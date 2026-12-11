package com.jarvis.assistant.automation

import com.jarvis.assistant.domain.model.PermissionSnapshot

enum class PermissionItemId(
    val title: String,
    val optional: Boolean,
    val rationale: String,
    val declinedImpact: String
) {
    MICROPHONE(
        title = "Microphone (RECORD_AUDIO)",
        optional = true,
        rationale = "Required only for voice commands, hands-free listening, and barge-in interruption.",
        declinedImpact = "Text chat, AI routing, web research, notes, and UI automation continue working normally."
    ),
    NOTIFICATIONS(
        title = "Notifications (POST_NOTIFICATIONS)",
        optional = true,
        rationale = "Used to show the active voice service notification, reminder alerts, and background task updates.",
        declinedImpact = "Core chat and foreground actions continue working without system notification alerts."
    ),
    ACCESSIBILITY(
        title = "Accessibility Service",
        optional = true,
        rationale = "Permits reading visible UI hierarchies and executing user-approved taps, typing, scrolling, and navigation in supported apps.",
        declinedImpact = "App intents, chat, web research, and voice continue working; automated UI tapping/reading is disabled."
    ),
    OVERLAY(
        title = "Display Over Other Apps",
        optional = true,
        rationale = "Allows an optional compact HUD overlay showing active agent status with quick Pause/Cancel/Off controls.",
        declinedImpact = "All features remain usable inside the main J.A.R.V.I.S. Home screen."
    ),
    SCREEN_CAPTURE(
        title = "Screen Capture (MediaProjection)",
        optional = true,
        rationale = "Requested strictly on-demand when you ask J.A.R.V.I.S. to OCR screen content that the Accessibility UI tree cannot expose. Protected FLAG_SECURE screens remain blocked.",
        declinedImpact = "Image URI OCR and Accessibility tree inspection still function where permitted."
    ),
    NOTIFICATION_LISTENER(
        title = "Notification Access & Filter",
        optional = true,
        rationale = "Allows J.A.R.V.I.S. to inspect notifications only from packages you explicitly permit, with OTPs and passwords redacted.",
        declinedImpact = "Notification-driven workflows stay disabled; all other assistant capabilities work normally."
    ),
    EXACT_ALARMS(
        title = "Exact Alarms",
        optional = true,
        rationale = "Ensures scheduled reminders fire at the exact time requested without Android Doze drift.",
        declinedImpact = "In-app reminders still appear in your timeline and upcoming list."
    ),
    BATTERY_BACKGROUND(
        title = "Background Operation & Battery",
        optional = true,
        rationale = "Explains Samsung/Android 16 battery optimization policies so hands-free voice or scheduled tasks are not killed aggressively while active.",
        declinedImpact = "Battery saver stays strict; active tasks run whenever the app is foregrounded or via Android-scheduled windows."
    ),
    CAMERA(
        title = "Camera (CAMERA)",
        optional = true,
        rationale = "Used only when you capture a photo for chat or open the authorized Combined Live Camera + Voice session.",
        declinedImpact = "You can still pick saved photos/videos from your gallery; live camera vision stays disabled."
    )
}

enum class PermissionItemState(val label: String) {
    GRANTED("GRANTED"),
    DECLINED_OPTIONAL("DECLINED (OPTIONAL)"),
    NOT_GRANTED("NOT GRANTED")
}

object PermissionCatalog {

    fun isGranted(item: PermissionItemId, snapshot: PermissionSnapshot): Boolean = when (item) {
        PermissionItemId.MICROPHONE -> snapshot.microphoneGranted
        PermissionItemId.CAMERA -> snapshot.cameraGranted
        PermissionItemId.NOTIFICATIONS -> snapshot.notificationsGranted
        PermissionItemId.ACCESSIBILITY -> snapshot.accessibilityEnabled
        PermissionItemId.OVERLAY -> snapshot.overlayGranted
        PermissionItemId.SCREEN_CAPTURE -> snapshot.screenCaptureConsented
        PermissionItemId.NOTIFICATION_LISTENER -> snapshot.notificationAccessEnabled
        PermissionItemId.EXACT_ALARMS -> snapshot.exactAlarmAllowed
        PermissionItemId.BATTERY_BACKGROUND -> snapshot.ignoringBatteryOptimizations
    }

    fun evaluateState(item: PermissionItemId, snapshot: PermissionSnapshot): PermissionItemState {
        return when {
            isGranted(item, snapshot) -> PermissionItemState.GRANTED
            item.name in snapshot.declinedOptionalIds -> PermissionItemState.DECLINED_OPTIONAL
            else -> PermissionItemState.NOT_GRANTED
        }
    }

    fun declineOptional(currentDeclined: Set<String>, item: PermissionItemId): Set<String> {
        return if (item.optional) currentDeclined + item.name else currentDeclined
    }

    fun clearDeclined(currentDeclined: Set<String>, item: PermissionItemId): Set<String> {
        return currentDeclined - item.name
    }
}
