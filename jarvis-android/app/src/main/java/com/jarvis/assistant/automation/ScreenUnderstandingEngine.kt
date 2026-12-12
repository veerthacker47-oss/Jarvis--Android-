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
        var capturedImageBase64: String? = null
        var capturedWidthPx = treeSnapshot?.screenWidthPx ?: 0
        var capturedHeightPx = treeSnapshot?.screenHeightPx ?: 0
        if (includeOcrScreenshot) {
            when (val axShot = accessibilityScreenshotProvider()) {
                is ScreenshotOutcome.Success -> {
                    try {
                        axShot.bitmap?.let { bmp ->
                            if (!bmp.isRecycled) {
                                if (capturedWidthPx <= 0) capturedWidthPx = bmp.width
                                if (capturedHeightPx <= 0) capturedHeightPx = bmp.height
                            }
                        }
                        capturedImageBase64 = encodeBitmapBoundedJpeg(axShot.bitmap)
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
                                    mpShot.bitmap?.let { bmp ->
                                        if (!bmp.isRecycled) {
                                            if (capturedWidthPx <= 0) capturedWidthPx = bmp.width
                                            if (capturedHeightPx <= 0) capturedHeightPx = bmp.height
                                        }
                                    }
                                    capturedImageBase64 = encodeBitmapBoundedJpeg(mpShot.bitmap)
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

        val hasPasswordFields = treeSnapshot?.containsSensitiveFields == true
        val authReason = DeviceSecurityGuard.containsRestrictedAuthOrChallenge(combined)
        val safeVisionImage = if (hasPasswordFields || authReason != null) null else capturedImageBase64
        val explanation = when {
            authReason != null -> {
                limitations.add("Protected authentication/challenge screen detected ($authReason); AI explanation skipped.")
                null
            }
            !explainPrompt.isNullOrBlank() && (combined.isNotBlank() || safeVisionImage != null) -> {
                askAiToExplain(
                    question = explainPrompt,
                    screenContent = combined.ifBlank { "No UI tree or OCR text extracted; analyze attached screenshot directly." },
                    imageBase64Jpeg = safeVisionImage
                )
            }
            else -> null
        }

        ScreenUnderstandingResult(
            success = combined.isNotBlank() || safeVisionImage != null,
            sourcesUsed = sources,
            foregroundPackage = treeSnapshot?.packageName,
            extractedText = ocrText,
            uiSummary = uiSummary,
            explanation = explanation,
            limitations = limitations,
            headings = headings,
            expandableLabels = expandables,
            detectedUrls = detectedUrls,
            actionableLabels = actionable,
            screenshotBase64 = safeVisionImage,
            screenWidthPx = capturedWidthPx,
            screenHeightPx = capturedHeightPx,
            screenStateVersion = treeSnapshot?.screenStateVersion ?: 0L,
            structuralDigest = treeSnapshot?.digestHash.orEmpty(),
            treeSnapshot = treeSnapshot
        )
    }

    private suspend fun askAiToExplain(
        question: String,
        screenContent: String,
        imageBase64Jpeg: String? = null
    ): String? {
        val router = providerRouter ?: return null
        val prompt = buildString {
            appendLine("Explain the visible screen content clearly and concisely for the user.")
            appendLine("User request: $question")
            appendLine()
            appendLine(screenContent)
        }
        val sysPrompt = "You are J.A.R.V.I.S. Describe only what is grounded in the provided UI tree, OCR text, and attached screen image. Never fabricate unseen UI controls or sensitive credentials."
        if (!imageBase64Jpeg.isNullOrBlank()) {
            val visionRequest = AiChatRequest(
                systemPrompt = sysPrompt,
                messages = listOf(
                    AiChatMessage(
                        role = AiRole.USER,
                        content = prompt,
                        imageBase64Jpeg = imageBase64Jpeg
                    )
                ),
                requiredCapabilities = setOf(ModelCapability.CHAT, ModelCapability.VISION),
                temperature = 0.2,
                maxTokens = 800
            )
            when (val res = router.routeAndComplete(visionRequest) { }) {
                is ProviderRouter.RoutingOutcome.Success -> return DeviceSecurityGuard.redactSensitiveText(res.response.text)
                is ProviderRouter.RoutingOutcome.Failure -> Unit // Fall back to text-only chat below
            }
        }
        val textRequest = AiChatRequest(
            systemPrompt = sysPrompt,
            messages = listOf(AiChatMessage(role = AiRole.USER, content = prompt)),
            requiredCapabilities = setOf(ModelCapability.CHAT),
            temperature = 0.2,
            maxTokens = 700
        )
        return when (val res = router.routeAndComplete(textRequest) { }) {
            is ProviderRouter.RoutingOutcome.Success -> DeviceSecurityGuard.redactSensitiveText(res.response.text)
            is ProviderRouter.RoutingOutcome.Failure -> null
        }
    }

    private fun encodeBitmapBoundedJpeg(bitmap: Bitmap?): String? {
        if (bitmap == null || bitmap.isRecycled) return null
        return runCatching {
            val maxDim = 1024
            val w = bitmap.width.coerceAtLeast(1)
            val h = bitmap.height.coerceAtLeast(1)
            val scale = minOf(1f, maxDim.toFloat() / maxOf(w, h).toFloat())
            val scaled = if (scale < 0.99f) {
                Bitmap.createScaledBitmap(bitmap, (w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1), true)
            } else {
                bitmap
            }
            val out = java.io.ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 76, out)
            if (scaled !== bitmap) scaled.recycle()
            val bytes = out.toByteArray()
            if (bytes.isEmpty() || bytes.size > 1_500_000) null
            else android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        }.getOrNull()
    }

    companion object {
        private val URL_REGEX = Regex("""https?://[^\s<>"'\)]+""")
    }
}
