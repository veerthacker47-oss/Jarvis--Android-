package com.jarvis.assistant.automation

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

/**
 * Optional NotificationListenerService respecting NotificationAccessPolicy toggles
 * and package allow/block filters while scrubbing OTPs, PINs, and API credentials.
 */
class JarvisNotificationListenerService : NotificationListenerService() {

    private lateinit var policy: NotificationAccessPolicy

    override fun onCreate() {
        super.onCreate()
        policy = NotificationAccessPolicy(this)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationBridge.setConnected(true)
    }

    override fun onListenerDisconnected() {
        NotificationBridge.setConnected(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName.orEmpty()
        if (!policy.shouldReadPackage(pkg, packageName)) return

        val extras = sbn.notification?.extras ?: return
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val rawBody = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()

        val scrubbedTitle = DeviceSecurityGuard.redactSensitiveText(rawTitle)
        val scrubbedBody = DeviceSecurityGuard.redactSensitiveText(rawBody)
        if (scrubbedTitle.isBlank() && scrubbedBody.isBlank()) return

        val wasRedacted = (scrubbedTitle != rawTitle) || (scrubbedBody != rawBody)
        NotificationBridge.record(
            CapturedNotificationItem(
                id = UUID.randomUUID().toString(),
                key = sbn.key ?: "$pkg:${sbn.postTime}",
                packageName = pkg,
                title = scrubbedTitle.take(120),
                text = scrubbedBody.take(400),
                postedAtMs = sbn.postTime,
                sensitiveRedacted = wasRedacted
            )
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        NotificationBridge.removeByKey(key)
    }
}

object NotificationBridge {
    private const val MAX_ITEMS = 40

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _recentItems = MutableStateFlow<List<CapturedNotificationItem>>(emptyList())
    val recentItems: StateFlow<List<CapturedNotificationItem>> = _recentItems.asStateFlow()

    fun setConnected(isConnected: Boolean) {
        _connected.value = isConnected
    }

    fun record(item: CapturedNotificationItem) {
        _recentItems.update { current ->
            val filtered = current.filterNot { it.key == item.key }
            (listOf(item) + filtered).take(MAX_ITEMS)
        }
    }

    fun removeByKey(key: String) {
        _recentItems.update { list -> list.filterNot { it.key == key } }
    }

    fun clearAll() {
        _recentItems.value = emptyList()
    }
}
