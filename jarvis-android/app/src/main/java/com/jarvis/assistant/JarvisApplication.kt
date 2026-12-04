package com.jarvis.assistant

import android.app.Application
import com.jarvis.assistant.scheduling.ReminderNotificationHelper
import com.jarvis.assistant.scheduling.ReminderScheduler

class JarvisApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ReminderNotificationHelper.ensureChannel(this)
        runCatching {
            ReminderScheduler(this).ensurePeriodicMaintenance()
        }
    }
}
