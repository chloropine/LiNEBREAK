package cc.linebreak.feature.composer

import cc.linebreak.core.strings.localized
import cc.linebreak.server.model.AgentDisplayName
import cc.linebreak.server.model.LiNEBREAKFormField
import cc.linebreak.server.model.LiNEBREAKFormFieldType
import cc.linebreak.server.model.LiNEBREAKFormOption
import cc.linebreak.server.model.LiNEBREAKFormRequest
import cc.linebreak.server.model.LiNEBREAKFormValue
import cc.linebreak.server.model.LiNEBREAKPermissionRequest
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKToolCall
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import cc.linebreak.server.model.TranscriptNoticeKind

/** Answer reading and writing the dock shares with its tests. */
object RequestDockAnswer {
    /**
     * A subagent's request names it, as the drawer does; a global or MCP form names its
     * server when present instead of falling back to “Subagent”.
     */
    fun caption(
        caption: String,
        sessionID: String,
        mcpServer: String? = null,
        currentSessionID: String?,
        familySessions: List<LiNEBREAKSession>,
    ): String {
        val owner = origin(sessionID, mcpServer, currentSessionID, familySessions) ?: return caption
        if (caption.isEmpty()) return owner
        if (sessionID == "global" && caption.contains(owner, ignoreCase = true)) return caption
        return "$owner · $caption"
    }

    fun origin(form: LiNEBREAKFormRequest, currentSessionID: String?, familySessions: List<LiNEBREAKSession>): String? =
        origin(form.sessionID, form.mcpServer, currentSessionID, familySessions)

    private fun origin(sessionID: String, mcpServer: String?, currentSessionID: String?, familySessions: List<LiNEBREAKSession>): String? {
        if (sessionID == currentSessionID) return null
        if (sessionID == "global") return mcpServer?.trim()?.ifEmpty { null }
        val owner = familySessions.firstOrNull { it.id == sessionID }
        return owner?.title ?: AgentDisplayName.of(owner?.agent) ?: TranscriptNoticeKind.Source.Subagent.title
    }

    fun options(field: LiNEBREAKFormField): List<LiNEBREAKFormOption> {
        if (field.type == LiNEBREAKFormFieldType.Boolean) {
            return listOf(LiNEBREAKFormOption(value = "true", label = localized(R.string.composer_request_yes)), LiNEBREAKFormOption(value = "false", label = localized(R.string.composer_request_no)))
        }
        return field.options ?: emptyList()
    }

    /** The question for a question form; the field's own title otherwise. */
    fun prompt(field: LiNEBREAKFormField, form: LiNEBREAKFormRequest): String {
        if (form.isQuestion) return field.description?.ifEmpty { null } ?: field.title?.ifEmpty { null } ?: field.key
        return field.title?.ifEmpty { null } ?: field.description?.ifEmpty { null } ?: form.title
    }

    fun values(value: LiNEBREAKFormValue?): List<String> = (value as? LiNEBREAKFormValue.Strings)?.values ?: emptyList()

    fun knownValues(value: LiNEBREAKFormValue?, field: LiNEBREAKFormField): List<String> {
        val known = options(field).map { it.value }.toSet()
        return values(value).filter { it in known }
    }

    fun toggling(option: String, value: LiNEBREAKFormValue?): LiNEBREAKFormValue {
        val current = values(value).toMutableList()
        val index = current.indexOf(option)
        if (index >= 0) current.removeAt(index) else current += option
        return LiNEBREAKFormValue.Strings(current)
    }

    fun pickedValue(option: String, field: LiNEBREAKFormField, current: LiNEBREAKFormValue?): LiNEBREAKFormValue = when (field.type) {
        LiNEBREAKFormFieldType.Multiselect -> toggling(option, current)
        LiNEBREAKFormFieldType.Boolean -> LiNEBREAKFormValue.Boolean(option == "true")
        else -> LiNEBREAKFormValue.Str(option)
    }

    fun isSelected(option: String, value: LiNEBREAKFormValue?): Boolean = when (value) {
        is LiNEBREAKFormValue.Str -> value.value == option
        is LiNEBREAKFormValue.Strings -> option in value.values
        is LiNEBREAKFormValue.Boolean -> value.value.toString() == option
        else -> false
    }

    /** What was written under Other: the answer that matches no option. */
    fun customText(value: LiNEBREAKFormValue?, options: List<LiNEBREAKFormOption>): String {
        val known = options.map { it.value }.toSet()
        return when (value) {
            is LiNEBREAKFormValue.Str -> if (value.value in known) "" else value.value
            is LiNEBREAKFormValue.Strings -> value.values.filter { it !in known }.joinToString(", ")
            else -> ""
        }
    }

    fun hasAnswer(value: LiNEBREAKFormValue?): Boolean = when (value) {
        is LiNEBREAKFormValue.Str -> value.value.isNotBlank()
        is LiNEBREAKFormValue.Strings -> value.values.any { it.isNotBlank() }
        is LiNEBREAKFormValue.Number, is LiNEBREAKFormValue.Boolean -> true
        null -> false
    }

    /** Whether the bar's words are the answer, rather than set aside for a choice. */
    fun isCustom(text: String, value: LiNEBREAKFormValue?): Boolean {
        if (text.isBlank()) return false
        return when (value) {
            is LiNEBREAKFormValue.Str -> value.value == text
            is LiNEBREAKFormValue.Strings -> text in value.values
            is LiNEBREAKFormValue.Number -> true
            else -> false
        }
    }

    /**
     * The tool call that asks, from this transcript or a subagent's: [transcripts] are the
     * session's items followed by its family transcript cache.
     */
    fun toolCall(permission: LiNEBREAKPermissionRequest, transcripts: List<List<LiNEBREAKTranscriptItem>>): LiNEBREAKToolCall? {
        val source = permission.source ?: return null
        for (items in transcripts) {
            for (item in items) {
                if (item is LiNEBREAKTranscriptItem.Tool && item.call.callID == source.id && item.call.messageID == source.messageID) {
                    return item.call
                }
            }
        }
        return null
    }
}

/**
 * Questions dock, as does a form with one simple field; anything else opens the request
 * sheet from the dock. Decided by the form alone, so answering never moves it between the two.
 */
val LiNEBREAKFormRequest.fitsDock: Boolean
    get() = isQuestion || (fields.size == 1 && fields[0].type != LiNEBREAKFormFieldType.External)
