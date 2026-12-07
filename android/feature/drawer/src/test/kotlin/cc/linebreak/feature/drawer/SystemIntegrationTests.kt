package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.isDraft
import cc.linebreak.feature.session.withDraft
import cc.linebreak.feature.system.SessionDirectory
import cc.linebreak.feature.system.SystemAction
import cc.linebreak.feature.system.SystemIntegrationClient
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.friendlyName
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.model.LiNEBREAKSession
import java.time.Instant
import java.util.Collections
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SystemIntegrationTests {
    @get:Rule val isolation = TestIsolationRule()

    private companion object {
        val server = LiNEBREAKServer(url = "https://saved.example", username = "kit", password = "test")
        val serverKey = SessionDirectory.serverKey(server.persistenceID)
        val project = LiNEBREAKProject(id = "prj_app", name = "app", directory = "/work/app")
        val docs = LiNEBREAKProject(id = "prj_docs", name = "docs", directory = "/work/docs")
        val older = LiNEBREAKSession(id = "ses_older", serverTitle = "Older work", projectID = "prj_docs", directory = "/work/docs", updatedAt = Instant.ofEpochSecond(100))
        val newer = LiNEBREAKSession(id = "ses_newer", serverTitle = "Fix login", projectID = "prj_app", directory = "/work/app", updatedAt = Instant.ofEpochSecond(300))
        val loose = LiNEBREAKSession(id = "ses_loose", serverTitle = "Scratch", projectID = "global", directory = "/", updatedAt = Instant.ofEpochSecond(200))

        fun snapshot(projects: List<LiNEBREAKProject>, sessions: List<LiNEBREAKSession>) =
            LiNEBREAKHomeSnapshot(projects = projects, sessions = sessions, activeSessionIDs = emptySet())
    }

    private fun opened(destination: SystemAction.Destination) = HomeFeature.Action.SystemActionOpened(destination)

    @Test
    fun homeBuildsItsEntryFromTheListPinsAndLastViewed() {
        val child = LiNEBREAKSession(
            id = "ses_child", serverTitle = "Subagent", projectID = "prj_app", directory = "/work/app",
            updatedAt = Instant.ofEpochSecond(400), parentID = "ses_newer",
        )
        var state = HomeFeature.State(server, snapshot(listOf(project, docs), listOf(older, newer, loose, child)))
        state = state.copy(
            pinnedSessionKeys = listOf(state.sessionKey("ses_older"), "elsewhere|ses_newer"),
            lastViewedSessionIDs = mapOf(server.persistenceID to "ses_loose"),
        )

        val entry = state.systemPublication.systemDirectoryEntry
        assertEquals(serverKey, entry.key)
        // The server's name, as the drawer shows it: never an address.
        assertEquals("Saved", entry.name)
        val unnamed = HomeFeature.State(
            LiNEBREAKServer(url = "http://192.168.1.20:4096", username = "kit", password = "test", name = null),
            snapshot(emptyList(), emptyList()),
        )
        assertEquals("Server 20", unnamed.systemPublication.systemDirectoryEntry.name)
        assertEquals(listOf("ses_newer", "ses_loose", "ses_older"), entry.sessions.map { it.id })
        assertEquals(listOf("app", null, "docs"), entry.sessions.map { it.projectName })
        assertEquals(listOf("ses_older"), entry.pinnedIDs)
        assertEquals("ses_loose", entry.lastViewedSessionID)
        assertEquals(listOf("prj_app", "prj_docs"), entry.projects.map { it.id })
    }

    @Test
    fun entryNeverCarriesMessageText() {
        var state = HomeFeature.State(server, snapshot(listOf(project), listOf(newer)))
        state = state.copy(transcriptCache = state.transcriptCache + (newer.id to emptyList()))
        val json = Json.encodeToString(SessionDirectory.Server.serializer(), state.systemPublication.systemDirectoryEntry)
        assertFalse(json.contains(server.password))
        assertFalse(json.contains(server.url))
        val keys = Json.parseToJsonElement(json).jsonObject.keys
        assertTrue(keys.toString(), setOf("key", "name", "lastViewedSessionID", "pinnedIDs", "sessions", "projects").containsAll(keys))
    }

    @Test
    fun aRunOnTheNewestSessionChangesNoEntryOrShareTargets() {
        val oldest = LiNEBREAKSession(id = "ses_c", serverTitle = "ses_c", projectID = "prj_app", directory = "/work/app", updatedAt = Instant.ofEpochSecond(50))
        var state = HomeFeature.State(server, snapshot(listOf(project, docs), listOf(newer, older, oldest)))
        val entry = state.systemPublication.systemDirectoryEntry
        val targets = state.shareTargetsPublication.targets()
        // A `session.updated` during a run: the session's time moves on.
        fun touched(state: HomeFeature.State, id: String, seconds: Long) =
            state.copy(sessions = state.sessions.map { if (it.id == id) it.copy(updatedAt = Instant.ofEpochSecond(seconds)) else it })
        for (tick in 1..20) {
            state = touched(state, "ses_newer", 300L + tick)
            assertEquals(entry, state.systemPublication.systemDirectoryEntry)
            assertEquals(targets, state.shareTargetsPublication.targets())
        }
        // Moving another session up the list changes both.
        val moved = touched(state, "ses_c", 1_000)
        assertEquals(listOf("ses_c", "ses_newer", "ses_older"), moved.systemPublication.systemDirectoryEntry.sessions.map { it.id })
        assertEquals(listOf("ses_c", "ses_newer", "ses_older"), moved.shareTargetsPublication.targets().recents.map { it.id })
    }

    // endregion

    // region SystemRoutingTests

    private val context = HomeTestContext()

    private fun home(lastViewed: String? = null): HomeFeature.State {
        val state = HomeFeature.State(server, snapshot(listOf(project, docs), listOf(older, newer)))
        return state
            .copy(lastViewedSessionIDs = if (lastViewed == null) emptyMap() else mapOf(server.persistenceID to lastViewed))
            .openingDraft()
    }

    private fun homeStore(
        scope: kotlinx.coroutines.CoroutineScope,
        initialState: () -> HomeFeature.State,
        dependencies: cc.linebreak.core.dependencies.DependencyValues.Builder.() -> Unit = {},
    ): TestStore<HomeFeature.State, HomeFeature.Action> = context.store(scope, initialState, dependencies)

    @Test
    fun openingASessionTapsItLikeTheDrawer() = runTest {
        val store = homeStore(backgroundScope, { home() }) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(getSession = { _, _ -> older }, transcript = hangingTranscript)
        }
        store.exhaustive = false
        store.send(opened(SystemAction.Destination.Session("ses_older")))
        store.receive(HomeFeature.Action.SessionTapped("ses_older"))
        store.receive(HomeFeature.Action.SessionNavigationReady("ses_older"))
        assertEquals("ses_older", store.state.sessionDetail?.session?.id)
    }

    @Test
    fun lastViewedOpensTheRememberedSessionElseTheNewest() = runTest {
        val remembered = homeStore(backgroundScope, { home(lastViewed = "ses_older") }) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(getSession = { _, _ -> older }, transcript = hangingTranscript)
        }
        remembered.exhaustive = false
        remembered.send(opened(SystemAction.Destination.LastViewed))
        remembered.receive(HomeFeature.Action.SessionTapped("ses_older"))

        val fresh = homeStore(backgroundScope, { home() }) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(getSession = { _, _ -> newer }, transcript = hangingTranscript)
        }
        fresh.exhaustive = false
        fresh.send(opened(SystemAction.Destination.LastViewed))
        fresh.receive(HomeFeature.Action.SessionTapped("ses_newer"))
    }

    @Test
    fun aDraftStartsInTheNamedProject() = runTest {
        val store = homeStore(this, {
            home().copy(sessionDetail = SessionFeature.State.session(server = server, session = newer, cachedItems = emptyList()))
                .showingSettings()
        })
        assertTrue(store.state.isSettingsShown)
        store.exhaustive = false
        store.send(opened(SystemAction.Destination.Draft(projectID = "prj_docs")))
        assertEquals(true, store.state.sessionDetail?.isDraft)
        assertEquals(docs, store.state.sessionDetail?.draftProject)
        assertFalse(store.state.isSettingsShown)
    }

    @Test
    fun anOpenDraftKeepsItsText() = runTest {
        val store = homeStore(this, { home().updatingDetail { it.withDraft("Half typed") } })
        store.exhaustive = false
        store.send(opened(SystemAction.Destination.Draft(projectID = null)))
        assertEquals("Half typed", store.state.sessionDetail?.draft)
    }

    @Test
    fun anUnlistedSessionIsIgnoredByHome() = runTest {
        val store = homeStore(this, { home() })
        store.send(opened(SystemAction.Destination.Session("ses_unknown")))
        store.finish()
    }

    // endregion

    // region SystemColdLaunchTests

    private val launchSnapshot = snapshot(listOf(project, docs), listOf(older, newer))

    private fun unloadedHome() = HomeFeature.State(server, snapshot(emptyList(), emptyList()), loaded = false)

    @Test
    fun nothingIsPublishedUntilTheFirstSnapshot() = runTest {
        val published = Collections.synchronizedList(mutableListOf<SessionDirectory.Server>())
        val store = homeStore(backgroundScope, { unloadedHome() }) {
            this[SystemIntegrationClient] = SystemIntegrationClient(
                actions = { kotlinx.coroutines.flow.emptyFlow() },
                publish = { entry -> published += entry },
                removeServer = {},
            )
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(homeAttention = { _, _, _ -> emptySet() }, transcript = { _, _, _ -> emptyList() })
            this[Clock] = TestClock()
        }
        store.exhaustive = false
        store.send(HomeFeature.Action.SystemPublishRequested)
        assertTrue(published.isEmpty())
        store.send(HomeFeature.Action.SnapshotRefreshed(launchSnapshot))
        assertEquals(listOf("ses_newer", "ses_older"), published.lastOrNull()?.sessions?.map { it.id })
    }

    @Test
    fun anUnloadedListKeepsTheRememberedSession() {
        val state = unloadedHome()
            .copy(lastViewedSessionIDs = mapOf(server.persistenceID to "ses_older"))
            .restoringInitialSession()
        assertEquals("ses_older", state.lastViewedSessionIDs[server.persistenceID])
        assertEquals(true, state.sessionDetail?.isDraft)
    }

    @Test
    fun aDraftForAMissingProjectAsksForOne() = runTest {
        val store = homeStore(this, {
            HomeFeature.State(server, launchSnapshot)
                .copy(sessionDetail = SessionFeature.State.session(server = server, session = newer, cachedItems = emptyList()))
        })
        store.exhaustive = false
        store.send(opened(SystemAction.Destination.Draft(projectID = "prj_gone")))
        assertEquals(true, store.state.sessionDetail?.isDraft)
        assertNull(store.state.sessionDetail?.draftProject)
    }

    // endregion

    // region SystemVoiceAvailabilityTests

    @Test
    fun renamingTheServerInPlaceRepublishesItsName() = runTest {
        // AppFeature persists the name; Home names its own server so the directory's watcher
        // sees the change. Kept to Home, so the test doesn't write the saved servers other tests read.
        val published = Collections.synchronizedList(mutableListOf<String>())
        val store = homeStore(this, { HomeFeature.State(server, snapshot(listOf(project), listOf(newer))) }) {
            this[SystemIntegrationClient] = SystemIntegrationClient(
                actions = { kotlinx.coroutines.flow.emptyFlow() },
                publish = { entry -> published += entry.name },
                removeServer = {},
            )
        }
        val renamed = server.copy(name = "Work Mac")
        store.send(HomeFeature.Action.Delegate(HomeFeature.DelegateAction.ServerRenamed(server, "  Work Mac "))) {
            it.withServer(renamed)
        }
        assertEquals(listOf("Work Mac"), published.toList())
        store.send(HomeFeature.Action.Delegate(HomeFeature.DelegateAction.ServerRenamed(renamed, ""))) {
            it.withServer(server)
        }
        assertEquals(listOf("Work Mac", server.friendlyName), published.toList())
        store.finish()
    }

    // endregion

}
