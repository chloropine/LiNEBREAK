package cc.linebreak.server

import cc.linebreak.core.strings.localized
import cc.linebreak.server.live.TranscriptContextCapture
import cc.linebreak.server.model.LiNEBREAKContextReading
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKFileReference
import cc.linebreak.server.model.LiNEBREAKFormValue
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.model.LiNEBREAKOutgoingAttachment
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import cc.linebreak.server.model.PromptContext
import cc.linebreak.server.model.SessionActivity
import cc.linebreak.server.retry.RetryBudget
import cc.linebreak.server.retry.RetryPolicy
import cc.linebreak.server.retry.withRetryPolicy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Whether the session holds this prompt, delivered or still in its inbox. Throws when it couldn't be read. */
suspend fun LiNEBREAKClient.holdsPrompt(server: LiNEBREAKServer, sessionID: String, messageID: String): Boolean {
    try {
        message(server, sessionID, messageID)
        return true
    } catch (_: LiNEBREAKClientError) {
    }
    return pendingInputs(server, sessionID).any { it.id == messageID }
}

/**
 * Sends a prompt under one ID for every attempt and, when its sending ends in doubt, reads it
 * back by that ID (once, briefly) before calling it a failure. Unseen, the error names the
 * prompt (`unconfirmedPromptID`) and says it may have arrived. Returns the prompt's ID.
 */
suspend fun LiNEBREAKClient.sendPromptConfirming(
    server: LiNEBREAKServer,
    sessionID: String,
    text: String,
    delivery: LiNEBREAKDelivery,
    files: List<LiNEBREAKFileReference> = emptyList(),
    attachments: List<LiNEBREAKOutgoingAttachment> = emptyList(),
    readBack: Duration = 1500.milliseconds,
    messageID: String? = null,
): String {
    val id = messageID ?: ServerIDClient.currentMessageID()
    val error = try {
        return PromptContext.messageID.withValue(id) {
            if (files.isEmpty() && attachments.isEmpty()) {
                sendDeliveredPrompt(server, sessionID, text, delivery)
            } else {
                sendPrompt(server, sessionID, text, attachments, files, id, delivery)
                id
            }
        }
    } catch (failure: LiNEBREAKClientError) {
        failure
    }
    if (!error.mayHaveReachedServer) throw error
    val held = RetryBudget.bounded(readBack) {
        withRetryPolicy(RetryPolicy.once) {
            try { holdsPrompt(server, sessionID, id) } catch (_: LiNEBREAKClientError) { null }
        }
    }
    if (held == true) return id
    // Not seen yet isn't proof it won't land: the server may still be admitting it.
    throw error.copy(unconfirmedPromptID = id, message = localized(R.string.server_error_prompt_unconfirmed))
}

/**
 * A server's Home snapshot with any unattributed active session parent chains resolved,
 * for other-server drawer lists.
 */
suspend fun LiNEBREAKClient.completeHomeSnapshot(server: LiNEBREAKServer): LiNEBREAKHomeSnapshot {
    val snapshot = homeSnapshot(server)
    val roots = snapshot.sessions.map { it.id }.toSet()
    val knownParents = snapshot.activeSessionParents ?: emptyMap()
    val hasUnattributedActive = snapshot.activeSessionIDs.any { SessionActivity.root(it, knownParents) !in roots }
    if (!hasUnattributedActive) return snapshot
    val resolved = activeSessionParents(server, snapshot.activeSessionIDs, snapshot.sessions.map { it.id })
    if (resolved.isEmpty()) return snapshot
    return snapshot.copy(activeSessionParents = knownParents + resolved)
}

/** A transcript window with the context usage and next cursor of the same `/message` response. */
data class LiNEBREAKTranscriptWindow(
    val items: List<LiNEBREAKTranscriptItem>,
    val context: LiNEBREAKContextReading,
    /** Present when the window came from a decoded wire payload: `next` is the older page's cursor. */
    val pageCursor: PageCursor?,
) {
    /**
     * [reachesStart]: the window holds the session's first message. V2 sends a `next` cursor even
     * when nothing is older, so a page shorter than its limit says so too (it names an unnamed
     * session after its first prompt; paging still follows [next]).
     */
    data class PageCursor(val next: String?, val reachesStart: Boolean = next == null, val isComplete: Boolean = next == null)
}

/**
 * Fetches a transcript window and derives context usage from the first 8 messages of the same
 * response, so page refreshes never issue a second message fetch. When a test stubs
 * `transcript` without decoding a wire payload, falls back to `contextUsage`.
 */
suspend fun LiNEBREAKClient.transcriptWithContextUsageAndCursor(server: LiNEBREAKServer, sessionID: String, limit: Int): LiNEBREAKTranscriptWindow {
    val capture = TranscriptContextCapture()
    val items = TranscriptContextCapture.current.withValue(capture) { transcript(server, sessionID, limit) }
    capture.take()?.let { captured ->
        val next = captured.cursor?.next
        // Missing cursor metadata is sufficient for the existing paging/title heuristics, not for erasing rows.
        val pageCursor = LiNEBREAKTranscriptWindow.PageCursor(next, next == null || captured.messageCount < limit, captured.cursor != null && next == null)
        return LiNEBREAKTranscriptWindow(items, captured.reading, pageCursor)
    }
    val fallback = try { contextUsage(server, sessionID) } catch (_: LiNEBREAKClientError) { LiNEBREAKContextReading.Inconclusive }
    return LiNEBREAKTranscriptWindow(items, fallback, null)
}

/** [LiNEBREAKClient.replyForm] for a `"global"` (MCP elicitation) form routed by `location[directory]`. */
suspend fun LiNEBREAKClient.replyForm(
    server: LiNEBREAKServer,
    sessionID: String,
    formID: String,
    answer: Map<String, LiNEBREAKFormValue>,
    directory: String?,
) = PromptContext.formLocationDirectory.withValue(directory) { replyForm(server, sessionID, formID, answer) }

/** [LiNEBREAKClient.cancelForm] for a `"global"` form routed by `location[directory]`. */
suspend fun LiNEBREAKClient.cancelForm(server: LiNEBREAKServer, sessionID: String, formID: String, message: String?, directory: String?) =
    PromptContext.formLocationDirectory.withValue(directory) { cancelForm(server, sessionID, formID, message) }
