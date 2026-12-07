package cc.linebreak.feature.system.liveactivity

import cc.linebreak.core.log.AppLog
import cc.linebreak.feature.system.notifications.SystemNotificationChannels
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * One notification ID per kind of Live Update, a fresh activity ID per start, and the stale date as
 * the notification's timeout. The state is tracked here rather than read back from the shade, whose
 * list lags a post.
 */
internal class LiveUpdateTracker(
    private val context: Context,
    private val notificationID: Int,
    private val channel: String,
) {
    class Entry(var staleAt: Instant, var state: LiveActivity.State)

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private val manager = NotificationManagerCompat.from(context)

    /** Notifications allowed for the app and this channel. */
    fun areEnabled(): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        SystemNotificationChannels.ensure(context)
        val importance = context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(channel)?.importance
        return importance != NotificationManager.IMPORTANCE_NONE
    }

    fun state(id: String): LiveActivity.State? = synchronized(lock) {
        val entry = entries[id] ?: return null
        if (entry.state == LiveActivity.State.Active && Instant.now().isAfter(entry.staleAt)) LiveActivity.State.Stale else entry.state
    }

    /** Posts a new one; throws [LiveUpdateSystem.RequestError] when notifications are off. */
    @SuppressLint("MissingPermission")
    fun request(staleDate: Instant, build: (String, Duration) -> Notification): String {
        if (!manager.areNotificationsEnabled()) throw LiveUpdateSystem.RequestError("NotificationsDisabled")
        if (!areEnabled()) throw LiveUpdateSystem.RequestError("ChannelBlocked")
        val id = UUID.randomUUID().toString().lowercase().take(8)
        synchronized(lock) {
            // One at a time: an older one is replaced.
            entries.values.forEach { if (it.state.isShowing) it.state = LiveActivity.State.Ended }
            entries[id] = Entry(staleDate, LiveActivity.State.Active)
        }
        try {
            manager.notify(notificationID, build(id, timeout(staleDate)))
        } catch (error: SecurityException) {
            synchronized(lock) { entries.remove(id) }
            throw LiveUpdateSystem.RequestError("PermissionDenied")
        }
        return id
    }

    @SuppressLint("MissingPermission")
    fun update(id: String, staleDate: Instant, build: (String, Duration) -> Notification) {
        synchronized(lock) {
            val entry = entries[id] ?: return
            if (!entry.state.isShowing) return
            entry.staleAt = staleDate
            entry.state = LiveActivity.State.Active
        }
        runCatching { manager.notify(notificationID, build(id, timeout(staleDate))) }
            .onFailure { AppLog.audio.error { "Live Update not updated: ${it::class.java.simpleName}" } }
    }

    fun end(id: String) {
        val current = synchronized(lock) {
            val entry = entries.remove(id)
            entry != null && entry.state.isShowing && entries.values.none { it.state.isShowing }
        }
        if (current) manager.cancel(notificationID)
    }

    fun endAll() {
        synchronized(lock) { entries.clear() }
        manager.cancel(notificationID)
    }

    fun dismissed(id: String) = synchronized(lock) {
        entries[id]?.state = LiveActivity.State.Dismissed
    }

    private fun timeout(staleDate: Instant): Duration =
        maxOf(1L, staleDate.toEpochMilli() - Instant.now().toEpochMilli()).milliseconds
}

internal object LiveUpdateSystem {
    class RequestError(val reason: String) : Exception(reason)

    fun dictation(context: Context): LiveUpdateTracker =
        LiveUpdateTracker(context.applicationContext, LiveUpdateNotifications.DICTATION_ID, SystemNotificationChannels.DICTATION)

}
