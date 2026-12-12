package com.jarvis.assistant.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jarvis.assistant.runtime.JarvisRuntimeContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Listens strictly for `Intent.ACTION_USER_PRESENT` (post-unlock confirmation) and delegates to
 * `UnlockGreetingManager` via `JarvisRuntimeContainer` without launching `MainActivity`.
 */
class UnlockGreetingReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_USER_PRESENT) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            try {
                val runtime = JarvisRuntimeContainer.getInstance(appContext)
                runtime.unlockGreetingManager.handleUnlockEvent("USER_PRESENT")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
