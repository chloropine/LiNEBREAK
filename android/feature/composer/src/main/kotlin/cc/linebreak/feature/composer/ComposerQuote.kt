package cc.linebreak.feature.composer

import cc.linebreak.server.model.LiNEBREAKQuote
import kotlinx.serialization.Serializable

@Serializable
data class ComposerQuote(val id: String, val text: String, val comment: String? = null) {
    val quote: LiNEBREAKQuote get() = LiNEBREAKQuote(text, comment)

    companion object {
        fun cleaned(text: String): String? {
            val trimmed = text.trim('\n', '\r', ' ', '\t')
            return trimmed.ifEmpty { null }
        }
    }
}
