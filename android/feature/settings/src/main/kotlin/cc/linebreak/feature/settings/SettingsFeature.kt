package cc.linebreak.feature.settings

import android.net.Uri
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.downloads.DownloadLocation
import cc.linebreak.core.downloads.Downloads
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.Reducer
import cc.linebreak.core.store.combine
import cc.linebreak.core.store.ifLet
import cc.linebreak.core.store.map
import cc.linebreak.core.store.scope
import cc.linebreak.feature.settings.serverdetails.ServerDetailsFeature
import cc.linebreak.feature.settings.whatsnew.WhatsNewEntry
import cc.linebreak.feature.settings.whatsnew.WhatsNewFeature
import cc.linebreak.feature.settings.whatsnew.canTryWhatsNew
import cc.linebreak.core.sharing.shared
import cc.linebreak.feature.system.notifications.PushLevel
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.ServerSharedKeys
import cc.linebreak.server.friendlyName

/**
 * Home's connection, as Settings shows it. Home owns the stream and passes the status in
 * ([SettingsFeature.Action.HomeChanged]).
 */
enum class ConnectionStatus { reconnecting, connected, disconnected }

/**
 * One page on Settings' own stack. [SettingsFeature.State.path] is the stack above the root page.
 */
sealed interface SettingsPage {
    /** Connection card › the server page (status, address, version, Servers, Rename Server…). */
    data object Server : SettingsPage
    data object ServerConfig : SettingsPage
    data object General : SettingsPage
    data object Appearance : SettingsPage
    data object Themes : SettingsPage
    data object Language : SettingsPage
    /** Settings › Sessions: the transcript and composer preferences. */
    data object Sessions : SettingsPage
    /** Settings › General › Models. */
    data object Models : SettingsPage
    /** Settings › Models › one provider (`ModelVisibilityProviderView`). */
    data class ModelProvider(val providerID: String) : SettingsPage
    data object Notifications : SettingsPage
    data object WhatsNew : SettingsPage
    /** One entry's page in What's New. */
    data class WhatsNewDetail(val entryID: String) : SettingsPage
    /** What's New › Smaller Changes. */
    data object WhatsNewSmallerChanges : SettingsPage
    /** Settings › Developer › Server Details. */
    data object ServerDetails : SettingsPage
    /** Settings › Developer. */
    data object Developer : SettingsPage
    data object Playgrounds : SettingsPage
    /** Settings › Playgrounds › Motion. */
    data object MotionPlayground : SettingsPage
    data object Updates : SettingsPage
}

/**
 * Home presents it (`HomeFeature.State.settings`) over the drawer and session: an overlay with its
 * own stack, never a push over Home.
 *
 * Home keeps owning the connection and server management: it passes the server and its health
 * in through [Action.HomeChanged] and handles every [Action.Delegate] (switch, rename, edit,
 * pair, add, remove, retry, notifications, What's New's try actions, close).
 */
class SettingsFeature : Reducer<SettingsFeature.State, SettingsFeature.Action> {
    data class State(
        /** The server in use; null only before Home hands it over. */
        val server: LiNEBREAKServer? = null,
        /** Kept for callers that only know the name (pre-port Home). */
        val serverName: String = "",
        val connectionStatus: ConnectionStatus = ConnectionStatus.connected,
        /** The server a switch is connecting to; Settings stays open through it. */
        val switchingTo: LiNEBREAKServer? = null,
        val connectionErrorMessage: String? = null,
        val credentialsRejected: Boolean = false,
        val notifications: NotificationsStatus = NotificationsStatus(),
        /** What the push shows, fixed as it opens: Settings, or What's New from the drawer's row. */
        val root: Root = Root.settings,
        /** Pages pushed above the root, innermost last. */
        val path: List<SettingsPage> = emptyList(),
        val whatsNew: WhatsNewFeature.State = WhatsNewFeature.State(),
        val serverDetails: ServerDetailsFeature.State? = null,
        val modelVisibility: ModelVisibilityFeature.State? = null,
        val downloadLocation: DownloadLocation = DownloadLocation.Default,
        val downloadLocationUpdating: Boolean = false,
        val downloadLocationError: Boolean = false,
    ) {
        enum class Root { settings, whatsNew }

        val displayName: String get() = server?.friendlyName ?: serverName

        companion object {
            /**
             * Opened from the drawer's Manage Servers…: Settings arrives showing the server page.
             */
            fun focusingServers(server: LiNEBREAKServer?) = State(server = server, path = listOf(SettingsPage.Server))

            /** Opened from the update notification banner: Settings arrives showing the App Update page. */
            fun focusingUpdates(server: LiNEBREAKServer?) = State(server = server, path = listOf(SettingsPage.Updates))

            /** What's New opened from the drawer's row, pushed the same way as Settings. */
            fun whatsNew(server: LiNEBREAKServer?) = State(server = server, root = Root.whatsNew)
        }
    }

    sealed interface Action {
        /** The view appeared (TCA `.task`). */
        data object Task : Action
        /** Servers: leave this server to pick or pair another (Home forwards it to `AppFeature`). */
        data object ServersTapped : Action

        /** Home's connection changed; Home sends it whenever these values change while Settings is up. */
        data class HomeChanged(
            val server: LiNEBREAKServer?,
            val connectionStatus: ConnectionStatus,
            val switchingTo: LiNEBREAKServer?,
            val connectionErrorMessage: String?,
            val credentialsRejected: Boolean,
        ) : Action

        /** Home's notification state changed. */
        data class NotificationsChanged(val status: NotificationsStatus) : Action

        /** Push a page. */
        data class PagePushed(val page: SettingsPage) : Action
        /** Back from the top page; at the root it closes Settings (`SettingsNavigator.escape`). */
        data object BackTapped : Action
        /**
         * Settings asked for while What's New is the page up cross-fades to Settings' root, keeping
         * what was read.
         */
        data object ShowSettingsRoot : Action

        data object RefreshDownloadLocation : Action
        data class DownloadFolderPicked(val uri: Uri) : Action
        data object ResetDownloadLocation : Action
        data object DownloadFolderPickerFailed : Action
        data class DownloadLocationLoaded(val location: DownloadLocation) : Action
        data class Settings(val action: HomeSettingsFeature.Action) : Action
        data class WhatsNew(val action: WhatsNewFeature.Action) : Action
        data class ServerDetails(val action: ServerDetailsFeature.Action) : Action
        data class ModelVisibility(val action: ModelVisibilityFeature.Action) : Action

        data class Delegate(val action: SettingsDelegate) : Action
    }

    /** What Settings asks of Home. */
    sealed interface SettingsDelegate {
        /** Back at the root, or the swipe that closes Settings. */
        data object Close : SettingsDelegate
        data class SwitchServer(val server: LiNEBREAKServer) : SettingsDelegate
        data class RenameServer(val server: LiNEBREAKServer, val name: String) : SettingsDelegate
        data object RetryConnection : SettingsDelegate
        data class EditServer(val server: LiNEBREAKServer) : SettingsDelegate
        data object PairServer : SettingsDelegate
        data object AddServer : SettingsDelegate
        data class RemoveServer(val server: LiNEBREAKServer) : SettingsDelegate
        /** Notifications opened, or the app came back to it. */
        data object NotificationSettingsRequested : SettingsDelegate
        data class NotificationsToggled(val isOn: Boolean) : SettingsDelegate
        data class NotifyAboutPicked(val level: PushLevel) : SettingsDelegate
        data object AndroidNotificationSettingsTapped : SettingsDelegate
        /** What's New's action that leaves Settings for a session (`HomeFeature.tryWhatsNew`). */
        data class TryWhatsNew(val destination: WhatsNewEntry.Destination, val entryID: String) : SettingsDelegate
    }

    private val core = Reducer<State, Action> { state, action -> reduceCore(state, action) }

    private val body: Reducer<State, Action> = combine(
        scope(
            state = { HomeSettingsFeature.State(server = it.server) },
            setState = { s, _ -> s },
            action = { (it as? Action.Settings)?.action },
            embed = { Action.Settings(it) },
            child = HomeSettingsFeature(),
        ),
        scope(
            state = { it.whatsNew },
            setState = { s, c -> s.copy(whatsNew = c) },
            action = { (it as? Action.WhatsNew)?.action },
            embed = { Action.WhatsNew(it) },
            child = WhatsNewFeature(),
        ),
        ifLet(
            parent = ifLet(
                parent = core,
                state = { it.serverDetails },
                setState = { s, c -> s.copy(serverDetails = c) },
                action = { (it as? Action.ServerDetails)?.action },
                embed = { Action.ServerDetails(it) },
                child = ServerDetailsFeature(),
                childID = { it.server.scopeKey },
            ),
            state = { it.modelVisibility },
            setState = { s, c -> s.copy(modelVisibility = c) },
            action = { (it as? Action.ModelVisibility)?.action },
            embed = { Action.ModelVisibility(it) },
            child = ModelVisibilityFeature(),
            childID = { it.server.scopeKey },
        ),
    )

    override fun reduce(state: State, action: Action): Reduced<State, Action> = body.reduce(state, action)

    private fun reduceCore(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task -> {
            // Until Home hands the server over (HomeChanged), Settings shows the last connected one.
            val server = state.server ?: shared(ServerSharedKeys.savedServer).value
            Reduced(state.copy(server = server))
        }
        Action.ServersTapped -> Reduced(state)
        is Action.HomeChanged -> {
            val serverChanged = state.server?.scopeKey != action.server?.scopeKey
            var next = state.copy(
                server = action.server,
                connectionStatus = action.connectionStatus,
                switchingTo = action.switchingTo,
                connectionErrorMessage = action.connectionErrorMessage,
                credentialsRejected = action.credentialsRejected,
            )
            // Server Details is keyed by the server: a switch opens a fresh page.
            if (serverChanged && next.serverDetails != null) {
                next = next.copy(serverDetails = action.server?.let { ServerDetailsFeature.State(it) })
            }
            if (serverChanged && next.modelVisibility != null) {
                next = next.copy(modelVisibility = action.server?.let { ModelVisibilityFeature.State(it) })
            }
            Reduced(
                next,
                if (serverChanged) {
                    Effect.merge(
                        leaveServerDetails(state.serverDetails),
                        if (next.modelVisibility != null) Effect.send(Action.ModelVisibility(ModelVisibilityFeature.Action.Task)) else Effect.none(),
                    )
                } else {
                    Effect.none()
                },
            )
        }
        is Action.NotificationsChanged -> Reduced(state.copy(notifications = action.status))
        is Action.PagePushed -> push(state, action.page)
        Action.BackTapped ->
            if (state.path.isEmpty()) close(state) else setPath(state, state.path.dropLast(1))
        Action.ShowSettingsRoot -> Reduced(
            state.copy(root = State.Root.settings, path = emptyList(), whatsNew = state.whatsNew.copy(isPresented = false)),
        )
        Action.RefreshDownloadLocation -> {
            val downloads = dependency(Downloads)
            Reduced(state, Effect.run { send -> send(Action.DownloadLocationLoaded(downloads.location())) })
        }
        is Action.DownloadFolderPicked -> updateDownloadLocation(state) { select(action.uri) }
        Action.ResetDownloadLocation -> updateDownloadLocation(state) { reset() }
        Action.DownloadFolderPickerFailed -> Reduced(state.copy(downloadLocationUpdating = false, downloadLocationError = true))
        is Action.DownloadLocationLoaded -> Reduced(state.copy(downloadLocation = action.location, downloadLocationUpdating = false))
        is Action.Settings -> Reduced(state)
        is Action.WhatsNew -> whatsNew(state, action.action)
        is Action.ServerDetails, is Action.ModelVisibility -> Reduced(state)
        is Action.Delegate -> when (action.action) {
            else -> Reduced(state)
        }
    }

    private fun updateDownloadLocation(
        state: State,
        change: suspend Downloads.() -> DownloadLocation,
    ): Reduced<State, Action> {
        if (state.downloadLocationUpdating) return Reduced(state)
        val downloads = dependency(Downloads)
        return Reduced(
            state.copy(downloadLocationUpdating = true, downloadLocationError = false),
            Effect.run(onError = { _, send -> send(Action.DownloadFolderPickerFailed) }) { send ->
                send(Action.DownloadLocationLoaded(downloads.change()))
            },
        )
    }

    private fun close(state: State): Reduced<State, Action> =
        markWhatsNewRead(state, Effect.send(Action.Delegate(SettingsDelegate.Close)))

    /**
     * Settings closing marks what was read in What's New as seen. Reduced inline, before the close
     * delegate, because Home drops this state when it handles the delegate.
     */
    private fun markWhatsNewRead(state: State, then: Effect<Action>): Reduced<State, Action> {
        val closed = WhatsNewFeature().reduce(state.whatsNew, WhatsNewFeature.Action.Closed)
        return Reduced(state.copy(whatsNew = closed.state), Effect.merge(closed.effect.map { Action.WhatsNew(it) }, then))
    }

    private fun push(state: State, page: SettingsPage): Reduced<State, Action> {
        var next = state.copy(path = state.path + page)
        val server = state.server
        when (page) {
            SettingsPage.ServerDetails ->
                if (server != null && next.serverDetails?.server?.scopeKey != server.scopeKey) {
                    next = next.copy(serverDetails = ServerDetailsFeature.State(server))
                }
            SettingsPage.Models ->
                if (server != null && next.modelVisibility?.server?.scopeKey != server.scopeKey) {
                    next = next.copy(modelVisibility = ModelVisibilityFeature.State(server))
                }
            else -> Unit
        }
        return Reduced(next)
    }

    /** Leaving a page drops what only it owned, which cancels its reads. */
    private fun setPath(state: State, path: List<SettingsPage>): Reduced<State, Action> {
        var next = state.copy(path = path)
        if (SettingsPage.ServerDetails !in path) next = next.copy(serverDetails = null)
        if (path.none { it == SettingsPage.Models || it is SettingsPage.ModelProvider }) next = next.copy(modelVisibility = null)
        return Reduced(next, if (next.serverDetails == null) leaveServerDetails(state.serverDetails) else Effect.none())
    }

    /**
     * `ifLet` cancels the removed child's reads and polling. Cancel its server-side sign-in from
     * the parent so that cleanup survives the child's removal.
     */
    private fun leaveServerDetails(old: ServerDetailsFeature.State?): Effect<Action> {
        old ?: return Effect.none()
        return ServerDetailsFeature().cancelSignIn(old).map { Action.ServerDetails(it) }
    }

    private fun whatsNew(state: State, action: WhatsNewFeature.Action): Reduced<State, Action> = when (action) {
        is WhatsNewFeature.Action.TryTapped -> when (val destination = action.destination) {
            // A Settings page pushes over the entry's page; the rest leave through Home.
            is WhatsNewEntry.Destination.Open -> push(state, destination.page.settingsPage())
            // A new session needs the server: offline the page stays.
            else -> if (!state.canTryWhatsNew(destination)) {
                Reduced(state)
            } else {
                Reduced(state, Effect.send(Action.Delegate(SettingsDelegate.TryWhatsNew(destination, action.entryID))))
            }
        }
        else -> Reduced(state)
    }
}

/** The Settings page a What's New action opens. */
fun WhatsNewEntry.SettingsDestination.settingsPage(): SettingsPage = when (this) {
    WhatsNewEntry.SettingsDestination.Themes -> SettingsPage.Themes
    WhatsNewEntry.SettingsDestination.Sessions -> SettingsPage.Sessions
    WhatsNewEntry.SettingsDestination.Notifications -> SettingsPage.Notifications
    WhatsNewEntry.SettingsDestination.Servers -> SettingsPage.Server
    WhatsNewEntry.SettingsDestination.General -> SettingsPage.General
    WhatsNewEntry.SettingsDestination.Developer -> SettingsPage.Developer
}
