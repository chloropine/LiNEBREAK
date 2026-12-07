package cc.linebreak.app

import cc.linebreak.feature.drawer.withoutGateway
import cc.linebreak.core.dependencies.PasteboardClient
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.feature.system.SessionDirectory
import cc.linebreak.feature.composer.ComposerPersistence
import cc.linebreak.feature.system.SystemIntegrationClient
import cc.linebreak.feature.system.notifications.PushSetting
import cc.linebreak.feature.system.notifications.SessionNotificationsClient
import cc.linebreak.feature.system.share.ShareInboxClient
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.ServerSharedKeys
import cc.linebreak.server.rememberName

/** Renames a saved server in place, without reconnecting; Home takes the name too. */
internal fun renameServer(server: LiNEBREAKServer, name: String, state: AppFeature.State): AppFeature.State {
    val trimmed = name.trim()
    val renamed = (state.knownServers.firstOrNull { it.persistenceID == server.persistenceID } ?: server)
        .copy(name = trimmed.ifEmpty { null })
    var next = state
    val home = next.home
    if (home != null && home.server.persistenceID == renamed.persistenceID) {
        next = next.copy(home = home.copy(connection = home.connection.copy(server = home.server.copy(name = renamed.name))))
    }
    renamed.rememberName()
    return next
}

internal fun AppFeature.selectServer(
    server: LiNEBREAKServer,
    state: AppFeature.State,
    preservingPending: Boolean = false,
    keepingHome: Boolean = false,
    pairing: PairingArrival? = null,
): Reduced<AppFeature.State, AppFeature.Action> = connect(
    state.copy(isScanningPairingCode = false, isEditingServer = false, editingSavedServer = null).load(server),
    preservingPending = preservingPending,
    keepingHome = keepingHome,
    pairing = pairing,
)

/** The form opens over Home; Home stays until the edit connects. */
internal fun editServer(server: LiNEBREAKServer, state: AppFeature.State): AppFeature.State {
    val saved = state.knownServers.firstOrNull { it.persistenceID == server.persistenceID } ?: server
    return state.copy(editingSavedServer = saved, manualEntryDraft = null, isEditingServer = true).load(saved)
}

/** The server in use isn't offered for removal; switch away first. */
internal fun confirmRemoval(server: LiNEBREAKServer, state: AppFeature.State): Effect<AppFeature.Action> =
    if (state.home?.server?.persistenceID == server.persistenceID) Effect.none()
    else Effect.send(AppFeature.Action.ServerDeleted(server))

/** Pairing's own screen: scan a code, or paste the link `linebreak pair` prints. */
internal fun beginScanningPairingCode(state: AppFeature.State): AppFeature.State =
    state.copy(editingSavedServer = null, isScanningPairingCode = true)

/** Opens the form for a new server: the last failed entry, or a blank one. */
internal fun beginNewServer(state: AppFeature.State): AppFeature.State {
    val next = state.copy(isEditingServer = true, editingSavedServer = null)
    val draft = next.manualEntryDraft
    return if (draft != null) next.load(draft) else next.copy(
        serverURL = "",
        username = "",
        harnessID = null,
        paired = false,
        password = "",
        alternateURLs = emptyList(),
        preferredURLs = emptyList(),
        serverName = "",
        headers = emptyList(),
    )
}

/** Leaving Home to pair. */
internal fun leaveHome(state: AppFeature.State): AppFeature.State {
    val current = state.homeServer ?: return state.withoutHome()
    return state.copy(returnServer = current).withoutHome()
}

/** An empty or wrong clipboard is an ordinary mistake: say so beside Paste, not in an error report. */
internal fun pastePairingCode(state: AppFeature.State): Reduced<AppFeature.State, AppFeature.Action> {
    val text = dependency(PasteboardClient).string().orEmpty()
    val problem = pasteProblem(text)
    if (problem != null) {
        dependency(HapticsClient).play(Haptic.error)
        return cancelConnection(state.copy(pasteError = problem))
    }
    return Reduced(state, Effect.send(AppFeature.Action.PairingCodeScanned(text)))
}

/** Why pasted text can't pair, or null when it can. */
internal fun pasteProblem(text: String): String? {
    if (text.isBlank()) return AppFeature.EMPTY_CLIPBOARD_MESSAGE
    val error = validatePairing(text).exceptionOrNull() ?: return null
    return pairingProblem(error.message.orEmpty())
}

internal fun cancelConnection(
    state: AppFeature.State,
    connection: AppFeature.State.Connection = AppFeature.State.Connection.Picking,
): Reduced<AppFeature.State, AppFeature.Action> = Reduced(
    state.copy(connection = connection, connectionAttempt = null, pendingNotification = null, pendingSystemAction = null),
    Effect.cancel(
        listOf(
            AppFeature.CancelID.Health, AppFeature.CancelID.Home, AppFeature.CancelID.Notification,
            AppFeature.CancelID.SystemSession, AppFeature.CancelID.SwitchTimeout,
        ),
    ),
)

internal fun serverDeleted(state: AppFeature.State, server: LiNEBREAKServer): Reduced<AppFeature.State, AppFeature.Action> {
    var next = state
    if (next.returnServer?.persistenceID == server.persistenceID) next = next.copy(returnServer = null)
    val wasEditingServer = next.editingSavedServer?.persistenceID == server.persistenceID
    if (wasEditingServer) next = next.copy(editingSavedServer = null, isEditingServer = false)
    val id = server.persistenceID
    val targets = next.cachedHomeSnapshots.value.keys.filter { it.startsWith("$id|harness:") }
    val persistence = dependency(ComposerPersistence)
    targets.forEach(persistence.removeServer)
    next.cachedHomeSnapshots.update { it - targets.toSet() - id }
    val transcripts = ServerSharedKeys.cachedTranscriptSnapshots()
    if (transcripts.value.entries.any { it.serverID.startsWith("$id|harness:") }) {
        transcripts.update { cache -> cache.copy(entries = cache.entries.filterNot { it.serverID.startsWith("$id|harness:") }) }
    }
    next = next.copy(home = next.home?.let { it.copy(harnessIndex = it.harnessIndex.withoutGateway(id)) })
    next.savedServers.update { servers -> servers.filterNot { it.persistenceID == server.persistenceID } }
    if (next.savedServer.value?.persistenceID == server.persistenceID) next.savedServer.set(null)
    discardStagedFiles(next.pendingShares.filter { it.handoff.serverID == server.persistenceID })
    next = next.copy(pendingShares = next.pendingShares.filterNot { it.handoff.serverID == server.persistenceID })
    dependency(ShareInboxClient).removeTargets(server.persistenceID)
    val sessionNotifications = dependency(SessionNotificationsClient)
    val forgotten = Effect.concatenate(
        Effect.run<AppFeature.Action> { sessionNotifications.setSetting(server, PushSetting(isOn = false)) },
        forgetIdentity(server.persistenceID, next).effect,
    )
    if (wasEditingServer || next.connectingServerID == server.id) {
        val cancelled = cancelConnection(next)
        return Reduced(cancelled.state, Effect.merge(cancelled.effect, forgotten))
    }
    return Reduced(next, forgotten)
}

/**
 * Forgets what the system, notifications and the composer keep for a server identity that is no
 * longer saved.
 */
internal fun forgetIdentity(persistenceID: String, state: AppFeature.State): Reduced<AppFeature.State, AppFeature.Action> {
    dependency(ComposerPersistence).removeServer(persistenceID)
    val transcripts = ServerSharedKeys.cachedTranscriptSnapshots()
    if (transcripts.value.entries.any { it.serverID == persistenceID }) transcripts.update { it.removeEntries(persistenceID) }
    dependency(SystemIntegrationClient).removeServer(SessionDirectory.serverKey(persistenceID))
    val sessionNotifications = dependency(SessionNotificationsClient)
    return Reduced(state, Effect.run { sessionNotifications.forget(persistenceID) })
}
