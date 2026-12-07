package cc.linebreak.feature.system.notifications

import cc.linebreak.feature.system.R
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/**
 * Android notification channels for Live Updates and notifications. Created on first use
 * (idempotent). One per kind, so each can be silenced on its own.
 */
object SystemNotificationChannels {
    /** A hands-free recording's Live Update. */
    const val DICTATION = "dictation"
    /** A push of a kind this app doesn't know. */
    const val SESSIONS = "sessions"
    /** A session waits on a permission or a question. */
    const val PUSH_ATTENTION = "push-attention"
    /** A session finished. */
    const val PUSH_FINISHED = "push-finished"
    /** A session failed. */
    const val PUSH_FAILED = "push-failed"
    /** The share sheet's “sent” and “continue” notices. */
    const val SHARE = "share"

    fun ensure(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.deleteNotificationChannel("session-run")
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(DICTATION, context.getString(R.string.system_channel_recording), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
                NotificationChannel(SESSIONS, context.getString(R.string.system_channel_session_updates), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(PUSH_ATTENTION, context.getString(R.string.system_channel_push_attention), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(PUSH_FINISHED, context.getString(R.string.system_channel_push_finished), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(PUSH_FAILED, context.getString(R.string.system_channel_push_failed), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(SHARE, context.getString(R.string.system_channel_shared_items), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    setShowBadge(false)
                },
            ),
        )
    }
}
