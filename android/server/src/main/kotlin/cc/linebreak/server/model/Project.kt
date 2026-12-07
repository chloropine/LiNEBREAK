package cc.linebreak.server.model

import cc.linebreak.server.internal.ElementSerializer
import cc.linebreak.server.internal.UrlParts
import cc.linebreak.server.internal.lenient
import cc.linebreak.server.internal.obj
import cc.linebreak.server.internal.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Project icon metadata (`url`, `override`, `color`); each field decodes leniently and trims to null. */
@Serializable(with = LiNEBREAKProjectIconSerializer::class)
class LiNEBREAKProjectIcon(url: String? = null, override: String? = null, color: String? = null) {
    val url: String? = nonEmpty(url)
    val override: String? = nonEmpty(override)
    val color: String? = nonEmpty(color)

    /** A user override takes precedence over a color tile or the supplied URL. */
    val resolvedSource: String? get() = ProjectMark.avatarSource(this)

    val isEmpty: Boolean get() = url == null && override == null && color == null

    override fun equals(other: Any?): Boolean =
        other is LiNEBREAKProjectIcon && other.url == url && other.override == override && other.color == color

    override fun hashCode(): Int = listOf(url, override, color).hashCode()
    override fun toString(): String = "LiNEBREAKProjectIcon(url=$url, override=$override, color=$color)"

    private companion object {
        fun nonEmpty(value: String?): String? = value?.trimmedWhitespace()?.ifEmpty { null }
    }
}

internal object LiNEBREAKProjectIconSerializer : ElementSerializer<LiNEBREAKProjectIcon>(
    decode = { element ->
        val o = element.obj()
        LiNEBREAKProjectIcon(o.lenient("url") { it.str() }, o.lenient("override") { it.str() }, o.lenient("color") { it.str() })
    },
    encode = { icon ->
        JsonObject(buildMap {
            icon.url?.let { put("url", JsonPrimitive(it)) }
            icon.override?.let { put("override", JsonPrimitive(it)) }
            icon.color?.let { put("color", JsonPrimitive(it)) }
        })
    },
)

/** Project names, fallback initials, and icon precedence. */
object ProjectMark {
    fun avatarSource(icon: LiNEBREAKProjectIcon?): String? {
        icon?.override?.takeIf { it.isNotEmpty() }?.let { return it }
        if (!icon?.color.isNullOrEmpty()) return null
        return icon?.url
    }

    /** A clean repository name from a git remote URL or plain name (`git@example.com:team/hex.git` → `hex`). */
    fun repositorySlug(raw: String?): String? {
        val value = raw?.trimmedWhitespace()?.ifEmpty { null } ?: return null
        if (!value.contains("/") && !value.contains(":")) return value
        if (value.lowercase().startsWith("file:")) return null
        if (value.contains("://")) {
            val parts = UrlParts.parse(value) ?: return null
            if (parts.host.isNullOrEmpty()) return null
            return lastPathSegment(parts.path)
        }
        val colon = value.indexOf(':')
        if (colon >= 0) {
            val head = value.substring(0, colon)
            val path = value.substring(colon + 1)
            val at = head.indexOf('@')
            if (at <= 0 || at + 1 >= head.length || head.contains("/")) return null
            return lastPathSegment(path)
        }
        return lastPathSegment(value)
    }

    private fun lastPathSegment(rawPath: String): String? {
        var cleaned = rawPath.trimmedWhitespace().trim('/')
        if (cleaned.lowercase().endsWith(".git")) cleaned = cleaned.dropLast(4).trimEnd('/')
        if (cleaned.isEmpty()) return null
        val tail = cleaned.split("/").lastOrNull { it.isNotEmpty() }?.trimmedWhitespace()
        return tail?.ifEmpty { null }
    }

    /** The folder basename of a path. */
    fun folderName(path: String): String {
        var trimmed = path.trimmedWhitespace()
        while (trimmed.length > 1 && (trimmed.endsWith("/") || trimmed.endsWith("\\"))) trimmed = trimmed.dropLast(1)
        val last = trimmed.split('/', '\\').lastOrNull { it.isNotEmpty() } ?: return path
        return last
    }

    /** Explicit `name`, git `repository` name, or the folder basename. */
    fun displayName(name: String?, repository: String?, canonical: String): String {
        name?.trimmedWhitespace()?.takeIf { it.isNotEmpty() }?.let { return it }
        repositorySlug(repository)?.let { return it }
        return folderName(canonical).ifEmpty { canonical }
    }

    /** The first usable character of the project or folder name. */
    fun initial(slugOrName: String): String {
        val raw = slugOrName.trimmedWhitespace()
        if (raw.isEmpty()) return "?"
        val base = raw.split('/', '\\').lastOrNull { it.isNotEmpty() } ?: raw
        base.firstOrNull { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }?.let { return it.uppercase() }
        return base.firstOrNull()?.uppercase() ?: "?"
    }
}

/** Readable display names for model provider IDs. */
object ModelProviderGroup {
    fun title(providerID: String): String = when (providerID) {
        "opencode" -> "OpenCode Zen"
        "openai" -> "OpenAI"
        "anthropic" -> "Anthropic"
        "google" -> "Google"
        "openrouter" -> "OpenRouter"
        "github-copilot" -> "GitHub Copilot"
        "xai" -> "xAI"
        "deepseek" -> "DeepSeek"
        "mistral" -> "Mistral"
        "groq" -> "Groq"
        "amazon-bedrock" -> "Amazon Bedrock"
        "google-vertex" -> "Google Vertex"
        "azure" -> "Azure"
        else -> providerID.split("-").filter { it.isNotEmpty() }
            .joinToString(" ") { it.take(1).uppercase() + it.drop(1) }
    }

    /** Drops a `console-` connection prefix and names a few more vendors. */
    fun canonicalVendorTitle(providerID: String): String {
        val cleaned = providerID.removePrefix("console-")
        return when (cleaned) {
            "meta" -> "Meta"
            "fireworks-ai" -> "Fireworks AI"
            "nvidia" -> "NVIDIA"
            "novita", "novita-chat-completion" -> "Novita"
            else -> title(cleaned)
        }
    }
}
