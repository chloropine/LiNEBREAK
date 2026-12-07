package cc.linebreak.feature.system.notifications

import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.log.AppLog
import cc.linebreak.feature.system.widgets.home.HomeWidgetStore
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKFormValue
import cc.linebreak.server.model.LiNEBREAKPermissionReply
import cc.linebreak.server.replyForm
import cc.linebreak.server.sendPromptConfirming
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** Sends what a push notification's button, option row or typed reply says, without opening the app. */
class PushActionReceiver : BroadcastReceiver() {
    private enum class Outcome { Sent, Gone, Failed }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_DISMISSED) {
            PushNotifications.removeEmptySummaries(context)
            return
        }
        val ref = intent.getStringExtra(EXTRA_REF) ?: return
        val key = intent.getStringExtra(EXTRA_KEY) ?: return
        val target = PushNotifications.Target(
            ref, key, intent.getStringExtra(EXTRA_SESSION), intent.getStringExtra(EXTRA_TITLE).orEmpty(),
            intent.getStringExtra(EXTRA_HARNESS), intent.getStringExtra(EXTRA_DIRECTORY),
        )
        val application = context.applicationContext
        val pending = goAsync()
        scope.launch {
            try {
                HomeWidgetStore.update(application) { it.answering(key, true) }
                val outcome = withTimeoutOrNull(9.seconds) { send(intent, target) } ?: Outcome.Failed
                AppLog.app.info { "Push action ${intent.action?.substringAfterLast('.')} outcome=$outcome" }
                // The server also answers a reply with a clear; removing here just doesn't wait for it.
                if (outcome == Outcome.Failed) {
                    HomeWidgetStore.update(application) { it.answering(key, false) }
                    PushNotifications.showSendFailure(application, target)
                } else {
                    PushNotifications.cancel(application, setOf(key), replied = RemoteInput.getResultsFromIntent(intent) != null)
                    HomeWidgetStore.update(application) { it.cleared(setOf(key), System.currentTimeMillis()) }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun send(intent: Intent, target: PushNotifications.Target): Outcome {
        val server = SessionNotifications.shared.server(target.ref)?.copy(harnessID = target.harnessID) ?: return Outcome.Failed
        val client = dependency(LiNEBREAKClient)
        val typed = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_TEXT)?.toString()?.trim()
        try {
            when (intent.action) {
                ACTION_PERMISSION -> {
                    val reply = when (intent.getStringExtra(EXTRA_DECISION)) {
                        "once" -> LiNEBREAKPermissionReply.Once
                        "always" -> LiNEBREAKPermissionReply.Always
                        "reject" -> LiNEBREAKPermissionReply.Reject
                        else -> return Outcome.Failed
                    }
                    val session = intent.getStringExtra(EXTRA_REPLY_SESSION) ?: return Outcome.Failed
                    val request = intent.getStringExtra(EXTRA_REQUEST) ?: return Outcome.Failed
                    client.replyPermission(server, session, request, reply, null)
                }
                ACTION_ANSWER -> {
                    val session = intent.getStringExtra(EXTRA_REPLY_SESSION) ?: return Outcome.Failed
                    val form = intent.getStringExtra(EXTRA_FORM) ?: return Outcome.Failed
                    val field = intent.getStringExtra(EXTRA_FIELD) ?: return Outcome.Failed
                    val value = intent.getStringExtra(EXTRA_VALUE) ?: typed
                    if (value.isNullOrEmpty()) return Outcome.Failed
                    client.replyForm(server, session, form, mapOf(field to LiNEBREAKFormValue.Str(value)), target.directory)
                }
                ACTION_REPLY -> {
                    val session = target.sessionID ?: return Outcome.Failed
                    if (typed.isNullOrEmpty()) return Outcome.Failed
                    client.sendPromptConfirming(server, session, typed, LiNEBREAKDelivery.Steer)
                }
                else -> return Outcome.Failed
            }
            return Outcome.Sent
        } catch (error: LiNEBREAKClientError) {
            // Answered somewhere else, or gone with its session.
            if (error.tag == null && (error.statusCode == 404 || error.statusCode == 409)) return Outcome.Gone
            AppLog.app.notice { "Push action failed: ${error.logSummary}" }
            return Outcome.Failed
        }
    }

    companion object {
        const val ACTION_PERMISSION = "cc.linebreak.push.PERMISSION"
        const val ACTION_ANSWER = "cc.linebreak.push.ANSWER"
        const val ACTION_REPLY = "cc.linebreak.push.REPLY"
        const val ACTION_DISMISSED = "cc.linebreak.push.DISMISSED"
        const val EXTRA_HARNESS = "linebreak.harnessID"
        const val EXTRA_DIRECTORY = "linebreak.directory"
        const val EXTRA_REF = "linebreak.ref"
        const val EXTRA_KEY = "linebreak.key"
        const val EXTRA_SESSION = "linebreak.session"
        const val EXTRA_TITLE = "linebreak.title"
        const val EXTRA_REPLY_SESSION = "linebreak.replySession"
        const val EXTRA_REQUEST = "linebreak.request"
        const val EXTRA_DECISION = "linebreak.decision"
        const val EXTRA_FORM = "linebreak.form"
        const val EXTRA_FIELD = "linebreak.field"
        const val EXTRA_VALUE = "linebreak.value"
        const val KEY_TEXT = "linebreak.text"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
