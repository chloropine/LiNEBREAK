package cc.linebreak.feature.composer

import cc.linebreak.server.model.LiNEBREAKAutocompleteMentions
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKModelRef
import cc.linebreak.server.model.LiNEBREAKOutgoingAttachment
import cc.linebreak.server.model.PageShareRequest

/**
 * One send on its way. Lives here because the outbox, persistence and undelivered prompts carry it.
 */
data class PendingPrompt(
    val messageID: String,
    val text: String,
    val attachments: List<LiNEBREAKOutgoingAttachment>,
    val files: List<ComposerFileAttachment> = emptyList(),
    val wasRunning: Boolean = false,
    /**
     * Whether this prompt can keep the composer awaiting a reply after the server reports idle.
     */
    val ownsRun: Boolean = true,
    val delivery: LiNEBREAKDelivery = LiNEBREAKDelivery.Steer,
    val requestEpoch: Int,
    /**
     * Applied (`POST …/model`) just before the prompt, as the TUI does: a pick made since the
     * last send, or a draft's model.
     */
    val model: LiNEBREAKModelRef? = null,
    /** Agent Selection: applied (`POST …/agent`) just before the prompt, like [model], when the session doesn't have it yet. */
    val agent: String? = null,
    /** Sent from the in-app browser's open page: read at delivery and folded into the body (`PromptPageContext`). */
    val page: PageShareRequest? = null,
    /** Structured autocomplete mentions folded into `PromptBody`. */
    val mentions: LiNEBREAKAutocompleteMentions? = null,
    /** Chosen autocomplete chips carried with the prompt for edit/restore. */
    val chips: List<ComposerAutocompleteChip> = emptyList(),
    val quotes: List<ComposerQuote> = emptyList(),
) {
    /** A queued send posted mid-run: the run it waits behind keeps its model. */
    val waitsBehindRun: Boolean get() = wasRunning && delivery == LiNEBREAKDelivery.Queue
}
