package cc.linebreak.feature.system.intents

import cc.linebreak.core.strings.localized
import cc.linebreak.feature.system.R
import cc.linebreak.feature.system.SystemAction
import cc.linebreak.feature.system.SystemActionInbox
import cc.linebreak.feature.system.ScopedID

/**
 * Each opens the app (through [SystemActionActivity]), where `perform` runs and hands its action to
 * [SystemActionInbox]. Android's equivalents of App Intents are app shortcuts, App Actions
 * capabilities (`res/xml/shortcuts.xml`), Quick Settings tiles and widgets.
 */
object OpenSessionIntent {
    val TITLE: String get() = localized(R.string.system_open_session)
    val DESCRIPTION: String get() = localized(R.string.system_intent_open_session_description)

    fun perform(target: SessionEntity) {
        target.action()?.let(SystemActionInbox.shared::post)
    }
}

object NewSessionIntent {
    val TITLE: String get() = localized(R.string.system_new_session)
    val DESCRIPTION: String get() = localized(R.string.system_intent_new_session_description)

    fun perform(project: ProjectEntity?) {
        val scoped = project?.let { ScopedID.parse(it.id) }
        SystemActionInbox.shared.post(SystemAction(scoped?.serverKey, SystemAction.Destination.Draft(scoped?.id)))
    }
}
