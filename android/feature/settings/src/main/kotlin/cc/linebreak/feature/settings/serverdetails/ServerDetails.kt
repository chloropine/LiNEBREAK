package cc.linebreak.feature.settings.serverdetails

import cc.linebreak.core.strings.localized
import cc.linebreak.feature.settings.R
import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DependencyKey
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.log.AppLog
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.Reducer
import cc.linebreak.core.store.cancellable
import cc.linebreak.server.HarnessInfo
import cc.linebreak.server.HarnessStatus
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKMCPServer
import cc.linebreak.server.model.LiNEBREAKOAuthAttempt
import cc.linebreak.server.model.LiNEBREAKOAuthStatus
import cc.linebreak.server.model.LiNEBREAKServerCapabilities
import cc.linebreak.server.retry.NetworkRetry
import cc.linebreak.server.retry.RetryPolicy
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Settings › Developer › Server Details: the server's MCP servers, provider sign-ins and skills as
 * three tiles that open into trays, with problems as banners on top. One read of each, for the
 * server's own folder. Effects are keyed by the server and cancelled by [Action.Disappeared] and by
 * SettingsFeature's `ifLet`, which keeps server-side sign-in cleanup alive.
 */
class ServerDetailsFeature : Reducer<ServerDetailsFeature.State, ServerDetailsFeature.Action> {
    /** What a tray shows: a tile's full list, or one MCP server. */
    sealed interface Tray {
        val id: String

        data object Mcp : Tray {
            override val id: String get() = "mcp"
        }

        data object Accounts : Tray {
            override val id: String get() = "accounts"
        }

        data object Skills : Tray {
            override val id: String get() = "skills"
        }

        data class Server(val name: String) : Tray {
            override val id: String get() = "server:$name"
        }
    }

    /** An integration sign-in in flight for an MCP server that needs one. */
    data class SignIn(val mcp: String, val integrationID: String, val attempt: LiNEBREAKOAuthAttempt)

    data class HarnessDetails(
        val harness: HarnessInfo,
        val capabilities: LiNEBREAKServerCapabilities? = null,
        val error: String? = null,
    )

    data class State(
        val server: LiNEBREAKServer,
        val capabilities: LiNEBREAKServerCapabilities? = null,
        val harnesses: List<HarnessDetails>? = null,
        val trayHarnessID: String? = null,
        val isLoading: Boolean = false,
        val error: String? = null,
        /**
         * MCP servers waiting on Connect, Retry, Disconnect or a sign-in: shown as connecting
         * until the server answers.
         */
        val changingMCP: Set<String> = emptySet(),
        val mcpError: String? = null,
        val tray: Tray? = null,
        /** The MCP server a sign-in runs for, from the tap until it settles. */
        val signingIn: String? = null,
        val signIn: SignIn? = null,
        /** The sign-in page shows a code to paste back (`code` mode). */
        val awaitingCode: Boolean = false,
    ) {
        private val trayHarness: HarnessDetails?
            get() = harnesses?.firstOrNull { it.harness.id == trayHarnessID }

        val catalogServer: LiNEBREAKServer
            get() = trayHarness?.let { server.withHarness(it.harness) }
                ?: trayHarnessID?.let { server.copy(harnessID = it, harness = null) }
                ?: server

        val currentCapabilities: LiNEBREAKServerCapabilities?
            get() = if (harnesses == null) capabilities else trayHarness?.capabilities

        /** The server as the person sees it, connecting while an action is in flight. */
        fun displayed(mcp: LiNEBREAKMCPServer): LiNEBREAKMCPServer =
            if (mcp.name in changingMCP) mcp.copy(status = LiNEBREAKMCPServer.Status.Pending) else mcp

        val mcpServers: List<LiNEBREAKMCPServer>
            get() = (currentCapabilities?.mcpServers ?: emptyList()).map(::displayed)

        /** Servers that need the person, as banners: sign-in first, then failures. */
        val problems: List<LiNEBREAKMCPServer>
            get() {
                val all = mcpServers
                return all.filter { it.status is LiNEBREAKMCPServer.Status.NeedsAuth } +
                    all.filter { it.status is LiNEBREAKMCPServer.Status.Failed }
            }
    }

    sealed interface Action {
        data object Task : Action
        /**
         * The page left the screen (or its server changed): stop loading and any sign-in so
         * nothing polls in the background.
         */
        data object Disappeared : Action
        data object RefreshPulled : Action
        data class Loaded(val capabilities: LiNEBREAKServerCapabilities) : Action
        data class HarnessesLoaded(val harnesses: List<HarnessDetails>) : Action
        data class LoadFailed(val message: String) : Action
        data class TrayChanged(val tray: Tray?) : Action
        data class HarnessTrayTapped(val harnessID: String, val tray: Tray) : Action
        /** Connect an Off server, or Retry a failed one. */
        data class ConnectTapped(val name: String) : Action
        data class DisconnectTapped(val name: String) : Action
        data class SignInTapped(val name: String) : Action
        data class MCPChanged(val name: String) : Action
        data class MCPChangeFailed(val name: String, val message: String) : Action
        data class SignInStarted(val signIn: SignIn) : Action
        data class SignInFinished(val name: String, val status: LiNEBREAKOAuthStatus) : Action
        data class CodeSubmitted(val code: String) : Action
        data object CodeCancelled : Action

        companion object {
            fun primaryAction(mcp: LiNEBREAKMCPServer): Action? = when (mcp.status) {
                is LiNEBREAKMCPServer.Status.NeedsAuth -> SignInTapped(mcp.name)
                LiNEBREAKMCPServer.Status.Connected -> DisconnectTapped(mcp.name)
                LiNEBREAKMCPServer.Status.Pending -> null
                else -> ConnectTapped(mcp.name)
            }
        }
    }

    private enum class CancelKind { load, signIn }

    /** Keyed by the server, so a fresh page for another server never cancels or receives the old one's work. */
    private data class CancelID(val kind: CancelKind, val server: String)

    private fun loadID(state: State) = CancelID(CancelKind.load, state.server.scopeKey)
    private fun signInID(state: State) = CancelID(CancelKind.signIn, state.server.scopeKey)

    companion object {
        /** How long a sign-in waits for the page to finish (`auto` mode). */
        val signInPollInterval: Duration = 2.seconds
        const val signInPollLimit = 150
    }

    internal fun cancelSignIn(state: State): Effect<Action> {
        val signIn = state.signIn ?: return Effect.none()
        val server = state.catalogServer
        return Effect.run {
            try {
                dependency(LiNEBREAKClient).cancelIntegrationOAuth(server, signIn.integrationID, signIn.attempt.attemptID)
            } catch (_: LiNEBREAKClientError) {
            }
        }
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> = when (action) {
        Action.Task ->
            if (state.capabilities != null || state.harnesses != null || state.isLoading) Reduced(state) else load(state)

        Action.Disappeared -> {
            var next = state.copy(isLoading = false, signIn = null, awaitingCode = false)
            state.signingIn?.let { name ->
                next = next.copy(changingMCP = next.changingMCP - name, signingIn = null)
            }
            Reduced(
                next,
                Effect.merge(
                    Effect.cancel(loadID(state)),
                    Effect.cancel(signInID(state)),
                    cancelSignIn(state),
                ),
            )
        }

        Action.RefreshPulled -> load(state)

        is Action.Loaded -> Reduced(
            state.copy(
                isLoading = false,
                error = null,
                capabilities = if (state.capabilities != action.capabilities) action.capabilities else state.capabilities,
            ),
        )

        is Action.HarnessesLoaded -> Reduced(state.copy(isLoading = false, error = null, harnesses = action.harnesses))

        is Action.HarnessTrayTapped -> {
            val harness = state.harnesses?.firstOrNull { it.harness.id == action.harnessID }
            if (harness?.capabilities == null) Reduced(state)
            else Reduced(state.copy(tray = action.tray, trayHarnessID = action.harnessID, mcpError = null))
        }

        is Action.LoadFailed -> Reduced(state.copy(isLoading = false, error = action.message))

        is Action.TrayChanged ->
            Reduced(if (state.tray != action.tray) state.copy(tray = action.tray) else state)

        is Action.ConnectTapped -> setConnected(state, action.name, true)

        is Action.DisconnectTapped -> setConnected(state, action.name, false)

        is Action.SignInTapped -> signInTapped(state, action.name)

        is Action.SignInStarted -> {
            val signIn = action.signIn
            val next = state.copy(signIn = signIn)
            val open: Effect<Action> = Effect.run { _ -> dependency(OpenURLClient).open(signIn.attempt.url) }
            if (signIn.attempt.mode != LiNEBREAKOAuthAttempt.Mode.Auto) {
                Reduced(next.copy(awaitingCode = true), open)
            } else {
                val server = state.catalogServer
                Reduced(
                    next,
                    Effect.merge(
                        open,
                        Effect.run<Action> { send ->
                            val status = NetworkRetry.policy.withValue(RetryPolicy.once) { poll(server, signIn) }
                            send(Action.SignInFinished(signIn.mcp, status))
                        }.cancellable(signInID(state), cancelInFlight = true),
                    ),
                )
            }
        }

        is Action.CodeSubmitted -> {
            val signIn = state.signIn
            if (signIn == null || !state.awaitingCode) {
                Reduced(state)
            } else {
                val server = state.catalogServer
                val trimmed = action.code.trim()
                Reduced(
                    state.copy(awaitingCode = false),
                    Effect.run<Action> { send ->
                        try {
                            dependency(LiNEBREAKClient).completeIntegrationOAuth(server, signIn.integrationID, signIn.attempt.attemptID, trimmed)
                            send(Action.SignInFinished(signIn.mcp, LiNEBREAKOAuthStatus.Complete))
                        } catch (error: LiNEBREAKClientError) {
                            send(Action.SignInFinished(signIn.mcp, LiNEBREAKOAuthStatus.Failed(error.message)))
                        }
                    }.cancellable(signInID(state), cancelInFlight = true),
                )
            }
        }

        Action.CodeCancelled -> {
            val signIn = state.signIn
            if (signIn == null) {
                Reduced(state)
            } else {
                val server = state.catalogServer
                Reduced(
                    state.copy(
                        awaitingCode = false,
                        signIn = null,
                        signingIn = null,
                        changingMCP = state.changingMCP - signIn.mcp,
                    ),
                    Effect.merge(
                        Effect.cancel(signInID(state)),
                        Effect.run { _ ->
                            try {
                                dependency(LiNEBREAKClient).cancelIntegrationOAuth(server, signIn.integrationID, signIn.attempt.attemptID)
                            } catch (_: LiNEBREAKClientError) {
                            }
                        },
                    ),
                )
            }
        }

        is Action.SignInFinished -> {
            val next = state.copy(signIn = null, signingIn = null, awaitingCode = false)
            if (action.status != LiNEBREAKOAuthStatus.Complete) {
                AppLog.network.notice("MCP sign-in ended without completing")
                Reduced(
                    next.copy(
                        changingMCP = next.changingMCP - action.name,
                        mcpError = localized(R.string.settings_server_details_sign_in_failed, action.name),
                    ),
                )
            } else {
                Reduced(next, changeConnection(state.catalogServer, action.name, true))
            }
        }

        is Action.MCPChanged -> load(state.copy(changingMCP = state.changingMCP - action.name))

        is Action.MCPChangeFailed -> {
            AppLog.network.notice("MCP connection change failed: ${action.message.length} chars")
            load(
                state.copy(
                    changingMCP = state.changingMCP - action.name,
                    mcpError = localized(R.string.settings_server_details_mcp_change_failed, action.name),
                ),
            )
        }
    }

    private fun signInTapped(state: State, name: String): Reduced<State, Action> {
        if (name in state.changingMCP || state.signingIn != null) return Reduced(state)
        // No integration to sign in with: connecting runs the server's own auth.
        val integrationID = state.currentCapabilities?.mcpServers?.firstOrNull { it.name == name }?.integrationID
            ?: return setConnected(state, name, true)
        val server = state.catalogServer
        return Reduced(
            state.copy(changingMCP = state.changingMCP + name, signingIn = name, mcpError = null),
            Effect.merge(
                Effect.run { _ -> dependency(HapticsClient).play(Haptic.tap) },
                Effect.run<Action> { send ->
                    try {
                        val attempt = dependency(LiNEBREAKClient).startIntegrationOAuth(server, integrationID)
                        send(Action.SignInStarted(SignIn(name, integrationID, attempt)))
                    } catch (error: LiNEBREAKClientError) {
                        send(Action.SignInFinished(name, LiNEBREAKOAuthStatus.Failed(error.message)))
                    }
                }.cancellable(signInID(state), cancelInFlight = true),
            ),
        )
    }

    private fun setConnected(state: State, name: String, connected: Boolean): Reduced<State, Action> {
        if (name in state.changingMCP) return Reduced(state)
        return Reduced(
            state.copy(changingMCP = state.changingMCP + name, mcpError = null),
            Effect.merge(
                Effect.run { _ -> dependency(HapticsClient).play(Haptic.tap) },
                changeConnection(state.catalogServer, name, connected),
            ),
        )
    }

    private fun changeConnection(server: LiNEBREAKServer, name: String, connected: Boolean): Effect<Action> =
        Effect.run { send ->
            try {
                dependency(LiNEBREAKClient).setMCPConnected(server, name, connected)
                send(Action.MCPChanged(name))
            } catch (error: LiNEBREAKClientError) {
                send(Action.MCPChangeFailed(name, error.message))
            }
        }

    private suspend fun poll(server: LiNEBREAKServer, signIn: SignIn): LiNEBREAKOAuthStatus {
        val client = dependency(LiNEBREAKClient)
        val clock = dependency(Clock)
        repeat(signInPollLimit) {
            try {
                clock.sleep(signInPollInterval)
                val status = client.integrationOAuthStatus(server, signIn.integrationID, signIn.attempt.attemptID)
                if (status != LiNEBREAKOAuthStatus.Pending) return status
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // Keep polling: one failed check doesn't end the sign-in.
            }
        }
        return LiNEBREAKOAuthStatus.Expired
    }

    private fun load(state: State): Reduced<State, Action> {
        val server = state.server
        return Reduced(
            state.copy(isLoading = true),
            Effect.run<Action> { send ->
                try {
                    val client = dependency(LiNEBREAKClient)
                    if (client.hasHarnessRegistry) {
                        val gateway = server.withHarness(null)
                        val registry = client.harnesses(gateway)
                        val details = coroutineScope {
                            registry.map { harness ->
                                async {
                                    if (harness.status != HarnessStatus.Ready) {
                                        HarnessDetails(harness)
                                    } else {
                                        try {
                                            HarnessDetails(harness, client.serverCapabilities(gateway.withHarness(harness)))
                                        } catch (error: LiNEBREAKClientError) {
                                            HarnessDetails(harness, error = error.message)
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                        send(Action.HarnessesLoaded(details))
                    } else {
                        send(Action.Loaded(client.serverCapabilities(server)))
                    }
                } catch (error: LiNEBREAKClientError) {
                    send(Action.LoadFailed(error.message))
                }
            }.cancellable(loadID(state), cancelInFlight = true),
        )
    }
}

/**
 * Port of TCA's `@Dependency(\.openURL)` as Server Details uses it: opens a sign-in page in the
 * system browser. No other module offers a URL opener yet.
 */
class OpenURLClient(val open: suspend (URI) -> Unit) {
    companion object Key : DependencyKey<OpenURLClient> {
        override val liveValue: OpenURLClient by lazy {
            val context = dependency(AppContext)
            OpenURLClient { url ->
                withContext(Dispatchers.Main) {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, url.toString().toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: ActivityNotFoundException) {
                        AppLog.app.notice("No app opens the sign-in page")
                    }
                }
            }
        }
        override val testValue = OpenURLClient { throw AssertionError("Unimplemented: OpenURLClient.open") }
    }
}
