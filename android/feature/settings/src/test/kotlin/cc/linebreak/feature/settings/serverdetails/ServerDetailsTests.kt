package cc.linebreak.feature.settings.serverdetails

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.settings.Locked
import cc.linebreak.feature.settings.serverdetails.ServerDetailsFeature.Action
import cc.linebreak.feature.settings.serverdetails.ServerDetailsFeature.SignIn
import cc.linebreak.feature.settings.serverdetails.ServerDetailsFeature.State
import cc.linebreak.server.HarnessInfo
import cc.linebreak.server.HarnessStatus
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKAccount
import cc.linebreak.server.model.LiNEBREAKAutocompleteSkill
import cc.linebreak.server.model.LiNEBREAKMCPServer
import cc.linebreak.server.model.LiNEBREAKMCPServer.Status
import cc.linebreak.server.model.LiNEBREAKOAuthAttempt
import cc.linebreak.server.model.LiNEBREAKOAuthStatus
import cc.linebreak.server.model.LiNEBREAKServerCapabilities
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.net.URI
import kotlin.time.Duration.Companion.seconds

class ServerDetailsTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "http://127.0.0.1:4096", username = "linebreak", password = "secret")

    private val capabilities = LiNEBREAKServerCapabilities(
        location = "/Users/kit",
        mcpServers = listOf(
            LiNEBREAKMCPServer(name = "github", status = Status.Connected, integrationID = null),
            LiNEBREAKMCPServer(name = "playwright", status = Status.Disabled, integrationID = null),
        ),
        skills = listOf(LiNEBREAKAutocompleteSkill(id = "puckett", name = "puckett", description = "Interface Craft")),
        accounts = listOf(LiNEBREAKAccount(integrationID = "openai", provider = "OpenAI", label = "default", method = LiNEBREAKAccount.Method.OAuth)),
    )

    private val needsAuth = LiNEBREAKServerCapabilities(
        location = null,
        mcpServers = listOf(LiNEBREAKMCPServer(name = "linear", status = Status.NeedsAuth("Sign in"), integrationID = "linear")),
        skills = emptyList(),
        accounts = emptyList(),
    )

    @Test fun loadsOnceOnAppear() = runTest {
        val store = TestStore(State(server), ServerDetailsFeature(), this) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(serverCapabilities = { capabilities })
        }
        store.send(Action.Task) { it.copy(isLoading = true) }
        store.receive(Action.Loaded(capabilities)) { it.copy(isLoading = false, capabilities = capabilities) }
        store.send(Action.Task)
        store.finish()
    }

    @Test fun loadsCatalogsForEachReadyHarnessAndScopesTheSelectedTray() = runTest {
        val codex = HarnessInfo("codex", "Codex", null, HarnessStatus.Ready, emptyList())
        val claude = HarnessInfo("claude", "Claude", null, HarnessStatus.Ready, emptyList())
        val authRequired = HarnessInfo("opencode", "OpenCode", null, HarnessStatus.AuthRequired, emptyList())
        val unavailable = HarnessInfo("agy", "AntiGravity", null, HarnessStatus.Unavailable, emptyList())
        val selected = server.withHarness(claude)
        val reads = Locked(emptyList<String>())
        val details = listOf(
            ServerDetailsFeature.HarnessDetails(codex, capabilities),
            ServerDetailsFeature.HarnessDetails(claude, error = "Catalog unavailable"),
            ServerDetailsFeature.HarnessDetails(authRequired),
            ServerDetailsFeature.HarnessDetails(unavailable),
        )
        val store = TestStore(State(selected), ServerDetailsFeature(), this) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                harnesses = { gateway ->
                    assertEquals(server, gateway)
                    listOf(codex, claude, authRequired, unavailable)
                },
                serverCapabilities = { target ->
                    reads.update { it + requireNotNull(target.harnessID) }
                    if (target.harnessID == claude.id) throw LiNEBREAKClientError("Catalog unavailable")
                    capabilities
                },
            )
        }
        store.send(Action.Task) { it.copy(isLoading = true) }
        store.receive(Action.HarnessesLoaded(details)) { it.copy(isLoading = false, harnesses = details) }
        assertEquals(setOf(codex.id, claude.id), reads.value.toSet())
        store.send(Action.HarnessTrayTapped(unavailable.id, ServerDetailsFeature.Tray.Skills))
        store.send(Action.HarnessTrayTapped(codex.id, ServerDetailsFeature.Tray.Mcp)) {
            it.copy(tray = ServerDetailsFeature.Tray.Mcp, trayHarnessID = codex.id)
        }
        assertEquals(server.withHarness(codex), store.state.catalogServer)
        assertEquals(capabilities, store.state.currentCapabilities)
        store.finish()
    }

    @Test fun loadFailureKeepsTheError() = runTest {
        val store = TestStore(State(server), ServerDetailsFeature(), this) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(serverCapabilities = { throw LiNEBREAKClientError("Offline") })
        }
        store.send(Action.Task) { it.copy(isLoading = true) }
        store.receive(Action.LoadFailed("Offline")) { it.copy(isLoading = false, error = "Offline") }
        store.finish()
    }

    @Test fun connectingAnMCPServerRereadsTheList() = runTest {
        val calls = Locked(listOf<String>())
        val reloaded = capabilities.copy(
            mcpServers = capabilities.mcpServers.mapIndexed { index, mcp -> if (index == 1) mcp.copy(status = Status.Connected) else mcp },
        )
        val store = TestStore(State(server, capabilities = capabilities), ServerDetailsFeature(), this) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                setMCPConnected = { _, name, isConnected -> calls.update { it + "$name:$isConnected" } },
                serverCapabilities = { reloaded },
            )
        }
        store.send(Action.ConnectTapped("playwright")) { it.copy(changingMCP = setOf("playwright")) }
        store.receive(Action.MCPChanged("playwright")) { it.copy(changingMCP = emptySet(), isLoading = true) }
        store.receive(Action.Loaded(reloaded)) { it.copy(isLoading = false, capabilities = reloaded) }
        store.finish()
        assertEquals(listOf("playwright:true"), calls.value)
    }

    @Test fun failedMCPChangeSaysWhich() = runTest {
        val store = TestStore(State(server, capabilities = capabilities), ServerDetailsFeature(), this) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                setMCPConnected = { _, _, _ -> throw LiNEBREAKClientError("404") },
                serverCapabilities = { capabilities },
            )
        }
        store.send(Action.DisconnectTapped("github")) { it.copy(changingMCP = setOf("github")) }
        store.receive(Action.MCPChangeFailed("github", "404")) {
            it.copy(changingMCP = emptySet(), mcpError = "Couldn’t change github", isLoading = true)
        }
        store.receive(Action.Loaded(capabilities)) { it.copy(isLoading = false) }
        store.finish()
    }

    @Test fun problemsListSignInFirstAndHideWhileConnecting() {
        var state = State(
            server,
            capabilities = LiNEBREAKServerCapabilities(
                location = null,
                mcpServers = listOf(
                    LiNEBREAKMCPServer(name = "sentry", status = Status.Failed("exited"), integrationID = null),
                    LiNEBREAKMCPServer(name = "github", status = Status.Connected, integrationID = null),
                    LiNEBREAKMCPServer(name = "linear", status = Status.NeedsAuth("Sign in"), integrationID = "linear"),
                ),
                skills = emptyList(),
                accounts = emptyList(),
            ),
        )
        assertEquals(listOf("linear", "sentry"), state.problems.map { it.name })
        state = state.copy(changingMCP = setOf("sentry"))
        assertEquals(listOf("linear"), state.problems.map { it.name })
        assertEquals(Status.Pending, state.mcpServers.first { it.name == "sentry" }.status)
    }

    @Test fun signInOpensThePageWaitsForItThenConnects() = runTest {
        val clock = TestClock()
        val opened = Locked(listOf<URI>())
        val polls = Locked(0)
        val connected = Locked(listOf<String>())
        val attempt = LiNEBREAKOAuthAttempt(attemptID = "att_1", url = URI("https://linear.app/oauth"), instructions = "", mode = LiNEBREAKOAuthAttempt.Mode.Auto)
        val after = needsAuth.copy(mcpServers = needsAuth.mcpServers.map { it.copy(status = Status.Connected) })
        val store = TestStore(State(server, capabilities = needsAuth), ServerDetailsFeature(), this) {
            this[Clock] = clock
            this[OpenURLClient] = OpenURLClient { url -> opened.update { it + url } }
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                startIntegrationOAuth = { _, id ->
                    assertEquals("linear", id)
                    attempt
                },
                integrationOAuthStatus = { _, _, _ ->
                    polls.update { it + 1 }
                    if (polls.value >= 2) LiNEBREAKOAuthStatus.Complete else LiNEBREAKOAuthStatus.Pending
                },
                setMCPConnected = { _, name, _ -> connected.update { it + name } },
                serverCapabilities = { after },
            )
        }
        val signIn = SignIn(mcp = "linear", integrationID = "linear", attempt = attempt)
        store.send(Action.SignInTapped("linear")) { it.copy(changingMCP = setOf("linear"), signingIn = "linear") }
        store.receive(Action.SignInStarted(signIn)) { it.copy(signIn = signIn) }
        clock.advance(4.seconds)
        store.receive(Action.SignInFinished("linear", LiNEBREAKOAuthStatus.Complete)) { it.copy(signIn = null, signingIn = null) }
        store.receive(Action.MCPChanged("linear")) { it.copy(changingMCP = emptySet(), isLoading = true) }
        store.receive(Action.Loaded(after)) { it.copy(isLoading = false, capabilities = after) }
        store.finish()
        assertEquals(listOf(attempt.url), opened.value)
        assertEquals(listOf("linear"), connected.value)
    }

    @Test fun codeSignInCanBeCancelled() = runTest {
        val cancelled = Locked(listOf<String>())
        val attempt = LiNEBREAKOAuthAttempt(attemptID = "att_2", url = URI("https://example.com/device"), instructions = "Paste the code", mode = LiNEBREAKOAuthAttempt.Mode.Code)
        val store = TestStore(State(server, capabilities = needsAuth), ServerDetailsFeature(), this) {
            this[OpenURLClient] = OpenURLClient { }
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                startIntegrationOAuth = { _, _ -> attempt },
                cancelIntegrationOAuth = { _, _, id -> cancelled.update { it + id } },
            )
        }
        store.send(Action.SignInTapped("linear")) { it.copy(changingMCP = setOf("linear"), signingIn = "linear") }
        store.receive(Action.SignInStarted(SignIn(mcp = "linear", integrationID = "linear", attempt = attempt))) {
            it.copy(signIn = SignIn(mcp = "linear", integrationID = "linear", attempt = attempt), awaitingCode = true)
        }
        store.send(Action.CodeCancelled) {
            it.copy(awaitingCode = false, signIn = null, signingIn = null, changingMCP = emptySet())
        }
        store.finish()
        assertEquals(listOf("att_2"), cancelled.value)
    }

    @Test fun failedSignInSaysWhich() = runTest {
        val store = TestStore(State(server, capabilities = needsAuth), ServerDetailsFeature(), this) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(startIntegrationOAuth = { _, _ -> throw LiNEBREAKClientError("nope") })
        }
        store.send(Action.SignInTapped("linear")) { it.copy(changingMCP = setOf("linear"), signingIn = "linear") }
        store.receive(Action.SignInFinished("linear", LiNEBREAKOAuthStatus.Failed("nope"))) {
            it.copy(changingMCP = emptySet(), signingIn = null, mcpError = "Couldn’t sign in to linear")
        }
        store.finish()
    }

    @Test fun brandsUseKnownMarksElseMonograms() {
        val github = ServerBrand.mcp("github-enterprise") { true }
        assertEquals("GitHub", github.name)
        assertEquals("mcp-github", github.asset)
        val custom = ServerBrand.mcp("browser-control") { true }
        assertNull(custom.asset)
        assertEquals("BC", custom.monogram)
        assertEquals("Ex", ServerBrand.monogram("exa"))
        assertEquals("Monogram colours are stable", custom, ServerBrand.mcp("browser-control") { true })
    }

    @Test fun leavingThePageStopsSignInPolling() = runTest {
        val clock = TestClock()
        val polls = Locked(0)
        val cancelled = Locked(listOf<String>())
        val attempt = LiNEBREAKOAuthAttempt(attemptID = "att_3", url = URI("https://linear.app/oauth"), instructions = "", mode = LiNEBREAKOAuthAttempt.Mode.Auto)
        val store = TestStore(State(server, capabilities = needsAuth), ServerDetailsFeature(), this) {
            this[Clock] = clock
            this[OpenURLClient] = OpenURLClient { }
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                startIntegrationOAuth = { _, _ -> attempt },
                integrationOAuthStatus = { _, _, _ ->
                    polls.update { it + 1 }
                    LiNEBREAKOAuthStatus.Pending
                },
                cancelIntegrationOAuth = { _, _, id -> cancelled.update { it + id } },
            )
        }
        store.send(Action.SignInTapped("linear")) { it.copy(changingMCP = setOf("linear"), signingIn = "linear") }
        store.receive(Action.SignInStarted(SignIn(mcp = "linear", integrationID = "linear", attempt = attempt))) {
            it.copy(signIn = SignIn(mcp = "linear", integrationID = "linear", attempt = attempt))
        }
        clock.advance(2.seconds)
        store.send(Action.Disappeared) { it.copy(changingMCP = emptySet(), signingIn = null, signIn = null) }
        val pollsAtLeave = polls.value
        clock.advance(60.seconds)
        store.finish()
        assertEquals(pollsAtLeave, polls.value)
        assertEquals(listOf("att_3"), cancelled.value)
    }

    @Test fun leavingWhileLoadingCancelsTheRead() = runTest {
        val store = TestStore(State(server), ServerDetailsFeature(), this) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                serverCapabilities = {
                    delay(60.seconds)
                    capabilities
                },
            )
        }
        store.send(Action.Task) { it.copy(isLoading = true) }
        store.send(Action.Disappeared) { it.copy(isLoading = false) }
        store.finish()
    }
}
