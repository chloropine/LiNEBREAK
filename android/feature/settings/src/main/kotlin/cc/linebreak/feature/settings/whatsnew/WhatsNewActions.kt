package cc.linebreak.feature.settings.whatsnew

import cc.linebreak.core.strings.localized
import cc.linebreak.feature.settings.R
import cc.linebreak.feature.settings.ConnectionStatus
import cc.linebreak.feature.settings.SettingsFeature

/** The page's button: what it does, in Title Case. */
fun WhatsNewEntry.Destination.title(): String = when (this) {
    WhatsNewEntry.Destination.NewSession -> localized(R.string.settings_whatsnew_action_new_session)
    is WhatsNewEntry.Destination.Prompt -> localized(R.string.settings_whatsnew_action_try_it)
    WhatsNewEntry.Destination.ModelList -> localized(R.string.settings_whatsnew_action_choose_model)
    is WhatsNewEntry.Destination.Open ->
        if (page == WhatsNewEntry.SettingsDestination.Servers) {
            localized(R.string.settings_whatsnew_action_manage_servers)
        } else {
            localized(R.string.settings_whatsnew_action_open_page, page.title)
        }
}

/** What the button does where its title alone doesn't say. */
val WhatsNewEntry.Destination.hint: String?
    get() = if (this is WhatsNewEntry.Destination.Prompt) localized(R.string.settings_whatsnew_action_try_it_hint) else null

val WhatsNewEntry.SettingsDestination.title: String
    get() = when (this) {
        WhatsNewEntry.SettingsDestination.Themes -> localized(R.string.settings_themes_title)
        WhatsNewEntry.SettingsDestination.Sessions -> localized(R.string.settings_sessions_title)
        WhatsNewEntry.SettingsDestination.Notifications -> localized(R.string.settings_notifications_title)
        WhatsNewEntry.SettingsDestination.Servers -> localized(R.string.settings_whatsnew_page_servers)
        WhatsNewEntry.SettingsDestination.General -> localized(R.string.settings_general_title)
        WhatsNewEntry.SettingsDestination.Developer -> localized(R.string.settings_developer_title)
    }

/**
 * Whether the action can go now: a new session needs the server, so offline the page stays.
 */
fun SettingsFeature.State.canTryWhatsNew(destination: WhatsNewEntry.Destination): Boolean = when (destination) {
    WhatsNewEntry.Destination.NewSession, is WhatsNewEntry.Destination.Prompt ->
        connectionStatus != ConnectionStatus.disconnected
    else -> true
}

/** Notifications are hidden, not disabled, where the build has none. */
fun SettingsFeature.State.offersWhatsNew(destination: WhatsNewEntry.Destination): Boolean =
    destination != WhatsNewEntry.Destination.notifications || notifications.permission != null
