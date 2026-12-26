package cc.linebreak.server.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.util.Base64

/** Bytes as a base64 string. */
object Base64ByteArraySerializer : KSerializer<ByteArray> {
    override val descriptor = PrimitiveSerialDescriptor("Base64ByteArray", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: ByteArray) = encoder.encodeString(Base64.getEncoder().encodeToString(value))
    override fun deserialize(decoder: Decoder): ByteArray = Base64.getDecoder().decode(decoder.decodeString())
}

/** `media:<hash>` references: content-addressed blobs the server serves instead of inline bytes. */
object LiNEBREAKMediaReference {
    const val PREFIX = "media:"
    const val CAPABILITY = "experimental-media-uri"

    data class UnavailablePlaceholder(val name: String?, val mime: String)

    /** Extracts a valid 64-character lowercase hex SHA-256 from `"media:<hash>"`. */
    fun hash(from: String?): String? {
        val trimmed = from?.trim() ?: return null
        if (!trimmed.startsWith(PREFIX)) return null
        val hash = trimmed.substring(PREFIX.length)
        return hash.takeIf(::isValidHash)
    }

    fun isValidHash(hash: String): Boolean =
        hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }

    fun uri(forHash: String): String = PREFIX + forHash

    /**
     * Parses the server's `[media unavailable: <name> (<mime>)]` or
     * `[media unavailable: <mime>]` placeholder text.
     */
    fun unavailablePlaceholder(from: String, fallbackName: String? = null): UnavailablePlaceholder? {
        val trimmed = from.trim()
        val open = "[media unavailable: "
        if (!trimmed.startsWith(open) || !trimmed.endsWith("]")) return null
        if (trimmed.length < open.length + 1) return null
        val body = trimmed.substring(open.length, trimmed.length - 1).trim()
        if (body.isEmpty()) return null
        val openParen = body.lastIndexOf(" (")
        if (body.endsWith(")") && openParen >= 0) {
            val rawName = body.substring(0, openParen).trim()
            val mime = body.substring(openParen + 2, body.length - 1).trim()
            if (mime.isEmpty()) return null
            return UnavailablePlaceholder(name = rawName.ifEmpty { null } ?: fallbackName, mime = mime)
        }
        return UnavailablePlaceholder(name = fallbackName, mime = body)
    }
}

/**
 * An image in a user message or tool result: inline [data], a `media:<hash>` reference
 * ([mediaHash], loaded through media's `MediaReferenceClient`), or the server's unavailable
 * placeholder ([isUnavailable]).
 */
@Serializable
class LiNEBREAKImageAttachment(
    val id: String,
    @Serializable(with = Base64ByteArraySerializer::class) val data: ByteArray = ByteArray(0),
    val mediaHash: String? = null,
    val name: String? = null,
    val mime: String? = null,
    val byteCount: Long? = null,
    val pixelWidth: Int? = null,
    val pixelHeight: Int? = null,
    val isUnavailable: Boolean = false,
) {
    val aspectRatio: Double?
        get() {
            val width = pixelWidth ?: return null
            val height = pixelHeight ?: return null
            if (width <= 0 || height <= 0) return null
            return width.toDouble() / height.toDouble()
        }

    override fun equals(other: Any?): Boolean = other is LiNEBREAKImageAttachment && other.id == id &&
        other.data.contentEquals(data) && other.mediaHash == mediaHash && other.name == name && other.mime == mime &&
        other.byteCount == byteCount && other.pixelWidth == pixelWidth && other.pixelHeight == pixelHeight &&
        other.isUnavailable == isUnavailable

    override fun hashCode(): Int = 31 * id.hashCode() + data.contentHashCode()
    override fun toString(): String = "LiNEBREAKImageAttachment(id=$id, ${data.size} bytes" +
        (mediaHash?.let { ", media ${it.take(12)}" } ?: "") + (if (isUnavailable) ", unavailable" else "") + ")"
}

/** Inline prompt media: re-encoded images, or a PDF the selected model reads natively. */
class LiNEBREAKOutgoingAttachment(
    val id: String = java.util.UUID.randomUUID().toString(),
    val data: ByteArray,
    val mime: String,
    /** Sent for inline non-image files so the transcript can label their chip. */
    val name: String? = null,
    /** A long paste's text and its card's summary, kept so nothing decodes the bytes again. */
    val pastedText: String? = null,
    val pasted: PastedTextSummary? = null,
    /** Content-addressed blob hash when re-sending a `media:<hash>` reference (its bytes may be empty). */
    val mediaHash: String? = null,
    val byteCount: Long? = null,
    /** A frame of a library video, sent as an image: its duration in seconds, for the composer thumbnail's “▶ 0:50” badge. */
    val videoDuration: Double? = null,
    /** Local playback source for a poster; never part of the prompt URI. */
    val localVideoURI: String? = null,
) {
    val isImage: Boolean get() = mime.startsWith("image/")

    val dataURL: String get() = "data:$mime;base64,${Base64.getEncoder().encodeToString(data)}"

    /** What a prompt sends: the `media:<hash>` reference when re-sending one, else the inline data URL. */
    val promptURI: String get() = mediaHash?.let(LiNEBREAKMediaReference::uri) ?: dataURL

    override fun equals(other: Any?): Boolean = other is LiNEBREAKOutgoingAttachment && other.id == id &&
        other.data.contentEquals(data) && other.mime == mime && other.name == name &&
        other.pastedText == pastedText && other.pasted == pasted && other.mediaHash == mediaHash &&
        other.byteCount == byteCount && other.videoDuration == videoDuration && other.localVideoURI == localVideoURI

    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "LiNEBREAKOutgoingAttachment(id=$id, mime=$mime, ${data.size} bytes)"
}

/** Who sent a user-role message when an agent did rather than the person at a keyboard. */
@Serializable
sealed interface LiNEBREAKPromptSource {
    @Serializable @SerialName("parentAgent")
    data object ParentAgent : LiNEBREAKPromptSource

    companion object {
        /** How the server opens a new subagent's first prompt. */
        const val SUBAGENT_PREAMBLE = "You are a subagent spawned by another session."

        fun of(text: String?): LiNEBREAKPromptSource? =
            ParentAgent.takeIf { text?.startsWith(SUBAGENT_PREAMBLE) == true }
    }
}

/**
 * One transcript row's content, as decoded from REST and cached. Markdown stays raw text;
 * `:feature:transcript` parses and caches it.
 */
@Serializable
sealed interface LiNEBREAKTranscriptItem {
    val id: String
    val isInProgressText: Boolean get() = (this is AssistantMarkdown && inProgress) || (this is Reasoning && inProgress)

    /** [source] is set when an agent sent it. */
    @Serializable @SerialName("userText")
    data class UserText(
        override val id: String,
        val text: String,
        val source: LiNEBREAKPromptSource? = null,
        /** Quotes from `metadata.comments`; [text] excludes their blocks and may be empty. */
        val quotes: List<LiNEBREAKQuote> = emptyList(),
    ) : LiNEBREAKTranscriptItem

    @Serializable @SerialName("userImages")
    data class UserImages(override val id: String, val images: List<LiNEBREAKImageAttachment>) : LiNEBREAKTranscriptItem

    /** Path references and inline non-image files; IDs end in `-files`. */
    @Serializable @SerialName("userFiles")
    data class UserFiles(override val id: String, val files: List<LiNEBREAKTranscriptFile>) : LiNEBREAKTranscriptItem {
        /** Older gateways appended inline copies of uploaded text after the user's own pastes. */
        internal fun withoutUploadCopies(): UserFiles {
            if (files.size < 2 || files.none { it.text != null }) return this
            val uploads = files.filter {
                it.path?.contains("/uploads/") == true && it.name != PastedText.NAME && PastedText.isText(it.mime)
            }
            if (uploads.isEmpty()) return this
            val retained = files.toMutableList()
            for (upload in uploads) {
                val index = retained.indexOfLast {
                    it.path == null && it.text != null && it.name == upload.name && it.mime == upload.mime
                }
                if (index >= 0) retained.removeAt(index)
            }
            return if (retained.size == files.size) this else copy(files = retained)
        }
    }

    /** Trimmed, non-empty Markdown of one assistant text part. */
    @Serializable @SerialName("assistantMarkdown")
    data class AssistantMarkdown(override val id: String, val text: String, val inProgress: Boolean = false) : LiNEBREAKTranscriptItem

    /** One thought's trimmed, non-empty text. Decoded only while Show Thinking is on. */
    @Serializable @SerialName("reasoning")
    data class Reasoning(override val id: String, val text: String, val inProgress: Boolean = false) : LiNEBREAKTranscriptItem

    @Serializable @SerialName("tool")
    data class Tool(override val id: String, val call: LiNEBREAKToolCall) : LiNEBREAKTranscriptItem

    @Serializable @SerialName("compaction")
    data class Compaction(override val id: String, val info: LiNEBREAKCompaction? = null) : LiNEBREAKTranscriptItem

    @Serializable @SerialName("info")
    data class Info(override val id: String, val text: String) : LiNEBREAKTranscriptItem

    /** The session switched model or thinking level; [name] is set as the list is built. */
    @Serializable @SerialName("modelSwitch")
    data class ModelSwitch(
        override val id: String,
        val model: LiNEBREAKModelRef,
        val previous: LiNEBREAKModelRef? = null,
        val name: String? = null,
    ) : LiNEBREAKTranscriptItem

    /** [kind] is set for a shell's or subagent's notice. */
    @Serializable @SerialName("notice")
    data class Notice(
        override val id: String,
        val text: String,
        val isError: Boolean = false,
        val kind: TranscriptNoticeKind? = null,
    ) : LiNEBREAKTranscriptItem

    /** Kept so the item set matches. Nothing makes it. */
    @Serializable @SerialName("sendFailure")
    data class SendFailure(override val id: String, val message: String) : LiNEBREAKTranscriptItem

    /** A run that ended early, in the Working line's place. */
    @Serializable @SerialName("runError")
    data class RunError(override val id: String, val error: LiNEBREAKRunError) : LiNEBREAKTranscriptItem

    /** The server will retry the run's failed step: the Working line counts down to it. */
    @Serializable @SerialName("runRetry")
    data class RunRetry(override val id: String, val retry: LiNEBREAKRunRetry) : LiNEBREAKTranscriptItem

    /** Where a staged undo hid the last [messages] prompts, offering Redo. Only the screen makes it. */
    @Serializable @SerialName("undone")
    data class Undone(override val id: String, val messages: Int) : LiNEBREAKTranscriptItem
}

/** A durable context compaction boundary, mirroring the TUI's states. */
@Serializable
data class LiNEBREAKCompaction(
    val status: Status,
    /** The provider compacted its own context; there is no local summary. */
    val isProvider: Boolean = false,
    /** The local summary's Markdown. */
    val summary: String = "",
    val errorMessage: String? = null,
    /** Usage of the compaction request itself, not the resulting context size. */
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
) {
    @Serializable
    enum class Status {
        @SerialName("running") Running,
        @SerialName("completed") Completed,
        @SerialName("failed") Failed,
        @SerialName("cancelled") Cancelled,
    }
}

data class LiNEBREAKTranscriptPage(val items: List<LiNEBREAKTranscriptItem>, val next: String?)
