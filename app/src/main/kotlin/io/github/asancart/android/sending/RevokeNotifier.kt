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
import java.util.Collections

/**
 * REQ-APP-030: one notification when a Profile becomes revoked, if notifications are allowed. Tapping
 * it opens the app on Home, where the banner explains what to do. No developer text, no IDs. It goes away
 * when it isn't true any more ([keepOnly], T4.57).
 */
class RevokeNotifier(private val context: Context) {
    /** Posted by this process: the system may not list one yet that was posted a moment ago. */
    private val posted = Collections.synchronizedSet(HashSet<String>())

    /** Takes away the notifications of Profiles not in [revoked], also those of an earlier process. */
    fun keepOnly(revoked: Set<String>) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val shown = manager.activeNotifications.filter { it.id == ID }.mapNotNull { it.tag }
        for (id in shown + posted.toList()) if (id !in revoked) manager.cancel(id, ID)
        posted.retainAll(revoked)
    }

    /** False: notifications aren't allowed, so nobody was told. */
    fun notify(profile: Profile): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, context.getString(R.string.notify_channel_connection), NotificationManager.IMPORTANCE_DEFAULT),
            )
            // The user can turn off this one kind.
            if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return false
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
        return try {
            manager.notify(profile.id, ID, n)
            posted += profile.id
            true
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS withdrawn in between: the Home banner still says it.
            false
        }
    }

    companion object {
        const val CHANNEL = "connection"
        private const val ID = 30
    }
}
