package com.jarvis.assistant.ui.state

import android.Manifest
import android.app.AlarmManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.jarvis.assistant.automation.NotificationAccessPolicy
import com.jarvis.assistant.automation.ScreenCaptureConsentManager
import com.jarvis.assistant.domain.model.PermissionSnapshot

object PermissionStatusChecker {

    fun inspect(
        context: Context,
        overlayFeatureEnabled: Boolean = false,
        declinedOptionalIds: Set<String> = emptySet()
    ): PermissionSnapshot {
        val mic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val camera = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        val notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        val overlay = Settings.canDrawOverlays(context)

        val exactAlarm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val am = context.getSystemService(AlarmManager::class.java)
            am?.canScheduleExactAlarms() == true
        } else {
            true
        }

        val accessibility = isServiceEnabledInSecureSettings(
            context = context,
            settingKey = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            packageName = context.packageName
        )

        val notificationListener = isServiceEnabledInSecureSettings(
            context = context,
            settingKey = "enabled_notification_listeners",
            packageName = context.packageName
        )

        val pm = context.getSystemService(PowerManager::class.java)
        val ignoringBattery = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        val notifPolicy = NotificationAccessPolicy(context)
        val awarenessPolicy = com.jarvis.assistant.automation.ContinuousAwarenessPolicy(context)

        return PermissionSnapshot(
            microphoneGranted = mic,
            cameraGranted = camera,
            notificationsGranted = notifications,
            accessibilityEnabled = accessibility,
            overlayGranted = overlay,
            exactAlarmAllowed = exactAlarm,
            notificationAccessEnabled = notificationListener,
            screenCaptureConsented = ScreenCaptureConsentManager.consentGranted.value,
            screenCaptureNeedsReauth = ScreenCaptureConsentManager.needsReauth.value,
            ignoringBatteryOptimizations = ignoringBattery,
            overlayFeatureEnabled = overlayFeatureEnabled && overlay,
            notificationPolicyEnabled = notifPolicy.isReaderEnabled(),
            notificationAllowedPackages = notifPolicy.allowedPackages(),
            declinedOptionalIds = declinedOptionalIds,
            continuousAwarenessEnabled = awarenessPolicy.isAwarenessEnabled(),
            awarenessPausedUntilMs = awarenessPolicy.pausedUntilMs(),
            authorizedAwarenessPackages = awarenessPolicy.authorizedPackages()
        )
    }

    private fun isServiceEnabledInSecureSettings(
        context: Context,
        settingKey: String,
        packageName: String
    ): Boolean {
        val enabled = Settings.Secure.getString(context.contentResolver, settingKey).orEmpty()
        if (enabled.isBlank()) return false
        return enabled.split(':').any { flat ->
            ComponentName.unflattenFromString(flat)?.packageName == packageName
        }
    }

    fun openAppDetails(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openOverlaySettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.fromParts("package", context.packageName, null)
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openExactAlarmSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } else {
            openAppDetails(context)
        }
    }

    fun openNotificationListenerSettings(context: Context) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openBatteryOptimizationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { openAppDetails(context) }
    }
}

