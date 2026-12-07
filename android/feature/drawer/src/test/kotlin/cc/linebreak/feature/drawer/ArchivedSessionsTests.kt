package cc.linebreak.feature.drawer

import cc.linebreak.feature.transcript.SessionSeenWatermark
import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.ImmediateClock
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.Gate
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.LockIsolated
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.append
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.date
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.homeTest
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.increment
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.receiveBounded
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.snapshot
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class ArchivedSessionsTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "http://localhost:9", username = "", password = "")

    private fun session(id: String, updated: Long, unread: Boolean = false, archived: Long? = null) = LiNEBREAKSession(
        id = id,
        serverTitle = id,
        projectID = "p",
        directory = "/project",
        updatedAt = date(updated),
        idleMilliseconds = 2_000,
        viewedMilliseconds = if (unread) 1_000 else 2_000,
        archivedMilliseconds = archived,
    )

    /** They come from Markdown. */
    private fun reply(text: String) = LiNEBREAKTranscriptItem.AssistantMarkdown(id = "reply", text = "```\nx\n```\n\n$text")

    private fun state(): HomeFeature.State {
        val sessions = listOf(
            session("read_old", updated = 100),
            session("unread_new", updated = 400, unread = true),
            session("waiting", updated = 50),
            session("working", updated = 300),
            session("newest_read", updated = 500),
            session("archived", updated = 600, unread = true, archived = 1_789_440_124_000),
            session("unread_old", updated = 200, unread = true),
        )
        val state = HomeFeature.State(
            server,
            snapshot(
                sessions,
                active = setOf("working"),
                projects = listOf(LiNEBREAKProject(id = "p", name = "linebreak", directory = "/project")),
            ),
        )
        val cache = sessions.associate { it.id to emptyList<LiNEBREAKTranscriptItem>() } +
            ("newest_read" to listOf(LiNEBREAKTranscriptItem.UserText(id = "ask", text = "Fix it"), reply("Fixed the   login\nflow.")))
        return state.copy(attentionSessionIDs = setOf("waiting"), transcriptCache = cache)
    }

    private fun key(id: String) = "${server.persistenceID}|$id"

    private val offline: LiNEBREAKClient.() -> LiNEBREAKClient = {
        copy(viewSession = { _, _, _ -> throw LiNEBREAKClientError("Offline") })
    }

    private suspend fun TestStore<HomeFeature.State, HomeFeature.Action>.receiveArchiveResponse(update: ((HomeFeature.State) -> HomeFeature.State)? = null) =
        receiveBounded(
            { ((it as? Action.ArchivedSessions)?.action) is ArchivedSessionsFeature.Action.ArchiveResponse },
            "archivedSessions.archiveResponse",
            update = update,
        )

    private fun HomeFeature.State.withSession(id: String, change: (LiNEBREAKSession) -> LiNEBREAKSession) =
        copy(sessions = sessions.map { if (it.id == id) change(it) else it })

    /** The session as a confirmed archive lists it first under Archived. */
    private fun HomeFeature.State.archivedEntry(id: String) = sessions.first { it.id == id }.copy(archivedMilliseconds = 1_000_000)

    @Test
    fun archiveHidesTheSessionAndPatchesTheServer() = homeTest { h ->
        val archived = LockIsolated<List<String>>(emptyList())
        val store = h.store(h.state { state() }) {
            this[DateClient] = DateClient.constant(date(1_000))
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.offline().copy(archiveSession = { _, id -> archived.append(id) })
        }
        assertTrue(store.state.drawerSessions.recents.map { it.id }.contains("newest_read"))
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchiveTapped(sessionID = "newest_read", title = "newest_read"))) {
            it.copy(archiveStatus = it.archiveStatus.copy(archivedIDs = setOf("newest_read")))
        }
        assertFalse(store.state.drawerSessions.recents.map { it.id }.contains("newest_read"))
        // The regular list's rows leave at once too (Archive in selection mode).
        assertFalse(store.state.drawerSessions.recents.map { it.id }.contains("newest_read"))
        store.receiveArchiveResponse {
            it.withSession("newest_read") { s -> s.copy(archivedMilliseconds = 1_000_000) }.copy(
                archiveStatus = it.archiveStatus.copy(archivedIDs = emptySet(), archived = listOf(it.archivedEntry("newest_read"))),
                locallyViewedMilliseconds = it.locallyViewedMilliseconds + ("newest_read" to 2_000L),
                sessionReadDates = it.sessionReadDates + (key("newest_read") to date(500)),
            ).settingSeenWatermark(SessionSeenWatermark(itemID = "reply", viewedMilliseconds = 2_000), "newest_read")
        }
        assertEquals(listOf("newest_read"), archived.value)
        assertFalse(store.state.drawerSessions.recents.any { it.id == "newest_read" })
        store.finish()
    }

    @Test
    fun archivingAnUnreadSessionTakesItOutOfCatchUp() = homeTest { h ->
        val gate = Gate()
        val store = h.store(h.state { state() }) {
            this[DateClient] = DateClient.constant(date(1_000))
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.offline().copy(archiveSession = { _, _ -> gate.await() })
        }
        assertEquals(listOf("waiting", "unread_new", "unread_old"), store.state.catchUpSessions.map { it.id })
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchiveTapped(sessionID = "unread_new", title = "unread_new"))) {
            it.copy(archiveStatus = it.archiveStatus.copy(archivedIDs = setOf("unread_new")))
        }
        // Gone from Catch Up while the request is in flight…
        assertEquals(listOf("waiting", "unread_old"), store.state.catchUpSessions.map { it.id })
        gate.yield()
        store.receiveArchiveResponse {
            it.withSession("unread_new") { s -> s.copy(archivedMilliseconds = 1_000_000, viewedMilliseconds = 2_000) }.copy(
                archiveStatus = it.archiveStatus.copy(archivedIDs = emptySet(), archived = listOf(it.archivedEntry("unread_new"))),
                locallyViewedMilliseconds = it.locallyViewedMilliseconds + ("unread_new" to 2_000L),
                sessionReadDates = it.sessionReadDates + (key("unread_new") to date(400)),
            ).settingSeenWatermark(SessionSeenWatermark(itemID = null, viewedMilliseconds = 2_000), "unread_new")
        }
        // …and after: read, so nothing counts it or reopens it.
        assertEquals(listOf("waiting", "unread_old"), store.state.catchUpSessions.map { it.id })
        assertFalse(store.state.isUnread(store.state.sessions.first { it.id == "unread_new" }))
        store.finish()
    }

    @Test
    fun theServersSnapshotDecidesOnceTheArchiveLands() = homeTest { h ->
        val store = h.store(h.state { state() }) {
            this[DateClient] = DateClient.constant(date(1_000))
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.offline().copy(
                archiveSession = { _, _ -> },
                homeAttention = { _, _, _ -> emptySet() },
                transcript = { _, _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchiveTapped(sessionID = "read_old", title = "read_old")))
        store.receiveArchiveResponse()
        assertTrue(store.state.archiveStatus.archivedIDs.isEmpty())
        assertFalse(store.state.drawerSessions.recents.map { it.id }.contains("read_old"))

        // The server reports it archived: still hidden, with nothing kept locally.
        val sessions = store.state.sessions.map { if (it.id == "read_old") it.copy(archivedMilliseconds = 1_789_440_124_000) else it }
        store.send(Action.SnapshotRefreshed(LiNEBREAKHomeSnapshot(projects = store.state.projects, sessions = sessions, activeSessionIDs = setOf("working"))))
        assertFalse(store.state.drawerSessions.recents.map { it.id }.contains("read_old"))

        // Restored on desktop: the next snapshot brings it back.
        val restored = sessions.map { if (it.id == "read_old") it.copy(archivedMilliseconds = null) else it }
        store.send(Action.SnapshotRefreshed(LiNEBREAKHomeSnapshot(projects = store.state.projects, sessions = restored, activeSessionIDs = setOf("working"))))
        assertTrue(store.state.drawerSessions.recents.map { it.id }.contains("read_old"))
        assertTrue(store.state.archiveStatus.archivedIDs.isEmpty())
        h.skipInFlightEffects()
    }

    @Test
    fun aSnapshotMidArchiveDoesNotBringItBack() = homeTest { h ->
        val gate = Gate()
        val store = h.store(h.state { state() }) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                archiveSession = { _, _ -> gate.await() },
                homeAttention = { _, _, _ -> emptySet() },
                transcript = { _, _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchiveTapped(sessionID = "read_old", title = "read_old")))
        store.send(Action.SnapshotRefreshed(LiNEBREAKHomeSnapshot(projects = store.state.projects, sessions = store.state.sessions, activeSessionIDs = setOf("working"))))
        assertFalse(store.state.drawerSessions.recents.map { it.id }.contains("read_old"))
        h.skipInFlightEffects()
    }

    @Test
    fun aFailedArchiveBringsTheSessionBackWithAnError() = homeTest { h ->
        val clock = TestClock()
        val store = h.store(h.state { state() }) {
            this[Clock] = clock
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(archiveSession = { _, _ -> throw LiNEBREAKClientError("Offline") })
        }
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchiveTapped(sessionID = "working", title = "Working title"))) {
            it.copy(archiveStatus = it.archiveStatus.copy(archivedIDs = setOf("working")))
        }
        store.receiveArchiveResponse {
            it.copy(archiveStatus = it.archiveStatus.copy(archivedIDs = emptySet(), archiveError = DrawerFailure(DrawerFailure.Action.archive, "Working title", "Offline")))
        }
        assertTrue(store.state.drawerSessions.recents.any { it.id == "working" })
        clock.advance(5.seconds)
        store.receiveBounded(
            { ((it as? Action.ArchivedSessions)?.action) == ArchivedSessionsFeature.Action.ArchiveErrorCleared },
            "archivedSessions.archiveErrorCleared",
        ) { it.copy(archiveStatus = it.archiveStatus.copy(archiveError = null)) }
    }

    @Test
    fun archivesThatFailTogetherShareOneError() = homeTest { h ->
        val gate = Gate()
        val store = h.store(h.state { state() }) {
            this[Clock] = TestClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                archiveSession = { _, _ ->
                    gate.await()
                    throw LiNEBREAKClientError("Offline")
                },
            )
        }
        store.exhaustive = false
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchiveTapped(sessionID = "working", title = "Working title")))
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchiveTapped(sessionID = "read_old", title = "read_old")))
        gate.finish()
        store.receiveArchiveResponse()
        store.receiveArchiveResponse()
        assertEquals("Couldn’t archive 2 sessions", store.state.archiveStatus.archiveError?.title)
        store.skipInFlightEffects()
    }

    @Test
    fun aSecondSwipeWhileArchivingDoesNothing() = homeTest { h ->
        val clock = TestClock()
        val requests = LockIsolated(0)
        val store = h.store(h.state { state() }) {
            this[DateClient] = DateClient.constant(date(1_000))
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.offline().copy(
                archiveSession = { _, _ ->
                    requests.increment()
                    clock.sleep(1.seconds)
                },
            )
        }
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchiveTapped(sessionID = "read_old", title = "read_old"))) {
            it.copy(archiveStatus = it.archiveStatus.copy(archivedIDs = setOf("read_old")))
        }
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchiveTapped(sessionID = "read_old", title = "read_old")))
        clock.advance(1.seconds)
        store.receiveArchiveResponse {
            it.withSession("read_old") { s -> s.copy(archivedMilliseconds = 1_000_000) }.copy(
                archiveStatus = it.archiveStatus.copy(archivedIDs = emptySet(), archived = listOf(it.archivedEntry("read_old"))),
                locallyViewedMilliseconds = it.locallyViewedMilliseconds + ("read_old" to 2_000L),
                sessionReadDates = it.sessionReadDates + (key("read_old") to date(100)),
            ).settingSeenWatermark(SessionSeenWatermark(itemID = null, viewedMilliseconds = 2_000), "read_old")
        }
        assertEquals(1, requests.value)
        store.finish()
    }

    @Test
    fun theArchivedPageListsTheServersArchivedSessionsAndUnarchiveRestoresOne() = homeTest { h ->
        val clock = TestClock()
        val unarchived = LockIsolated<List<String>>(emptyList())
        val old = session("old_archive", updated = 50, archived = 1_789_440_000_000)
        // Restored on desktop since the list loaded: it's back in the session list, not under Archived.
        val restored = session("read_old", updated = 100, archived = 1_789_440_000_000)
        val store = h.store(h.state { state() }) {
            this[Clock] = clock
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.offline().copy(
                archivedSessions = { _, search, limit ->
                    assertEquals("", search)
                    assertEquals(50, limit)
                    listOf(old, restored)
                },
                unarchiveSession = { _, id -> unarchived.append(id) },
            )
        }
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchivedListRequested))
        store.receiveBounded(
            { ((it as? Action.ArchivedSessions)?.action) is ArchivedSessionsFeature.Action.ArchivedListResponse },
            "archivedSessions.archivedListResponse",
        ) { it.copy(archiveStatus = it.archiveStatus.copy(archived = listOf(old, restored))) }
        assertEquals(listOf("old_archive"), store.state.archivedSessionRows().map { it.id })

        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.UnarchiveTapped(sessionID = "old_archive", title = "old_archive"))) {
            it.copy(archiveStatus = it.archiveStatus.copy(unarchivingIDs = setOf("old_archive")))
        }
        assertTrue(store.state.archivedSessionRows().isEmpty())
        store.receiveBounded(
            { ((it as? Action.ArchivedSessions)?.action) is ArchivedSessionsFeature.Action.UnarchiveResponse },
            "archivedSessions.unarchiveResponse",
        ) { it.copy(archiveStatus = it.archiveStatus.copy(unarchivingIDs = emptySet(), archived = listOf(restored))) }
        assertEquals(listOf("old_archive"), unarchived.value)
        // The snapshot it refetches brings the session back to the list.
        h.skipInFlightEffects()
    }

    @Test
    fun searchingArchivedAsksTheServerAndListsItsMatches() = homeTest { h ->
        val clock = TestClock()
        val old = session("old_archive", updated = 50, archived = 1_789_440_000_000)
        val match = session("login_archive", updated = 40, archived = 1_789_440_000_000)
        val initial = h.state { state() }.let { it.copy(archiveStatus = it.archiveStatus.copy(archived = listOf(old))) }
        val store = h.store(initial) {
            this[Clock] = clock
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.offline().copy(
                archivedSessions = { _, search, _ ->
                    assertEquals("login", search)
                    listOf(match)
                },
            )
        }
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchivedSearchChanged("login "))) {
            it.copy(archiveStatus = it.archiveStatus.copy(archivedSearch = "login "))
        }
        clock.advance(HomeFeature.sessionSearchDebounce)
        store.receiveBounded(
            { ((it as? Action.ArchivedSessions)?.action) is ArchivedSessionsFeature.Action.ArchivedSearchResponse },
            "archivedSessions.archivedSearchResponse",
        ) { it.copy(archiveStatus = it.archiveStatus.copy(archivedMatches = listOf(match))) }
        assertEquals(listOf("login_archive"), store.state.archivedSessionRows().map { it.id })

        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.ArchivedSearchChanged(""))) {
            it.copy(archiveStatus = it.archiveStatus.copy(archivedSearch = "", archivedMatches = null))
        }
        assertEquals(listOf("old_archive"), store.state.archivedSessionRows().map { it.id })
    }

    @Test
    fun aFailedUnarchiveKeepsTheSessionArchivedWithAnError() = homeTest { h ->
        val clock = TestClock()
        val old = session("old_archive", updated = 50, archived = 1_789_440_000_000)
        val initial = h.state { state() }.let { it.copy(archiveStatus = it.archiveStatus.copy(archived = listOf(old))) }
        val store = h.store(initial) {
            this[Clock] = clock
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(unarchiveSession = { _, _ -> throw LiNEBREAKClientError("Offline") })
        }
        store.send(Action.ArchivedSessions(ArchivedSessionsFeature.Action.UnarchiveTapped(sessionID = "old_archive", title = "Old title"))) {
            it.copy(archiveStatus = it.archiveStatus.copy(unarchivingIDs = setOf("old_archive")))
        }
        store.receiveBounded(
            { ((it as? Action.ArchivedSessions)?.action) is ArchivedSessionsFeature.Action.UnarchiveResponse },
            "archivedSessions.unarchiveResponse",
        ) { it.copy(archiveStatus = it.archiveStatus.copy(unarchivingIDs = emptySet(), archiveError = DrawerFailure(DrawerFailure.Action.unarchive, "Old title", "Offline"))) }
        assertEquals(listOf("old_archive"), store.state.archivedSessionRows().map { it.id })
        clock.advance(5.seconds)
        store.receiveBounded(
            { ((it as? Action.ArchivedSessions)?.action) == ArchivedSessionsFeature.Action.ArchiveErrorCleared },
            "archivedSessions.archiveErrorCleared",
        ) { it.copy(archiveStatus = it.archiveStatus.copy(archiveError = null)) }
    }

    @Test
    fun ageIsShort() {
        val now = date(1_000_000)
        assertEquals("now", ArchivedSessionsRow.age(now.minusSeconds(20), now))
        assertEquals("5m", ArchivedSessionsRow.age(now.minusSeconds(300), now))
        assertEquals("3h", ArchivedSessionsRow.age(now.minusSeconds(3L * 3_600), now))
        assertEquals("2d", ArchivedSessionsRow.age(now.minusSeconds(2L * 86_400), now))
    }
}
