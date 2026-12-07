package cc.linebreak.feature.session

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.ImmediateClock
import cc.linebreak.feature.composer.PendingPrompt
import cc.linebreak.feature.composer.PromptOutbox
import cc.linebreak.feature.session.SessionFeature.Action
import cc.linebreak.feature.session.SessionTestSupport.Harness
import cc.linebreak.feature.session.SessionTestSupport.LockIsolated
import cc.linebreak.feature.session.SessionTestSupport.increment
import cc.linebreak.feature.session.SessionTestSupport.receive
import cc.linebreak.feature.session.SessionTestSupport.sessionTest
import cc.linebreak.feature.session.SessionTestSupport.testServer
import cc.linebreak.feature.transcript.TranscriptEntry
import cc.linebreak.feature.transcript.user.TranscriptUserMessage
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKPendingInput
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKTranscriptFile
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * A message sent into a session from another client must show before, or with, the Working line it starts:
 * the run's start arrives over the event stream at once, while the page read
 * that has the message can take seconds on a session heavy with images.
 */
class WorkingOrderTests {
    private val server = testServer
    private val session = LiNEBREAKSession(id = "ses_blog", serverTitle = "Blog game", projectID = "p", directory = "/notes", updatedAt = Instant.EPOCH)
    private val earlier: List<LiNEBREAKTranscriptItem> = listOf(
        LiNEBREAKTranscriptItem.UserText(id = "msg_1", text = "Add a lockbox to the desk"),
        LiNEBREAKTranscriptItem.AssistantMarkdown(id = "msg_2-text-0", text = ""),
    )
    private val outsideText = "Improve the desk lockbox"

    private val outsideInput: LiNEBREAKPendingInput
        get() = LiNEBREAKPendingInput(id = "msg_OUTSIDE", text = outsideText, delivery = LiNEBREAKDelivery.Steer)

    private fun promptIndex(id: String, items: List<LiNEBREAKTranscriptItem>): List<Int> =
        items.indices.filter { TranscriptEntry.promptID(items[it]) == id }

    private fun Harness.sessionState(
        cachedItems: List<LiNEBREAKTranscriptItem> = earlier,
        initialTranscriptRequestIsExternal: Boolean = false,
        isRunning: Boolean = false,
    ) = state {
        SessionFeature.State.session(
            server = server,
            session = session,
            cachedItems = cachedItems,
            initialTranscriptRequestIsExternal = initialTranscriptRequestIsExternal,
            isRunning = isRunning,
        )
    }

    private fun outsidePending() = PendingPrompt(messageID = "msg_OUTSIDE", text = outsideText, attachments = emptyList(), requestEpoch = 0)

    /**
     * The real server's order for a steer into an idle session: enqueued,
     * execution started, delivered, all within a millisecond, while the inbox
     * read comes back empty and the page read is still on its way.
     */
    @Test fun anOutsideSendShowsAboveWorkingBeforeThePageRead() = sessionTest { h ->
        val page = Channel<List<LiNEBREAKTranscriptItem>>(Channel.UNLIMITED)
        val pageReads = LockIsolated(0)
        val store = h.store(h.sessionState()) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                pendingInputs = { _, _ -> emptyList() },
                message = { _, _, _ -> throw LiNEBREAKClientError(message = "Offline") },
                getSession = { _, _ -> session },
                transcript = { _, _, _ ->
                    pageReads.increment()
                    page.receiveCatching().getOrNull() ?: emptyList()
                },
            )
        }
        store.exhaustive = false

        // Idle, the server delivers it at once: it joins the transcript from its
        // admission, never waiting below Working as steering.
        store.send(Action.InputEnqueued(outsideInput))
        assertEquals("The message shows from its own event", listOf(earlier.size), promptIndex("msg_OUTSIDE", store.state.items))
        assertTrue(store.state.queuedInputs.isEmpty())
        store.send(Action.ExternalRunStateChanged(isRunning = true))
        assertTrue(store.state.isRunning)
        store.send(Action.InputQueueChanged(deliveredID = "msg_OUTSIDE"))

        // Delivered: it's in the transcript, which Working closes, while the
        // page read is still out.
        assertNotNull(store.state.refresh)
        assertEquals(listOf(earlier.size), promptIndex("msg_OUTSIDE", store.state.items))
        assertTrue(store.state.queuedInputs.isEmpty())
        val message = TranscriptEntry.build(store.state.items, isRunning = true).mapNotNull { TranscriptUserMessage.from(it) }.lastOrNull()
        assertEquals("msg_OUTSIDE", message?.id)
        assertEquals(outsideText, message?.displayText)

        // The page read lands with the server's copy: one row, in its place.
        page.send(
            earlier + listOf(
                LiNEBREAKTranscriptItem.UserText(id = "msg_OUTSIDE", text = outsideText),
                LiNEBREAKTranscriptItem.AssistantMarkdown(id = "msg_3-text-0", text = ""),
            ),
        )
        store.receive(Action.RefreshResponse::class)
        assertEquals(listOf(earlier.size), promptIndex("msg_OUTSIDE", store.state.items))
        assertTrue(store.state.echoedPromptIDs.isEmpty())
        assertTrue(store.state.queuedInputs.isEmpty())
        page.close()
        store.finish()
        assertTrue(pageReads.value >= 1)
    }

    /**
     * A page read that started before the delivery doesn't have the message;
     * it mustn't take the delivered row away again.
     */
    @Test fun anEarlierPageReadKeepsTheDeliveredMessage() = sessionTest { h ->
        val store = h.store(h.sessionState(isRunning = true)) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                pendingInputs = { _, _ -> emptyList() },
                message = { _, _, _ -> throw LiNEBREAKClientError(message = "Offline") },
                getSession = { _, _ -> session },
                transcript = { _, _, _ -> earlier },
            )
        }
        store.exhaustive = false

        store.send(Action.InputEnqueued(outsideInput))
        store.send(Action.InputQueueChanged(deliveredID = "msg_OUTSIDE"))
        store.receive(Action.RefreshResponse::class)
        store.skipReceivedActions()
        assertEquals(listOf(earlier.size), promptIndex("msg_OUTSIDE", store.state.items))
        assertTrue("Never also a pending row", store.state.queuedInputs.isEmpty())
        store.finish()
    }

    /**
     * Mid-run, a steering message waits in the inbox (below Working) until the
     * agent's next step takes it.
     */
    @Test fun aSteerIntoABusySessionWaitsAsSteeringUntilDelivered() = sessionTest { h ->
        val input = outsideInput
        val store = h.store(h.sessionState(isRunning = true)) {
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                pendingInputs = { _, _ -> listOf(input) },
                message = { _, _, _ -> throw LiNEBREAKClientError(message = "Offline") },
            )
        }
        store.exhaustive = false

        store.send(Action.InputEnqueued(input))
        store.receive(Action.PendingInputsResponse::class)
        assertEquals(listOf("msg_OUTSIDE"), store.state.queuedInputRows.map { it.id })
        assertEquals("A dim steering bubble in the transcript", false, store.state.queuedInputRows.firstOrNull()?.waitsInQueuedPill)
        assertTrue(promptIndex("msg_OUTSIDE", store.state.items).isEmpty())
        // A second event for the same message (or a delivery change) adds no row.
        store.send(Action.InputEnqueued(input))
        assertEquals(1, store.state.queuedInputs.size)
        store.finish()
    }

    /** Withdrawn before the idle run took it, it goes again. */
    @Test fun anIdleAdmissionCancelledBeforeDeliveryLeaves() = sessionTest { h ->
        val store = h.store(h.sessionState()) {
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                pendingInputs = { _, _ -> emptyList() },
                message = { _, _, _ -> throw LiNEBREAKClientError(message = "Offline") },
            )
        }
        store.exhaustive = false
        store.send(Action.InputEnqueued(outsideInput))
        assertEquals(listOf(earlier.size), promptIndex("msg_OUTSIDE", store.state.items))
        store.send(Action.InputCancelled("msg_OUTSIDE"))
        assertEquals(earlier, store.state.items)
        store.finish()
    }

    /** This screen's own sends keep their own rows; an event never adds another. */
    @Test fun anEventForThisScreensOwnSendAddsNothing() = sessionTest { h ->
        val state = h.sessionState(cachedItems = earlier + LiNEBREAKTranscriptItem.UserText(id = "msg_MINE", text = "Typed"))
            .copy(optimisticPromptIDs = setOf("msg_MINE"))
        val store = h.store(state) {
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(pendingInputs = { _, _ -> emptyList() })
        }
        store.exhaustive = false
        store.send(Action.InputEnqueued(LiNEBREAKPendingInput(id = "msg_MINE", text = "Typed")))
        assertTrue(store.state.queuedInputs.isEmpty())
        assertEquals(1, promptIndex("msg_MINE", store.state.items).size)
        store.finish()
    }

    /**
     * Off screen: another client sent into a busy session; opening it shows
     * the message as steering at once, before any read.
     */
    @Test fun anOutsideSendWaitingOffScreenShowsOnEntry() = sessionTest { h ->
        val outbox = PromptOutbox()
        outbox.recordAdmitted(outsidePending(), sessionID = session.id, serverKey = server.persistenceID)
        val store = h.store(h.sessionState(initialTranscriptRequestIsExternal = true, isRunning = true)) {
            this[PromptOutbox] = outbox
        }
        store.exhaustive = false
        store.send(Action.Task)
        assertEquals(listOf("msg_OUTSIDE"), store.state.queuedInputRows.map { it.id })
        assertEquals(false, store.state.queuedInputRows.firstOrNull()?.waitsInQueuedPill)
        assertEquals(outsideText, TranscriptUserMessage.from(store.state.queuedInputRows[0])?.displayText)
        assertFalse("An outside row restored on entry must not own the composer run", store.state.hasPendingLocalPrompt)
        assertFalse(store.state.hasMovingLocalPrompt)
        assertFalse(store.state.hasSteerOnItsWay)
        store.finish()
    }

    /**
     * Off screen: it was delivered (the server said so) before the session was
     * opened, and the cached transcript predates it: it shows as sent, ending
     * the transcript Working closes.
     */
    @Test fun anOutsideSendDeliveredOffScreenShowsAsSentOnEntry() = sessionTest { h ->
        val outbox = PromptOutbox()
        // The delivery can be heard before the send's own response.
        outbox.markDelivered("msg_OUTSIDE")
        outbox.recordAdmitted(outsidePending(), sessionID = session.id, serverKey = server.persistenceID)
        val store = h.store(h.sessionState(initialTranscriptRequestIsExternal = true, isRunning = true)) {
            this[PromptOutbox] = outbox
        }
        store.exhaustive = false
        store.send(Action.Task)
        assertTrue(store.state.queuedInputs.isEmpty())
        assertEquals(listOf(earlier.size), promptIndex("msg_OUTSIDE", store.state.items))
        store.finish()
    }

    /**
     * Delivery can beat the send callback. Restoring that admission twice
     * must keep one delivered row even while REST still has the old page.
     */
    /**
     * A message that is only a Pasted Text card still shows from its
     * admission, card included.
     */
    @Test fun anOutsideSendOfOnlyAPastedCardShowsItsCard() = sessionTest { h ->
        val card = LiNEBREAKTranscriptFile(id = "msg_PASTE-inline-0", name = "Pasted text", mime = "text/plain", text = "a long paste")
        val store = h.store(h.sessionState()) {
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                pendingInputs = { _, _ -> emptyList() },
                message = { _, _, _ -> throw LiNEBREAKClientError(message = "Offline") },
            )
        }
        store.exhaustive = false
        store.send(Action.InputEnqueued(LiNEBREAKPendingInput(id = "msg_PASTE", text = "", inlineFiles = listOf(card))))
        assertEquals(LiNEBREAKTranscriptItem.UserFiles(id = "msg_PASTE-files", files = listOf(card)), store.state.items.last())
        store.finish()
    }

    /**
     * Delivered into a session whose history is still loading, the echo is
     * the newest row once the page lands, never above the history.
     */
    @Test fun anEchoIntoALoadingSessionStaysAfterTheHistory() {
        val merged = SessionFeature.mergeTranscript(
            fetched = earlier,
            existing = listOf(LiNEBREAKTranscriptItem.UserText(id = "msg_OUTSIDE", text = "x")),
            echoedPromptIDs = setOf("msg_OUTSIDE"),
        )
        assertEquals(earlier.map { it.id } + "msg_OUTSIDE", merged.map { it.id })
    }
}
