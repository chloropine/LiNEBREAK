package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.ImmediateClock
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.core.testing.eventually
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.Harness
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.detail
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.homeTest
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.session
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.snapshot
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.from
import cc.linebreak.feature.session.missingFolderMoveTarget
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.LiNEBREAKServerEvent
import cc.linebreak.server.model.LiNEBREAKModelCatalog
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKSessionFamily
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.util.UUID

/**
 * A session whose folder is gone moves to its project's folder (Move to, or the server's
 * `session.moved`): every screen knows the project to offer, and every copy Home holds follows the
 * move.
 */
class HomeFeatureTestsMovedSessions {
    @get:Rule val isolation = TestIsolationRule()

    private val testServer = LiNEBREAKServer(url = "http://127.0.0.1:9", username = "linebreak", password = "pw")
    private val repo = LiNEBREAKProject(id = "proj_1", name = "repo", directory = "/work/repo")

    private fun worktreeSession(id: String = "ses_1", parentID: String? = null): LiNEBREAKSession =
        session(id, title = "Fix login bug", projectID = "proj_1", directory = "/work/linked", parentID = parentID)

    private fun Harness.quietStore(
        state: HomeFeature.State,
        dependencies: DependencyValues.Builder.() -> Unit = {},
    ): TestStore<HomeFeature.State, Action> {
        val store = store(state) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                transcript = { _, _, _ -> awaitCancellation() },
                getSession = { _, _ -> awaitCancellation() },
                familyPendingRequests = { _, _, _ -> LiNEBREAKPendingRequests(permissions = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
                sessionFamily = { _, root -> LiNEBREAKSessionFamily(listOf(root), emptySet()) },
                runningShells = { _, _ -> emptyList() },
                modelCatalog = { _, _ -> LiNEBREAKModelCatalog(models = emptyList(), defaultModel = null) },
                homeAttention = { _, _, _ -> emptySet() },
            )
            dependencies()
        }
        store.exhaustive = false
        return store
    }

    /**
     * Opened from the drawer or pushed as a subagent, a session in a removed worktree offers its
     * project's folder and follows later project updates.
     */
    @Test
    fun projectsReachEveryOpenScreen() = homeTest { h ->
        val session = worktreeSession()
        val child = worktreeSession(id = "ses_child", parentID = session.id)
        val store = h.quietStore(h.state { HomeFeature.State(testServer, snapshot(listOf(session), projects = listOf(repo))) })

        store.send(Action.SessionTapped(session.id))
        store.receive(Action.SessionNavigationReady(session.id))
        store.send(detail(SessionFeature.Action.Delegate(SessionFeature.Delegate.OpenSubagent(child))))
        assertEquals(repo, store.state.sessionDetail?.missingFolderMoveTarget)
        assertEquals(repo, store.state.subagentStack.lastOrNull()?.missingFolderMoveTarget)

        val other = LiNEBREAKProject(id = "proj_2", name = "other", directory = "/work/other")
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.ProjectUpdated(other)))
        assertEquals(listOf(other, repo), store.state.sessionDetail?.projects)
        assertEquals(listOf(other, repo), store.state.subagentStack.lastOrNull()?.projects)

        store.send(Action.SnapshotRefreshed(snapshot(listOf(session), projects = listOf(other))))
        assertEquals(listOf(other), store.state.sessionDetail?.projects)
        assertEquals(listOf(other), store.state.subagentStack.lastOrNull()?.projects)
        assertNull(store.state.sessionDetail?.missingFolderMoveTarget)
        h.skipInFlightEffects()
    }

    /**
     * The server moved a session: Home's list, its saved screens, and the open screen all follow,
     * and the open screen reads its messages again.
     */
    @Test
    fun aMovedSessionFollowsEverywhereHomeHoldsIt() = homeTest { h ->
        val session = worktreeSession()
        val other = worktreeSession(id = "ses_2")
        val state = h.state {
            val home = HomeFeature.State(testServer, snapshot(listOf(session, other), projects = listOf(repo)))
            val saved = home.copy(
                sessionSnapshots = mapOf(other.id to requireNotNull(SessionFeature.SwitchSnapshot.from(SessionFeature.State.session(server = testServer, session = other, cachedItems = emptyList())))),
            )
            val (made, detail) = saved.makeDetail(session, cachedItems = emptyList())
            made.copy(sessionDetail = detail)
        }
        val store = h.quietStore(state)

        // Another session: only Home's copies change.
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.SessionMoved(sessionID = other.id, directory = "/work/repo")))
        assertEquals(listOf("/work/linked", "/work/repo"), store.state.sessions.map { it.directory })
        assertEquals("/work/repo", store.state.sessionSnapshots[other.id]?.session?.directory)
        assertEquals(listOf("/work/repo"), store.state.sessionSnapshots[other.id]?.family?.map { it.directory })
        assertEquals("/work/linked", store.state.sessionDetail?.session?.directory)

        // The open session: its screen follows and reads again.
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.SessionMoved(sessionID = session.id, directory = "/work/repo")))
        store.receive(detail(SessionFeature.Action.SessionMoved(sessionID = session.id, directory = "/work/repo")))
        store.receive(detail(SessionFeature.Action.MessageInvalidated(sessionID = session.id)))
        assertEquals(listOf("/work/repo", "/work/repo"), store.state.sessions.map { it.directory })
        assertEquals("/work/repo", store.state.sessionDetail?.session?.directory)
        assertEquals(listOf("/work/repo"), store.state.sessionDetail?.familySessions?.map { it.directory })
        assertNull(store.state.sessionDetail?.missingFolderMoveTarget)
        h.skipInFlightEffects()
    }

    /**
     * A call on a session that moves stays on it, now in its new folder: no "Moved to" note, no
     * retarget. Opening another session is a move.
     */
}
