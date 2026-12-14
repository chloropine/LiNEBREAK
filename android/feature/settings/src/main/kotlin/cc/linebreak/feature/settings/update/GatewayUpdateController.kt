package cc.linebreak.feature.settings.update

import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.asContextElement
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.feature.system.update.SemVer
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKGatewayUpdateStatus
import cc.linebreak.server.model.LiNEBREAKServerInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class GatewayUpdateFailureKind {
    CheckFailed,
    SelfUpdateUnsupported,
    UpdateFailed,
    ReconnectTimedOut,
}

sealed interface GatewayUpdateStage {
    data object Idle : GatewayUpdateStage
    data object Checking : GatewayUpdateStage
    data object Unsupported : GatewayUpdateStage
    data class UpToDate(val currentVersion: String) : GatewayUpdateStage
    data class Available(val status: LiNEBREAKGatewayUpdateStatus) : GatewayUpdateStage
    data class ConfirmActiveSessions(val status: LiNEBREAKGatewayUpdateStatus) : GatewayUpdateStage
    data class Updating(val fromVersion: String, val toVersion: String) : GatewayUpdateStage
    data class Restarting(val fromVersion: String, val toVersion: String) : GatewayUpdateStage
    data class Updated(val fromVersion: String, val toVersion: String) : GatewayUpdateStage
    data class ManualRestartRequired(val fromVersion: String, val toVersion: String) : GatewayUpdateStage
    data class Failed(
        val kind: GatewayUpdateFailureKind,
        val status: LiNEBREAKGatewayUpdateStatus? = null,
        val fromVersion: String? = null,
        val toVersion: String? = null,
    ) : GatewayUpdateStage
}

/**
 * Drives checking, triggering, and waiting for a remote gateway self-update + restart for one
 * connected [LiNEBREAKServer].
 */
class GatewayUpdateController(
    private val server: LiNEBREAKServer,
    private val scope: CoroutineScope,
    private val client: () -> LiNEBREAKClient = { dependency(LiNEBREAKClient) },
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val maxPollAttempts: Int = DEFAULT_MAX_POLL_ATTEMPTS,
    private val onUpdated: () -> Unit = {},
) {
    private val _stage = MutableStateFlow<GatewayUpdateStage>(GatewayUpdateStage.Idle)
    val stage: StateFlow<GatewayUpdateStage> = _stage.asStateFlow()

    private var activeJob: Job? = null

    fun checkIfIdle() {
        if (_stage.value is GatewayUpdateStage.Idle) {
            check(refresh = false)
        }
    }

    fun check(refresh: Boolean = true) {
        when (_stage.value) {
            is GatewayUpdateStage.Updating,
            is GatewayUpdateStage.Restarting -> return
            else -> Unit
        }
        activeJob?.cancel()
        _stage.value = GatewayUpdateStage.Checking
        activeJob = scope.launch(DependencyValues.current.asContextElement()) {
            try {
                val status = client().gatewayUpdateStatus(server, refresh)
                _stage.value = when {
                    status.inProgress -> GatewayUpdateStage.Restarting(status.current, status.latest)
                    status.updateAvailable -> GatewayUpdateStage.Available(status)
                    else -> GatewayUpdateStage.UpToDate(status.current)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: LiNEBREAKClientError) {
                _stage.value = if (error.statusCode == 404) {
                    GatewayUpdateStage.Unsupported
                } else {
                    GatewayUpdateStage.Failed(GatewayUpdateFailureKind.CheckFailed)
                }
            } catch (_: Exception) {
                _stage.value = GatewayUpdateStage.Failed(GatewayUpdateFailureKind.CheckFailed)
            }
        }
    }

    fun startUpdate(allowActiveSessions: Boolean = false) {
        val status = when (val current = _stage.value) {
            is GatewayUpdateStage.Available -> current.status
            is GatewayUpdateStage.ConfirmActiveSessions -> current.status
            is GatewayUpdateStage.Failed -> current.status ?: return
            else -> return
        }
        if (!status.canSelfUpdate) {
            _stage.value = GatewayUpdateStage.Failed(
                GatewayUpdateFailureKind.SelfUpdateUnsupported,
                status = status,
                fromVersion = status.current,
                toVersion = status.latest,
            )
            return
        }
        if (status.activeSessions > 0 && !allowActiveSessions) {
            _stage.value = GatewayUpdateStage.ConfirmActiveSessions(status)
            return
        }

        activeJob?.cancel()
        _stage.value = GatewayUpdateStage.Updating(status.current, status.latest)
        activeJob = scope.launch(DependencyValues.current.asContextElement()) {
            val result = try {
                client().applyGatewayUpdate(server, allowActiveSessions)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: LiNEBREAKClientError) {
                when (error.statusCode) {
                    404 -> _stage.value = GatewayUpdateStage.Unsupported
                    409 -> if (!allowActiveSessions) {
                        _stage.value = GatewayUpdateStage.ConfirmActiveSessions(
                            status.copy(activeSessions = maxOf(status.activeSessions, 1)),
                        )
                    } else {
                        _stage.value = GatewayUpdateStage.Failed(
                            GatewayUpdateFailureKind.UpdateFailed,
                            status = status,
                            fromVersion = status.current,
                            toVersion = status.latest,
                        )
                    }
                    403, 422 -> _stage.value = GatewayUpdateStage.Failed(
                        GatewayUpdateFailureKind.SelfUpdateUnsupported,
                        status = status,
                        fromVersion = status.current,
                        toVersion = status.latest,
                    )
                    else -> _stage.value = GatewayUpdateStage.Failed(
                        GatewayUpdateFailureKind.UpdateFailed,
                        status = status,
                        fromVersion = status.current,
                        toVersion = status.latest,
                    )
                }
                return@launch
            } catch (_: Exception) {
                _stage.value = GatewayUpdateStage.Failed(
                    GatewayUpdateFailureKind.UpdateFailed,
                    status = status,
                    fromVersion = status.current,
                    toVersion = status.latest,
                )
                return@launch
            }

            if (!result.updated) {
                _stage.value = GatewayUpdateStage.UpToDate(result.to)
                return@launch
            }
            if (!result.restarting) {
                _stage.value = GatewayUpdateStage.ManualRestartRequired(result.from, result.to)
                return@launch
            }

            _stage.value = GatewayUpdateStage.Restarting(result.from, result.to)
            val confirmed = awaitGatewayReconnect(
                server, client(), pollIntervalMs, maxPollAttempts,
            ) { info ->
                info.version == result.to || SemVer.isNewer(info.version, result.from) ||
                    (result.pid > 0L && info.pid != result.pid && info.version != result.from)
            }?.version
            if (confirmed != null) {
                _stage.value = GatewayUpdateStage.Updated(result.from, confirmed)
                onUpdated()
            } else {
                _stage.value = GatewayUpdateStage.Failed(
                    GatewayUpdateFailureKind.ReconnectTimedOut,
                    status = status,
                    fromVersion = result.from,
                    toVersion = result.to,
                )
            }
        }
    }

    fun cancelActiveSessionsPrompt() {
        val confirm = _stage.value as? GatewayUpdateStage.ConfirmActiveSessions ?: return
        _stage.value = GatewayUpdateStage.Available(confirm.status)
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS: Long = 1_000L
        const val DEFAULT_MAX_POLL_ATTEMPTS: Int = 60
    }
}

internal suspend fun awaitGatewayReconnect(
    server: LiNEBREAKServer,
    client: LiNEBREAKClient,
    pollIntervalMs: Long = GatewayUpdateController.DEFAULT_POLL_INTERVAL_MS,
    maxPollAttempts: Int = GatewayUpdateController.DEFAULT_MAX_POLL_ATTEMPTS,
    matches: (LiNEBREAKServerInfo) -> Boolean,
): LiNEBREAKServerInfo? {
    repeat(maxPollAttempts) {
        delay(pollIntervalMs)
        val info = try {
            client.serverInfo(server)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (info != null && matches(info)) return info
    }
    return null
}
