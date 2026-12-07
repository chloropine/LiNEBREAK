package cc.linebreak.server.live

import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.ServerIDClient
import cc.linebreak.server.model.LiNEBREAKAgentMention
import cc.linebreak.server.model.LiNEBREAKAutocompleteMentions
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKFileReference
import cc.linebreak.server.model.LiNEBREAKMention
import cc.linebreak.server.model.LiNEBREAKOutgoingAttachment
import cc.linebreak.server.model.LiNEBREAKPageContext
import cc.linebreak.server.model.LiNEBREAKPendingInput
import cc.linebreak.server.model.LiNEBREAKPromptPresentation
import cc.linebreak.server.model.LiNEBREAKQuote
import cc.linebreak.server.model.LiNEBREAKPromptSource
import cc.linebreak.server.model.LiNEBREAKSkillMention
import cc.linebreak.server.model.PromptContext
import cc.linebreak.server.model.trimmedWhitespace
import cc.linebreak.server.retry.RequestIdempotency
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

internal suspend fun requestSendPrompt(
    server: LiNEBREAKServer,
    sessionID: String,
    text: String,
    attachments: List<LiNEBREAKOutgoingAttachment>,
    files: List<LiNEBREAKFileReference>,
    messageID: String,
    delivery: LiNEBREAKDelivery,
) = postPrompt(server, sessionID, messageID, text, attachments, files, delivery)

internal suspend fun requestSendDeliveredPrompt(server: LiNEBREAKServer, sessionID: String, text: String, delivery: LiNEBREAKDelivery?): String {
    val messageID = PromptContext.messageID.current() ?: ServerIDClient.currentMessageID()
    postPrompt(server, sessionID, messageID, text, delivery = delivery)
    return messageID
}

private suspend fun postPrompt(
    server: LiNEBREAKServer,
    sessionID: String,
    messageID: String,
    text: String,
    attachments: List<LiNEBREAKOutgoingAttachment> = emptyList(),
    files: List<LiNEBREAKFileReference> = emptyList(),
    delivery: LiNEBREAKDelivery?,
) {
    val body = encodedBody(
        promptBody(
            messageID, text, attachments, files, delivery,
            page = PromptContext.page.current(),
            mentions = PromptContext.mentions.current(),
            quotes = PromptContext.quotes.current(),
        ),
        "message",
    )
    // The server admits a message ID once (first admission wins), so a retry after a lost
    // response can't make a second copy.
    perform(
        "/api/session/$sessionID/prompt", method = "POST", body = body, timeout = 30.seconds,
        idempotency = RequestIdempotency.Idempotent, server = server,
    )
}

/** The prompt admission body (see [PromptBody]). */
internal fun promptBody(
    messageID: String,
    text: String,
    attachments: List<LiNEBREAKOutgoingAttachment>,
    files: List<LiNEBREAKFileReference>,
    delivery: LiNEBREAKDelivery?,
    page: LiNEBREAKPageContext? = null,
    mentions: LiNEBREAKAutocompleteMentions? = null,
    quotes: List<LiNEBREAKQuote> = emptyList(),
): PromptBody {
    val bounded = page?.bounded
    val attachmentFiles = attachments.map { PromptBody.File(uri = it.promptURI, name = it.name) }
    val mentionFiles = (mentions?.files ?: emptyList()).map { PromptBody.File(it.uri, it.name, it.description, it.mention) }
    val combinedFiles = attachmentFiles + mentionFiles
    return PromptBody(
        id = messageID,
        text = LiNEBREAKPromptPresentation.modelText(text, files, bounded, quotes),
        files = combinedFiles.ifEmpty { null },
        agents = mentions?.agents?.ifEmpty { null },
        skills = mentions?.skills?.ifEmpty { null },
        delivery = delivery?.rawValue,
        metadata = PromptBody.Metadata.of(text, files, bounded, quotes),
    )
}

/**
 * The prompt admission body. Absent files, delivery, and metadata are omitted. Path
 * attachments follow desktop's wire format: reference lines in `text`, with `displayText`,
 * `comments`, and `attachments` metadata that lets every client render chips.
 */
@Serializable
internal data class PromptBody(
    val id: String,
    val text: String,
    val files: List<File>? = null,
    val agents: List<LiNEBREAKAgentMention>? = null,
    val skills: List<LiNEBREAKSkillMention>? = null,
    val delivery: String? = null,
    val metadata: Metadata? = null,
) {
    @Serializable
    data class File(val uri: String, val name: String? = null, val description: String? = null, val mention: LiNEBREAKMention? = null)

    @Serializable
    data class Metadata(
        val displayText: String? = null,
        /** Desktop only reads `displayText` when `comments` is an array. */
        val comments: List<Comment>? = null,
        val attachments: List<LiNEBREAKFileReference>? = null,
        val page: Page? = null,
    ) {
        @Serializable data class Comment(val type: String, val text: String, val comment: String? = null)

        /** The page a message was sent from; its visible text travels in `text` as a `<page>` block. */
        @Serializable data class Page(val url: String, val title: String, val selection: String? = null, val scroll: Double? = null)

        companion object {
            /** Null when there is nothing to say, so plain prompts carry no metadata. */
            fun of(
                text: String,
                files: List<LiNEBREAKFileReference>,
                page: LiNEBREAKPageContext?,
                quotes: List<LiNEBREAKQuote> = emptyList(),
            ): Metadata? {
                if (files.isEmpty() && page == null && quotes.isEmpty()) return null
                val comments = ArrayList<Comment>()
                for (quote in quotes) comments += Comment("quote", quote.text, quote.comment?.trim()?.ifEmpty { null })
                return Metadata(
                    displayText = text,
                    comments = comments,
                    attachments = files.ifEmpty { null },
                    page = page?.let { Page(it.url, it.title, it.selection, it.scroll) },
                )
            }
        }
    }
}

internal suspend fun requestPendingInputs(server: LiNEBREAKServer, sessionID: String): List<LiNEBREAKPendingInput> =
    pendingInputRows(request<PendingInputsPayload>("/api/session/$sessionID/inbox", server = server))

@Serializable private data class DeliveryBody(val delivery: String)

internal suspend fun requestSetPendingInputDelivery(server: LiNEBREAKServer, sessionID: String, inputID: String, delivery: LiNEBREAKDelivery) {
    // Not repeatable: V2 changes the row only from the other delivery, so a change that landed
    // answers a repeat with 409. Resent only when it provably never left; after an ambiguous
    // failure the inbox says whether it took.
    try {
        perform(
            "/api/session/$sessionID/inbox/$inputID",
            method = "PATCH",
            body = encodedBody(DeliveryBody(delivery.rawValue)),
            idempotency = RequestIdempotency.Unsafe,
            server = server,
        )
    } catch (error: LiNEBREAKClientError) {
        if (!(error.mayHaveReachedServer || error.statusCode == 409)) throw error
        val inbox = try { requestPendingInputs(server, sessionID) } catch (_: LiNEBREAKClientError) { throw error }
        // Pending with the delivery asked for: the change took. Anything else stays a failure.
        if (inbox.none { it.id == inputID && it.delivery == delivery }) throw error
    }
}

internal suspend fun requestCancelPendingInput(server: LiNEBREAKServer, sessionID: String, inputID: String) {
    // V2 answers 204 for an item that's no longer pending, so a repeat can't fail or act twice.
    perform("/api/session/$sessionID/inbox/$inputID", method = "DELETE", idempotency = RequestIdempotency.Idempotent, server = server)
}

internal fun pendingInputRows(payload: PendingInputsPayload): List<LiNEBREAKPendingInput> = payload.data.mapNotNull { item ->
    if (item.type == "move") return@mapNotNull null
    val source = item.payload
    if (item.type == "synthetic") {
        val notice = syntheticNotice(item.id, source?.description, source?.metadata) ?: return@mapNotNull null
        return@mapNotNull LiNEBREAKPendingInput(id = item.id, text = "", notice = notice)
    }
    val files = LiNEBREAKPromptPresentation.files(source?.metadata)
    LiNEBREAKPendingInput(
        id = item.id,
        text = LiNEBREAKPromptPresentation.displayText(source?.text ?: "", files, source?.metadata).trimmedWhitespace(),
        isCompaction = item.type == "compaction",
        delivery = item.delivery?.let(LiNEBREAKDelivery::of) ?: LiNEBREAKDelivery.Steer,
        files = files,
        quotes = LiNEBREAKPromptPresentation.quotes(source?.metadata),
        source = LiNEBREAKPromptSource.of(source?.text),
        inlineFiles = FilePayload.attachedFiles(source?.files ?: emptyList(), item.id),
        images = FilePayload.attachedImages(source?.files ?: emptyList(), item.id),
    )
}
