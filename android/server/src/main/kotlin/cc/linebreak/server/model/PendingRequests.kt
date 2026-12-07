package cc.linebreak.server.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.URI

@Serializable
data class LiNEBREAKPermissionRequest(
    val id: String,
    val sessionID: String,
    val action: String,
    val resources: List<String>,
    val save: List<String>? = null,
    val metadata: Map<String, LiNEBREAKJSONValue>? = null,
    val source: Source? = null,
) {
    /** The tool call that asked, when a tool did. */
    @Serializable
    data class Source(val messageID: String, val id: String)

    data class PermissionOption(val optionID: String, val name: String, val kind: String) {
        val decision: LiNEBREAKPermissionReply? get() = when (kind) {
            "allow_once" -> LiNEBREAKPermissionReply.Once
            "allow_always" -> LiNEBREAKPermissionReply.Always
            "reject_once", "reject_always" -> LiNEBREAKPermissionReply.Reject
            else -> null
        }
    }

    val permissionOptions: List<PermissionOption>
        get() = (metadata?.get("permissionOptions") as? LiNEBREAKJSONValue.Array)?.values.orEmpty().mapNotNull { item ->
            val option = item.obj ?: return@mapNotNull null
            PermissionOption(
                option["optionID"]?.string ?: return@mapNotNull null,
                option["name"]?.string ?: return@mapNotNull null,
                option["kind"]?.string ?: return@mapNotNull null,
            )
        }

    /**
     * Options to show as buttons on the permission card above the composer bar: hides a single
     * default `reject_once` option because the docked bar's Deny button already maps to it on
     * the gateway, while keeping approvals, permanent rejections (`reject_always`), and multiple
     * distinct `reject_once` choices.
     */
    fun dockVisibleOptions(): List<PermissionOption> {
        val options = permissionOptions
        if (options.count { it.kind == "reject_once" } != 1) return options
        return options.filterNot { it.kind == "reject_once" }
    }

    /** An edit's unified diff (`metadata.files[0].patch`) and its file. */
    val filePreview: Pair<String, String>?
        get() {
            val files = (metadata?.get("files") as? LiNEBREAKJSONValue.Array)?.values ?: return null
            val first = files.firstOrNull()?.obj ?: return null
            val patch = first["patch"]?.string?.nonEmpty ?: return null
            return (first["file"]?.string ?: resources.firstOrNull() ?: "") to patch
        }
}

@Serializable
enum class LiNEBREAKPermissionReply {
    @SerialName("once") Once,
    @SerialName("always") Always,
    @SerialName("reject") Reject,
}

data class LiNEBREAKPendingRequests(
    val permissions: List<LiNEBREAKPermissionRequest>,
    val forms: List<LiNEBREAKFormRequest> = emptyList(),
)

/** An undelivered message in a session's inbox (steering or queued). */
data class LiNEBREAKPendingInput(
    val id: String,
    val text: String,
    /** Compaction barriers queue like input but carry no prompt of their own. */
    val isCompaction: Boolean = false,
    /** Synthetic instructions are not user prompts: a notice the transcript folds into the active turn. */
    val notice: LiNEBREAKTranscriptItem? = null,
    val delivery: LiNEBREAKDelivery = LiNEBREAKDelivery.Steer,
    /** Path attachments from `metadata.attachments`; [text] excludes their reference lines. */
    val files: List<LiNEBREAKFileReference> = emptyList(),
    /** Quotes from `metadata.comments`; [text] excludes their blocks. */
    val quotes: List<LiNEBREAKQuote> = emptyList(),
    /** Set when an agent sent it. */
    val source: LiNEBREAKPromptSource? = null,
    /** Inline files that aren't images: chips, and Pasted Text cards. */
    val inlineFiles: List<LiNEBREAKTranscriptFile> = emptyList(),
    /** Attached images from the inbox payload (inline base64, `media:<hash>`, or unavailable placeholder). */
    val images: List<LiNEBREAKImageAttachment> = emptyList(),
)

/**
 * Client presentation for an admitted input. Local outgoing images take precedence while in flight;
 * otherwise inbox images are shown.
 */
data class LiNEBREAKQueuedInput(val input: LiNEBREAKPendingInput, val images: List<LiNEBREAKImageAttachment> = input.images) {
    val id: String get() = input.id
    val files: List<LiNEBREAKFileReference> get() = input.files
    val text: String get() = input.text
    val isCompaction: Boolean get() = input.isCompaction
    val notice: LiNEBREAKTranscriptItem? get() = input.notice
    val delivery: LiNEBREAKDelivery get() = input.delivery

    /** A plain message waiting for the response to finish; everything else shows in the transcript. */
    val waitsInQueuedPill: Boolean get() = !isCompaction && notice == null && delivery == LiNEBREAKDelivery.Queue
}

/** An MCP server from `GET /api/mcp` and its connection status. */
data class LiNEBREAKMCPServer(val name: String, val status: Status, val integrationID: String?) {
    sealed interface Status {
        data object Connected : Status
        data object Pending : Status
        data object Disabled : Status
        data class Failed(val error: String) : Status
        data class NeedsAuth(val error: String) : Status
        data class Unknown(val raw: String) : Status
    }

    val id: String get() = name
}

/** A sign-in the server holds for a provider (`GET /api/integration`). */
data class LiNEBREAKAccount(val integrationID: String, val provider: String, val label: String, val method: Method) {
    enum class Method(val rawValue: String) {
        OAuth("oauth"), Key("key"), External("external"), Environment("environment");

        companion object {
            fun of(raw: String): Method? = entries.firstOrNull { it.rawValue == raw }
        }
    }

    val id: String get() = "$integrationID|${method.rawValue}|$label"
}

/** A sign-in attempt from `POST /api/integration/{id}/connect/oauth`: open [url]. */
data class LiNEBREAKOAuthAttempt(val attemptID: String, val url: URI, val instructions: String, val mode: Mode) {
    enum class Mode(val rawValue: String) { Auto("auto"), Code("code") }
}

sealed interface LiNEBREAKOAuthStatus {
    data object Pending : LiNEBREAKOAuthStatus
    data object Complete : LiNEBREAKOAuthStatus
    data object Expired : LiNEBREAKOAuthStatus
    data class Failed(val message: String) : LiNEBREAKOAuthStatus
}

/** What the server can do beyond sessions, read once for the server's own location. */
data class LiNEBREAKServerCapabilities(
    val location: String?,
    val mcpServers: List<LiNEBREAKMCPServer>,
    val skills: List<LiNEBREAKAutocompleteSkill>,
    val accounts: List<LiNEBREAKAccount>,
    val integrations: Map<String, String> = emptyMap(),
) {
    companion object {
        val empty = LiNEBREAKServerCapabilities(null, emptyList(), emptyList(), emptyList())
    }
}

/** Where a project file outside the open session's directory lives. */
data class FileReadTarget(val location: String, val relativePath: String)
