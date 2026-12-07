package cc.linebreak.feature.drawer

import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.composer.PendingPrompt
import cc.linebreak.feature.composer.PromptOutbox
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.LiNEBREAKServerEvent
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WorkingOrderTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "http://127.0.0.1:9", username = "linebreak", password = "pw")
    private fun home() = HomeFeature.State(server, LiNEBREAKHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()))
    private fun outbox() = PromptOutbox(scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)).also {
        it.recordAdmitted(
            PendingPrompt(messageID = "msg_VOICE", text = "x", attachments = emptyList(), requestEpoch = 0),
            sessionID = "ses_elsewhere", serverKey = server.persistenceID,
        )
    }

    /** Home hears every session's deliveries, so a send it recorded reads as sent wherever the screen is. */
    @Test
    fun homeMarksDeliveriesForEverySession() = runTest {
        val outbox = outbox()
        val store = TestStore(home(), HomeFeature(), backgroundScope) { this[PromptOutbox] = outbox }
        store.exhaustive = false
        store.send(HomeFeature.Action.ServerEvent(LiNEBREAKServerEvent.InputQueueChanged(sessionID = "ses_elsewhere", inputID = "msg_VOICE")))
        assertEquals(listOf(false), outbox.contents(serverKey = server.persistenceID, sessionID = "ses_elsewhere").admitted.map { it.wasRunning })
    }

    /** Withdrawn from the inbox before delivery, a recorded send doesn't come back as a pending row on entry. */
    @Test
    fun aCancelledRecordedSendIsForgotten() = runTest {
        val outbox = outbox()
        val store = TestStore(home(), HomeFeature(), backgroundScope) { this[PromptOutbox] = outbox }
        store.exhaustive = false
        store.send(HomeFeature.Action.ServerEvent(LiNEBREAKServerEvent.InputCancelled(sessionID = "ses_elsewhere", inputID = "msg_VOICE")))
        assertTrue(outbox.contents(serverKey = server.persistenceID, sessionID = "ses_elsewhere").admitted.isEmpty())
    }
}
