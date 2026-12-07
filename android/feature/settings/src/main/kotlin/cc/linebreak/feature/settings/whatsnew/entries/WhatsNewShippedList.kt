package cc.linebreak.feature.settings.whatsnew.entries

import cc.linebreak.core.R as CoreR
import cc.linebreak.core.strings.localized
import cc.linebreak.feature.settings.whatsnew.WhatsNewEntry
import cc.linebreak.feature.settings.whatsnew.WhatsNewShipped

// Android keeps it by hand. Add its line here in file-name order, newest first.

/**
 * Every shipped entry, newest first: by day, then by `NN` (higher is newer). The list is built
 * once per language, because each entry reads its text from string resources.
 */
internal val whatsNewShippedEntries: List<WhatsNewEntry>
    get() = synchronized(WhatsNewShipped) {
        val language = localized(CoreR.string.core_language_tag)
        if (language != builtForLanguage) {
            builtEntries = buildEntries()
            builtForLanguage = language
        }
        builtEntries
    }

private var builtForLanguage: String? = null
private var builtEntries: List<WhatsNewEntry> = emptyList()

private fun buildEntries(): List<WhatsNewEntry> = emptyList()
