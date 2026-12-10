package cc.linebreak.server.model

import cc.linebreak.core.strings.localized
import cc.linebreak.core.strings.localizedPlural
import cc.linebreak.core.ui.appFormattingLocale
import cc.linebreak.server.R
import cc.linebreak.server.internal.ElementSerializer
import cc.linebreak.server.internal.arr
import cc.linebreak.server.internal.str
import cc.linebreak.server.internal.UrlParts
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.text.DecimalFormatSymbols
import java.time.OffsetDateTime
import java.util.Locale

/** A form answer. Decodes: Bool, then number, then string, else a string list. */
@Serializable(with = LiNEBREAKFormValueSerializer::class)
sealed interface LiNEBREAKFormValue {
    data class Str(val value: String) : LiNEBREAKFormValue
    data class Number(val value: Double) : LiNEBREAKFormValue
    data class Boolean(val value: kotlin.Boolean) : LiNEBREAKFormValue
    data class Strings(val values: List<String>) : LiNEBREAKFormValue

    companion object {
        /**
         * A number as typed in [locale]: grouping separators ignored, a trailing decimal
         * separator reads as the whole number. Blank or unreadable text is no answer.
         */
        fun typedNumber(text: String, locale: Locale = appFormattingLocale()): LiNEBREAKFormValue? {
            val symbols = DecimalFormatSymbols.getInstance(locale)
            var cleaned = text.trim()
            cleaned = cleaned.replace(symbols.groupingSeparator.toString(), "")
            if (symbols.decimalSeparator != '.') cleaned = cleaned.replace(symbols.decimalSeparator, '.')
            if (cleaned.isEmpty()) return null
            if (cleaned.endsWith(".")) cleaned = cleaned.dropLast(1)
            if (cleaned.isEmpty() || cleaned.last() in "dDfF") return null
            return cleaned.toDoubleOrNull()?.let(::Number)
        }
    }
}

internal object LiNEBREAKFormValueSerializer : ElementSerializer<LiNEBREAKFormValue>(
    decode = { element ->
        val primitive = element as? JsonPrimitive
        when {
            primitive != null && !primitive.isString && primitive.booleanOrNull != null -> LiNEBREAKFormValue.Boolean(primitive.booleanOrNull!!)
            primitive != null && !primitive.isString && primitive.doubleOrNull != null -> LiNEBREAKFormValue.Number(primitive.doubleOrNull!!)
            primitive != null && primitive.isString -> LiNEBREAKFormValue.Str(primitive.content)
            else -> LiNEBREAKFormValue.Strings(element.arr().map { it.str() })
        }
    },
    encode = { value ->
        when (value) {
            is LiNEBREAKFormValue.Str -> JsonPrimitive(value.value)
            is LiNEBREAKFormValue.Number -> JsonPrimitive(value.value)
            is LiNEBREAKFormValue.Boolean -> JsonPrimitive(value.value)
            is LiNEBREAKFormValue.Strings -> JsonArray(value.values.map(::JsonPrimitive))
        }
    },
)

@Serializable
data class LiNEBREAKFormOption(val value: String, val label: String, val description: String? = null) {
    val id: String get() = value
}

@Serializable
data class LiNEBREAKFormCondition(val key: String, val op: Operation, val value: LiNEBREAKFormValue) {
    @Serializable
    enum class Operation { @SerialName("eq") Eq, @SerialName("neq") Neq }
}

@Serializable
enum class LiNEBREAKFormFieldType {
    @SerialName("string") String,
    @SerialName("number") Number,
    @SerialName("integer") Integer,
    @SerialName("boolean") Boolean,
    @SerialName("multiselect") Multiselect,
    @SerialName("external") External,
}

@Serializable
data class LiNEBREAKFormField(
    val key: String,
    val type: LiNEBREAKFormFieldType,
    val title: String? = null,
    val description: String? = null,
    val required: Boolean? = null,
    val `when`: List<LiNEBREAKFormCondition>? = null,
    val format: String? = null,
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val pattern: String? = null,
    val options: List<LiNEBREAKFormOption>? = null,
    val custom: Boolean? = null,
    val minimum: Double? = null,
    val maximum: Double? = null,
    val minItems: Int? = null,
    val maxItems: Int? = null,
    val url: String? = null,
    @SerialName("default") val defaultValue: LiNEBREAKFormValue? = null,
) {
    val id: String get() = key

    fun isVisible(answers: Map<String, LiNEBREAKFormValue>): Boolean = (`when` ?: emptyList()).all { condition ->
        val answer = answers[condition.key] ?: return@all false
        val expected = condition.value
        val matches = if (answer is LiNEBREAKFormValue.Strings && expected is LiNEBREAKFormValue.Str) {
            expected.value in answer.values
        } else answer == expected
        if (condition.op == LiNEBREAKFormCondition.Operation.Neq) !matches else matches
    }

    fun validationError(value: LiNEBREAKFormValue?): kotlin.String? {
        if (type == LiNEBREAKFormFieldType.External && value != LiNEBREAKFormValue.Boolean(true)) return localized(R.string.server_form_complete_step)
        if (required == true && value == null) return localized(R.string.server_form_required)
        value ?: return null
        when {
            type == LiNEBREAKFormFieldType.String && value is LiNEBREAKFormValue.Str -> {
                val text = value.value
                val length = text.codePointCount(0, text.length)
                if (required == true && text.trimmedWhitespace().isEmpty()) return localized(R.string.server_form_required)
                minLength?.let { if (length < it) return localizedPlural(R.plurals.server_form_min_length, it, it) }
                maxLength?.let { if (length > it) return localizedPlural(R.plurals.server_form_max_length, it, it) }
                pattern?.let { if (runCatching { Regex(it).containsMatchIn(text) }.getOrDefault(false).not()) return localized(R.string.server_form_invalid_format) }
                options?.let { opts -> if (custom != true && opts.none { it.value == text }) return localized(R.string.server_form_choose_option) }
                if (format == "email" && !text.contains("@")) return localized(R.string.server_form_invalid_email)
                if (format == "uri" && UrlParts.parse(text)?.scheme == null) return localized(R.string.server_form_invalid_url)
                if (format == "date" && !ISO_DATE.matches(text)) return localized(R.string.server_form_invalid_date)
                if (format == "date-time" && runCatching { OffsetDateTime.parse(text) }.isFailure) return localized(R.string.server_form_invalid_date_time)
            }
            (type == LiNEBREAKFormFieldType.Number || type == LiNEBREAKFormFieldType.Integer) && value is LiNEBREAKFormValue.Number -> {
                val number = value.value
                minimum?.let { if (number < it) return localized(R.string.server_form_minimum, formatGroupedNumber(it)) }
                maximum?.let { if (number > it) return localized(R.string.server_form_maximum, formatGroupedNumber(it)) }
                if (type == LiNEBREAKFormFieldType.Integer && Math.rint(number) != number) return localized(R.string.server_form_whole_number)
            }
            type == LiNEBREAKFormFieldType.Multiselect && value is LiNEBREAKFormValue.Strings -> {
                if (required == true && value.values.isEmpty()) return localized(R.string.server_form_required)
                minItems?.let { if (value.values.size < it) return localizedPlural(R.plurals.server_form_min_items, it, it) }
                maxItems?.let { if (value.values.size > it) return localizedPlural(R.plurals.server_form_max_items, it, it) }
            }
            (type == LiNEBREAKFormFieldType.Boolean || type == LiNEBREAKFormFieldType.External) && value is LiNEBREAKFormValue.Boolean -> Unit
            else -> return localized(R.string.server_form_invalid_value)
        }
        return null
    }

    private companion object {
        val ISO_DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    }
}

@Serializable
data class LiNEBREAKFormRequest(
    val id: String,
    val sessionID: String,
    val title: String,
    val fields: List<LiNEBREAKFormField>,
    val metadata: Map<String, LiNEBREAKJSONValue>? = null,
) {
    val isQuestion: Boolean get() = metadata?.get("kind")?.string == "question"
    val isGlobal: Boolean get() = sessionID == "global"
    val mcpServer: String? get() = metadata?.get("server")?.string?.trimmedWhitespace()?.nonEmpty

    val defaultAnswers: Map<String, LiNEBREAKFormValue>
        get() = fields.mapNotNull { field ->
            field.defaultValue?.let { field.key to it }
                ?: if (field.type == LiNEBREAKFormFieldType.External) field.key to LiNEBREAKFormValue.Boolean(false) else null
        }.toMap()

    fun activeFields(answers: Map<String, LiNEBREAKFormValue>): List<LiNEBREAKFormField> {
        val active = mutableListOf<LiNEBREAKFormField>()
        val activeAnswers = answers.toMutableMap()
        for (field in fields) {
            if (field.isVisible(activeAnswers)) active += field else activeAnswers.remove(field.key)
        }
        return active
    }

    data class ValidationError(val message: String, /** The failing field's position among the active fields. */ val fieldIndex: Int)

    fun validatedAnswer(answers: Map<String, LiNEBREAKFormValue>): Result<Map<String, LiNEBREAKFormValue>> {
        val active = activeFields(answers)
        val effective = LinkedHashMap<String, LiNEBREAKFormValue>(active.size)
        for ((index, field) in active.withIndex()) {
            val raw = answers[field.key]
            val value = if (field.required == false && isBlankOptional(raw)) null else raw
            field.validationError(value)?.let {
                return Result.failure(ValidationFailure(ValidationError(it, index)))
            }
            if (value != null) effective[field.key] = value
        }
        return Result.success(effective)
    }

    private fun isBlankOptional(value: LiNEBREAKFormValue?): Boolean = when (value) {
        is LiNEBREAKFormValue.Str -> value.value.trimmedWhitespace().isEmpty()
        is LiNEBREAKFormValue.Strings -> value.values.none { it.trimmedWhitespace().isNotEmpty() }
        else -> false
    }

    class ValidationFailure(val error: ValidationError) : Exception(error.message)
}
