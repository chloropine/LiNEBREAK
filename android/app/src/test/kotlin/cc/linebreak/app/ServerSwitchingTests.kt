package cc.linebreak.app

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.drawer.HomeFeature
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.ServerSharedKeys
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * The `AppFeature` part. A `Shared` here is a reference, so shared values are checked after the
 * step.
 */
class ServerSwitchingTests {
    @get:Rule val isolation = TestIsolationRule()

    private val shared = AppTestShared()
    private lateinit var effects: CoroutineScope
    private val snapshot = emptySnapshot

    private fun TestScope.store(
        state: AppFeature.State,
        dependencies: DependencyValues.Builder.() -> Unit = {},
    ): TestStore<AppFeature.State, AppFeature.Action> {
        effects = detachedScope(coroutineContext)
        return shared.appStore(state, effects, dependencies)
    }

    private fun home(server: LiNEBREAKServer, snapshot: LiNEBREAKHomeSnapshot = this.snapshot): HomeFeature.State =
        shared.run { HomeFeature.State(server, snapshot) }

    private fun delegate(action: HomeFeature.DelegateAction) = AppFeature.Action.Home(HomeFeature.Action.Delegate(action))

    private val savedServer get() = shared.run { shared(ServerSharedKeys.savedServer).value }
    private val savedServers get() = shared.run { shared(ServerSharedKeys.savedServers).value }
    private fun save(server: LiNEBREAKServer?) = shared.run { shared(ServerSharedKeys.savedServer).set(server) }
    private fun saveAll(servers: List<LiNEBREAKServer>) = shared.run { shared(ServerSharedKeys.savedServers).set(servers) }

    private fun connected(server: LiNEBREAKServer) = shared.appState().copy(connection = AppFeature.State.Connection.Connected, home = home(server))

    // MARK: Names

    @Test
    fun renamingInPlaceKeepsHomeAndPersistsTheName() = runTest {
        val laptop = LiNEBREAKServer(url = "http://192.168.1.20:4096", username = "linebreak", password = "a")
        val studio = LiNEBREAKServer(url = "http://10.0.0.4:4096", username = "linebreak", password = "b")
        val state = connected(laptop)
        save(laptop)
        saveAll(listOf(laptop, studio))
        val store = store(state)

        val renamed = laptop.copy(name = "Work Mac")
        store.send(delegate(HomeFeature.DelegateAction.ServerRenamed(laptop, "  Work Mac "))) {
            it.copy(home = it.home?.withServer(renamed))
        }
        assertEquals(renamed, savedServer)
        assertEquals(listOf(renamed, studio), savedServers)
        // Blank goes back to the default name.
        store.send(delegate(HomeFeature.DelegateAction.ServerRenamed(renamed, ""))) {
            it.copy(home = it.home?.withServer(laptop))
        }
        assertEquals(laptop, savedServer)
        assertEquals(listOf(laptop, studio), savedServers)
        // Another saved server renames without touching Home.
        val renamedStudio = studio.copy(name = "Studio")
        store.send(delegate(HomeFeature.DelegateAction.ServerRenamed(studio, "Studio")))
        assertEquals(listOf(laptop, renamedStudio), savedServers)
        store.finish()
    }

    @Test
    fun rePairingKeepsTheSavedNameAndHeaders() = runTest {
        val saved = LiNEBREAKServer(
            url = "http://10.0.10.26:4196", username = "linebreak", password = "1780000000.old",
            name = "Studio", headers = listOf(LiNEBREAKServer.Header("X-Proxy", "1")),
        )
        val paired = LiNEBREAKServer(url = saved.url, username = "linebreak", password = "1790000000.new")
        saveAll(listOf(saved))
        val state = shared.appState()
        val store = store(state) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(redeemPairing = { paired }, health = {}, homeSnapshot = { snapshot })
        }
        store.exhaustive = false
        store.send(AppFeature.Action.PairingCodeScanned("http://10.0.10.26:4196/auth/connect/abc"))
        store.receiveCase<AppFeature.Action.PairingRedeemed> { it.copy(serverName = "Studio", headers = saved.headers) }
        store.receiveCase<AppFeature.Action.HealthResponse>()
        store.receiveCase<AppFeature.Action.HomeResponse>()
        assertEquals(paired.password, savedServer?.password)
        assertEquals("Studio", savedServer?.name)
        assertEquals(listOf("Studio"), savedServers.map { it.name })
        assertEquals(saved.headers, savedServers.firstOrNull()?.headers)
        effects.skipInFlightEffects()
    }

    // MARK: Switching

    @Test
    fun aSwitchFromSettingsStaysInSettings() = runTest {
        val laptop = LiNEBREAKServer(url = "http://192.168.1.20:4096", username = "linebreak", password = "a")
        val studio = LiNEBREAKServer(url = "http://10.0.0.4:4096", username = "linebreak", password = "b", name = "Studio")
        val state = shared.appState().copy(
            connection = AppFeature.State.Connection.Connected,
            home = shared.run { home(laptop).showingSettings() },
        )
        saveAll(listOf(laptop, studio))
        val store = store(state) {
            this[Clock] = TestClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(health = {}, homeSnapshot = { snapshot }, archivedSessions = { _, _, _ -> emptyList() })
        }
        store.exhaustive = false
        store.send(delegate(HomeFeature.DelegateAction.ServerSwitchTapped(studio))) { it.copy(home = it.home?.copy(switchingTo = studio)) }
        assertEquals("Settings stays up while the switch connects", true, store.state.home?.isSettingsShown)
        store.receiveCase<AppFeature.Action.HealthResponse>()
        store.receiveCase<AppFeature.Action.HomeResponse>()
        assertEquals(studio.persistenceID, store.state.home?.server?.persistenceID)
        assertNull(store.state.home?.switchingTo)
        assertEquals("and on the new server's Home", true, store.state.home?.isSettingsShown)
        effects.skipInFlightEffects()
    }

    @Test
    fun editingFromTheDrawerOpensTheFormOverHome() = runTest {
        val studio = LiNEBREAKServer(
            url = "https://studio.example", username = "linebreak", password = "b",
            name = "Studio", headers = listOf(LiNEBREAKServer.Header("CF-Access-Client-Id", "id")),
        )
        val state = connected(studio)
        saveAll(listOf(studio))
        val store = store(state)

        store.send(delegate(HomeFeature.DelegateAction.EditServerRequested(studio))) {
            it.copy(
                editingSavedServer = studio,
                isEditingServer = true,
                serverURL = studio.url,
                username = studio.username,
                password = studio.password,
                serverName = "Studio",
                headers = studio.headers,
            )
        }
        assertEquals(studio, store.state.server)
        // Cancelling leaves Home and its connection as they were.
        store.send(AppFeature.Action.CancelEditingTapped) { it.copy(isEditingServer = false, editingSavedServer = null) }
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        store.finish()
    }

    @Test
    fun editingTheServerInUseToANewAddressReconnectsInsteadOfKeepingItsHome() = runTest {
        val laptop = LiNEBREAKServer(url = "http://192.168.1.20:4096", username = "linebreak", password = "a")
        saveAll(listOf(laptop))
        // The server in use, open in its form with a new port: a new persistence ID, but still the server in use.
        val state = connected(laptop).copy(editingSavedServer = laptop, isEditingServer = true).load(laptop)
            .copy(serverURL = "http://192.168.1.20:4097")
        val store = store(state) { this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(health = { throw LiNEBREAKClientError("Offline") }) }
        store.exhaustive = false
        store.send(AppFeature.Action.ConnectButtonTapped)
        assertNull("The stale Home ends; the edited address connects afresh", store.state.home)
        assertEquals(AppFeature.State.Connection.Connecting, store.state.connection)
        store.receiveCase<AppFeature.Action.HealthResponse>()
        effects.skipInFlightEffects()
    }

    @Test
    fun cancellingAFailedNewServerKeepsTheServerInUse() = runTest {
        val laptop = LiNEBREAKServer(url = "http://192.168.1.20:4096", username = "linebreak", password = "a")
        save(laptop)
        saveAll(listOf(laptop))
        val state = connected(laptop).copy(isEditingServer = true, serverURL = "http://10.0.0.9:9", password = "")
        val store = store(state) { this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(health = { throw LiNEBREAKClientError("Offline") }) }
        store.exhaustive = false
        store.send(AppFeature.Action.ConnectButtonTapped)
        store.receiveCase<AppFeature.Action.HealthResponse>()
        assertNotNull("The form shows the error", store.state.errorMessage)
        assertEquals("over the Home it kept", laptop, store.state.home?.server)
        assertNull(store.state.home?.switchingTo)
        store.send(AppFeature.Action.CancelEditingTapped)
        assertEquals(laptop, store.state.home?.server)
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        assertEquals(laptop, savedServer)
        // Cancelling before the attempt ends turns back to the server in use.
        store.send(delegate(HomeFeature.DelegateAction.AddServerRequested))
        store.send(AppFeature.Action.ServerURLChanged("http://10.0.0.9:9"))
        store.send(AppFeature.Action.ConnectButtonTapped)
        store.send(AppFeature.Action.CancelEditingTapped)
        assertEquals(laptop, store.state.home?.server)
        assertNull(store.state.home?.switchingTo)
        assertNull(store.state.connectionAttempt)
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        effects.skipInFlightEffects()
    }

    @Test
    fun aServerFormFromSettingsOpensOverIt() = runTest {
        // Settings is an overlay on Home, not a sheet: the form presents over it, and Cancel returns to the server page.
        val laptop = LiNEBREAKServer(url = "http://192.168.1.20:4096", username = "linebreak", password = "a")
        val state = shared.appState().copy(
            connection = AppFeature.State.Connection.Connected,
            home = shared.run { home(laptop).showingSettings() },
        )
        saveAll(listOf(laptop))
        val store = store(state)
        store.exhaustive = false
        store.send(delegate(HomeFeature.DelegateAction.EditServerRequested(laptop)))
        assertTrue(store.state.isEditingServer)
        assertEquals("Settings stays beneath the form", true, store.state.home?.isSettingsShown)
        store.send(delegate(HomeFeature.DelegateAction.PairServerRequested))
        assertTrue(store.state.isScanningPairingCode)
        assertEquals(true, store.state.home?.isSettingsShown)
        effects.skipInFlightEffects()
    }

    @Test
    fun addingFromTheDrawerOpensTheFormOrScannerOverHome() = runTest {
        val laptop = LiNEBREAKServer(url = "http://192.168.1.20:4096", username = "linebreak", password = "a")
        saveAll(listOf(laptop))
        val state = connected(laptop).load(laptop)
        val store = store(state)

        store.send(delegate(HomeFeature.DelegateAction.PairServerRequested)) { it.copy(isScanningPairingCode = true) }
        store.send(AppFeature.Action.ScannerDismissed) { it.copy(isScanningPairingCode = false) }
        store.send(delegate(HomeFeature.DelegateAction.AddServerRequested)) {
            it.copy(isEditingServer = true, serverURL = "", username = "", password = "")
        }
        assertEquals(AppFeature.State.Connection.Connected, store.state.connection)
        assertNotNull(store.state.home)
        store.finish()
    }

    @Test
    fun removingFromTheDrawerForgetsAnotherServerButNotTheOneInUse() = runTest {
        val laptop = LiNEBREAKServer(url = "http://192.168.1.20:4096", username = "linebreak", password = "a")
        val studio = LiNEBREAKServer(url = "http://10.0.0.4:4096", username = "linebreak", password = "b")
        val state = connected(laptop)
        saveAll(listOf(laptop, studio))
        val store = store(state)
        store.exhaustive = false

        store.send(delegate(HomeFeature.DelegateAction.ServerRemovalConfirmed(laptop)))
        store.send(delegate(HomeFeature.DelegateAction.ServerRemovalConfirmed(studio)))
        store.receiveCase<AppFeature.Action.ServerDeleted>()
        assertEquals(listOf(laptop), savedServers)
        assertEquals(laptop, store.state.home?.server)
        effects.skipInFlightEffects()
    }

    // MARK: Headers

    @Test
    fun theFormDropsBlankHeaderRowsAndNamesAnInvalidOne() {
        var state = shared.appState().copy(
            serverURL = "https://studio.example",
            headers = listOf(LiNEBREAKServer.Header(" X-Proxy ", " 1 "), LiNEBREAKServer.Header("", "")),
        )
        assertEquals(listOf(LiNEBREAKServer.Header("X-Proxy", "1")), state.server.headers)
        assertNull(state.headerProblem)

        state = state.copy(headers = state.headers + LiNEBREAKServer.Header("Bad Name", "x"))
        assertEquals("“Bad Name” isn’t a valid header name", state.headerProblem)

        state = state.copy(headers = listOf(LiNEBREAKServer.Header("X-Proxy", "a\nInjected: b")))
        assertEquals("The value of X-Proxy can’t contain a line break", state.headerProblem)
    }
}
