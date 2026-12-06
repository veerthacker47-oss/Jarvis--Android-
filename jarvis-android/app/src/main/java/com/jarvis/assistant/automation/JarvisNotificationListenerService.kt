package com.jarvis.assistant.automation

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.RemoteInput as AndroidXRemoteInput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional NotificationListenerService respecting NotificationAccessPolicy toggles
 * and package allow/block filters while scrubbing OTPs, PINs, and API credentials,
 * and preserving active RemoteInput reply handles for strictly approved workflows.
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
        NotificationReplyRegistry.clear()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName.orEmpty()
        if (!policy.shouldReadPackage(pkg, packageName)) return

        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val rawConversation = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString().orEmpty()
        val rawBody = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val isGroup = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) ||
            (rawConversation.isNotBlank() && !rawConversation.equals(rawTitle, ignoreCase = true))

        val scrubbedTitle = DeviceSecurityGuard.redactSensitiveText(rawTitle)
        val scrubbedBody = DeviceSecurityGuard.redactSensitiveText(rawBody)
        val scrubbedConversation = DeviceSecurityGuard.redactSensitiveText(rawConversation)
        if (scrubbedTitle.isBlank() && scrubbedBody.isBlank()) return

        val notifKey = sbn.key ?: "$pkg:${sbn.postTime}"
        val replyCapability = extractReplyAction(notification)
        if (replyCapability != null) {
            NotificationReplyRegistry.register(
                ActiveReplyHandle(
                    notificationKey = notifKey,
                    packageName = pkg,
                    pendingIntent = replyCapability.first,
                    remoteInput = replyCapability.second,
                    registeredAtMs = sbn.postTime
                )
            )
        } else {
            NotificationReplyRegistry.unregister(notifKey)
        }

        val senderName = when {
            scrubbedTitle.contains(":") && isGroup -> scrubbedTitle.substringAfter(":").trim()
            else -> scrubbedTitle
        }

        val wasRedacted = (scrubbedTitle != rawTitle) || (scrubbedBody != rawBody)
        NotificationBridge.record(
            CapturedNotificationItem(
                id = UUID.randomUUID().toString(),
                key = notifKey,
                packageName = pkg,
                title = scrubbedTitle.take(120),
                text = scrubbedBody.take(400),
                postedAtMs = sbn.postTime,
                sensitiveRedacted = wasRedacted,
                conversationTitle = scrubbedConversation.take(120),
                senderName = senderName.take(80),
                hasDirectReplyAction = replyCapability != null,
                isGroupConversation = isGroup
            )
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        NotificationBridge.removeByKey(key)
        NotificationReplyRegistry.unregister(key)
    }

    private fun extractReplyAction(notification: Notification): Pair<PendingIntent, android.app.RemoteInput>? {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val remoteInputs = action.remoteInputs ?: continue
            val textInput = remoteInputs.firstOrNull { !it.isDataOnly } ?: continue
            val intent = action.actionIntent ?: continue
            return intent to textInput
        }
        return null
    }
}

data class ActiveReplyHandle(
    val notificationKey: String,
    val packageName: String,
    val pendingIntent: PendingIntent,
    val remoteInput: android.app.RemoteInput,
    val registeredAtMs: Long
)

object NotificationReplyRegistry {
    private val handles = ConcurrentHashMap<String, ActiveReplyHandle>()

    fun register(handle: ActiveReplyHandle) {
        handles[handle.notificationKey] = handle
    }

    fun unregister(notificationKey: String) {
        handles.remove(notificationKey)
    }

    fun hasReplyAction(notificationKey: String): Boolean = handles.containsKey(notificationKey)

    fun sendDirectReply(context: Context, notificationKey: String, replyText: String): Result<String> {
        val handle = handles[notificationKey]
            ?: return Result.failure(IllegalStateException("Active RemoteInput reply action is no longer available for this notification."))
        val cleanText = DeviceSecurityGuard.redactSensitiveText(replyText.trim())
        if (cleanText.isBlank()) {
            return Result.failure(IllegalArgumentException("Reply text cannot be blank."))
        }
        return runCatching {
            val fillInIntent = Intent()
            val bundle = Bundle().apply {
                putCharSequence(handle.remoteInput.resultKey, cleanText)
            }
            AndroidXRemoteInput.addResultsToIntent(
                arrayOf(AndroidXRemoteInput.Builder(handle.remoteInput.resultKey).build()),
                fillInIntent,
                bundle
            )
            handle.pendingIntent.send(context, 0, fillInIntent)
            "Direct reply dispatched via OS RemoteInput for ${handle.packageName}."
        }
    }

    fun clear() {
        handles.clear()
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
        NotificationReplyRegistry.clear()
    }
}

