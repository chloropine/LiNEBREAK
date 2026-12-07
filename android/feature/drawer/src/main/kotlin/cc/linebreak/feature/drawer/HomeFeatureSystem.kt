package cc.linebreak.feature.drawer

import cc.linebreak.feature.session.*
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeature.State
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.hasLiveDictation
import cc.linebreak.feature.session.isDraft
import cc.linebreak.feature.system.liveactivity.DictationCommand
import cc.linebreak.feature.system.liveactivity.DictationLiveActivityClient
import cc.linebreak.feature.composer.SharedComposerDraft
import cc.linebreak.feature.composer.SharedDraftTarget
import cc.linebreak.feature.drawer.HomeFeature.State.Indicator
import cc.linebreak.feature.drawer.HomeFeature.State.StatusSnapshot
import cc.linebreak.feature.drawer.icons.ProjectAvatarPalette
import cc.linebreak.feature.system.SessionDirectory
import cc.linebreak.feature.system.SystemAction
import cc.linebreak.feature.system.widgets.home.HomeWidgetData
import cc.linebreak.feature.system.widgets.home.HomeWidgetsClient
import cc.linebreak.server.model.LiNEBREAKProject
import androidx.compose.ui.graphics.toArgb
import cc.linebreak.feature.system.SystemIntegrationClient
import cc.linebreak.feature.system.SystemPublication
import cc.linebreak.feature.system.notifications.SessionNotificationsClient
import cc.linebreak.feature.system.share.ShareTargets
import cc.linebreak.feature.system.share.ShareTargetsPublication
import cc.linebreak.feature.system.share.ReceivedShare
import cc.linebreak.feature.system.share.ShareHandoff
import cc.linebreak.feature.system.share.resolvedShareTarget
import cc.linebreak.server.model.LiNEBREAKOutgoingAttachment
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKSession

/*
 * The share sheet's credentials, the call's and the recording's ongoing-notification commands,
 * shares arriving, and what Shortcuts, launcher actions and links open (and calls they start), and
 * the list published to the system.
 */

@Suppress("UnusedReceiverParameter")
internal fun HomeFeature.registerForPush(server: LiNEBREAKServer): Effect<Action> {
    val sessionNotifications = dependency(SessionNotificationsClient)
    return Effect.run { sessionNotifications.register(server) }
}

internal fun HomeFeature.reduceSystem(state: State, action: Action): HomeReduced = when (action) {
    is Action.DictationCommandReceived -> {
        val child = state.subagentStack.lastOrNull { it.hasLiveDictation }
        when {
            child != null -> when (action.command) {
                DictationCommand.Stop -> Reduced(state, Effect.send(Action.SubagentStack(child.navigationID, SessionFeature.Action.dictationStopRequested)))
            }
            state.sessionDetail?.hasLiveDictation != true -> {
                // No recording owns the notification the tap came from.
                val client = dependency(DictationLiveActivityClient)
                Reduced(state.copy(dictationActivity = null), Effect.run { client.update(null, null) })
            }
            else -> when (action.command) {
                DictationCommand.Stop -> Reduced(state, Effect.send(Action.detail(SessionFeature.Action.dictationStopRequested)))
            }
        }
    }

    is Action.SharesReceived -> sharesReceived(state, action.shares)

    is Action.SystemActionOpened -> openSystemDestination(state, action.destination)

    Action.SystemPublishRequested -> {
        publishToSystem(state)
        Reduced(state)
    }

    else -> Reduced(state)
}

private fun HomeFeature.sharesReceived(state: State, shares: List<ReceivedShare>): HomeReduced {
    if (shares.isEmpty()) return Reduced(state)
    var s = state
    var newestTarget: SharedDraftTarget = SharedDraftTarget.NewSession
    for (share in shares) {
        val resolved = resolvedShareTarget(share.handoff.target, s.sessions)
        val target = SharedDraftTarget(resolved.sessionID)
        val drafts = s.sharedDrafts
        drafts[target] = drafts.getOrDefault(target) { SharedComposerDraft() }.appending(sharedComposerDraft(share, resolved.projectID))
        newestTarget = target
    }
    s = s.leavingCatchUp()
    dependency(HapticsClient).play(Haptic.success)
    // The composer on screen keeps only what's for it once the newest share's session is open;
    // until then it takes nothing it would lose.
    val onScreen = s.sessionDetail?.let { SharedDraftTarget(it.session?.id) }
    s = s.copy(shareNavigationTarget = if (onScreen == newestTarget) null else newestTarget)
    return when (val newest = newestTarget) {
        is SharedDraftTarget.Session -> Reduced(s, Effect.send(Action.SessionTapped(newest.id)))
        SharedDraftTarget.NewSession -> {
            if (s.sessionDetail?.isDraft != true) s = s.openingDraft()
            Reduced(s)
        }
    }
}

/**
 * The composer half of a share. Built here because `:feature:composer` can't see
 * `:feature:system`'s [ReceivedShare].
 */
private fun sharedComposerDraft(share: ReceivedShare, projectID: String?): SharedComposerDraft {
    val base = SharedComposerDraft(
        text = share.handoff.text.trim(),
        attachments = share.images.map { LiNEBREAKOutgoingAttachment(id = it.id.toString(), data = it.data, mime = it.mime) },
        files = share.files,
        projectID = projectID,
    )
    return when (share.handoff.resolvedDelivery) {
        ShareHandoff.Delivery.draft -> base
        ShareHandoff.Delivery.openInComposer -> base.copy(focusesComposer = true)
        ShareHandoff.Delivery.send -> base.copy(send = SharedComposerDraft.Send(share.handoff.messageID, share.handoff.newSessionID))
    }
}

/**
 * Hands the list to Shortcuts, launcher actions and search, never before it has loaded: an empty
 * list then means "not yet", not "none".
 */
@Suppress("UnusedReceiverParameter")
internal fun HomeFeature.publishToSystem(state: State) {
    if (!state.snapshotLoaded) return
    dependency(SystemIntegrationClient).publish(state.systemPublication.systemDirectoryEntry)
}

/** What Shortcuts, launcher actions and search are handed. */
internal val State.systemPublication: SystemPublication
    get() = SystemPublication(
        server = server,
        loaded = snapshotLoaded,
        sessions = sessions,
        projects = projects,
        projectsByRecency = projectsByRecency,
        pinnedSessionKeys = pinnedSessionKeys,
        lastViewedSessionIDs = lastViewedSessionIDs,
    )

/** What the home-screen widgets are built from; null before the list has loaded. */
internal data class WidgetPublication(
    val sessions: List<LiNEBREAKSession>,
    val projects: List<LiNEBREAKProject>,
    val status: StatusSnapshot,
    /** Leaving the app publishes once more, which records when the list was last live. */
    val isInBackground: Boolean,
)

internal val State.widgetPublication: WidgetPublication?
    get() = if (snapshotLoaded) WidgetPublication(sessions, projects, statusSnapshot(), connection.isInBackground) else null

/** Hands the home-screen widgets the drawer's sessions and their status. */
@Suppress("UnusedReceiverParameter")
internal fun HomeFeature.publishToWidgets(publication: WidgetPublication, server: LiNEBREAKServer) {
    val status = publication.status
    // Without live activity every session reads as idle.
    if (!status.showsActivity) return
    val projects = publication.projects.associateBy { it.id }
    val sessions = publication.sessions.filter { it.parentID == null && !it.isArchived }.map { session ->
        val project = projects[session.projectID]?.takeIf { it.id != SystemPublication.GLOBAL_PROJECT_ID }
        HomeWidgetData.Session(
            id = session.id,
            title = session.title,
            projectName = project?.name,
            projectID = project?.id,
            badge = project?.let { ProjectAvatarPalette.resolve(it.icon?.color, isDark = false).background.toArgb() },
            status = when (status.indicator(session)) {
                Indicator.attention -> HomeWidgetData.Status.NeedsInput
                Indicator.running -> HomeWidgetData.Status.Working
                Indicator.unread -> HomeWidgetData.Status.Unread
                Indicator.none -> HomeWidgetData.Status.Idle
            },
            // Whole minutes, so a streaming session doesn't redraw the widgets on every message.
            updatedAt = session.updatedAt.toEpochMilli() / 60_000 * 60_000,
        )
    }
    val kept = HomeWidgetData.Server(sessions).listed.take(HomeWidgetData.MAXIMUM_SESSIONS)
    dependency(HomeWidgetsClient).publish(SessionDirectory.serverKey(server.persistenceID), kept)
}

/**
 * What the share sheet's targets are built from: Catch Up's card isn't the session you'd share to,
 * the one it was opened from is.
 */
internal val State.shareTargetsPublication: ShareTargetsPublication
    get() = ShareTargetsPublication(
        hasConnected = hasConnected,
        server = server,
        sessions = sessions,
        projects = projects,
        pinnedSessionKeys = pinnedSessionKeys,
        lastViewedSessionID = if (catchUp == null) sessionDetail?.session?.id else (catchUp?.returnSessionID ?: lastViewedSessionIDs[server.scopeKey]),
        draftProject = if (catchUp == null && sessionDetail?.isDraft == true) sessionDetail.draftProject else null,
    )

/** Pinned and recent sessions in drawer order, without the drawer's search. */
internal val State.shareTargets: ShareTargets get() = shareTargetsPublication.targets()

/**
 * Opens what a shortcut, launcher action, search result or link names, and starts a call there
 * through the call button's own path when asked. `AppFeature` sends this only once the list has loaded.
 */
internal fun HomeFeature.openSystemDestination(
    state: State,
    destination: SystemAction.Destination,
): HomeReduced {
    var s = state.copy(settings = null)
    val session: LiNEBREAKSession? = when (destination) {
        is SystemAction.Destination.Session -> s.sessions.firstOrNull { it.id == destination.id } ?: return Reduced(s)
        SystemAction.Destination.LastViewed -> s.lastViewedOrNewestSession
        is SystemAction.Destination.Draft -> null
    }

    if (session == null) {
        // A draft, as New Session makes one; one already open keeps its text.
        if (s.connectionStatus == HomeConnectionFeature.State.ConnectionStatus.disconnected) return Reduced(s)
        s = s.withCatchUp(null)
        val projectID = (destination as? SystemAction.Destination.Draft)?.projectID
        val project = projectID?.let { id -> s.projects.firstOrNull { it.id == id } }
        val effects = mutableListOf<Effect<Action>>()
        if (s.sessionDetail?.isDraft != true) {
            s = s.openingDraft(directory = project?.directory)
        } else if (project != null && s.sessionDetail?.draftProject != project) {
            // The picker's own path, which also moves a live call's draft.
            effects += Effect.send(Action.detail(SessionFeature.Action.ProjectPicked(project)))
        }
        // A project that's gone is asked for again, never swapped for another.
        if (projectID != null && project == null) s = s.updatingDetail { it.copy(draftProject = null) }
        return Reduced(s, Effect.concatenate(effects))
    }

    return Reduced(s, Effect.send(Action.SessionTapped(session.id)))
}

/** Tells the open screens their requests lost the connection. */
@Suppress("UnusedReceiverParameter")
internal fun HomeFeature.requestsDisconnected(state: State): Effect<Action> = Effect.merge(
    sendToDetail(state, SessionFeature.Action.RequestsConnectionChanged(false)),
    forwardToSubagents(state, SessionFeature.Action.RequestsConnectionChanged(false)),
)
