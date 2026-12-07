package cc.linebreak.feature.drawer

import cc.linebreak.core.store.Effect
import cc.linebreak.feature.session.*
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.PresentationAction
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.map
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeature.DelegateAction
import cc.linebreak.feature.drawer.HomeFeature.State
import cc.linebreak.feature.system.notifications.NotificationPermission
import cc.linebreak.feature.media.BrowserFeature
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.isDraft
import cc.linebreak.feature.session.sessionComposer
import cc.linebreak.feature.session.typeBelow
import cc.linebreak.feature.drawer.catchup.CatchUpFeature
import cc.linebreak.feature.settings.ConnectionStatus
import cc.linebreak.feature.settings.HomeSettingsFeature
import cc.linebreak.feature.settings.SettingsFeature
import cc.linebreak.feature.settings.SettingsFeature.SettingsDelegate
import cc.linebreak.feature.settings.whatsnew.WhatsNewEntry
import cc.linebreak.feature.settings.whatsnew.WhatsNewFeature

/*
 * And the Settings half of `HomeFeature` and `SettingsPresentation`: Home presents
 * `:feature:settings`' [SettingsFeature] ([State.settings]), keeps it told about the connection and
 * notifications, and answers what it asks for ([SettingsDelegate]) through Home's own actions and
 * delegates. What's New's Try It leaves the page and the drawer for the session, then opens where
 * the feature is.
 */

/**
 * Settings opens with Home’s connection and notification state.
 */
internal fun State.presentingSettings(settings: SettingsFeature.State): State {
    val home = settingsHome
    return copy(
        settings = settings.copy(
            serverDetails = settings.serverDetails?.let {
                if (it.server.scopeKey == server.scopeKey) it else cc.linebreak.feature.settings.serverdetails.ServerDetailsFeature.State(server)
            },
            modelVisibility = settings.modelVisibility?.let {
                if (it.server.scopeKey == server.scopeKey) it else cc.linebreak.feature.settings.ModelVisibilityFeature.State(server)
            },
            server = home.server,
            connectionStatus = home.connectionStatus,
            switchingTo = home.switchingTo,
            connectionErrorMessage = home.connectionErrorMessage,
            credentialsRejected = home.credentialsRejected,
            notifications = notificationState,
        ),
    )
}

private val State.settingsHome: SettingsFeature.Action.HomeChanged
    get() = SettingsFeature.Action.HomeChanged(
        server = server,
        connectionStatus = when (connectionStatus) {
            HomeConnectionFeature.State.ConnectionStatus.reconnecting -> ConnectionStatus.reconnecting
            HomeConnectionFeature.State.ConnectionStatus.connected -> ConnectionStatus.connected
            HomeConnectionFeature.State.ConnectionStatus.disconnected -> ConnectionStatus.disconnected
        },
        switchingTo = switchingTo,
        connectionErrorMessage = connectionErrorMessage,
        credentialsRejected = credentialsRejected,
    )

/** What Settings shows of Home's connection while it's up (null while it isn't). */
internal val State.settingsHomeInput: SettingsFeature.Action.HomeChanged?
    get() = if (settings == null) null else settingsHome

/** What Settings shows of Home's notification state while it's up (null while it isn't). */
internal val State.settingsNotificationsInput: SettingsFeature.Action.NotificationsChanged?
    get() = if (settings == null) null else SettingsFeature.Action.NotificationsChanged(notificationState)

/** The drawer's What's New row, read again from What's New's shared keys. */
internal fun State.refreshingWhatsNewButton(): State {
    val shows = WhatsNewFeature.State().showsButton
    return if (shows == showsWhatsNewButton) this else copy(showsWhatsNewButton = shows)
}

/**
 * Settings closed, by whatever closed it: what was read in What's New is seen now, so its dots stay
 * while you read and the drawer's row leaves on the way back.
 */
internal fun settingsClosed(whatsNew: WhatsNewFeature.State, state: State): State {
    WhatsNewFeature().reduce(whatsNew, WhatsNewFeature.Action.Closed)
    return state.refreshingWhatsNewButton()
}

/** The drawer's What's New row. */
internal fun HomeFeature.reduceWhatsNew(state: State, action: WhatsNewFeature.Action): HomeReduced = when (action) {
    // Pushed over the open drawer, like Settings.
    WhatsNewFeature.Action.ButtonTapped ->
        if (state.settings != null) {
            Reduced(state)
        } else {
            val whatsNew = SettingsFeature.State.whatsNew(state.server)
            Reduced(state.presentingSettings(whatsNew.copy(whatsNew = whatsNew.whatsNew.copy(isPresented = true))))
        }
    WhatsNewFeature.Action.HideTapped -> {
        WhatsNewFeature().reduce(WhatsNewFeature.State(), action)
        Reduced(state.refreshingWhatsNewButton())
    }
    else -> Reduced(state)
}

/**
 * Preferences. Home's sidebar mirrors `SharedKeys.sidebarShown`, so its toggle is handled here (the
 * mirror and the key move together); the rest go to `:feature:settings`' [HomeSettingsFeature].
 */
internal fun reducePreferences(state: State, action: HomeSettingsFeature.Action): HomeReduced = when (action) {
    HomeSettingsFeature.Action.SidebarToggled -> {
        val next = !state.isSidebarShown
        // A further window's sidebar is its own (`HomeFeature.State.isWindowLocal`).
        if (!state.isWindowLocal) shared(SharedKeys.sidebarShown).set(next)
        Reduced(state.copy(isSidebarShown = next))
    }
    else -> {
        val reduced = HomeSettingsFeature().reduce(HomeSettingsFeature.State(server = state.server), action)
        Reduced(state, reduced.effect.map { Action.Settings(it) })
    }
}

/** What the presented Settings asks of Home. Its own actions are reduced by [SettingsFeature] first. */
internal fun HomeFeature.reduceSettingsScreen(state: State, action: PresentationAction<SettingsFeature.Action>): HomeReduced {
    val presented = (action as? PresentationAction.Presented)?.action ?: return Reduced(state)
    return when (presented) {
        // Nothing sends it.
        SettingsFeature.Action.ServersTapped -> Reduced(state)
        is SettingsFeature.Action.Settings ->
            when {
                presented.action is HomeSettingsFeature.Action.ShowThinkingChanged -> Reduced(state, rereadTranscripts(state))
                else -> Reduced(state)
            }
        is SettingsFeature.Action.Delegate -> when (val delegate = presented.action) {
            SettingsDelegate.Close -> Reduced(state.copy(settings = null))
            is SettingsDelegate.SwitchServer -> Reduced(state, Effect.send(Action.Delegate(DelegateAction.ServerSwitchTapped(delegate.server))))
            is SettingsDelegate.RenameServer ->
                Reduced(state, Effect.send(Action.Delegate(DelegateAction.ServerRenamed(delegate.server, delegate.name))))
            SettingsDelegate.RetryConnection -> Reduced(state, Effect.send(Action.RetryConnectionTapped))
            is SettingsDelegate.EditServer -> Reduced(state, Effect.send(Action.Delegate(DelegateAction.EditServerRequested(delegate.server))))
            SettingsDelegate.PairServer -> Reduced(state, Effect.send(Action.Delegate(DelegateAction.PairServerRequested)))
            SettingsDelegate.AddServer -> Reduced(state, Effect.send(Action.Delegate(DelegateAction.AddServerRequested)))
            is SettingsDelegate.RemoveServer ->
                Reduced(state, Effect.send(Action.Delegate(DelegateAction.ServerRemovalConfirmed(delegate.server))))
            SettingsDelegate.NotificationSettingsRequested -> Reduced(
                state,
                Effect.merge(
                    Effect.send(Action.Notifications(HomeNotificationsFeature.Action.SettingsRequested)),
                    Effect.send(Action.Notifications(HomeNotificationsFeature.Action.OfferRequested)),
                ),
            )
            is SettingsDelegate.NotificationsToggled -> Reduced(state, Effect.send(Action.Notifications(HomeNotificationsFeature.Action.Toggled(delegate.isOn))))
            is SettingsDelegate.NotifyAboutPicked -> Reduced(state, Effect.send(Action.Notifications(HomeNotificationsFeature.Action.LevelPicked(delegate.level))))
            SettingsDelegate.AndroidNotificationSettingsTapped ->
                Reduced(state, Effect.send(Action.Notifications(HomeNotificationsFeature.Action.AndroidSettingsTapped)))
            is SettingsDelegate.TryWhatsNew -> tryWhatsNew(delegate.destination, delegate.entryID, state)
        }
        else -> Reduced(state)
    }
}

/**
 * What's New's Try It opens the destination without sending a prompt. New sessions and prompt
 * drafts stay on the What's New page when the gateway is disconnected.
 */
@Suppress("UNUSED_PARAMETER")
internal fun HomeFeature.tryWhatsNew(destination: WhatsNewEntry.Destination, entryID: String, state: State): HomeReduced {
    when (destination) {
        // Settings pages push on What's New's own stack (WhatsNewFeature).
        is WhatsNewEntry.Destination.Open -> return Reduced(state)
        WhatsNewEntry.Destination.NewSession, is WhatsNewEntry.Destination.Prompt ->
            if (state.connectionStatus == HomeConnectionFeature.State.ConnectionStatus.disconnected) return Reduced(state)
        WhatsNewEntry.Destination.ModelList -> Unit
    }
    var s = state.copy(settings = null, drawerCloseRequests = state.drawerCloseRequests + 1)
    return when (destination) {
        WhatsNewEntry.Destination.NewSession -> reduceDrawer(s, Action.NewSessionTapped)
        is WhatsNewEntry.Destination.Prompt -> {
            // There's one new-session draft. Words already in it stay, and the prompt goes below
            // them; New Session over a draft would clear it.
            val detail = s.sessionDetail
            if (s.catchUp == null && s.subagentStack.isEmpty() && detail != null && detail.isDraft && detail.readsOnView &&
                !detail.sessionComposer.isEmpty
            ) {
                return Reduced(s.updatingDetail { it.typeBelow(destination.text) })
            }
            val opened = reduceDrawer(s, Action.NewSessionTapped)
            Reduced(opened.state.updatingDetail { it.typeBelow(destination.text) }, opened.effect)
        }
        WhatsNewEntry.Destination.ModelList -> {
            // The screen the reader comes back to: Catch Up's card opened as the session (or, with
            // no card left, where Catch Up returns), and no in-app page over it.
            val effects = mutableListOf<Effect<Action>>()
            if (s.catchUp != null) {
                val opened = reduceCatchUp(s, CatchUpFeature.Action.OpenTapped)
                // Onto the session itself: Try It shows the feature there, not the drawer.
                s = opened.state.returningFromCatchUp()
                effects += opened.effect
            }
            if (s.sessionDetail == null) s = s.openingDraft()
            val top = s.subagentStack.lastOrNull()
            if (top?.browser?.isOpen ?: (s.sessionDetail?.browser?.isOpen == true)) {
                val close = SessionFeature.Action.Browser(BrowserFeature.Action.CloseTapped)
                effects += Effect.send(if (top != null) Action.SubagentStack(top.navigationID, close) else Action.detail(close))
            }
            val models = SessionFeature.Action.ModelButtonTapped
            effects += Effect.send(if (top != null) Action.SubagentStack(top.navigationID, models) else Action.detail(models))
            Reduced(s, Effect.concatenate(effects))
        }
        is WhatsNewEntry.Destination.Open -> Reduced(s)
    }
}

/** Thoughts are read or skipped as a transcript is decoded, so open sessions read theirs again. */
internal fun rereadTranscripts(state: State): Effect<Action> =
    forwardToScreens(state, SessionFeature.Action.RefreshRequested(RefreshReason.Invalidation))
