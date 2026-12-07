package cc.linebreak.feature.drawer

import cc.linebreak.server.EventStreamFocusClient
import cc.linebreak.feature.session.*
import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.diagnostics.LabMarks
import cc.linebreak.core.log.AppLog
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.SharedStore
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.cancellable
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeature.State
import cc.linebreak.feature.composer.ComposerPersistence
import cc.linebreak.feature.composer.unsentDrafts
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.sessionComposer
import cc.linebreak.feature.system.liveactivity.DictationLiveActivityClient
import cc.linebreak.feature.system.share.ShareCredentials
import cc.linebreak.feature.system.share.ShareInboxClient
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKServerEvent
import cc.linebreak.server.ServerLinkClient
import cc.linebreak.server.TranscriptCachePersistence
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.SessionActivity
import cc.linebreak.server.model.keepingFirstPrompts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds
import java.time.Duration
import java.time.Instant
import cc.linebreak.feature.composer.DictationFeature

/*
 * What Home does as the connection comes and goes (before `HomeConnectionFeature` settles the same
 * action), the authoritative snapshot's reconciliation into the list and the open screens, the
 * active-ancestry merge, and the attention read.
 */

internal fun HomeFeature.reduceConnection(state: State, action: Action): HomeReduced = when (action) {
    Action.Task -> {
        LabMarks.mark("home_task_started")
        // A launch has already chosen its session (`restoringInitialSession`).
        var s = state.forgettingAppLeft()
        if (s.isConnected) s = s.initializingInbox()
        // A restored session was open before any change could publish it.
        dependency(EventStreamFocusClient).publish(streamFocusOwner, s.streamFocusSessionIDs)
        val composerPersistence = dependency(ComposerPersistence)
        s = s.copy(unsentDrafts = composerPersistence.unsentDrafts(s.server.scopeKey))
        val load = if (s.isConnected) Reduced(s, Effect.merge(refreshAttention(s), resolveActiveAncestry(s))) else refreshSnapshot(s)
        // The recording's ongoing-notification buttons.
        val dictationLiveActivity = dependency(DictationLiveActivityClient)
        Reduced(
            load.state,
            Effect.merge(
                load.effect,
                s.observeGateways(start = true),
                Effect.run<Action> { send -> dictationLiveActivity.commands().collect { send(Action.DictationCommandReceived(it)) } }
                    .cancellable(HomeFeature.CancelID.DictationCommands, cancelInFlight = true),
                Effect.run<Action> { send -> composerPersistence.outboxChanges.collect { send(Action.UnsentDraftsChanged) } }
                    .cancellable(HomeFeature.CancelID.UnsentDrafts, cancelInFlight = true),
            ),
        )
    }

    Action.TranscriptCacheFlushRequested -> {
        // Leaving the app is when the share sheet becomes reachable: it offers these sessions and
        // sends with this server's credentials.
        val shareInbox = dependency(ShareInboxClient)
        shareInbox.publishTargets(state.shareTargets)
        shareInbox.publishCredentials(ShareCredentials(state.server))
        val persistence = dependency(TranscriptCachePersistence)
        val sharedStore = dependency(SharedStore)
        val flush = Effect.run<Action> {
            withContext(Dispatchers.IO) {
                persistence.flush()
                // Home's snapshots and read dates still waiting for the writer land too.
                sharedStore.flush()
            }
        }
        Reduced(state, Effect.merge(flush, flushPersistedComposer(state)))
    }

    Action.SceneEnteredBackground -> {
        val sessionID = state.sessionDetail?.session?.id
        val synced = if (sessionID != null) state.syncingSeenItemsFromOpenDetail(sessionID) else state
        val s = synced.appLeft(dependency(AppAwayDate).now())
        Reduced(s, s.observeGateways(start = false))
    }

    is Action.ServerConnected -> {
        // The stream started before any rename since; the name on screen wins.
        val server = action.server.copy(name = state.server.name, harnessID = state.server.harnessID, harness = state.server.harness, needsHarnessSelection = state.server.needsHarnessSelection)
        val s = state.unsettlingNotices().withServer(server)
        // The share sheet offers this server's sessions and sends with its credentials, as soon
        // as it's connected.
        dependency(ShareInboxClient).publishTargets(s.shareTargets)
        Reduced(
            s,
            Effect.merge(
                Effect.send(Action.ServerEvent(LiNEBREAKServerEvent.Connected)),
                sendToDetail(s, SessionFeature.Action.EventStreamConnected(server)),
                forwardToSubagents(s, SessionFeature.Action.EventStreamConnected(server)),
                registerForPush(server),
            ),
        )
    }

    is Action.EventStreamFailed -> {
        val s = state.unsettlingNotices()
        Reduced(s, requestsDisconnected(s))
    }

    Action.ConnectionLost -> {
        val background = cancelBackgroundTranscriptReads(state.unsettlingNotices())
        val s = background.state
        Reduced(
            s,
            Effect.merge(
                Effect.cancel(HomeFeature.CancelID.Refresh),
                Effect.cancel(HomeFeature.CancelID.Attention),
                Effect.cancel(HomeFeature.CancelID.SnapshotRetry),
                background.effect,
                requestsDisconnected(s),
            ),
        )
    }

    Action.SnapshotFailed -> {
        if (state.isEventStreamLive) {
            Reduced(state)
        } else {
            val s = state.unsettlingNotices()
            Reduced(s, requestsDisconnected(s))
        }
    }

    Action.SnapshotRetryRequested -> refreshSnapshot(state)

    Action.LastKnownActivityExpired -> Reduced(state)

    Action.NetworkRerouted ->
        if (!state.isStreaming || state.credentialsRejected || state.connection.isInBackground) {
            Reduced(state)
        } else {
            refreshSnapshot(state.unsettlingNotices())
        }

    Action.RetryConnectionTapped ->
        if (state.credentialsRejected) Reduced(state) else refreshSnapshot(state.unsettlingNotices())

    Action.SceneBecameActive -> {
        val s = state.returnedToApp(dependency(AppAwayDate).now())
        // Decided on the connection's state before it settles this action.
        val silence = dependency(ServerLinkClient).streamSilence(s.server.persistenceID)
        val local = if (!s.connection.resyncsWhenActive(silence)) Reduced(s, removeStaleNotifications(s)) else refreshSnapshot(s.unsettlingNotices())
        Reduced(local.state, Effect.merge(local.effect, s.observeGateways(start = true)))
    }

    Action.ReconnectingGraceElapsed, is Action.OfflineGraceElapsed -> Reduced(state)

    is Action.SnapshotRefreshed -> snapshotRefreshed(state, action)

    is Action.ActiveAncestryResolved -> activeAncestryResolved(state, action.parents)

    is Action.AttentionRefreshed -> {
        val sessionIDs = action.sessionIDs
        var s = state.copy(attentionSessionIDs = sessionIDs)
        // The read the list started: from here on, changes are news.
        if (s.noticeReadiness == State.NoticeReadiness.listed) s = s.copy(noticeReadiness = State.NoticeReadiness.settled)
        var snapshots = s.sessionSnapshots
        for ((id, snapshot) in s.sessionSnapshots) {
            val rootID = snapshot.family.firstOrNull { it.parentID == null }?.id ?: snapshot.session.parentID ?: id
            if (rootID in sessionIDs) continue
            snapshots = snapshots + (id to snapshot.pruneRequests { it is PendingRequest.Permission || it.sessionID != "global" })
        }
        Reduced(if (snapshots == s.sessionSnapshots) s else s.copy(sessionSnapshots = snapshots))
    }

    else -> Reduced(state)
}

private fun HomeFeature.snapshotRefreshed(state: State, action: Action.SnapshotRefreshed): HomeReduced {
    var s = state
    if (s.noticeReadiness == State.NoticeReadiness.unsettled) s = s.copy(noticeReadiness = State.NoticeReadiness.listed)
    val wasConnected = s.isConnected
    val previousAttentionDirectories = HomeFeature.attentionDirectories(s)
    val incoming = action.snapshot
    val incomingSessionIDs = incoming.sessions.mapTo(HashSet()) { it.id }
    s = s.copy(recentlyDeletedIDs = s.recentlyDeletedIDs.filterTo(LinkedHashSet()) { it in incomingSessionIDs })
    val recentlyDeleted = s.recentlyDeletedIDs
    // Runs that started or ended after the snapshot's active read.
    val readActiveIDs = incoming.activeSessionIDs
    val runChanges = s.runChangesDuringRefresh
    val snapshotActive = LinkedHashSet(incoming.activeSessionIDs)
    for ((sessionID, isRunning) in runChanges) {
        if (isRunning) snapshotActive += sessionID else snapshotActive -= sessionID
    }
    s = s.copy(runChangesDuringRefresh = emptyMap())
    snapshotActive.removeAll(recentlyDeleted)
    val previousUpdatedAt = s.sessions.associate { it.id to it.updatedAt }
    val localActivity = s.localActivity.toMutableMap()
    val locallyViewed = s.locallyViewedMilliseconds.toMutableMap()
    val snapshotSessions: List<LiNEBREAKSession> = incoming.sessions.filter { it.id !in recentlyDeleted }.map { listed ->
        var session = listed
        localActivity[session.id]?.let { local ->
            if (session.updatedAt > local.serverUpdatedAt) {
                localActivity -= session.id
            } else {
                session = session.copy(updatedAt = local.sentAt)
            }
        }
        val local = locallyViewed[session.id] ?: return@map session
        if ((session.viewedMilliseconds ?: -1) >= local) {
            locallyViewed -= session.id
        } else {
            session = session.copy(viewedMilliseconds = local)
        }
        session
    }
    s = s.copy(
        localActivity = localActivity,
        locallyViewedMilliseconds = locallyViewed,
        projects = if (s.projects == incoming.projects) s.projects else incoming.projects,
        snapshotLoaded = true,
    )
    // The list is one page of the newest roots, not the whole server. Whatever is open or pinned
    // and fell off that page is unknown, not gone (deletion arrives as its own event), so keep the
    // last copy instead of kicking the reader to a draft or silently dropping a pin. Older pages
    // the drawer read (or is reading: its cursor follows the rows already listed) stay too, and
    // their cursor goes on, as do search results the person acted on.
    val openRootID = s.sessionDetail?.familyRootID
    val keepsOlderPages = s.sessionPages.olderPagesLoaded > 0 || s.sessionPages.older.isLoading
    val adopted = s.sessionPages.adoptedIDs
    val carried = s.sessions.filter { session ->
        session.id !in incomingSessionIDs && session.id !in recentlyDeleted &&
            (keepsOlderPages || session.id == openRootID || s.isPinned(session.id) || session.id in adopted ||
                session.projectID == action.preservingSessionsInProject)
    }
    // Server copies don't carry the first prompt an unnamed session is shown by; keep what's known.
    s = s.copy(sessions = snapshotSessions.keepingFirstPrompts(s.sessions) + carried, activeSessionIDs = snapshotActive)
    if (!keepsOlderPages && !s.sessionPages.older.isLoading) {
        s = s.copy(sessionPages = s.sessionPages.copy(older = s.sessionPages.older.copy(next = incoming.nextCursor, failed = false)))
    }
    // A search typed before the list knew it had more pages asks now.
    var searchesServer: Effect<Action> = Effect.none()
    if (s.sessionPages.search == null) {
        val searched = sessionSearchChanged(s)
        s = searched.state
        searchesServer = searched.effect
    }
    var parents = s.activeSessionParents + (incoming.activeSessionParents ?: emptyMap())
    if (parents.size > HomeFeature.parentLinkLimit) parents = SessionActivity.ancestry(s.activeSessionIDs, parents)
    s = s.copy(activeSessionParents = parents)
    // A run that started mid-request after the active read may belong to a subagent whose
    // ancestry that request didn't look up.
    val knownParents = if (runChanges.isEmpty()) emptyMap() else s.knownParents
    val unattributed = runChanges.any { (sessionID, isRunning) ->
        isRunning && sessionID !in readActiveIDs && !s.isAttributed(sessionID, knownParents)
    }
    val activeDetail = s.sessionDetail
    val detailActivity: Effect<Action> =
        if (activeDetail?.session != null && activeDetail.activeFamilySessionIDs != snapshotActive) {
            Effect.send(Action.detail(SessionFeature.Action.ActiveSessionsRead(snapshotActive)))
        } else {
            Effect.none()
        }
    val subagentRuns = Effect.merge(
        s.subagentStack.mapNotNull { child ->
            val childID = child.session?.id ?: return@mapNotNull null
            val running = childID in snapshotActive
            Effect.merge(
                if (child.activeFamilySessionIDs == snapshotActive) Effect.none()
                else Effect.send(Action.SubagentStack(child.navigationID, SessionFeature.Action.ActiveSessionsRead(snapshotActive))),
                if (child.isExternallyActive == running) Effect.none()
                else Effect.send(Action.SubagentStack(child.navigationID, SessionFeature.Action.ExternalRunStateChanged(running))),
                if (wasConnected) Effect.none()
                else Effect.send(Action.SubagentStack(child.navigationID, SessionFeature.Action.RequestsConnectionChanged(true))),
            )
        },
    )
    val shown = s.sessionDetail
    if (shown != null && shown.isVisible && shown.readsOnView) {
        val selectedID = shown.session?.id
        s.sessions.firstOrNull { it.id == selectedID }?.let { s = s.markingReadLocally(it) }
    }
    val openID = s.sessionDetail?.familyRootID
    if (openID != null && s.sessions.none { it.id == openID }) {
        val serverID = s.server.scopeKey
        s = s.updatingLastViewedSessionIDs { it - serverID }.openingDraft()
    } else if (s.sessionDetail?.isDraft == true) {
        // A draft opened before the first snapshot (cold launch, empty cache) has no folders to
        // offer; refresh its choices as the list arrives so the Project picker is never empty on a
        // live server.
        val recents = s.projectsByRecency
        s = s.updatingDetail { it.copy(projects = recents, draftProject = it.draftProject ?: recents.firstOrNull()) }
    } else if (s.sessionDetail != null && s.sessionDetail?.projects != s.projects) {
        // A session finds its project's folder here (Move to).
        val projects = s.projects
        s = s.updatingDetail { it.copy(projects = projects) }
    }
    if (s.subagentStack.any { it.projects != s.projects }) {
        val projects = s.projects
        s = s.updatingSubagents { if (it.projects != projects) it.copy(projects = projects) else it }
    }
    val currentUpdatedAt = s.sessions.associate { it.id to it.updatedAt }
    // A cached session that changed is read again rather than dropped, so opening it shows what's
    // new without waiting for the read.
    val changedCached = s.transcriptCache.keys.filter { sessionID ->
        val current = currentUpdatedAt[sessionID] ?: return@filter false
        previousUpdatedAt[sessionID]?.let { it != current } ?: false
    }
    s = s.copy(
        transcriptCache = s.transcriptCache.filterKeys { currentUpdatedAt[it] != null },
        dirtyCachedTranscriptIDs = s.dirtyCachedTranscriptIDs.filter { currentUpdatedAt[it] != null },
    )
    for (sessionID in changedCached.sorted()) s = s.notingDirtyCachedTranscript(sessionID)
    s = s.restoringTranscriptCache()
    s = s.copy(
        connection = s.connection.copy(
            connectionStatus = HomeConnectionFeature.State.ConnectionStatus.connected,
            connectionErrorMessage = null,
            credentialsRejected = false,
            snapshotFailures = 0,
            lastKnownActivityDeadline = null,
        ).settleRecovery(),
    )
    s = s.initializingInbox()
    val needsAttentionRefresh = !wasConnected ||
        !s.isEventStreamLive ||
        s.noticeReadiness != State.NoticeReadiness.settled ||
        HomeFeature.attentionDirectories(s).toSet() != previousAttentionDirectories.toSet()
    val attention = if (needsAttentionRefresh) refreshAttention(s) else Effect.none()
    val ancestry = resolveActiveAncestry(s)
    // A few at a time, behind the open session's own read.
    val drained = drainDirtyCachedTranscripts(s)
    s = drained.state
    val prefetch = prefetchTranscripts(s)
    var retry: Effect<Action> = Effect.none()
    if (unattributed) {
        val refreshed = refreshSnapshot(s)
        s = refreshed.state
        retry = refreshed.effect
    }
    val snapshotEffects = Effect.merge(
        Effect.cancel(HomeFeature.CancelID.SnapshotRetry),
        Effect.cancel(HomeFeature.CancelID.LastKnownActivity),
        Effect.cancel(HomeFeature.CancelID.ConnectionGrace),
        retry,
    )
    // The open screen hears the server is back, a draft too: a draft that becomes a session in
    // place starts its polls from there.
    val detailReconnected = if (wasConnected) {
        Effect.none()
    } else {
        sendToDetail(s, SessionFeature.Action.RequestsConnectionChanged(true))
    }
    // A whole run can start and finish while disconnected. Even idle → idle must revalidate the
    // transcript, not just the working indicator.
    val detail = s.sessionDetail
    val openSessionID = detail?.session?.id
    if (detail != null && openSessionID != null) {
        val update = snapshotSessions.firstOrNull { it.id == openSessionID }
            ?.let { sendToDetail(s, SessionFeature.Action.SessionSnapshotUpdated(it)) } ?: Effect.none()
        val runState = openSessionID in snapshotActive
        return Reduced(
            s,
            Effect.merge(
                attention,
                ancestry,
                prefetch,
                drained.effect,
                snapshotEffects,
                detailActivity,
                subagentRuns,
                searchesServer,
                update,
                if (detail.isExternallyActive == runState) Effect.none()
                else sendToDetail(s, SessionFeature.Action.ExternalRunStateChanged(runState)),
                detailReconnected,
            ),
        )
    }
    return Reduced(s, Effect.merge(attention, ancestry, prefetch, drained.effect, snapshotEffects, detailActivity, subagentRuns, searchesServer, detailReconnected))
}

private fun HomeFeature.activeAncestryResolved(state: State, resolved: Map<String, String>): HomeReduced {
    val previousDirectories = HomeFeature.attentionDirectories(state)
    var parents = state.activeSessionParents
    var added = false
    for ((childID, parentID) in resolved) {
        if (parents[childID] == parentID) continue
        parents = parents + (childID to parentID)
        added = true
    }
    if (!added) return Reduced(state)
    if (parents.size > HomeFeature.parentLinkLimit) parents = SessionActivity.ancestry(state.activeSessionIDs, parents)
    val s = state.copy(activeSessionParents = parents).persistingSnapshot(dependency(HomeSnapshotDate).now())
    val known = s.knownParents
    val activeIDs = s.activeSessionIDs
    val reread = { screen: SessionFeature.State -> activeIDs.any { joinsUnlisted(screen, it, known) } }
    val pushed = forwardToSubagents(s, SessionFeature.Action.FamilyRefreshRequested, reread)
    val detailReread = s.sessionDetail?.let {
        if (reread(it)) sendToDetail(s, SessionFeature.Action.FamilyRefreshRequested) else Effect.none()
    } ?: Effect.none()
    val attention = if (HomeFeature.attentionDirectories(s).toSet() == previousDirectories.toSet()) Effect.none() else refreshAttention(s)
    return Reduced(s, Effect.merge(attention, pushed, detailReread))
}

/**
 * Debounced and serialized: event bursts (subagent swarms finishing) coalesce into one fetch, and
 * cancel-in-flight guarantees an older response can never land after a newer one and resurrect
 * stale state. Execution events from here until the response are re-applied over it.
 */
internal fun HomeFeature.refreshSnapshot(state: State, preservingSessionsInProject: String? = null): HomeReduced {
    val server = state.server
    val client = dependency(LiNEBREAKClient)
    val clock = dependency(Clock)
    return Reduced(
        state,
        Effect.run<Action> { send ->
            clock.sleep(250.milliseconds)
            val snapshot = try {
                LabMarks.mark("home_snapshot_request")
                client.homeSnapshot(server).also { LabMarks.mark("home_snapshot_response") }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                if (!currentCoroutineContext().isActive) return@run
                send(Action.SnapshotFailed)
                return@run
            }
            if (!currentCoroutineContext().isActive) return@run
            send(Action.SnapshotRefreshed(snapshot, preservingSessionsInProject))
        }.cancellable(HomeFeature.CancelID.Refresh, cancelInFlight = true),
    )
}

/** Upper bound on directories one attention refresh may query. */
internal const val attentionDirectoryLimit = 8

/**
 * Directories that can actually hold a pending request. Every location-scoped read makes the server
 * boot that directory's full service graph (MCP servers, watchers, plugins) for an hour, so only
 * running roots, roots already flagged and the open session are asked.
 */
internal fun HomeFeature.Companion.attentionDirectories(state: State): List<String> {
    val busy = state.busySessionIDs
    val openID = state.sessionDetail?.session?.id
    val hot = state.sessions
        .filter { it.id in busy || it.id in state.attentionSessionIDs || it.id == openID }
        .sortedByDescending { it.updatedAt }
    val seen = HashSet<String>()
    return hot.mapNotNull { if (seen.add(it.directory)) it.directory else null }.take(attentionDirectoryLimit)
}

internal fun HomeFeature.refreshAttention(state: State): Effect<Action> {
    val server = state.server
    val roots = state.sessions
    val directories = if (server.harnessID != null) roots.map { it.directory }.distinct()
        else HomeFeature.attentionDirectories(state)
    val client = dependency(LiNEBREAKClient)
    val clock = dependency(Clock)
    return Effect.run<Action> { send ->
        clock.sleep(150.milliseconds)
        val sessionIDs = try {
            client.homeAttention(server, roots, directories)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
        if (sessionIDs != null) {
            send(Action.AttentionRefreshed(sessionIDs))
        }
    }.cancellable(HomeFeature.CancelID.Attention, cancelInFlight = true)
}

/** Leaving the app saves every composer on screen that keeps its draft, then writes at once. */
internal fun HomeFeature.flushPersistedComposer(state: State): Effect<Action> {
    val persistence = dependency(ComposerPersistence)
    val serverID = state.server.scopeKey
    fun schedule(detail: SessionFeature.State) {
        val composer = detail.sessionComposer
        if (composer.isEmpty) return
        persistence.scheduleDraft(serverID, detail.session?.id, if (detail.session == null) detail.draftProject else null, composer)
    }
    val detail = state.sessionDetail
    if (detail != null && state.catchUp == null && detail.readsOnView) schedule(detail)
    for (child in state.subagentStack) if (child.readsOnView) schedule(child)
    return Effect.run { persistence.flush() }
}

fun wasAwayLongEnoughForNewSession(now: Instant): Boolean {
    val leftAt = shared(SharedKeys.appLeftAt).value ?: return false
    return Duration.between(leftAt, now) >= HomeFeature.newSessionAfterAway
}

internal fun State.appLeft(at: Instant): State {
    // Further windows on a tablet keep what they show; the app's one leave time is the first window's.
    if (isWindowLocal) return this
    shared(SharedKeys.appLeftAt).set(at)
    return copy(detailGenerationWhenLeft = detailGeneration)
}

/**
 * Back from the background: after [HomeFeature.newSessionAfterAway], a session on screen gives way
 * to a new one. A live call or recording keeps its screen, and anything opened on the way back (a
 * notification, a link) wins.
 */
internal fun State.returnedToApp(now: Instant): State {
    if (isWindowLocal) return this
    val leftGeneration = detailGenerationWhenLeft
    val leftAt = shared(SharedKeys.appLeftAt).value
    val awayLongEnough = wasAwayLongEnoughForNewSession(now)
    val s = forgettingAppLeft()
    if (!awayLongEnough || leftAt == null) return s
    if (leftGeneration != detailGeneration) return s
    if (selectedTranscriptFetch != null || pendingSubagentPush != null) return s
    val detail = sessionDetail ?: return s
    if (detail.isDraft || detail.carriedDictation != null) return s
    if (subagentStack.any { it.carriedDictation != null }) return s
    AppLog.app.info { "away ${Duration.between(leftAt, now).seconds}s opens a new session" }
    return s.leavingCatchUp().openingDraft()
}

internal fun State.forgettingAppLeft(): State {
    if (isWindowLocal) return this
    val appLeftAt = shared(SharedKeys.appLeftAt)
    if (appLeftAt.value != null) appLeftAt.set(null)
    return if (detailGenerationWhenLeft == null) this else copy(detailGenerationWhenLeft = null)
}
