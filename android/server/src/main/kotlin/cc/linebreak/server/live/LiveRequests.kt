package cc.linebreak.server.live

import cc.linebreak.core.log.AppLog
import cc.linebreak.core.strings.localized
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.R
import cc.linebreak.server.model.LiNEBREAKFormRequest
import cc.linebreak.server.model.LiNEBREAKFormValue
import cc.linebreak.server.model.LiNEBREAKJob
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKPermissionReply
import cc.linebreak.server.model.LiNEBREAKPermissionRequest
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKShell
import cc.linebreak.server.model.LiNEBREAKShellOutputPage
import cc.linebreak.server.model.PromptContext
import cc.linebreak.server.model.nonEmpty
import cc.linebreak.server.retry.RequestIdempotency
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

/** A location-scoped read boots that location's service graph (MCP processes too) on first touch. */
internal val LOCATION_BOOT_TIMEOUT = 60.seconds

internal suspend fun requestFamilyPendingRequests(server: LiNEBREAKServer, sessionIDs: List<String>, directory: String): LiNEBREAKPendingRequests {
    val requests = requestLocationPendingRequests(server, directory)
    val family = sessionIDs.toSet()
    return LiNEBREAKPendingRequests(
        permissions = requests.permissions.filter { it.sessionID in family },
        forms = requests.forms.filter { it.sessionID == "global" || it.sessionID in family },
    )
}

private suspend fun requestLocationPendingRequests(server: LiNEBREAKServer, directory: String?): LiNEBREAKPendingRequests {
    val query = locationQuery(directory)
    // Booting a location routinely exceeds the default 10 s: treat that as slow, not unreachable.
    val (permissions, forms) = coroutineScope {
        val permissions = async {
            capturedRequest<DataPayload<List<LiNEBREAKPermissionRequest>>>("/api/permission/request", query, LOCATION_BOOT_TIMEOUT, server)
        }
        val forms = async { capturedRequest<DataPayload<List<LiNEBREAKFormRequest>>>("/api/form", query, LOCATION_BOOT_TIMEOUT, server) }
        permissions.await() to forms.await()
    }
    return LiNEBREAKPendingRequests(permissions.getOrThrow().data, forms.getOrThrow().data)
}

internal const val CONCURRENT_ATTENTION_DIRECTORIES = 4

private suspend fun requestLocationPendingRequests(server: LiNEBREAKServer, directories: List<String>): List<LiNEBREAKPendingRequests> {
    val slots = Semaphore(CONCURRENT_ATTENTION_DIRECTORIES)
    return coroutineScope {
        val reads = mutableListOf<Deferred<LiNEBREAKPendingRequests>>()
        for (directory in directories) {
            reads += async { slots.withPermit { requestLocationPendingRequests(server, directory) } }
        }
        reads.awaitAll()
    }
}

internal suspend fun requestHomeAttention(server: LiNEBREAKServer, roots: List<LiNEBREAKSession>, directories: List<String>): Set<String> {
    val pendingSessionIDs = LinkedHashSet<String>()
    val batches = when {
        server.harnessID != null -> if (directories.isEmpty()) emptyList() else listOf(requestLocationPendingRequests(server, null))
        else -> requestLocationPendingRequests(server, directories)
    }
    for (requests in batches) {
        pendingSessionIDs += requests.permissions.map { it.sessionID }
        pendingSessionIDs += requests.forms.map { it.sessionID }.filter { it != "global" }
    }
    val attentionRoots = LinkedHashSet<String>()
    val knownRoots = roots.associate { it.id to it.id }.toMutableMap()
    for (sessionID in pendingSessionIDs) attentionRoots += requestRootSessionID(server, sessionID, knownRoots)
    return attentionRoots
}

private suspend fun requestRootSessionID(server: LiNEBREAKServer, sessionID: String, knownRoots: MutableMap<String, String>): String {
    var currentID = sessionID
    val visited = HashSet<String>()
    val lineage = mutableListOf<String>()
    while (visited.add(currentID)) {
        knownRoots[currentID]?.let { rootID ->
            for (id in lineage) knownRoots[id] = rootID
            return rootID
        }
        lineage += currentID
        val payload = request<DataPayload<SessionPayload>>("/api/session/$currentID", server = server)
        val parentID = payload.data.parentID
        if (parentID == null) {
            for (id in lineage) knownRoots[id] = payload.data.id
            return payload.data.id
        }
        currentID = parentID
    }
    return sessionID
}

@Serializable private data class PermissionReplyBody(val decision: LiNEBREAKPermissionReply, val message: String? = null, val optionID: String? = null)
@Serializable private data class FormReplyBody(val answer: Map<String, LiNEBREAKFormValue>)

internal suspend fun requestReplyPermission(
    server: LiNEBREAKServer,
    sessionID: String,
    requestID: String,
    reply: LiNEBREAKPermissionReply,
    message: String?,
    optionID: String? = null,
) {
    perform(
        "/api/session/$sessionID/permission/$requestID/reply",
        method = "POST",
        body = encodedBody(PermissionReplyBody(reply, message?.nonEmpty, optionID), "permission response"),
        server = server,
    )
}

internal suspend fun requestReplyForm(server: LiNEBREAKServer, sessionID: String, formID: String, answer: Map<String, LiNEBREAKFormValue>) {
    val body = encodedBody(FormReplyBody(answer), "form response")
    val query = if (sessionID == "global") locationQuery(PromptContext.formLocationDirectory.current()) else emptyList()
    settleForm(server, sessionID, formID, FormSettlement.Answered(answer)) {
        perform("/api/session/$sessionID/form/$formID/reply", query = query, method = "POST", body = body, server = server)
    }
}

internal suspend fun requestCancelForm(server: LiNEBREAKServer, sessionID: String, formID: String, message: String?) {
    val query = (if (sessionID == "global") locationQuery(PromptContext.formLocationDirectory.current()) else emptyList()).toMutableList()
    val reason = message?.nonEmpty
    if (reason != null) query += "message" to reason
    settleForm(server, sessionID, formID, FormSettlement.Cancelled(reason)) {
        perform("/api/session/$sessionID/form/$formID", query = query, method = "DELETE", server = server)
    }
}

@Serializable
enum class FormStatus {
    @SerialName("pending") Pending,
    @SerialName("answered") Answered,
    @SerialName("cancelled") Cancelled,
}

/** A form's state on the server: what settled it, if anything did. */
@Serializable
data class FormState(
    val status: FormStatus,
    val answer: Map<String, LiNEBREAKFormValue>? = null,
    val message: String? = null,
)

/** How a reply or dismissal asks a form to settle. */
sealed interface FormSettlement {
    data class Answered(val answer: Map<String, LiNEBREAKFormValue>) : FormSettlement
    data class Cancelled(val message: String?) : FormSettlement

    /** The form settled this way: the same answer, or the same reason. */
    fun matches(state: FormState): Boolean = when (this) {
        is Answered -> state.status == FormStatus.Answered && state.answer == answer
        is Cancelled -> state.status == FormStatus.Cancelled && state.message?.nonEmpty == message
    }

    /** Why a form settled otherwise can't take this one. */
    fun conflict(state: FormState): String = when (this) {
        is Answered -> if (state.status == FormStatus.Answered) localized(R.string.server_request_already_answered_elsewhere) else localized(R.string.server_request_already_dismissed)
        is Cancelled -> if (state.status == FormStatus.Answered) localized(R.string.server_request_already_answered) else localized(R.string.server_request_already_dismissed_elsewhere)
    }

    val logName: String
        get() = when (this) {
            is Answered -> "reply"
            is Cancelled -> "dismissal"
        }
}

@Serializable private data class FormDetail(val state: FormState)

/** Where a form stands on the server now. */
internal suspend fun requestFormState(server: LiNEBREAKServer, sessionID: String, formID: String): FormState =
    request<DataPayload<FormDetail>>(
        "/api/session/$sessionID/form/$formID",
        query = if (sessionID == "global") locationQuery(PromptContext.formLocationDirectory.current()) else emptyList(),
        server = server,
    ).data.state

/**
 * Replies to and dismissals of a form aren't repeatable: one that landed answers a repeat with
 * 409. When the connection broke after sending (a pooled connection the phone's sleep left dead
 * fails the first POST while the event stream stays up), or the server says it's settled, the
 * form's state says whether it took: settled with this answer (or reason) is success, still
 * pending sends once more, settled otherwise or gone is final ([LiNEBREAKClientError.requestSettled]),
 * and anything else stays the failure.
 */
private suspend fun settleForm(
    server: LiNEBREAKServer,
    sessionID: String,
    formID: String,
    wanted: FormSettlement,
    send: suspend () -> Unit,
) {
    var resent = false
    while (true) {
        val error = try {
            send()
            return
        } catch (failure: LiNEBREAKClientError) {
            failure
        }
        if (error.tag != null) throw error
        if (isGone(error)) throw settled(error, localized(R.string.server_request_no_longer_waiting))
        if (!error.mayHaveReachedServer && error.statusCode != 409) throw error
        val state = try {
            requestFormState(server, sessionID, formID)
        } catch (read: LiNEBREAKClientError) {
            throw if (isGone(read)) settled(error, localized(R.string.server_request_no_longer_waiting)) else error
        }
        if (wanted.matches(state)) return
        if (state.status != FormStatus.Pending) throw settled(error, wanted.conflict(state))
        if (error.statusCode == 409 || resent) throw error
        AppLog.send.notice { "form ${wanted.logName} still pending after ${error.logSummary}: resending" }
        resent = true
    }
}

/** The form, or its session, no longer exists on the server. */
private fun isGone(error: LiNEBREAKClientError): Boolean = error.statusCode == 404 && !error.isLocationMissing

private fun settled(error: LiNEBREAKClientError, message: String): LiNEBREAKClientError =
    error.copy(message = message, requestSettled = true)

// Background jobs (experimental).

/** The session's running jobs and those of every session below it. */
internal suspend fun requestRunningJobs(server: LiNEBREAKServer, sessionID: String): List<LiNEBREAKJob> =
    request<DataPayload<List<JobInfo>>>(
        "/api/experimental/job",
        query = listOf("sessionID" to sessionID, "descendants" to "true", "status" to "running"),
        server = server,
    ).data.map { it.job() }.filter { it.isRunning }

internal suspend fun requestCancelJob(server: LiNEBREAKServer, jobID: String) {
    // Cancelling a job that already finished does nothing, so a second copy is harmless.
    perform("/api/experimental/job/$jobID/cancel", method = "POST", idempotency = RequestIdempotency.Idempotent, server = server)
}

// Shells.

internal suspend fun requestRunningShells(server: LiNEBREAKServer, directory: String): List<LiNEBREAKShell> =
    request<DataPayload<List<ShellInfo>>>("/api/shell", query = locationQuery(directory), server = server)
        .data.filter { it.status == "running" }.map { it.shell(isListed = true) }

internal suspend fun requestShell(server: LiNEBREAKServer, directory: String, shellID: String): LiNEBREAKShell =
    request<DataPayload<ShellInfo>>("/api/shell/$shellID", query = locationQuery(directory), server = server).data.shell(isListed = true)

internal suspend fun requestShellOutput(server: LiNEBREAKServer, directory: String, shellID: String, cursor: Int, limit: Int): LiNEBREAKShellOutputPage =
    request<DataPayload<LiNEBREAKShellOutputPage>>(
        "/api/shell/$shellID/output",
        query = locationQuery(directory) + listOf("cursor" to cursor.toString(), "limit" to limit.toString()),
        timeout = 20.seconds,
        server = server,
    ).data

internal suspend fun requestStopShell(server: LiNEBREAKServer, directory: String, shellID: String) {
    perform("/api/shell/$shellID", query = locationQuery(directory), method = "DELETE", server = server)
}
