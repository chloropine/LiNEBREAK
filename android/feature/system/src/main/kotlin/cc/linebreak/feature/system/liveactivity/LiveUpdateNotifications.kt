package cc.linebreak.feature.system.liveactivity

import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.feature.system.R
import cc.linebreak.feature.system.notifications.SystemNotificationChannels
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import java.time.Instant
import kotlin.time.Duration

/**
 * How a hands-free recording reads away from the app. Android 16 draws a promoted ongoing
 * notification (a Live Update) in the status bar chip, the shade and on the lock screen. Same
 * states, copy and buttons; Material visuals.
 */
object LiveUpdateNotifications {
    const val DICTATION_ID = 4102

    data class RecordingDisplay(val title: String, val startedAt: Instant, val isRecording: Boolean) {
        constructor(content: DictationActivityAttributes.ContentState, isStale: Boolean = false) :
            this(content.title, content.startedAt, !isStale)
    }

    /**
     * A hands-free recording while the app is away: a still mic, the session the words go to,
     * how long it has been recording, and Stop, which puts the words in that session's draft.
     * No transcript: the lock screen is for anyone to see.
     */
    fun dictation(context: Context, activityID: String, content: DictationActivityAttributes.ContentState, timeout: Duration): Notification {
        SystemNotificationChannels.ensure(context)
        val recording = RecordingDisplay(content)
        return NotificationCompat.Builder(context, SystemNotificationChannels.DICTATION)
            .setSmallIcon(SFSymbol.MicFill.drawable)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(true)
            .setRequestPromotedOngoing(true)
            .setContentTitle(recording.title)
            .setContentText(if (recording.isRecording) context.getString(R.string.system_recording_active) else context.getString(R.string.system_recording_stopped))
            .setWhen(recording.startedAt.toEpochMilli())
            .setShowWhen(true)
            .setUsesChronometer(recording.isRecording)
            .setContentIntent(openApp(context))
            .setDeleteIntent(LiveActivityActionReceiver.dismissed(context, LiveActivityActionReceiver.Kind.Dictation, activityID))
            .setTimeoutAfter(timeout.inWholeMilliseconds)
            .setStyle(NotificationCompat.ProgressStyle().setProgressIndeterminate(true).setStyledByProgress(false))
            .addAction(
                NotificationCompat.Action.Builder(
                    IconCompat.createWithResource(context, SFSymbol.StopFill.drawable),
                    context.getString(R.string.system_recording_stop),
                    LiveActivityActionReceiver.command(context, LiveActivityActionReceiver.ACTION_STOP_DICTATION),
                ).build(),
            )
            .build()
    }

    /** Tapping a Live Update opens the app. */
    private fun openApp(context: Context): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

}
