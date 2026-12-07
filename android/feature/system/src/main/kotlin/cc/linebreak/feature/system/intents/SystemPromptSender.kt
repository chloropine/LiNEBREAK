package cc.linebreak.feature.system.intents

import cc.linebreak.core.strings.localized
import cc.linebreak.feature.system.R
import cc.linebreak.feature.system.SessionDirectory
import cc.linebreak.feature.system.ScopedID
import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.sharing.shared
import cc.linebreak.server.ServerID
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.ServerSharedKeys
import cc.linebreak.server.sendPromptConfirming
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.retry.RetryBudget
import cc.linebreak.feature.system.share.ShareSendRequest
import kotlin.time.Duration.Companion.seconds

/**
 * Submits Ask LiNEBREAK prompts using the published [SessionDirectory] and saved credentials.
 */
object SystemPromptSender {
    data class Sent(
        val sessionTitle: String,
        val delivery: LiNEBREAKDelivery,
        /** Created for this message, in the project named by [sessionTitle]. */
        val isNewSession: Boolean = false,
    ) {
        /** What the confirmation says once it's sent. */
        val confirmation: String
            get() = when {
                isNewSession -> localized(R.string.system_ask_started_new_session, sessionTitle)
                delivery == LiNEBREAKDelivery.Queue -> localized(R.string.system_ask_queued_for, sessionTitle)
                else -> localized(R.string.system_ask_sent_to, sessionTitle)
            }
    }

    class Failure(override val message: String) : Exception(message) {
        override fun equals(other: Any?) = other is Failure && other.message == message
        override fun hashCode() = message.hashCode()

        companion object {
            val noServer: Failure get() = Failure(localized(R.string.system_ask_no_server))
            val noProject: Failure get() = Failure(localized(R.string.system_ask_no_project))
            val emptyMessage: Failure get() = Failure(localized(R.string.system_ask_empty_message))
        }
    }

    /** Every required step of one send, together. */
    val budget = 30.seconds

    /** [target] is a [SessionEntity] ID; null means Last Viewed Session. */
    suspend fun send(
        text: String,
        target: String?,
        delivery: LiNEBREAKDelivery,
        directory: SessionDirectory?,
        servers: List<LiNEBREAKServer>,
        client: LiNEBREAKClient,
    ): Sent {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw Failure.emptyMessage
        val scoped = target?.let(ScopedID::parse)
        val key = scoped?.serverKey ?: directory?.currentServerKey ?: throw Failure.noServer
        val server = servers.firstOrNull { SessionDirectory.serverKey(it.persistenceID) == key } ?: throw Failure.noServer
        val entry = directory?.servers?.get(key)

        var session: Pair<String, String>? = null
        if (scoped != null) {
            session = scoped.id to (entry?.session(scoped.id)?.title ?: localized(R.string.system_ask_your_session))
        } else if (target != SessionEntity.NEW_SESSION_ID) {
            entry?.lastViewed?.let { session = it.id to it.title }
        }
        // New Session, or Last Viewed with nothing viewed yet.
        val project = if (session == null) entry?.projects?.firstOrNull() else null
        if (session == null && project == null) throw Failure.noProject
        val title = project?.name ?: session?.second ?: ""
        try {
            // The create and send calls share the operation budget.
            RetryBudget(budget).scope {
                var sessionID = session?.first ?: ""
                if (project != null) {
                    sessionID = client.createSession(server, project.directory, ServerID.newSessionID()).id
                }
                client.sendPromptConfirming(server, sessionID, trimmed, delivery)
            }
        } catch (error: LiNEBREAKClientError) {
            throw Failure(localized(R.string.system_ask_send_failed, error.message.toString()))
        }
        return Sent(title, delivery, isNewSession = project != null)
    }

    /** The live directory, saved servers and client. */
    suspend fun send(text: String, target: String?, delivery: LiNEBREAKDelivery): Sent {
        val context = dependency(AppContext)
        val savedServers = shared(ServerSharedKeys.savedServers).value
        val savedServer = shared(ServerSharedKeys.savedServer).value
        return send(
            text, target, delivery,
            directory = SessionDirectory.load(SessionDirectory.file(context.filesDir)),
            servers = savedServers + listOfNotNull(savedServer),
            client = dependency(LiNEBREAKClient),
        )
    }
}
