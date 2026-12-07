package cc.linebreak.app

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.drawer.HomeFeature
import cc.linebreak.feature.drawer.ServerMenuStatus
import cc.linebreak.feature.drawer.ServerReachability
import cc.linebreak.feature.drawer.ServerSwitchNote
import cc.linebreak.feature.session.ServerFlowTunables
import cc.linebreak.feature.system.NotificationDestination
import cc.linebreak.server.CachedHomeSnapshot
import cc.linebreak.server.HarnessInfo
import cc.linebreak.server.HarnessStatus
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.ServerSharedKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

/**
 * The `AppFeature` part. A `Shared` here is a reference, so shared values are checked after the
 * step.
 */
class ServerFlowTests {
    @get:Rule val isolation = TestIsolationRule()

    private val shared = AppTestShared()
    private lateinit var effects: CoroutineScope
    private val snapshot = emptySnapshot
    private val laptop = LiNEBREAKServer(url = "http://192.168.1.20:4096", username = "linebreak", password = "a", name = "Laptop")
    private val studio = LiNEBREAKServer(url = "http://10.0.0.4:4096", username = "linebreak", password = "b", name = "Studio")

    private val savedServer get() = shared.run { shared(ServerSharedKeys.savedServer).value }
    private val savedServers get() = shared.run { shared(ServerSharedKeys.savedServers).value }
    private val cachedHomeSnapshots get() = shared.run { shared(ServerSharedKeys.cachedHomeSnapshots).value }

    private fun home(server: LiNEBREAKServer): HomeFeature.State = shared.run { HomeFeature.State(server, snapshot) }

    private fun connectedState(): AppFeature.State {
        shared.run {
            shared(ServerSharedKeys.savedServer).set(laptop)
            shared(ServerSharedKeys.savedServers).set(listOf(laptop, studio))
        }
        return shared.appState().copy(connection = AppFeature.State.Connection.Connected, home = home(laptop)).load(laptop)
    }

    private fun TestScope.store(
        state: AppFeature.State,
        clock: TestClock = TestClock(),
        client: (LiNEBREAKClient) -> LiNEBREAKClient,
    ): TestStore<AppFeature.State, AppFeature.Action> {
        effects = detachedScope(coroutineContext)
        return shared.appStore(state, effects) {
            this[Clock] = clock
            this[LiNEBREAKClient] = client(LiNEBREAKClient.testValue.copy(archivedSessions = { _, _, _ -> emptyList() }))
        }
    }

    private fun delegate(action: HomeFeature.DelegateAction) = AppFeature.Action.Home(HomeFeature.Action.Delegate(action))

    /** The switch to Studio, which the drawer shows from the start. */
    private fun switching(state: AppFeature.State, attempt: Int = 1): AppFeature.State = state.load(studio).copy(
        returnServer = laptop,
        home = state.home?.copy(switchingTo = studio),
        connection = AppFeature.State.Connection.Connecting,
        connectionGeneration = attempt,
        connectionAttempt = AppFeature.ConnectionAttempt(id = attempt, server = studio, switchesBack = true),
    )

    /** Sends the switch to Studio, which the drawer shows from the start. */
    private suspend fun switchToStudio(store: TestStore<AppFeature.State, AppFeature.Action>, attempt: Int = 1) {
        store.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(studio))) { switching(it, attempt) }
    }

    /** Back on the laptop's Home, as it was, with a note when it went back on its own. */
    private fun switchedBack(state: AppFeature.State, reason: ServerSwitchNote.Reason?): AppFeature.State {
        var home = checkNotNull(state.home).copy(switchingTo = null)
        if (reason != null) {
            val note = ServerSwitchNote(server = studio, returnedTo = "Laptop", reason = reason)
            home = home.copy(serverSwitchNote = note, serverReachability = home.serverReachability + (studio.persistenceID to note.reachability))
        }
        return state.copy(
            connectionAttempt = null,
            connection = AppFeature.State.Connection.Connected,
            returnServer = null,
            home = home,
        ).load(laptop)
    }

    @Test fun notificationOpensTheExactHarnessBeforeLoadingTheRoot() = runTest {
        val first = cc.linebreak.server.HarnessInfo("one", "One", null, cc.linebreak.server.HarnessStatus.Ready, listOf("agents"))
        val second = first.copy(id = "two", name = "Two", capabilities = listOf("commands"))
        val current = laptop.withHarness(first)
        val session = cc.linebreak.server.model.LiNEBREAKSession("ses_same", "Root", "p", "/work", Instant.EPOCH)
        val initial = connectedState().load(current).copy(home = shared.run {
            HomeFeature.State(current, snapshot.copy(sessions = listOf(session)))
        })
        val calls = mutableListOf<String>()
        val store = store(initial) { client -> client.copy(
            health = {}, harnesses = { listOf(first, second) },
            homeSnapshot = { calls += "home:${it.harnessID}"; snapshot },
            getSession = { target, id ->
                calls += "session:${target.harnessID}:$id"
                session
            },
        ) }
        store.exhaustive = false
        val destination = NotificationDestination(laptop.persistenceID, session.id, second.id)
        store.send(AppFeature.Action.NotificationOpened(destination))
        store.receiveCase<AppFeature.Action.HealthResponse>()
        store.receiveCase<AppFeature.Action.HomeResponse>()
        assertEquals(laptop.withHarness(second), store.state.homeServer)
        store.receiveCase<AppFeature.Action.NotificationSessionLoaded>()
        assertEquals(listOf("home:two", "session:two:ses_same"), calls)
        assertEquals(second.id, savedServer?.harnessID)
        assertEquals(second.capabilities, shared.appState().homeServer?.harness?.capabilities)
        effects.skipInFlightEffects()
    }

    @Test fun missingOrUnavailableNotificationHarnessKeepsCurrentHome() = runTest {
        val first = cc.linebreak.server.HarnessInfo("one", "One", null, cc.linebreak.server.HarnessStatus.Ready, emptyList())
        val unavailable = first.copy(id = "busy", status = cc.linebreak.server.HarnessStatus.Unavailable)
        val current = laptop.withHarness(first)
        val initial = connectedState().load(current).copy(home = home(current))
        val store = store(initial) { it.copy(health = {}, harnesses = { listOf(first, unavailable) }) }
        store.exhaustive = false
        for (id in listOf("missing", "busy")) {
            store.send(AppFeature.Action.NotificationOpened(NotificationDestination(laptop.persistenceID, "ses_same", id)))
            store.receiveCase<AppFeature.Action.HealthResponse>()
            assertEquals(current, store.state.homeServer)
            org.junit.Assert.assertNotNull(store.state.notificationError)
            org.junit.Assert.assertNull(store.state.pendingNotification)
        }
        effects.skipInFlightEffects()
    }

    // MARK: Switching

    @Test
    fun aSwitchThatAnswersSwapsHomeAndStopsTheTimeout() = runTest {
        val gate = GatedHome()
        val state = connectedState().let { it.copy(home = it.home?.copy(serverReachability = mapOf(studio.persistenceID to ServerReachability.unreachable))) }
        val store = store(state) { gate.client(it) }
        switchToStudio(store)
        store.receiveCase<AppFeature.Action.HealthResponse> { it.copy(connection = AppFeature.State.Connection.LoadingHome(studio)) }
        assertEquals(studio, savedServer)
        assertEquals(listOf(studio, laptop), savedServers)
        gate.yield(snapshot)
        gate.finish()
        store.receiveCase<AppFeature.Action.HomeResponse> {
            it.copy(
                connection = AppFeature.State.Connection.Connected,
                connectionAttempt = null,
                returnServer = null,
                // It answered: the menu no longer calls it unreachable.
                home = home(studio),
            )
        }
        assertEquals(
            CachedHomeSnapshot(serverID = studio.persistenceID, snapshot = snapshot, capturedAt = Instant.EPOCH),
            cachedHomeSnapshots[studio.persistenceID],
        )
        store.finish()
    }

    @Test
    fun aSwitchThatDoesNotAnswerGoesBackOnItsOwn() = runTest {
        val clock = TestClock()
        // Never answers until the switch gives up on it.
        val store = store(connectedState(), clock = clock) { it.copy(health = { awaitCancellation() }) }
        switchToStudio(store)
        clock.advance(ServerFlowTunables.timeout.seconds)
        store.receiveCase<AppFeature.Action.ServerSwitchTimedOut> {
            switchedBack(it, ServerSwitchNote.Reason.TimedOut(ServerFlowTunables.timeout))
        }
        assertEquals("Switched back to Laptop", store.state.home?.serverSwitchNote?.title)
        assertEquals("Studio didn’t answer in 8 s", store.state.home?.serverSwitchNote?.detail)
        assertEquals("Try Again", store.state.home?.serverSwitchNote?.action)
        store.finish()
    }

    @Test
    fun aSessionOnAnotherServerWaitsForTheSwitchAndIsForgottenWhenItGoesBack() = runTest {
        val clock = TestClock()
        val store = store(connectedState(), clock = clock) { it.copy(health = { awaitCancellation() }) }
        val pending = NotificationDestination(serverKey = studio.persistenceID, sessionID = "ses_studio")
        store.send(delegate(HomeFeature.DelegateAction.SessionOnServerTapped(studio, "ses_studio"))) {
            switching(it).copy(pendingNotification = pending)
        }
        clock.advance(ServerFlowTunables.timeout.seconds)
        store.receiveCase<AppFeature.Action.ServerSwitchTimedOut> {
            switchedBack(it, ServerSwitchNote.Reason.TimedOut(ServerFlowTunables.timeout)).copy(pendingNotification = null)
        }
        store.finish()
    }

    @Test
    fun anUnreachableServerGoesBackAndIsMarkedInTheMenu() = runTest {
        val store = store(connectedState()) { it.copy(health = { throw LiNEBREAKClientError("Offline") }) }
        switchToStudio(store)
        store.receiveCase<AppFeature.Action.HealthResponse> { switchedBack(it, ServerSwitchNote.Reason.Unreachable) }
        val home = checkNotNull(store.state.home)
        assertEquals("the Home it left, sessions and all", laptop, home.server)
        assertEquals(
            ServerMenuStatus.unreachable,
            ServerMenuStatus.of(
                studio, current = laptop, status = home.connectionStatus, credentialsRejected = false,
                switchingTo = null, reachability = home.serverReachability,
            ),
        )
        store.finish()
    }

    @Test
    fun aRejectedSignInGoesBackAndOffersPairAgain() = runTest {
        val store = store(connectedState()) { it.copy(health = { throw LiNEBREAKClientError("Unauthorized", statusCode = 401) }) }
        switchToStudio(store)
        store.receiveCase<AppFeature.Action.HealthResponse> { switchedBack(it, ServerSwitchNote.Reason.SignInFailed) }
        assertEquals("Pair Again", store.state.home?.serverSwitchNote?.action)
        assertEquals("Couldn’t sign in to Studio", store.state.home?.serverSwitchNote?.detail)

        store.send(AppFeature.Action.Home(HomeFeature.Action.ServerSwitchNoteActionTapped)) {
            it.copy(home = it.home?.copy(serverSwitchNote = null))
        }
        store.receive(delegate(HomeFeature.DelegateAction.PairServerRequested), update = { it.copy(isScanningPairingCode = true) })
        store.finish()
    }

    @Test
    fun aFailedSessionsReadGoesBackAndKeepsTheLaptopSaved() = runTest {
        val gate = GatedHome()
        val store = store(connectedState()) { gate.client(it) }
        switchToStudio(store)
        store.receiveCase<AppFeature.Action.HealthResponse> { it.copy(connection = AppFeature.State.Connection.LoadingHome(studio)) }
        assertEquals(studio, savedServer)
        assertEquals(listOf(studio, laptop), savedServers)
        gate.finish()
        store.receiveCase<AppFeature.Action.HomeResponse> { switchedBack(it, ServerSwitchNote.Reason.Unreachable) }
        // The laptop is the server to reopen again.
        assertEquals(laptop, savedServer)
        store.finish()
    }

    @Test
    fun pickingTheServerInUseMidSwitchTurnsBackWithoutANote() = runTest {
        val store = store(connectedState()) { it.copy(health = { awaitCancellation() }) }
        switchToStudio(store)
        // Picking Studio again changes nothing.
        store.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(studio)))
        store.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(laptop))) { switchedBack(it, reason = null) }
        store.finish()
    }

    @Test
    fun tryAgainSwitchesToTheServerAgain() = runTest {
        val store = store(connectedState()) { it.copy(health = { throw LiNEBREAKClientError("Offline") }) }
        switchToStudio(store)
        store.receiveCase<AppFeature.Action.HealthResponse> { switchedBack(it, ServerSwitchNote.Reason.Unreachable) }
        store.send(AppFeature.Action.Home(HomeFeature.Action.ServerSwitchNoteActionTapped)) {
            it.copy(home = it.home?.copy(serverSwitchNote = null))
        }
        store.receive(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(studio)), update = { switching(it, attempt = 2) })
        store.receiveCase<AppFeature.Action.HealthResponse> { switchedBack(it, ServerSwitchNote.Reason.Unreachable) }
        store.finish()
    }

    @Test
    fun sameServerHarnessTimeoutUsesHarnessNamesAndKeepsServerReachable() = runTest {
        val opencode = HarnessInfo("opencode", "OpenCode", null, HarnessStatus.Ready, emptyList())
        val claude = HarnessInfo("claude", "Claude", null, HarnessStatus.Ready, emptyList())
        val current = laptop.withHarness(opencode)
        val target = laptop.withHarness(claude)
        shared.run {
            shared(ServerSharedKeys.savedServer).set(current)
            shared(ServerSharedKeys.savedServers).set(listOf(current, studio))
        }
        val initial = shared.appState().copy(connection = AppFeature.State.Connection.Connected, home = home(current)).load(current)
        val clock = TestClock()
        val gate = GatedHome()
        val store = store(initial, clock = clock) { client ->
            gate.client(client).copy(health = {}, harnesses = { listOf(opencode, claude) })
        }
        store.exhaustive = false
        store.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(target)))
        store.receiveCase<AppFeature.Action.HealthResponse>()
        assertEquals(AppFeature.State.Connection.LoadingHome(target), store.state.connection)
        clock.advance(ServerFlowTunables.timeout.seconds)
        store.receiveCase<AppFeature.Action.ServerSwitchTimedOut>()
        val home = checkNotNull(store.state.home)
        assertEquals(current, home.server)
        assertEquals("Switched back to OpenCode", home.serverSwitchNote?.title)
        assertEquals("Claude didn’t answer in 8 s", home.serverSwitchNote?.detail)
        assertTrue(home.serverReachability.isEmpty())
        effects.skipInFlightEffects()
    }

    @Test
    fun sameServerHarnessHomeFailureUsesHarnessNamesAndKeepsServerReachable() = runTest {
        val opencode = HarnessInfo("opencode", "OpenCode", null, HarnessStatus.Ready, emptyList())
        val claude = HarnessInfo("claude", "Claude", null, HarnessStatus.Ready, emptyList())
        val current = laptop.withHarness(opencode)
        val target = laptop.withHarness(claude)
        shared.run {
            shared(ServerSharedKeys.savedServer).set(current)
            shared(ServerSharedKeys.savedServers).set(listOf(current, studio))
        }
        val initial = shared.appState().copy(connection = AppFeature.State.Connection.Connected, home = home(current)).load(current)
        val gate = GatedHome()
        val store = store(initial) { client ->
            gate.client(client).copy(health = {}, harnesses = { listOf(opencode, claude) })
        }
        store.exhaustive = false
        store.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(target)))
        store.receiveCase<AppFeature.Action.HealthResponse>()
        gate.finish()
        store.receiveCase<AppFeature.Action.HomeResponse>()
        val home = checkNotNull(store.state.home)
        assertEquals(current, home.server)
        assertEquals("Switched back to OpenCode", home.serverSwitchNote?.title)
        assertEquals("Couldn’t connect to Claude", home.serverSwitchNote?.detail)
        assertTrue(home.serverReachability.isEmpty())
        effects.skipInFlightEffects()
    }

    @Test
    fun sameServerHealthFailureKeepsServerReachableUnlessSignInFailed() = runTest {
        val opencode = HarnessInfo("opencode", "OpenCode", null, HarnessStatus.Ready, emptyList())
        val claude = HarnessInfo("claude", "Claude", null, HarnessStatus.Ready, emptyList())
        val current = laptop.withHarness(opencode)
        val target = laptop.withHarness(claude)
        shared.run {
            shared(ServerSharedKeys.savedServer).set(current)
            shared(ServerSharedKeys.savedServers).set(listOf(current))
        }
        val initial = shared.appState().copy(connection = AppFeature.State.Connection.Connected, home = home(current)).load(current)
        val unreachableStore = store(initial) { it.copy(health = { throw LiNEBREAKClientError("Offline") }) }
        unreachableStore.exhaustive = false
        unreachableStore.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(target)))
        unreachableStore.receiveCase<AppFeature.Action.HealthResponse>()
        assertEquals("Switched back to OpenCode", unreachableStore.state.home?.serverSwitchNote?.title)
        assertEquals("Couldn’t connect to Laptop", unreachableStore.state.home?.serverSwitchNote?.detail)
        assertTrue(unreachableStore.state.home?.serverReachability?.isEmpty() == true)
        effects.skipInFlightEffects()

        val authStore = store(initial) { it.copy(health = { throw LiNEBREAKClientError("Unauthorized", statusCode = 401) }) }
        authStore.exhaustive = false
        authStore.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(target)))
        authStore.receiveCase<AppFeature.Action.HealthResponse>()
        assertEquals("Switched back to OpenCode", authStore.state.home?.serverSwitchNote?.title)
        assertEquals("Couldn’t sign in to Laptop", authStore.state.home?.serverSwitchNote?.detail)
        assertEquals(ServerReachability.signInFailed, authStore.state.home?.serverReachability?.get(target.persistenceID))
        effects.skipInFlightEffects()
    }

    @Test
    fun crossServerHarnessSwitchBackDistinguishesServerVsHarnessPhase() = runTest {
        val opencode = HarnessInfo("opencode", "OpenCode", null, HarnessStatus.Ready, emptyList())
        val claude = HarnessInfo("claude", "Claude", null, HarnessStatus.Ready, emptyList())
        val current = laptop.withHarness(opencode)
        val target = studio.withHarness(claude)
        shared.run {
            shared(ServerSharedKeys.savedServer).set(current)
            shared(ServerSharedKeys.savedServers).set(listOf(current, target))
        }
        val initial = shared.appState().copy(connection = AppFeature.State.Connection.Connected, home = home(current)).load(current)

        // Timeout during Connecting names the remote server.
        val connectClock = TestClock()
        val connectStore = store(initial, clock = connectClock) { it.copy(health = { awaitCancellation() }) }
        connectStore.exhaustive = false
        connectStore.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(target)))
        connectClock.advance(ServerFlowTunables.timeout.seconds)
        connectStore.receiveCase<AppFeature.Action.ServerSwitchTimedOut>()
        assertEquals("Switched back to OpenCode · Laptop", connectStore.state.home?.serverSwitchNote?.title)
        assertEquals("Studio didn’t answer in 8 s", connectStore.state.home?.serverSwitchNote?.detail)
        assertEquals(ServerReachability.unreachable, connectStore.state.home?.serverReachability?.get(target.persistenceID))
        effects.skipInFlightEffects()

        // Timeout during LoadingHome names the remote harness + server.
        val homeClock = TestClock()
        val gate = GatedHome()
        val homeStore = store(initial, clock = homeClock) { client ->
            gate.client(client).copy(health = {}, harnesses = { listOf(claude) })
        }
        homeStore.exhaustive = false
        homeStore.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(target)))
        homeStore.receiveCase<AppFeature.Action.HealthResponse>()
        homeClock.advance(ServerFlowTunables.timeout.seconds)
        homeStore.receiveCase<AppFeature.Action.ServerSwitchTimedOut>()
        assertEquals("Switched back to OpenCode · Laptop", homeStore.state.home?.serverSwitchNote?.title)
        assertEquals("Claude · Studio didn’t answer in 8 s", homeStore.state.home?.serverSwitchNote?.detail)
        assertEquals(ServerReachability.unreachable, homeStore.state.home?.serverReachability?.get(target.persistenceID))
        effects.skipInFlightEffects()

        // SignInFailed names only the remote server.
        val authStore = store(initial) { it.copy(health = { throw LiNEBREAKClientError("Unauthorized", statusCode = 401) }) }
        authStore.exhaustive = false
        authStore.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(target)))
        authStore.receiveCase<AppFeature.Action.HealthResponse>()
        assertEquals("Switched back to OpenCode · Laptop", authStore.state.home?.serverSwitchNote?.title)
        assertEquals("Couldn’t sign in to Studio", authStore.state.home?.serverSwitchNote?.detail)
        effects.skipInFlightEffects()
    }
}
