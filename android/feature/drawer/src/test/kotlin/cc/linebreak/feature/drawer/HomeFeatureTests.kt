package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.ImmediateClock
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.Gate
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.LockIsolated
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.append
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.date
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.detail
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.distantPast
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.homeTest
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.increment
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.receive
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.receiveDetail
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.session
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.snapshot
import cc.linebreak.feature.drawer.notices.DeliveredNotificationsClient
import cc.linebreak.feature.session.RefreshReason
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.SessionTimers
import cc.linebreak.feature.session.isDraft
import cc.linebreak.feature.settings.HomeSettingsFeature
import cc.linebreak.feature.settings.SettingsFeature
import cc.linebreak.feature.settings.SettingsPage
import cc.linebreak.feature.system.notifications.NotificationPermission
import cc.linebreak.feature.system.notifications.NotificationPermissionClient
import cc.linebreak.feature.system.notifications.PushSetting
import cc.linebreak.feature.system.notifications.SessionNotificationsClient
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.LiNEBREAKServerEvent
import cc.linebreak.server.ServerSharedKeys
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKPendingInput
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import cc.linebreak.server.model.SessionActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.core.testing.eventually
import java.time.Instant
import java.util.UUID

/**
 * Notifications and Settings, busy state and priority, the transcript caches, snapshots, prefetch
 * and attention. The drawer's pins, mutes, deletion and read state are in
 * `HomeFeatureTestsDrawer.kt`; navigation and the connection in `HomeFeatureTestsNavigation.kt`.
 */
class HomeFeatureTests {
    @get:Rule val isolation = TestIsolationRule()

    private val savedServer = LiNEBREAKServer(url = "https://saved.example", username = "kit", password = "test")
    private val testServer = LiNEBREAKServer(url = "http://127.0.0.1:9", username = "linebreak", password = "pw")

    private fun testSession(
        id: String = "ses_1",
        title: String = "Fix login bug",
        projectID: String = "proj_1",
        directory: String = "/tmp/demo",
        updatedAt: Instant = date(1_000),
    ) = LiNEBREAKSession(id = id, serverTitle = title, projectID = projectID, directory = directory, updatedAt = updatedAt)

    @Test
    fun aSendAsksToNotifyWhenNeverAsked() = homeTest { h ->
        val session = LiNEBREAKSession(id = "ses_first", serverTitle = "First", projectID = "p", directory = "/work", updatedAt = Instant.now())
        val state = h.state {
            val base = HomeFeature.State(savedServer, snapshot(listOf(session)))
            base.copy(
                notificationState = base.notificationState.copy(permission = NotificationPermission.NotDetermined),
                sessionDetail = SessionFeature.State.session(savedServer, session, cachedItems = emptyList()).copy(isAwaitingReply = true),
            )
        }
        val registered = LockIsolated<List<LiNEBREAKServer>>(emptyList())
        val store = h.store(state) {
            this[NotificationPermissionClient] = NotificationPermissionClient(
                status = { NotificationPermission.NotDetermined },
                request = { NotificationPermission.Enabled },
                openSettings = {},
            )
            this[SessionNotificationsClient] = SessionNotificationsClient(isAvailable = true, register = { server -> registered.append(server) })
        }
        store.exhaustive = false
        store.send(detail(SessionFeature.Action.SessionCreated(session)))
        store.receive(Action.Notifications(HomeNotificationsFeature.Action.PermissionWanted))
        store.receive(Action.Notifications(HomeNotificationsFeature.Action.Loaded(NotificationPermission.Enabled, PushSetting())))
        assertEquals(NotificationPermission.Enabled, store.state.notificationPermission)
        assertTrue(eventually { registered.value == listOf(savedServer) })
        h.skipInFlightEffects()
    }

    @Test
    fun freshStateClearsThisServersStaleNotifications() = homeTest { h ->
        val sessions = listOf(
            session("unread", updatedAt = date(10), idle = 2_000, viewed = 1_000),
            session("read", updatedAt = date(10), idle = 1_000, viewed = 1_000),
            session("waiting", updatedAt = date(10), idle = 1_000, viewed = 1_000),
        )
        // The list has loaded; its attention read hasn't.
        val state = h.state {
            val base = HomeFeature.State(savedServer, snapshot(sessions))
            val listed = base.copy(
                connection = base.connection.copy(hasConnected = true),
                noticeReadiness = HomeFeature.State.NoticeReadiness.listed,
            ).openingDraft()
            listed.copy(sessionDetail = listed.sessionDetail?.copy(isVisible = true))
        }
        val stale = LockIsolated<List<Triple<String, Set<String>, Set<String>>>>(emptyList())
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[DateClient] = DateClient.constant(Instant.ofEpochSecond(100))
            this[DeliveredNotificationsClient] = DeliveredNotificationsClient(
                removeAll = {},
                removeNeedsInput = {},
                removeStale = { serverKey, read, waiting -> stale.append(Triple(serverKey, read, waiting)) },
            )
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                viewSession = { _, _, _ -> },
                transcript = { _, _, _ -> emptyList() },
                homeAttention = { _, _, _ -> setOf("waiting") },
                homeSnapshot = { snapshot(sessions) },
            )
        }
        store.exhaustive = false
        store.send(Action.AttentionRefreshed(setOf("waiting")))
        val expected = Triple(savedServer.persistenceID, setOf("read", "waiting"), setOf("waiting"))
        assertTrue(eventually { stale.value == listOf(expected) })
        h.skipInFlightEffects()
    }

    /** The drawer's Settings pushes Settings over the drawer rather than presenting a sheet, and Back returns to it. */
    @Test
    fun settingsPushesOverTheDrawerAndBackReturnsToIt() = homeTest { h ->
        val state = h.state { HomeFeature.State(savedServer, snapshot(emptyList())) }
        val store = h.store(state)
        store.send(Action.SettingsTapped) { h.state { it.presentingSettings(SettingsFeature.State(server = savedServer)).syncingTranscriptCover() } }
        assertTrue(store.state.isSettingsShown)
        store.send(Action.SettingsShownChanged(false)) { it.copy(settings = null).syncingTranscriptCover() }
        assertFalse(store.state.isSettingsShown)
    }

    @Test
    fun appUpdatesOpensSettingsDirectlyToUpdatesPage() = homeTest { h ->
        val state = h.state { HomeFeature.State(savedServer, snapshot(emptyList())) }
        val store = h.store(state)
        store.send(Action.AppUpdatesTapped) {
            h.state { it.presentingSettings(SettingsFeature.State.focusingUpdates(savedServer)).syncingTranscriptCover() }
        }
        assertEquals(listOf(SettingsPage.Updates), store.state.settings?.path)
    }

    @Test
    fun homePausesTheTimersOfCoveredScreens() = homeTest { h ->
        val root = session(id = "ses_root", title = "Root")
        val child = session(id = "ses_child", title = "Child", parentID = root.id)
        var home = h.state {
            val base = HomeFeature.State(savedServer, snapshot(listOf(root)))
            val (opened, detail) = base.makeDetail(root, cachedItems = emptyList())
            opened.copy(sessionDetail = detail)
        }
        assertFalse(home.pollingPauseIsStale)

        home = h.state { home.pushingSubagent(child) }
        val top = home.subagentStack.last().navigationID
        fun topState() = home.subagentStack.first { it.navigationID == top }
        fun updateTop(change: (SessionFeature.State) -> SessionFeature.State) {
            home = home.copy(subagentStack = home.subagentStack.map { if (it.navigationID == top) change(it) else it })
        }
        assertTrue(home.pollingPauseIsStale)
        home = home.syncingPollingPause().state
        assertEquals("The parent under the subagent waits", true, home.sessionDetail?.isPollingPaused)
        assertFalse(topState().isPollingPaused)
        assertFalse(home.pollingPauseIsStale)

        home = home.copy(settings = SettingsFeature.State(server = savedServer)).syncingPollingPause().state
        assertTrue("Settings covers the top screen", topState().isPollingPaused)
        home = home.copy(settings = null)
        updateTop { it.copy(browser = it.browser.copy(pageID = UUID.randomUUID())) }
        home = home.syncingPollingPause().state
        assertTrue(topState().isPollingPaused)
        updateTop { it.copy(browser = it.browser.copy(peekMessageID = "msg_ask")) }
        home = home.syncingPollingPause().state
        assertTrue("An Ask that's done keeps nothing awake", topState().isPollingPaused)
        updateTop { it.copy(queuedInputs = listOf(LiNEBREAKPendingInput(id = "msg_ask", text = "Ask", delivery = LiNEBREAKDelivery.Queue))) }
        home = home.syncingPollingPause().state
        assertFalse("Queued", topState().isPollingPaused)
        updateTop { it.copy(queuedInputs = emptyList(), isExternallyActive = true) }
        home = home.syncingPollingPause().state
        assertFalse("Its turn runs", topState().isPollingPaused)
        updateTop { it.copy(cancelledInputIDs = setOf("msg_ask")) }
        home = home.syncingPollingPause().state
        assertTrue("Cancelled", topState().isPollingPaused)

        home = h.state { home.poppingSubagents(toDepth = 0) }.syncingPollingPause().state
        assertEquals(false, home.sessionDetail?.isPollingPaused)
    }

    private fun DependencyValues.Builder.answerPendingWork(log: LockIsolated<List<String>>) {
        this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
            homeAttention = { _, _, _ -> emptySet() },
            familyPendingRequests = { _, _, _ ->
                log.append("requests")
                LiNEBREAKPendingRequests(permissions = emptyList(), forms = emptyList())
            },
            pendingInputs = { _, _ ->
                log.append("inbox")
                emptyList()
            },
        )
    }

    @Test
    fun settingsPausesTheOpenScreensTimers() = homeTest { h ->
        val open = session(id = "ses_settings", title = "Settings")
        val log = LockIsolated<List<String>>(emptyList())
        val home = h.state {
            val base = HomeFeature.State(savedServer, snapshot(listOf(open), active = setOf(open.id)))
            val (opened, detail) = base.makeDetail(open, cachedItems = emptyList())
            opened.copy(sessionDetail = detail.copy(hasRenderedFirstContentFrame = true))
        }
        val store = h.store(home) {
            this[Clock] = TestClock()
            this[SessionTimers] = SessionTimers.testValue.copy(watchdog = true)
            answerPendingWork(log)
        }
        store.exhaustive = false
        store.send(detail(SessionFeature.Action.RequestsConnectionChanged(false)))
        store.send(detail(SessionFeature.Action.RequestsConnectionChanged(true)))
        assertNotNull(store.state.sessionDetail?.pendingWorkPollSeconds)

        store.send(Action.SettingsTapped)
        store.receive(detail(SessionFeature.Action.PollingPauseChanged(true)))
        assertEquals(true, store.state.sessionDetail?.isPollingPaused)
        assertNull(store.state.sessionDetail?.pendingWorkPollSeconds)
        assertNull(store.state.sessionDetail?.watchdogSchedule)

        assertTrue(eventually { log.value.count { it == "requests" } == 1 })
        store.send(Action.SettingsShownChanged(false))
        store.receive(detail(SessionFeature.Action.PollingPauseChanged(false)))
        assertEquals(false, store.state.sessionDetail?.isPollingPaused)
        assertNotNull(store.state.sessionDetail?.pendingWorkPollSeconds)
        assertTrue(eventually { log.value.count { it == "requests" } == 2 })
        store.skipInFlightEffects()
    }

    @Test
    fun aSubagentTheListShowsRunningFirstPutsItsParentOnTheRunningCadence() = homeTest { h ->
        val root = session(id = "ses_root", title = "Root")
        val child = session(id = "ses_kid", title = "Kid", parentID = root.id)
        val log = LockIsolated<List<String>>(emptyList())
        val home = h.state {
            val base = HomeFeature.State(savedServer, snapshot(listOf(root))).copy(activeSessionParents = mapOf(child.id to root.id))
            val (opened, detail) = base.makeDetail(root, cachedItems = emptyList())
            opened.copy(
                sessionDetail = detail.copy(
                    familySessions = listOf(root, child),
                    familyRootID = root.id,
                    hasRenderedFirstContentFrame = true,
                    streamIsHealthy = true,
                    pendingWorkPollSeconds = 60,
                ),
            )
        }
        val store = h.store(home) {
            this[Clock] = TestClock()
            answerPendingWork(log)
        }
        store.exhaustive = false

        store.send(Action.SnapshotRefreshed(snapshot(listOf(root), active = setOf(child.id))))
        store.receive(detail(SessionFeature.Action.ActiveSessionsRead(setOf(child.id))))
        assertEquals(12, store.state.sessionDetail?.pendingWorkPollSeconds)
        assertTrue("The new cadence reads at once", eventually { log.value.count { it == "requests" } == 1 })

        store.send(detail(SessionFeature.Action.FamilyRunStateChanged(sessionID = child.id, isRunning = true)))
        assertEquals(12, store.state.sessionDetail?.pendingWorkPollSeconds)
        store.skipInFlightEffects()
    }

    @Test
    fun buildsWithoutARelayNeverOfferNotifications() = homeTest { h ->
        val session = LiNEBREAKSession(id = "ses_first", serverTitle = "First", projectID = "p", directory = "/work", updatedAt = Instant.now())
        val state = h.state {
            HomeFeature.State(savedServer, snapshot(listOf(session)))
                .copy(sessionDetail = SessionFeature.State.session(savedServer, session, cachedItems = emptyList()))
        }
        val store = h.store(state) {
            this[SessionNotificationsClient] = SessionNotificationsClient(isAvailable = false)
            this[NotificationPermissionClient] = NotificationPermissionClient(
                status = { throw AssertionError("Without a relay the app must not read or ask for permission") },
                request = { NotificationPermission.Enabled },
                openSettings = {},
            )
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                pendingInputs = { _, _ -> emptyList() },
                message = { _, _, _ -> throw LiNEBREAKClientError("Missing", statusCode = 404) },
            )
        }
        store.exhaustive = false
        store.send(Action.Notifications(HomeNotificationsFeature.Action.SettingsRequested))
        store.send(detail(SessionFeature.Action.PromptAdmitted(sessionID = session.id, messageID = "msg_test", requestEpoch = 1)))
        assertNull(store.state.notificationPermission)
        h.skipInFlightEffects()
    }

    @Test
    fun turningNotificationsOnRegistersThisPhone() {
        for (permission in listOf(NotificationPermission.Enabled, NotificationPermission.Disabled)) homeTest { h ->
            val off = PushSetting(isOn = false)
            val state = h.state {
                val base = HomeFeature.State(savedServer, snapshot(emptyList()))
                base.copy(notificationState = base.notificationState.copy(permission = NotificationPermission.NotDetermined, setting = off))
            }
            val registered = LockIsolated<List<LiNEBREAKServer>>(emptyList())
            val store = h.store(state) {
                this[NotificationPermissionClient] = NotificationPermissionClient(
                    status = { NotificationPermission.NotDetermined },
                    request = { permission },
                    openSettings = {},
                )
                this[SessionNotificationsClient] = SessionNotificationsClient(isAvailable = true, register = { server -> registered.append(server) })
            }
            val settled = if (permission == NotificationPermission.Enabled) PushSetting(isOn = true) else off
            store.send(Action.Notifications(HomeNotificationsFeature.Action.Toggled(true))) {
                it.copy(notificationState = it.notificationState.copy(setting = PushSetting(isOn = true), isChanging = true))
            }
            store.receive(Action.Notifications(HomeNotificationsFeature.Action.Changed(permission, settled, null))) {
                it.copy(notificationState = it.notificationState.copy(permission = permission, setting = settled, isChanging = false))
            }
            store.finish()
            assertEquals(if (permission == NotificationPermission.Enabled) listOf(savedServer) else emptyList<LiNEBREAKServer>(), registered.value)
        }
    }

    @Test
    fun blockedNotificationsOpenSettingsAndRefreshOnReturn() = homeTest { h ->
        val state = h.state {
            val base = HomeFeature.State(savedServer, snapshot(emptyList()))
            base.copy(notificationState = base.notificationState.copy(permission = NotificationPermission.Disabled))
        }
        val opened = LockIsolated(false)
        val store = h.store(state) {
            this[NotificationPermissionClient] = NotificationPermissionClient(
                status = { NotificationPermission.Enabled },
                request = { throw AssertionError("Blocked notifications use Android settings, not the prompt") },
                openSettings = { opened.setValue(true) },
            )
        }
        store.send(Action.Notifications(HomeNotificationsFeature.Action.AndroidSettingsTapped))
        assertTrue(eventually { opened.value })
        store.send(Action.Notifications(HomeNotificationsFeature.Action.SettingsRequested))
        store.receive(Action.Notifications(HomeNotificationsFeature.Action.Loaded(NotificationPermission.Enabled, PushSetting()))) {
            it.copy(notificationState = it.notificationState.copy(permission = NotificationPermission.Enabled))
        }
        store.finish()
    }

    @Test
    fun drawerArrivalNeverRepeatsTheReleaseHaptic() = homeTest { h ->
        val drawerHaptics = LockIsolated(0)
        val store = h.store(h.state { HomeFeature.State(testServer, snapshot(emptyList())) }) {
            this[HapticsClient] = HapticsClient(play = { if (it == Haptic.snap) drawerHaptics.increment() })
        }
        store.send(Action.SessionDrawerArrived(isOpen = true)) { it.copy(isDrawerOpen = true) }
        assertEquals(0, drawerHaptics.value)
        store.send(Action.SessionDrawerArrived(isOpen = false)) { it.copy(isDrawerOpen = false) }
        assertEquals(0, drawerHaptics.value)
    }

    @Test
    fun unopenedParentsStayBusyUntilTheirLastDescendantFinishes() = homeTest { h ->
        val root = LiNEBREAKSession(id = "root", serverTitle = "Main", projectID = "p", directory = "/p", updatedAt = distantPast)
        val server = LiNEBREAKServer(url = "http://localhost:9", username = "", password = "")
        val parents = mapOf("child" to "root", "nested" to "child", "sibling" to "root")
        val state = h.state {
            HomeFeature.State(server, snapshot(listOf(root), active = setOf("nested", "sibling"), parents = parents)).copy(sessionDetail = null)
        }
        h.state {
            assertEquals(HomeFeature.State.Indicator.running, state.indicator(root))
            assertTrue(state.catchUpSessions.isEmpty())
            assertEquals(listOf("/p"), HomeFeature.attentionDirectories(state))
        }
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                homeAttention = { _, _, _ -> emptySet() },
                transcript = { _, _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        store.send(Action.SnapshotRefreshed(snapshot(listOf(root), active = setOf("sibling"), parents = parents)))
        assertEquals(HomeFeature.State.Indicator.running, store.withDependencies { store.state.indicator(root) })
        store.send(Action.SnapshotRefreshed(snapshot(listOf(root))))
        assertNotEquals(HomeFeature.State.Indicator.running, store.withDependencies { store.state.indicator(root) })
        store.finish()
        assertEquals(setOf("a", "b"), SessionActivity.ancestors(setOf("a"), mapOf("a" to "b", "b" to "a")))
    }

    @Test
    fun prioritySortUsesCurrentActivityAndAttentionBeforeRecency() = homeTest { h ->
        h.state {
            val sessions = (0 until 5).map { testSession(id = "root-$it", updatedAt = date(it)) }
            var state = HomeFeature.State(
                testServer,
                snapshot(sessions, active = setOf("nested"), parents = mapOf("nested" to "child", "child" to "root-0")),
            ).copy(attentionSessionIDs = setOf("root-1"))
            assertEquals(listOf("root-1", "root-0", "root-4", "root-3", "root-2"), state.sessionsByPriority().map { it.id })
            state = state.copy(activeSessionIDs = emptySet())
            assertEquals(listOf("root-1", "root-4", "root-3", "root-2", "root-0"), state.sessionsByPriority().map { it.id })
            state = state.copy(attentionSessionIDs = emptySet())
            assertEquals(listOf("root-4", "root-3", "root-2", "root-1", "root-0"), state.sessionsByPriority().map { it.id })
        }
    }

    @Test
    fun restoresRememberedSessionFromPersistedTranscriptOrStartsDraft() = homeTest { h ->
        h.state {
            val server = LiNEBREAKServer(url = "https://saved.example", username = "", password = "")
            val session = LiNEBREAKSession(id = "remembered", serverTitle = "Remembered", projectID = "p", directory = "/p", updatedAt = Instant.now())
            val items = listOf<LiNEBREAKTranscriptItem>(LiNEBREAKTranscriptItem.UserText(id = "m1", text = "ready offline"))
            var state = HomeFeature.State(server, snapshot(listOf(session)))
                .updatingLastViewedSessionIDs { it + (server.persistenceID to session.id) }
            state = state.copy(transcriptCache = state.transcriptCache + (session.id to items)).restoringInitialSession()
            assertEquals(session, state.sessionDetail?.session)
            assertEquals(items, state.sessionDetail?.items)
            assertEquals(false, state.sessionDetail?.isLoading)

            state = state.copy(sessions = emptyList()).restoringInitialSession()
            assertEquals(true, state.sessionDetail?.isDraft)
            assertNull(state.lastViewedSessionIDs[server.persistenceID])
        }
    }

    @Test
    fun viewOnlyRefreshPublishesBoundedTranscriptForNextRestore() = homeTest { h ->
        val server = LiNEBREAKServer(url = "https://saved.example", username = "", password = "")
        val session = LiNEBREAKSession(id = "ses_cached", serverTitle = "Cached", projectID = "p", directory = "/p", updatedAt = date(1_000))
        val stale = listOf<LiNEBREAKTranscriptItem>(LiNEBREAKTranscriptItem.UserText(id = "old", text = "Old"))
        val fresh = (0 until 45).map { LiNEBREAKTranscriptItem.UserText(id = "m$it", text = "Fresh $it") }
        val state = h.state {
            HomeFeature.State(server, snapshot(listOf(session))).copy(
                sessionDetail = SessionFeature.State.session(server, session, cachedItems = stale)
                    .copy(isVisible = true, refresh = SessionFeature.State.Refresh(id = 1, reason = RefreshReason.Open)),
            )
        }
        val store = h.store(state)
        store.exhaustive = false

        store.send(
            detail(
                SessionFeature.Action.RefreshResponse(
                    sessionID = session.id,
                    requestID = 1,
                    result = Result.success(SessionFeature.AuthoritativeRefresh(observed = session, items = fresh, scope = SessionFeature.AuthoritativeRefresh.Scope.Page)),
                ),
            ),
        )
        store.receiveDetail(SessionFeature.Action.AcceptedTranscriptUpdated::class)

        val cached = requireNotNull(store.state.transcriptCache[session.id])
        assertEquals(fresh.takeLast(SessionFeature.initialFetchLimit), cached)
        val persisted = h.state { ServerSharedKeys.cachedTranscriptSnapshots().value }
        assertEquals(cached, persisted.validItems(server.persistenceID, listOf(session))[session.id])

        // A relaunch reads the same shared cache.
        val restored = h.state { HomeFeature.State(server, snapshot(listOf(session))).copy(transcriptCache = emptyMap()).restoringTranscriptCache() }
        assertEquals(cached, restored.transcriptCache[session.id])
        h.skipInFlightEffects()
    }

    @Test
    fun inMemoryTranscriptCacheRetainsTheOpenSessionAndPrioritySessions() = homeTest { h ->
        h.state {
            val server = LiNEBREAKServer(url = "https://saved.example", username = "", password = "")
            val sessions = (0 until 24).map { index ->
                LiNEBREAKSession(id = "ses_$index", serverTitle = "Session $index", projectID = "p", directory = "/p", updatedAt = date(index))
            }
            var state = HomeFeature.State(server, snapshot(sessions, active = setOf("ses_0")))
            state = state.copy(
                sessionDetail = SessionFeature.State.session(server, sessions[0]),
                sessionSnapshotOrder = listOf("ses_1"),
                transcriptCache = sessions.associate { it.id to listOf(LiNEBREAKTranscriptItem.UserText(id = it.id, text = it.title)) },
            ).trimmingTranscriptCache()

            assertEquals(HomeFeature.transcriptMemoryLimit, state.transcriptCache.size)
            assertNotNull(state.transcriptCache["ses_0"])
            assertNotNull(state.transcriptCache["ses_1"])
            assertNotNull(state.transcriptCache["ses_23"])
        }
    }

    @Test
    fun runStartedWhileSnapshotInFlightSurvivesTheSnapshot() = homeTest { h ->
        val server = LiNEBREAKServer(url = "https://saved.example", username = "", password = "")
        val session = LiNEBREAKSession(id = "ses_1", serverTitle = "Work", projectID = "p", directory = "/p", updatedAt = distantPast)
        val stale = snapshot(listOf(session))
        val gate = Gate()
        val store = h.store(h.state { HomeFeature.State(server, stale) }) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                homeSnapshot = { _ ->
                    gate.await()
                    stale
                },
                homeAttention = { _, _, _ -> emptySet() },
                transcript = { _, _, _ -> emptyList() },
            )
        }
        store.exhaustive = false

        store.send(Action.ServerEvent(LiNEBREAKServerEvent.SessionCreated(sessionID = "ses_other", parentID = null)))
        // The server started a run after the snapshot's active read left.
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.ExecutionStarted(sessionID = "ses_1"))) {
            it.copy(activeSessionIDs = setOf("ses_1"), runChangesDuringRefresh = mapOf("ses_1" to true))
        }
        gate.yield()
        gate.finish()
        store.receive(Action.SnapshotRefreshed::class) {
            it.copy(runChangesDuringRefresh = emptyMap(), activeSessionIDs = setOf("ses_1"))
        }
        assertEquals(HomeFeature.State.Indicator.running, store.withDependencies { store.state.indicator(session) })
        store.finish()
    }

    @Test
    fun snapshotPrefetchesHotAndRecentTranscriptsWithoutRegressingCache() = homeTest { h ->
        val server = LiNEBREAKServer(url = "https://saved.example", username = "", password = "")
        fun session(id: String, seconds: Int) = LiNEBREAKSession(id = id, serverTitle = id, projectID = "p", directory = "/p", updatedAt = date(seconds))
        val sessions = listOf(session("old", 1), session("newest", 5), session("running", 2), session("cached", 4), session("mid", 3))
        val snapshot = snapshot(sessions, active = setOf("running"))
        val longer = listOf<LiNEBREAKTranscriptItem>(LiNEBREAKTranscriptItem.UserText(id = "a", text = "a"), LiNEBREAKTranscriptItem.UserText(id = "b", text = "b"))
        val state = h.state { HomeFeature.State(server, snapshot).let { it.copy(transcriptCache = it.transcriptCache + ("cached" to longer)) } }
        val requested = LockIsolated<List<String>>(emptyList())
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                homeSnapshot = { _ -> snapshot },
                homeAttention = { _, _, _ -> emptySet() },
                transcript = { _, id, _ ->
                    requested.append(id)
                    listOf(LiNEBREAKTranscriptItem.UserText(id = "$id-1", text = id))
                },
            )
        }
        store.exhaustive = false

        store.send(Action.SnapshotRefreshed(snapshot))
        store.receive(Action.TranscriptPrefetched::class)
        store.receive(Action.TranscriptPrefetched::class)
        store.finish()
        assertEquals("running first, then recency; only the top three rows are candidates", listOf("running", "newest"), requested.value)
        assertEquals(1, store.state.transcriptCache["running"]?.size)
        assertEquals(longer, store.state.transcriptCache["cached"])
        assertNull(store.state.transcriptCache["mid"])

        store.send(Action.TranscriptPrefetched(sessionID = "cached", items = listOf(LiNEBREAKTranscriptItem.UserText(id = "x", text = "x"))))
        assertEquals("A prefetch never overwrites an existing entry", longer, store.state.transcriptCache["cached"])
    }

    /**
     * Every location-scoped read boots that directory's service graph on the server. Home must
     * only ask about directories that can hold a pending request, never the whole history.
     */
    @Test
    fun attentionRefreshQueriesOnlyHotDirectoriesWithinAStrictBound() = homeTest { h ->
        val server = LiNEBREAKServer(url = "https://saved.example", username = "", password = "")
        val roots = (0 until 150).map { index ->
            LiNEBREAKSession(id = "ses_$index", serverTitle = "Work $index", projectID = "p$index", directory = "/projects/dir$index", updatedAt = date(index))
        }
        val state = h.state {
            HomeFeature.State(server, snapshot(roots, active = setOf("ses_3", "ses_40"))).copy(
                attentionSessionIDs = setOf("ses_7"),
                sessionDetail = SessionFeature.State.session(server, roots[120], cachedItems = emptyList()),
            )
        }
        val queried = LockIsolated<List<List<String>>>(emptyList())
        val store = h.store(state) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                homeAttention = { _, _, directories ->
                    queried.append(directories)
                    setOf("ses_7")
                },
                familyPendingRequests = { _, _, _ -> LiNEBREAKPendingRequests(permissions = emptyList()) },
            )
        }
        store.exhaustive = false

        store.send(Action.ServerEvent(LiNEBREAKServerEvent.AttentionChanged(askedSessionID = null)))
        store.receive(Action.AttentionRefreshed(setOf("ses_7")))
        assertEquals(
            "open session, then running and flagged roots by recency; 146 idle directories are never touched",
            listOf(listOf("/projects/dir120", "/projects/dir40", "/projects/dir7", "/projects/dir3")),
            queried.value,
        )

        // Even a swarm of running roots stays under the cap.
        val swarm = state.copy(activeSessionIDs = roots.map { it.id }.toSet())
        assertEquals(attentionDirectoryLimit, HomeFeature.attentionDirectories(swarm).size)
        assertTrue(HomeFeature.attentionDirectories(h.state { HomeFeature.State(server, snapshot(roots)) }).isEmpty())
        h.skipInFlightEffects()
    }

    @Test
    fun persistSnapshotSkipsUnchangedWriteAndSettingsActionsUpdateSharedState() = homeTest { h ->
        val session = testSession()
        val capturedAt = Instant.EPOCH
        val state = h.state { HomeFeature.State(testServer, snapshot(listOf(session))).persistingSnapshot(capturedAt) }
        val cache = h.state { state.cachedHomeSnapshot }
        val store = h.store(state)

        // Persisting when the cached snapshot already matches produces no write.
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.SessionRenamed(sessionID = session.id, title = session.title)))
        assertEquals(cache, h.state { store.state.cachedHomeSnapshot })

        store.send(Action.Settings(HomeSettingsFeature.Action.SidebarToggled)) { it.copy(isSidebarShown = false) }
        assertFalse(h.shared(SharedKeys.sidebarShown))

    }
}
