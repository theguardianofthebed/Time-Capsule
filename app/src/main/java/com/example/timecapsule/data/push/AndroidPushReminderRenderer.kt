package com.example.timecapsule.data.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.timecapsule.MainActivity
import com.example.timecapsule.R
import com.example.timecapsule.domain.model.PushReminderEvent

/** Renders generic time reminders and opens the ordinary authenticated app entry. */
class AndroidPushReminderRenderer(context: Context) : PushReminderRenderer {
    private val app = context.applicationContext
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val channelId = "capsule_time_reminders"

    /** Checks app permission and the specific reminder channel. */
    override fun isPermitted(): Boolean {
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                app, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED) return false
        return manager.getNotificationChannel(channelId)?.importance !=
            NotificationManager.IMPORTANCE_NONE
    }

    /** Checks permission again before displaying an alert without capsule details. */
    override fun postReminder(event: PushReminderEvent): PushPostResult {
        manager.createNotificationChannel(NotificationChannel(
            channelId, app.getString(R.string.push_reminder_channel),
            NotificationManager.IMPORTANCE_DEFAULT
        ))
        val open = Intent(app, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val tap = PendingIntent.getActivity(app, 0, open, PendingIntent.FLAG_IMMUTABLE)
        val alert = NotificationCompat.Builder(app, channelId)
            .setSmallIcon(R.drawable.ic_bell)
            .setContentTitle(app.getString(R.string.app_name))
            .setContentText(app.getString(R.string.push_reminder_message))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build()
        if (!isPermitted()) return PushPostResult.NOT_ATTEMPTED
        manager.notify("time_reminder:${event.accountUid}:${event.eventId}", 1, alert)
        return PushPostResult.ATTEMPTED
    }

    /** Removes active time reminders associated with a retired account. */
    fun cancelAccountReminders(uid: String) {
        val prefix = "time_reminder:$uid:"
        manager.activeNotifications.filter { it.tag?.startsWith(prefix) == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }
}
