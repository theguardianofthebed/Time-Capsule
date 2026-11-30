package com.example.timecapsule.data.push

import com.example.timecapsule.BuildConfig
import com.example.timecapsule.TimeCapsuleApplication
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/** Receives data-only reminders and forwards token changes to the registration owner. */
class TimeReminderMessagingService : FirebaseMessagingService() {
    /** Passes only the data payload through the app's account and receipt checks. */
    override fun onMessageReceived(message: RemoteMessage) {
        if (!BuildConfig.CLOUD_PUSH_ENABLED || message.notification != null) return
        (application as TimeCapsuleApplication).pushReminders?.receive(message.data)
    }

    /** Updates registration when Firebase rotates this installation's token. */
    override fun onNewToken(token: String) {
        if (BuildConfig.CLOUD_PUSH_ENABLED) {
            (application as TimeCapsuleApplication).pushReminders?.refresh()
        }
    }
}
