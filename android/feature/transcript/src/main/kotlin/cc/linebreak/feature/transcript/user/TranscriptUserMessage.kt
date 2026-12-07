package cc.linebreak.feature.transcript.user

import cc.linebreak.feature.transcript.TranscriptEntry
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKImageAttachment
import cc.linebreak.server.model.LiNEBREAKPromptSource
import cc.linebreak.server.model.LiNEBREAKQueuedInput
import cc.linebreak.server.model.LiNEBREAKQuote
import cc.linebreak.server.model.LiNEBREAKTranscriptFile
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import androidx.compose.runtime.Immutable

/**
 * One user message, whether still pending (steering or queued, from the inbox) or delivered (a
 * transcript user group). Both render through [TranscriptUserMessageView] so a pending row promotes
 * in place: the same view brightens and its label fades, instead of one row replacing another.
 */
@Immutable
data class TranscriptUserMessage(
    val id: String,
    val text: String,
    val images: List<LiNEBREAKImageAttachment>,
    val files: List<LiNEBREAKTranscriptFile>,
    /** Set while the message waits in the inbox. */
    val pending: LiNEBREAKDelivery?,
    /** Another session's agent or the parent agent sent it. */
    val source: LiNEBREAKPromptSource? = null,
    val quotes: List<LiNEBREAKQuote> = emptyList(),
) {
    /** A location shared from the + menu, drawn as a card above the text. */
    val location: SharedLocation?

    /** The text to show: the prompt without its location block. */
    val displayText: String

    init {
        val shared = SharedLocation.parse(text)
        location = shared?.first
        displayText = shared?.second ?: text
    }

    val isFromAgent: Boolean get() = source != null

    /**
     * Whether every attachment on this message can be restored to the composer without losing
     * inline binary files whose bytes aren't retained.
     */
    val canRestoreToComposer: Boolean
        get() = images.none { it.isUnavailable } &&
            files.none { it.isUnavailable || (it.text == null && it.path == null && it.mediaHash == null) }

    companion object {
        /** A user group made of exactly one prompt's text, images, and files. */
        fun from(entry: TranscriptEntry): TranscriptUserMessage? {
            if (entry !is TranscriptEntry.UserGroup) return null
            val id = entry.userMessageID ?: return null
            var text = ""
            var images: List<LiNEBREAKImageAttachment> = emptyList()
            var files: List<LiNEBREAKTranscriptFile> = emptyList()
            var source: LiNEBREAKPromptSource? = null
            var quotes: List<LiNEBREAKQuote> = emptyList()
            for (item in entry.items) {
                if (TranscriptEntry.promptID(item) != id) return null
                when (item) {
                    is LiNEBREAKTranscriptItem.UserText -> { text = item.text; source = item.source; quotes = item.quotes }
                    is LiNEBREAKTranscriptItem.UserImages -> images = item.images
                    is LiNEBREAKTranscriptItem.UserFiles -> files = item.files
                    else -> return null
                }
            }
            return TranscriptUserMessage(id, text, images, files, pending = null, source = source, quotes = quotes)
        }

        /** A plain pending message; compaction and notices keep their own rows. */
        fun from(input: LiNEBREAKQueuedInput): TranscriptUserMessage? {
            if (input.isCompaction || input.notice != null) return null
            return TranscriptUserMessage(
                id = input.id,
                text = input.text,
                images = input.images,
                files = input.files.mapIndexed { index, file ->
                    LiNEBREAKTranscriptFile(id = "${input.id}-file-$index", name = file.name, mime = file.mime, path = file.path)
                } + input.input.inlineFiles,
                pending = input.delivery,
                source = input.input.source,
                quotes = input.input.quotes,
            )
        }
    }
}

/** The same glyphs as Send's menu: Steer and Queue. */
val LiNEBREAKDelivery.symbolName: String
    get() = when (this) {
        LiNEBREAKDelivery.Steer -> "arrow.turn.up.right"
        LiNEBREAKDelivery.Queue -> "text.badge.plus"
    }
