package io.github.asancart.android.sending

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.asancart.android.MainActivity
import io.github.asancart.android.R
import io.github.asancart.android.core.profile.Profile

/**
 * REQ-APP-030: one notification when a Profile becomes revoked, if notifications are allowed. Tapping
 * it opens the app on Home, where the banner explains what to do. No developer text, no IDs.
 */
class RevokeNotifier(private val context: Context) {
    fun notify(profile: Profile) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.notify_channel_connection), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(context, CHANNEL) else android.app.Notification.Builder(context)
        val n = builder
            .setSmallIcon(R.drawable.ic_lock)
            .setContentTitle(context.getString(R.string.profile_revoked_title))
            .setContentText(context.getString(R.string.notify_revoked_body, profile.name))
            .setStyle(android.app.Notification.BigTextStyle().bigText(context.getString(R.string.notify_revoked_body, profile.name)))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(profile.id, ID, n)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS withdrawn in between: the Home banner still says it.
        }
    }

    companion object {
        const val CHANNEL = "connection"
        private const val ID = 30
    }
}
