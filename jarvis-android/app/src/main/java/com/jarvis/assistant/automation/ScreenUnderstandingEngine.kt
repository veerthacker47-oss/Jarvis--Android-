package com.jarvis.assistant.automation

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.jarvis.assistant.ai.model.AiChatMessage
import com.jarvis.assistant.ai.model.AiChatRequest
import com.jarvis.assistant.ai.model.AiRole
import com.jarvis.assistant.ai.routing.ProviderRouter
import com.jarvis.assistant.domain.model.ModelCapability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Abstraction over ML Kit text extraction so OCR processing and redaction
 * can be verified cleanly in JVM unit tests without Play Services runtime.
 */
interface OcrRecognizer {
    suspend fun recognizeCapture(capture: ScreenshotOutcome.Success): Result<String>
    suspend fun recognizeImageUri(context: Context?, uriString: String): Result<String>
}

class MlKitOcrRecognizer : OcrRecognizer {
    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    override suspend fun recognizeCapture(capture: ScreenshotOutcome.Success): Result<String> {
        val bmp: Bitmap = capture.bitmap
            ?: return Result.failure(IllegalArgumentException("Screenshot bitmap was empty."))
        val input = InputImage.fromBitmap(bmp, 0)
        return runTask(input)
    }

    override suspend fun recognizeImageUri(context: Context?, uriString: String): Result<String> {
        val ctx = context ?: return Result.failure(IllegalStateException("Android Context required for image URI OCR."))
        val uri = runCatching { Uri.parse(uriString) }.getOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid image URI."))
        val input = InputImage.fromFilePath(ctx, uri)
        return runTask(input)
    }

    private suspend fun runTask(input: InputImage): Result<String> {
        val deferred = CompletableDeferred<Result<String>>()
        recognizer.process(input)
            .addOnSuccessListener { visionText ->
                deferred.complete(Result.success(visionText.text.orEmpty()))
            }
            .addOnFailureListener { err ->
                deferred.complete(Result.failure(err))
            }
        return deferred.await()
    }
}

/**
 * Combines Accessibility UI tree inspection, Google ML Kit OCR on authorized images or captures,
 * capture-limitation transparency, sensitive-data redaction, and optional online AI explanation.
 */
class ScreenUnderstandingEngine(
    private val context: Context? = null,
    private val ocrRecognizer: OcrRecognizer = MlKitOcrRecognizer(),
    private val providerRouter: ProviderRouter? = null,
    private val accessibilitySnapshotProvider: () -> ScreenTreeSnapshot? = {
        AccessibilityBridge.inspectScreenNow().verifiedSnapshot ?: AccessibilityBridge.latestSnapshot.value
    },
    private val accessibilityScreenshotProvider: suspend () -> ScreenshotOutcome = {
        AccessibilityBridge.takeScreenshot()
    },
    private val mediaProjectionCaptureProvider: suspend () -> ScreenshotOutcome = {
        if (context != null) {
            ScreenCaptureConsentManager.captureSingleFrame(context.applicationContext)
        } else {
            ScreenshotOutcome.Unavailable("MediaProjection requires Android Context.")
        }
    }
) {

    suspend fun recognizeImageUri(
        imageUri: String,
        question: String? = null
    ): ScreenUnderstandingResult = withContext(Dispatchers.IO) {
        val ocrResult = ocrRecognizer.recognizeImageUri(context, imageUri)
        val rawText = ocrResult.getOrNull().orEmpty()
        val cleanText = DeviceSecurityGuard.redactSensitiveText(rawText)

        if (ocrResult.isFailure) {
            return@withContext ScreenUnderstandingResult(
                success = false,
                sourcesUsed = emptySet(),
                foregroundPackage = null,
                extractedText = "",
                uiSummary = "",
                explanation = null,
                limitations = listOf(
                    "Image OCR failed: ${DeviceSecurityGuard.redactSensitiveText(ocrResult.exceptionOrNull()?.message)}"
                )
            )
        }

        val explanation = if (!question.isNullOrBlank() && cleanText.isNotBlank()) {
            askAiToExplain(question = question, screenContent = cleanText)
        } else null

        ScreenUnderstandingResult(
            success = cleanText.isNotBlank(),
            sourcesUsed = setOf(CaptureSource.IMAGE_URI_OCR),
            foregroundPackage = null,
            extractedText = cleanText,
            uiSummary = "",
            explanation = explanation,
            limitations = if (cleanText.isBlank()) listOf("ML Kit found no readable text in the selected image.") else emptyList()
        )
    }

    suspend fun understandCurrentScreen(
        includeOcrScreenshot: Boolean = true,
        explainPrompt: String? = null
    ): ScreenUnderstandingResult = withContext(Dispatchers.Default) {
        val sources = linkedSetOf<CaptureSource>()
        val limitations = mutableListOf<String>()

        val treeSnapshot = accessibilitySnapshotProvider()
        val uiSummary = if (treeSnapshot != null) {
            sources.add(CaptureSource.ACCESSIBILITY_TREE)
            treeSnapshot.toCompactSummary()
        } else {
            limitations.add("Accessibility Service is disabled or detached; structural UI tree unavailable.")
            ""
        }

        var ocrText = ""
        if (includeOcrScreenshot) {
            when (val axShot = accessibilityScreenshotProvider()) {
                is ScreenshotOutcome.Success -> {
                    try {
                        val ocr = ocrRecognizer.recognizeCapture(axShot)
                        ocrText = DeviceSecurityGuard.redactSensitiveText(ocr.getOrNull())
                        if (ocrText.isNotBlank()) {
                            sources.add(CaptureSource.ACCESSIBILITY_SCREENSHOT_OCR)
                        } else if (ocr.isFailure) {
                            limitations.add("ML Kit OCR error: ${ocr.exceptionOrNull()?.message ?: "unknown"}")
                        }
                    } finally {
                        axShot.bitmap?.recycle()
                    }
                }
                is ScreenshotOutcome.Unavailable -> {
                    limitations.add("Accessibility capture: ${axShot.reason}")
                    if (!axShot.reason.contains("FLAG_SECURE")) {
                        when (val mpShot = mediaProjectionCaptureProvider()) {
                            is ScreenshotOutcome.Success -> {
                                try {
                                    val ocr = ocrRecognizer.recognizeCapture(mpShot)
                                    ocrText = DeviceSecurityGuard.redactSensitiveText(ocr.getOrNull())
                                    if (ocrText.isNotBlank()) {
                                        sources.add(CaptureSource.MEDIA_PROJECTION_OCR)
                                    }
                                } finally {
                                    mpShot.bitmap?.recycle()
                                }
                            }
                            is ScreenshotOutcome.Unavailable -> {
                                limitations.add("MediaProjection OCR: ${mpShot.reason}")
                            }
                        }
                    }
                }
            }
        }

        val headings = treeSnapshot?.extractHeadings().orEmpty()
        val expandables = treeSnapshot?.extractExpandableControls().orEmpty()
        val actionable = treeSnapshot?.nodes
            ?.filter { !it.isPasswordMasked && (it.clickable || it.editable) }
            ?.map { it.displayLabel() }
            ?.filter { it.isNotBlank() }
            ?.distinct()
            .orEmpty()

        val ocrUrls = URL_REGEX.findAll(ocrText)
            .map { it.value.trimEnd('.', ',', ';', ')') }
            .toList()
        val detectedUrls = (treeSnapshot?.extractDetectedUrls().orEmpty() + ocrUrls).distinct()

        val combined = buildString {
            if (uiSummary.isNotBlank()) {
                appendLine("=== ACCESSIBILITY UI SUMMARY ===")
                appendLine(uiSummary)
            }
            if (ocrText.isNotBlank()) {
                appendLine("=== ML KIT OCR TEXT ===")
                appendLine(ocrText.take(3_500))
            }
        }.trim()

        val authReason = DeviceSecurityGuard.containsRestrictedAuthOrChallenge(combined)
        val explanation = when {
            authReason != null -> {
                limitations.add("Protected authentication/challenge screen detected ($authReason); AI explanation skipped.")
                null
            }
            !explainPrompt.isNullOrBlank() && combined.isNotBlank() -> {
                askAiToExplain(explainPrompt, combined)
            }
            else -> null
        }

        ScreenUnderstandingResult(
            success = combined.isNotBlank(),
            sourcesUsed = sources,
            foregroundPackage = treeSnapshot?.packageName,
            extractedText = ocrText,
            uiSummary = uiSummary,
            explanation = explanation,
            limitations = limitations,
            headings = headings,
            expandableLabels = expandables,
            detectedUrls = detectedUrls,
            actionableLabels = actionable
        )
    }

    private suspend fun askAiToExplain(question: String, screenContent: String): String? {
        val router = providerRouter ?: return null
        val prompt = buildString {
            appendLine("Explain the visible screen content clearly and concisely for the user.")
            appendLine("User request: $question")
            appendLine()
            appendLine(screenContent)
        }
        val request = AiChatRequest(
            systemPrompt = "You are J.A.R.V.I.S. Describe only what is grounded in the provided UI tree and OCR text. Never fabricate unseen UI controls or sensitive credentials.",
            messages = listOf(AiChatMessage(role = AiRole.USER, content = prompt)),
            requiredCapabilities = setOf(ModelCapability.CHAT),
            temperature = 0.2,
            maxTokens = 700
        )
        return when (val res = router.routeAndComplete(request) { }) {
            is ProviderRouter.RoutingOutcome.Success -> DeviceSecurityGuard.redactSensitiveText(res.response.text)
            is ProviderRouter.RoutingOutcome.Failure -> null
        }
    }

    companion object {
        private val URL_REGEX = Regex("""https?://[^\s<>"'\)]+""")
    }
}
