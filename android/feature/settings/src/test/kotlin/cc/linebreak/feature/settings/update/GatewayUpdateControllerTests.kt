package cc.linebreak.feature.settings.update

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKGatewayUpdateResult
import cc.linebreak.server.model.LiNEBREAKGatewayUpdateStatus
import cc.linebreak.server.model.LiNEBREAKServerInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GatewayUpdateControllerTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "https://gateway.example", username = "u", password = "p")

    @Test
    fun checkTransitionsBetweenAvailableUpToDateAndUnsupported() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var response: () -> LiNEBREAKGatewayUpdateStatus = {
            LiNEBREAKGatewayUpdateStatus(
                current = "0.2.0",
                latest = "0.3.0",
                updateAvailable = true,
                canSelfUpdate = true,
                restartMode = "systemd",
            )
        }
        val client = LiNEBREAKClient.testValue.copy(
            gatewayUpdateStatus = { _, _ -> response() },
        )
        val controller = GatewayUpdateController(
            server = server,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            client = { client },
        )

        controller.check(refresh = false)
        advanceUntilIdle()
        val available = controller.stage.value as GatewayUpdateStage.Available
        assertEquals("0.3.0", available.status.latest)

        response = {
            LiNEBREAKGatewayUpdateStatus(
                current = "0.3.0",
                latest = "0.3.0",
                updateAvailable = false,
                canSelfUpdate = true,
            )
        }
        controller.check(refresh = true)
        advanceUntilIdle()
        assertEquals(GatewayUpdateStage.UpToDate("0.3.0"), controller.stage.value)

        response = { throw LiNEBREAKClientError("Not found", statusCode = 404) }
        controller.check(refresh = true)
        advanceUntilIdle()
        assertEquals(GatewayUpdateStage.Unsupported, controller.stage.value)
    }

    @Test
    fun activeSessionsPromptConfirmationBeforeApplyingUpdate() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var appliedWithAllow: Boolean? = null
        val client = LiNEBREAKClient.testValue.copy(
            gatewayUpdateStatus = { _, _ ->
                LiNEBREAKGatewayUpdateStatus(
                    current = "0.2.0",
                    latest = "0.3.0",
                    updateAvailable = true,
                    canSelfUpdate = true,
                    activeSessions = 2,
                )
            },
            applyGatewayUpdate = { _, allow ->
                appliedWithAllow = allow
                LiNEBREAKGatewayUpdateResult(
                    updated = true,
                    from = "0.2.0",
                    to = "0.3.0",
                    restarting = false,
                )
            },
        )
        val controller = GatewayUpdateController(
            server = server,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            client = { client },
        )

        controller.check(refresh = true)
        advanceUntilIdle()
        controller.startUpdate(allowActiveSessions = false)
        assertTrue(controller.stage.value is GatewayUpdateStage.ConfirmActiveSessions)
        assertEquals(null, appliedWithAllow)

        controller.cancelActiveSessionsPrompt()
        assertTrue(controller.stage.value is GatewayUpdateStage.Available)

        controller.startUpdate(allowActiveSessions = true)
        advanceUntilIdle()
        assertEquals(true, appliedWithAllow)
        assertEquals(GatewayUpdateStage.ManualRestartRequired("0.2.0", "0.3.0"), controller.stage.value)
    }

    @Test
    fun applyUpdatePollsAcrossRestartDowntimeUntilNewVersionAnswers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var infoCalls = 0
        var updatedCallbackCalled = false
        val client = LiNEBREAKClient.testValue.copy(
            gatewayUpdateStatus = { _, _ ->
                LiNEBREAKGatewayUpdateStatus(
                    current = "0.2.0",
                    latest = "0.3.0",
                    updateAvailable = true,
                    canSelfUpdate = true,
                    restartMode = "systemd",
                )
            },
            applyGatewayUpdate = { _, _ ->
                LiNEBREAKGatewayUpdateResult(
                    updated = true,
                    from = "0.2.0",
                    to = "0.3.0",
                    restarting = true,
                    restartMode = "systemd",
                    pid = 1001L,
                )
            },
            serverInfo = {
                infoCalls += 1
                when (infoCalls) {
                    1, 2 -> throw LiNEBREAKClientError("Offline")
                    3 -> LiNEBREAKServerInfo(version = "0.2.0", pid = 1001L)
                    else -> LiNEBREAKServerInfo(version = "0.3.0", pid = 2002L)
                }
            },
        )
        val controller = GatewayUpdateController(
            server = server,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            client = { client },
            pollIntervalMs = 100L,
            maxPollAttempts = 10,
            onUpdated = { updatedCallbackCalled = true },
        )

        controller.check(refresh = true)
        advanceUntilIdle()
        controller.startUpdate()
        advanceUntilIdle()

        assertEquals(4, infoCalls)
        assertTrue(updatedCallbackCalled)
        assertEquals(GatewayUpdateStage.Updated("0.2.0", "0.3.0"), controller.stage.value)
    }

    @Test
    fun applyUpdateTimesOutWhenGatewayDoesNotReturn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var updatedCallbackCalled = false
        val client = LiNEBREAKClient.testValue.copy(
            gatewayUpdateStatus = { _, _ ->
                LiNEBREAKGatewayUpdateStatus(
                    current = "0.2.0",
                    latest = "0.3.0",
                    updateAvailable = true,
                    canSelfUpdate = true,
                )
            },
            applyGatewayUpdate = { _, _ ->
                LiNEBREAKGatewayUpdateResult(
                    updated = true,
                    from = "0.2.0",
                    to = "0.3.0",
                    restarting = true,
                )
            },
            serverInfo = { throw LiNEBREAKClientError("Offline") },
        )
        val controller = GatewayUpdateController(
            server = server,
            scope = CoroutineScope(SupervisorJob() + dispatcher),
            client = { client },
            pollIntervalMs = 50L,
            maxPollAttempts = 3,
            onUpdated = { updatedCallbackCalled = true },
        )

        controller.check(refresh = true)
        advanceUntilIdle()
        controller.startUpdate()
        advanceUntilIdle()

        assertFalse(updatedCallbackCalled)
        val failed = controller.stage.value as GatewayUpdateStage.Failed
        assertEquals(GatewayUpdateFailureKind.ReconnectTimedOut, failed.kind)
    }
}
