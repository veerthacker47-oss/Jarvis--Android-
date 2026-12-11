package com.jarvis.assistant.automation

import android.content.Context
import android.content.SharedPreferences
import com.jarvis.assistant.domain.model.PermissionSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionsAndScreenUnderstandingTest {

    @Test
    fun permissionCatalogTracksGrantsOptionalDeclinesAndReEnable() {
        var declined = emptySet<String>()
        val initial = PermissionSnapshot(
            microphoneGranted = true,
            notificationsGranted = false,
            accessibilityEnabled = false,
            overlayGranted = false,
            screenCaptureConsented = false,
            declinedOptionalIds = declined
        )

        assertEquals(PermissionItemState.GRANTED, PermissionCatalog.evaluateState(PermissionItemId.MICROPHONE, initial))
        assertEquals(PermissionItemState.NOT_GRANTED, PermissionCatalog.evaluateState(PermissionItemId.ACCESSIBILITY, initial))

        // Declining optional permissions works gracefully without breaking other granted capabilities
        declined = PermissionCatalog.declineOptional(declined, PermissionItemId.ACCESSIBILITY)
        declined = PermissionCatalog.declineOptional(declined, PermissionItemId.OVERLAY)
        val afterDecline = initial.copy(declinedOptionalIds = declined)

        assertEquals(PermissionItemState.DECLINED_OPTIONAL, PermissionCatalog.evaluateState(PermissionItemId.ACCESSIBILITY, afterDecline))
        assertEquals(PermissionItemState.DECLINED_OPTIONAL, PermissionCatalog.evaluateState(PermissionItemId.OVERLAY, afterDecline))
        assertEquals(PermissionItemState.GRANTED, PermissionCatalog.evaluateState(PermissionItemId.MICROPHONE, afterDecline))

        // Clearing decline prepares re-request
        val cleared = afterDecline.copy(
            declinedOptionalIds = PermissionCatalog.clearDeclined(declined, PermissionItemId.ACCESSIBILITY)
        )
        assertEquals(PermissionItemState.NOT_GRANTED, PermissionCatalog.evaluateState(PermissionItemId.ACCESSIBILITY, cleared))

        // Camera permission is tracked cleanly and optional
        val withCamera = cleared.copy(cameraGranted = true)
        assertEquals(PermissionItemState.GRANTED, PermissionCatalog.evaluateState(PermissionItemId.CAMERA, withCamera))
        assertEquals(PermissionItemState.NOT_GRANTED, PermissionCatalog.evaluateState(PermissionItemId.CAMERA, initial))
    }

    @Test
    fun accessibilityBridgeTracksConnectionDisconnectionAndSnapshotSafely() {
        AccessibilityBridge.detach()
        assertFalse(AccessibilityBridge.connected.value)
        val detachedInspect = AccessibilityBridge.inspectScreenNow()
        assertFalse(detachedInspect.success)
        assertTrue(detachedInspect.message.contains("not connected"))

        val sampleTree = ScreenTreeSnapshot(
            packageName = "com.example.notes",
            nodes = listOf(
                UiNodeSnapshot(
                    index = 0,
                    viewIdResourceName = "com.example.notes:id/title",
                    className = "android.widget.TextView",
                    text = "Meeting Notes",
                    contentDescription = "",
                    bounds = UiNodeBounds(0, 0, 400, 120),
                    clickable = true,
                    editable = false,
                    scrollable = false,
                    focused = false,
                    isPasswordMasked = false
                )
            )
        )
        AccessibilityBridge.updateLatestSnapshot(sampleTree)
        AccessibilityBridge.recordInterruption("Accessibility service interrupted by system.")
        assertEquals("com.example.notes", AccessibilityBridge.latestSnapshot.value?.packageName)
        assertTrue(AccessibilityBridge.lastNotice.value!!.contains("interrupted"))

        AccessibilityBridge.updateLatestSnapshot(null)
    }

    @Test
    fun screenUnderstandingCombinesTreeAndOcrRedactsSecretsAndRespectsFlagSecure() = runBlocking {
        val fakeOcr = object : OcrRecognizer {
            override suspend fun recognizeCapture(capture: ScreenshotOutcome.Success): Result<String> =
                Result.success("Inbox summary. Verification code 482910. Key sk-proj-secret1234567890")

            override suspend fun recognizeImageUri(context: Context?, uriString: String): Result<String> =
                Result.success("Invoice #991 Total $42.00 OTP 123456")
        }

        val sampleTree = ScreenTreeSnapshot(
            packageName = "com.example.mail",
            nodes = listOf(
                UiNodeSnapshot(
                    index = 0,
                    viewIdResourceName = "compose_btn",
                    className = "android.widget.Button",
                    text = "Compose",
                    contentDescription = "",
                    bounds = UiNodeBounds(10, 10, 100, 80),
                    clickable = true,
                    editable = false,
                    scrollable = false,
                    focused = false,
                    isPasswordMasked = false
                )
            )
        )

        // 1. Combined Accessibility tree + Accessibility screenshot OCR with OTP/API redaction
        val combinedEngine = ScreenUnderstandingEngine(
            ocrRecognizer = fakeOcr,
            accessibilitySnapshotProvider = { sampleTree },
            accessibilityScreenshotProvider = { ScreenshotOutcome.Success(null, "frame-1") }
        )
        val combined = combinedEngine.understandCurrentScreen(includeOcrScreenshot = true)
        assertTrue(combined.success)
        assertTrue(CaptureSource.ACCESSIBILITY_TREE in combined.sourcesUsed)
        assertTrue(CaptureSource.ACCESSIBILITY_SCREENSHOT_OCR in combined.sourcesUsed)
        assertFalse(combined.extractedText.contains("482910"))
        assertFalse(combined.extractedText.contains("sk-proj-secret1234567890"))
        assertTrue(combined.extractedText.contains("[REDACTED_CODE]"))
        assertTrue(combined.extractedText.contains("[REDACTED_KEY]"))

        // 2. Falls back cleanly to MediaProjection when Accessibility capture is unavailable
        val fallbackEngine = ScreenUnderstandingEngine(
            ocrRecognizer = fakeOcr,
            accessibilitySnapshotProvider = { null },
            accessibilityScreenshotProvider = { ScreenshotOutcome.Unavailable("Accessibility disabled") },
            mediaProjectionCaptureProvider = { ScreenshotOutcome.Success(null, "mp-frame") }
        )
        val mpResult = fallbackEngine.understandCurrentScreen(includeOcrScreenshot = true)
        assertTrue(mpResult.success)
        assertEquals(setOf(CaptureSource.MEDIA_PROJECTION_OCR), mpResult.sourcesUsed)
        assertTrue(mpResult.limitations.any { it.contains("Accessibility") })

        // 3. Refuses MediaProjection bypass when FLAG_SECURE is reported
        var mpCalled = false
        val secureEngine = ScreenUnderstandingEngine(
            ocrRecognizer = fakeOcr,
            accessibilitySnapshotProvider = { null },
            accessibilityScreenshotProvider = {
                ScreenshotOutcome.Unavailable("Screen contains FLAG_SECURE protected content")
            },
            mediaProjectionCaptureProvider = {
                mpCalled = true
                ScreenshotOutcome.Success(null)
            }
        )
        val secureResult = secureEngine.understandCurrentScreen(includeOcrScreenshot = true)
        assertFalse(mpCalled)
        assertFalse(secureResult.success)
        assertTrue(secureResult.limitations.any { it.contains("FLAG_SECURE") })

        // 4. Image URI OCR redacts OTP codes cleanly
        val imageRes = combinedEngine.recognizeImageUri("content://gallery/receipt.png")
        assertTrue(imageRes.success)
        assertFalse(imageRes.extractedText.contains("123456"))
        assertTrue(imageRes.extractedText.contains("Invoice #991"))
    }

    @Test
    fun notificationPolicyAndOverlayControllerEnforcePermissionsAndFilters() {
        val prefs = InMemorySharedPreferences()
        val policy = NotificationAccessPolicy(prefs)

        // Disabled by default until explicitly enabled
        assertFalse(policy.isReaderEnabled())
        assertFalse(policy.shouldReadPackage("com.whatsapp", "com.jarvis.assistant"))

        policy.setReaderEnabled(true)
        assertTrue(policy.shouldReadPackage("com.whatsapp", "com.jarvis.assistant"))
        assertFalse(policy.shouldReadPackage("com.bank.app", "com.jarvis.assistant"))
        assertFalse(policy.shouldReadPackage("com.jarvis.assistant", "com.jarvis.assistant"))

        // Disable single package cleanly
        policy.setPackageAllowed("com.whatsapp", false)
        assertFalse(policy.shouldReadPackage("com.whatsapp", "com.jarvis.assistant"))

        // Overlay permission gating & disable control
        var overlayPermitted = false
        val overlay = JarvisOverlayController(
            context = null,
            canDrawOverlayCheck = { overlayPermitted }
        )
        assertFalse(overlay.setOverlayEnabled(true))
        assertFalse(overlay.state.value.featureEnabled)

        overlayPermitted = true
        assertTrue(overlay.setOverlayEnabled(true))
        overlay.updateAutomationStatus("run-9", "Research Agent", "Working: sk-proj-1234567890abcdef", isPaused = false)
        assertFalse(overlay.state.value.statusText.contains("sk-proj-1234567890abcdef"))
        overlay.hideAndDisable()
        assertFalse(overlay.state.value.featureEnabled)
    }

    @Test
    fun continuousAwarenessPolicyIncludesOneUiHomePauseResumeAndTracksMediaProjectionReauth() {
        val prefs = InMemorySharedPreferences()
        val policy = ContinuousAwarenessPolicy(prefs)
        policy.setAwarenessEnabled(true)

        assertTrue("com.sec.android.app.launcher" in policy.authorizedPackages())
        assertTrue(policy.isPackageAuthorized("com.sec.android.app.launcher", "com.jarvis.assistant"))
        assertTrue(policy.isAwarenessActiveNow(nowMs = 1_000L))

        policy.pauseAwareness(durationMs = 3_600_000L, nowMs = 1_000L)
        assertTrue(policy.isAwarenessPausedNow(nowMs = 2_000L))
        assertFalse(policy.isAwarenessActiveNow(nowMs = 2_000L))
        assertFalse(policy.isPackageAuthorized("com.android.chrome", "com.jarvis.assistant", nowMs = 2_000L))

        policy.resumeAwareness()
        assertFalse(policy.isAwarenessPausedNow(nowMs = 3_000L))
        assertTrue(policy.isAwarenessActiveNow(nowMs = 3_000L))

        ScreenCaptureConsentManager.clearConsent()
        assertFalse(ScreenCaptureConsentManager.needsReauth.value)
        ScreenCaptureConsentManager.onConsentResult(android.app.Activity.RESULT_OK, android.content.Intent("test"))
        assertTrue(ScreenCaptureConsentManager.consentGranted.value)
        assertFalse(ScreenCaptureConsentManager.needsReauth.value)

        val consumed = ScreenCaptureConsentManager.consumeToken()
        assertTrue(consumed != null)
        assertFalse(ScreenCaptureConsentManager.consentGranted.value)
        assertTrue(ScreenCaptureConsentManager.needsReauth.value)
        ScreenCaptureConsentManager.clearConsent()
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }
}
