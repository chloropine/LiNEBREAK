package cc.linebreak.feature.drawer

import cc.linebreak.devtools.traces.ProblemReportFeature
import cc.linebreak.feature.session.*
import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.PresentationAction
import cc.linebreak.core.store.Reduced
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeature.State
import cc.linebreak.feature.composer.SharedComposerDraft
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.SessionSheetFeature
import cc.linebreak.feature.session.modelApplied
import cc.linebreak.feature.session.reconcileInvariants
import cc.linebreak.feature.session.restoreSessionData
import cc.linebreak.feature.system.share.ShareInboxClient
import cc.linebreak.server.LiNEBREAKLiveContentEvent

/*
 * What the open session and pushed subagents did that Home coordinates (sends, receipts, family
 * reads, model picks, delegate requests), matched after the screen has reduced the action, how Home
 * forwards server events to the screens that care, and the root's call (which a pushed subagent's
 * screen shows and targets).
 */

internal fun HomeFeature.reduceSubagent(state: State, id: Int, action: SessionFeature.Action): HomeReduced {
    val now = { dependency(DateClient).now() }
    return when (action) {
        SessionFeature.Action.SendTapped, SessionFeature.Action.QueueTapped,
        is SessionFeature.Action.DeferredSendReady, SessionFeature.Action.SharedSendRequested ->
            Reduced(state.notingScreenSendIfAccepted(state.subagentStack.firstOrNull { it.navigationID == id }, action, now).first)
        is SessionFeature.Action.ModelApplied ->
            Reduced(state.notingModel(action.model, action.sessionID).updatingDetail { it.modelApplied(action.model, action.sessionID) })
        is SessionFeature.Action.SessionSheet -> {
            val compacted = (action.action as? SessionSheetFeature.Action.Delegate)?.delegate as? SessionSheetFeature.Delegate.Compacted
            val model = compacted?.model
            val sessionID = state.subagentStack.firstOrNull { it.navigationID == id }?.sessionSheet?.sessionID
            if (model == null || sessionID == null) Reduced(state)
            else Reduced(state.notingModel(model, sessionID).updatingDetail { it.modelApplied(model, sessionID) })
        }
        is SessionFeature.Action.ViewAcknowledged -> Reduced(state.notingViewAcknowledged(action.sessionID, action.idle))
        is SessionFeature.Action.MissingFolderMoved -> sessionMoved(state, action.sessionID, action.directory)
        is SessionFeature.Action.Delegate -> reduceSessionDelegate(state, action.delegate)
        else -> Reduced(state)
    }
}

internal fun HomeFeature.reduceSessionDetail(state: State, action: SessionFeature.Action): HomeReduced {
    val now = { dependency(DateClient).now() }
    when (action) {
        is SessionFeature.Action.Browser, SessionFeature.Action.SendTapped, SessionFeature.Action.QueueTapped,
        is SessionFeature.Action.DeferredSendReady, SessionFeature.Action.SharedSendRequested -> {
            // The session reducer has already run: an accepted send cleared the draft and is
            // awaiting its reply. Recents lists roots.
            val (s, sessionID) = state.notingScreenSendIfAccepted(state.sessionDetail, action, now)
            if (sessionID != null && action !is SessionFeature.Action.Browser) {
                s.sessions.firstOrNull { it.id == sessionID }?.let { session ->
                    dependency(ShareInboxClient).donateSuggestion(s.server.persistenceID, sessionID, session.title)
                }
            }
            return if (sessionID == null) Reduced(s) else askingToNotify(Reduced(s))
        }

        is SessionFeature.Action.ViewAcknowledged -> return Reduced(state.notingViewAcknowledged(action.sessionID, action.idle))

        is SessionFeature.Action.MissingFolderMoved -> return sessionMoved(state, action.sessionID, action.directory)

        is SessionFeature.Action.FamilyPicked -> {
            var s = state
            val detail = s.sessionDetail
            val snapshot = s.sessionSnapshots[action.sessionID]
            if (detail != null && detail.session?.id == action.sessionID && snapshot != null &&
                snapshot.session.directory == detail.session?.directory
            ) {
                // What the reader saw there last time, as reopening it would.
                val restored = snapshot.restoreSessionData(detail).noteOpening(seen = snapshot.seenItemIDs, unread = snapshot.hasUnseenItems)
                s = s.copy(sessionDetail = restored.reconcileInvariants())
            }
            if (s.sessionDetail?.readsOnView == true) {
                s.sessionDetail?.familySessions?.firstOrNull { it.id == action.sessionID }?.let { s = s.markingReadLocally(it) }
            }
            return Reduced(s)
        }

        is SessionFeature.Action.FamilyResponse ->
            return Reduced(if (action.result.isSuccess) state.syncingBusyAncestryFromFamily() else state)

        is SessionFeature.Action.FamilySessionDeleted -> return Reduced(state.syncingBusyAncestryFromFamily(action.sessionID))

        SessionFeature.Action.Task -> {
            val detail = state.sessionDetail ?: return Reduced(state)
            val sessionID = detail.session?.id
            if (detail.initialTranscriptRequestIsExternal || sessionID == null) return Reduced(state)
            return cancelBackgroundTranscriptReads(state, setOf(sessionID))
        }

        is SessionFeature.Action.RefreshRequested -> {
            if (action.reason !in foregroundRefreshReasons) return Reduced(state)
            return cancelBackgroundTranscriptReads(state, setOfNotNull(state.sessionDetail?.session?.id))
        }

        is SessionFeature.Action.VisibilityChanged -> {
            if (action.isVisible) {
                val detail = state.sessionDetail
                val listed = state.sessions.firstOrNull { it.id == detail?.session?.id }
                if (detail == null || !detail.readsOnView || listed == null) return Reduced(state)
                return Reduced(state.markingReadLocally(listed))
            }
            if (state.selectedTranscriptFetch == null) return Reduced(state)
            val s = state.copy(selectedTranscriptFetch = null)
                .updatingDetail { it.copy(initialTranscriptRequestIsExternal = false, isLoading = false) }
            return Reduced(s, Effect.cancel(HomeFeature.CancelID.SelectedTranscript))
        }

        is SessionFeature.Action.AcceptedTranscriptUpdated -> {
            val s = state.learningFirstPrompt(state.sessionDetail?.session?.takeIf { it.id == action.sessionID })
                .publishingTranscript(action.sessionID, action.items).persistingTranscriptCache(action.sessionID)
                .syncingSeenItemsFromOpenDetail(action.sessionID)
            return Reduced(s, prefetchTranscripts(s))
        }

        is SessionFeature.Action.NewMessagesPassed, is SessionFeature.Action.NewMessagesFit -> {
            val sessionID = state.sessionDetail?.session?.id ?: return Reduced(state)
            return Reduced(state.syncingSeenItemsFromOpenDetail(sessionID))
        }

        is SessionFeature.Action.ModelApplied -> return Reduced(state.notingModel(action.model, action.sessionID))

        is SessionFeature.Action.SessionSheet -> {
            val compacted = (action.action as? SessionSheetFeature.Action.Delegate)?.delegate as? SessionSheetFeature.Delegate.Compacted
            val model = compacted?.model ?: return Reduced(state)
            val sessionID = state.sessionDetail?.sessionSheet?.sessionID ?: return Reduced(state)
            return Reduced(state.notingModel(model, sessionID))
        }

        is SessionFeature.Action.SessionCreated -> {
            // The screen's copy knows the first prompt it was created with.
            val session = state.sessionDetail?.session?.takeIf { it.id == action.session.id } ?: action.session
            // The event stream may have listed it already.
            val s = state.copy(sessions = listOf(session) + state.sessions.filterNot { it.id == session.id })
                .updatingSessionReadDates { it + (state.sessionKey(session.id) to session.updatedAt) }
                .updatingLastViewedSessionIDs { it + (state.server.scopeKey to session.id) }
            return if (session.parentID != null || s.sessionDetail?.session?.id != session.id ||
                s.sessionDetail?.isAwaitingReply != true
            ) Reduced(s) else askingToNotify(Reduced(s))
        }

        is SessionFeature.Action.Delegate -> return reduceSessionDelegate(state, action.delegate)

        else -> return Reduced(state)
    }
}

private fun HomeFeature.reduceSessionDelegate(state: State, delegate: SessionFeature.Delegate): HomeReduced = when (delegate) {
    is SessionFeature.Delegate.ProjectCreated -> reduceProjects(state, ProjectAction.Created(delegate.scopeKey, delegate.project))
    is SessionFeature.Delegate.DeleteProjectRequested -> reduceProjects(state, ProjectAction.DeleteRequested(delegate.scopeKey, delegate.project))
    is SessionFeature.Delegate.OpenSession -> openSessionFromDelegate(state, delegate)
    is SessionFeature.Delegate.OpenSubagent -> {
        // A Catch Up card swaps its family in place: its swipe is the deck's, so nothing is pushed over it.
        if (state.catchUp != null) {
            Reduced(state, Effect.send(Action.detail(SessionFeature.Action.FamilyPicked(delegate.session.id))))
        } else if (state.topDetail?.session?.id == delegate.session.id) {
            Reduced(state)
        } else {
            cancelBackgroundTranscriptReads(state.pushingSubagent(delegate.session), setOf(delegate.session.id))
        }
    }
    is SessionFeature.Delegate.ResolveSessionLinks -> resolveSessionLinks(state, delegate.ids)
    is SessionFeature.Delegate.OpenSessionLink -> openSessionLink(state, delegate.id)
    is SessionFeature.Delegate.TogglePin -> Reduced(state, Effect.send(Action.TogglePin(delegate.sessionID)))
    is SessionFeature.Delegate.ToggleMute -> Reduced(state, Effect.send(Action.ToggleMute(delegate.sessionID)))
    is SessionFeature.Delegate.KeepDraft -> {
        val drafts = state.sharedDrafts
        drafts[delegate.target] = drafts.getOrDefault(delegate.target) { SharedComposerDraft() }.appending(delegate.draft)
        Reduced(state)
    }
    is SessionFeature.Delegate.ToggleRead -> {
        val session = state.sessions.firstOrNull { it.id == delegate.sessionID }
        if (session == null) Reduced(state)
        else Reduced(state, Effect.send(if (state.isUnread(session)) Action.MarkRead(delegate.sessionID) else Action.MarkUnread(delegate.sessionID)))
    }
    is SessionFeature.Delegate.DeleteSession -> {
        // The sheet already confirmed; the drawer's deletion path does the rest.
        val session = state.sessions.firstOrNull { it.id == delegate.sessionID }
        if (session == null) Reduced(state)
        else Reduced(state.copy(pendingDeletion = session, deletionError = null), Effect.send(Action.DeleteSessionConfirmed))
    }
    SessionFeature.Delegate.ReportProblem -> {
        val context = state.problemReportContext
        Reduced(state, Effect.send(Action.Traces(ProblemReportFeature.Action.ReportProblemTapped(context))))
    }
}

/** Sends pushed subagents' screens what Home sends the session's, to those [matching] picks: they stay live while covered. */
internal fun forwardToSubagents(
    state: State,
    action: SessionFeature.Action,
    matching: (SessionFeature.State) -> Boolean = { true },
): Effect<Action> = Effect.merge(
    state.subagentStack.filter(matching).map { Effect.send(Action.SubagentStack(it.navigationID, action)) },
)

internal fun forwardToSubagents(state: State, sessionID: String, action: SessionFeature.Action): Effect<Action> =
    forwardToSubagents(state, action) { it.session?.id == sessionID }

/** Sends [action] to the root session detail and every pushed screen matching [matching]. */
internal fun forwardToScreens(
    state: State,
    action: SessionFeature.Action,
    matching: (SessionFeature.State) -> Boolean = { true },
): Effect<Action> {
    val pushed = forwardToSubagents(state, action, matching)
    val detail = state.sessionDetail
    if (detail == null || !matching(detail)) return pushed
    return Effect.merge(Effect.send(Action.detail(action)), pushed)
}

internal fun forwardToSession(state: State, sessionID: String, action: SessionFeature.Action): Effect<Action> =
    forwardToScreens(state, action) { it.session?.id == sessionID }

/** `.send(.sessionDetail(.presented(action)))` while a session screen is open. */
internal fun sendToDetail(state: State, action: SessionFeature.Action): Effect<Action> =
    if (state.sessionDetail == null) Effect.none() else Effect.send(Action.detail(action))

/** Whether [sessionID] descends from a member of the screen's family by [parents] without being listed in it. */
internal fun joinsUnlisted(screen: SessionFeature.State, sessionID: String, parents: Map<String, String>): Boolean {
    val members = screen.familySessions.mapTo(HashSet()) { it.id }
    if (sessionID in members) return false
    var id = sessionID
    val seen = hashSetOf(id)
    while (true) {
        val parent = parents[id] ?: return false
        if (!seen.add(parent)) return false
        if (parent in members) return true
        id = parent
    }
}

/**
 * Whether [screen] cares about a family run-state change on [sessionID]: members of its family,
 * sessions descending from it by [parents], or unattributed sessions that may belong to any open
 * family until their ancestry resolves. Known roots and descendants of other families are skipped.
 */
internal fun shouldForwardFamilyRunState(
    screen: SessionFeature.State,
    sessionID: String,
    unattributed: Boolean,
    parents: Map<String, String>,
): Boolean {
    val session = screen.session ?: return false
    if (session.id == sessionID || screen.familyRootID == sessionID) return true
    if (screen.familySessions.any { it.id == sessionID }) return true
    if (joinsUnlisted(screen, sessionID, parents)) return true
    return unattributed
}

internal fun forwardToSubagentFamilies(state: State, member: String, action: SessionFeature.Action): Effect<Action> =
    forwardToSubagents(state, action) { screen -> screen.familySessions.any { it.id == member } }

/**
 * A content batch for the screens showing [sessionID], and a step's end for the call's reply watch.
 */
internal fun forwardContentBatch(state: State, sessionID: String, events: List<LiNEBREAKLiveContentEvent>): Effect<Action> =
    forwardToSession(state, sessionID, SessionFeature.Action.ContentBatch(sessionID, events))

private fun HomeFeature.openSessionFromDelegate(state: State, delegate: SessionFeature.Delegate.OpenSession): HomeReduced {
    val session = delegate.session
    var s = state.copy(settings = null, pendingDeletion = null).clearingSessionCovers()
    val index = s.sessions.indexOfFirst { it.id == session.id }
    if (index >= 0) {
        // The event stream may have listed it before its model was set.
        val model = session.model
        if (model != null) s = s.updatingSession(session.id) { it.copy(model = model) }
    } else {
        s = s.copy(sessions = listOf(session) + s.sessions)
    }
    s = s.copy(drawerCloseRequests = s.drawerCloseRequests + 1)
    return Reduced(s, Effect.send(Action.SessionTapped(session.id)))
}
