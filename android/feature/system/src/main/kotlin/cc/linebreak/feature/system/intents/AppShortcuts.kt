package cc.linebreak.feature.system.intents

import cc.linebreak.feature.system.R
import cc.linebreak.feature.system.SessionDirectory
import cc.linebreak.core.strings.localized
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.server.model.LiNEBREAKDelivery
import androidx.annotation.StringRes

enum class DeliveryOption(@StringRes private val titleRes: Int, val symbol: SFSymbol, val delivery: LiNEBREAKDelivery) {
    Steer(R.string.system_delivery_steer, SFSymbol.ArrowTurnUpRight, LiNEBREAKDelivery.Steer),
    Queue(R.string.system_delivery_queue, SFSymbol.TextBadgePlus, LiNEBREAKDelivery.Queue),
    ;

    val title: String get() = localized(titleRes)

    companion object {
        val TYPE_DISPLAY_NAME: String get() = localized(R.string.system_delivery_type_name)
    }
}

/** Sends a typed or dictated message to a session without opening the app. */
object AskLiNEBREAKIntent {
    val TITLE: String get() = localized(R.string.system_ask_title)
    val DESCRIPTION: String get() = localized(R.string.system_ask_description)
    val MESSAGE_TITLE: String get() = localized(R.string.system_ask_message_title)
    val REQUEST_VALUE_DIALOG: String get() = localized(R.string.system_ask_message_placeholder)
    val SESSION_TITLE: String get() = localized(R.string.system_ask_session_title)
    val defaultDelivery = DeliveryOption.Steer
}

/**
 * Android has no phrase-based shortcut provider; each maps to a door in `res/xml/shortcuts.xml`.
 *
 * - Ask LiNEBREAK → [AskLiNEBREAKActivity] (App Action `actions.intent.CREATE_MESSAGE`).
 * - New Session and Open Session → App Action
 *   `actions.intent.OPEN_APP_FEATURE` into [SystemActionActivity], whose feature name
 *   [feature] reads back; and the Open Session / New Session tiles and widgets.
 *
 * The phrases are kept as the App Action features' names.
 */
object LiNEBREAKShortcuts {
    data class AppShortcut(val shortTitle: String, val symbol: SFSymbol, val phrases: List<String>)

    val appShortcuts = listOf(
        AppShortcut("Ask LiNEBREAK", SFSymbol.TextBubble, listOf("Ask LiNEBREAK", "Send a message to LiNEBREAK", "Tell LiNEBREAK")),
        AppShortcut(
            "New Session", SFSymbol.SquareAndPencil,
            listOf("New LiNEBREAK session", "Start a new session in LiNEBREAK", "New LiNEBREAK session in <project>"),
        ),
        AppShortcut("Open Session", SFSymbol.BubbleLeft, listOf("Open <session> in LiNEBREAK", "Show <session> in LiNEBREAK")),
    )

    sealed interface Feature {
        data class NewSession(val project: ProjectEntity?) : Feature
        data class OpenSession(val session: SessionEntity) : Feature
    }

    /**
     * Reads an App Action's spoken feature: a new session
     * (optionally “in <project>”), or a session's name (“Open <session>”), resolved from the
     * directory as Siri resolves an entity.
     */
    fun feature(spoken: String, directory: SessionDirectory): Feature? {
        val text = spoken.trim().lowercase()
        if (text.isEmpty()) return null
        if (text.contains("new session") || text == "new") {
            val project = Regex("\\bin (.+)$").find(text)?.groupValues?.get(1)
                ?.let { directory.projectEntities(it).firstOrNull() }
            return Feature.NewSession(project)
        }
        val name = text.removePrefix("open ").removePrefix("show ").trim()
        return directory.sessionEntities(name).firstOrNull()?.let(Feature::OpenSession)
    }
}
