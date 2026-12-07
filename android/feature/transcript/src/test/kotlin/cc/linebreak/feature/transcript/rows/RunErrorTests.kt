package cc.linebreak.feature.transcript.rows

import cc.linebreak.server.model.LiNEBREAKPromptSource
import cc.linebreak.server.model.LiNEBREAKRunError
import cc.linebreak.server.model.LiNEBREAKRunError.Action
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The transcript's item-level [RunErrorState] and `LiNEBREAKRunError`'s kinds. */
class RunErrorTests {
    private val filter = LiNEBREAKRunError(type = "provider.content-filter", message = "Provider blocked the response")

    private val failedTurn: List<LiNEBREAKTranscriptItem>
        get() = listOf(
            LiNEBREAKTranscriptItem.UserText(id = "msg_earlier", text = "Hi"),
            LiNEBREAKTranscriptItem.AssistantMarkdown(id = "msg_hello-text-0", text = "Hello"),
            LiNEBREAKTranscriptItem.UserText(id = "msg_ask", text = "Tighten the drawer"),
            LiNEBREAKTranscriptItem.AssistantMarkdown(id = "msg_reply-text-0", text = "On it"),
            LiNEBREAKTranscriptItem.RunError(id = "msg_reply-error", error = filter),
            LiNEBREAKTranscriptItem.RunError(id = "msg_idle", error = LiNEBREAKRunError(type = filter.type, message = filter.message, beforeReply = true)),
        )

    private fun actionableID(items: List<LiNEBREAKTranscriptItem>, isAwaitingReply: Boolean = false) =
        RunErrorState.actionableRunErrorID(
            items, hasSession = true, isRunning = isAwaitingReply, hasFailedSends = false, hasQueuedInputs = false, revertMessageID = null,
        )

    private fun editable(items: List<LiNEBREAKTranscriptItem>) = RunErrorState.editableLastMessage(items, optimisticPromptIDs = emptySet())

    private fun actions(items: List<LiNEBREAKTranscriptItem>) =
        RunErrorState.actionableRunErrorActions(items, actionableID(items), canEditLastMessage = editable(items) != null)

    @Test fun theNewestErrorOffersItsActionUntilThereIsSomethingNewer() {
        val items = failedTurn.toMutableList()
        assertEquals("msg_reply-error", actionableID(items))
        assertEquals(listOf(Action.Edit, Action.TryAgain, Action.SwitchModel), actions(items))
        assertEquals("msg_ask", editable(items)?.first)

        items += LiNEBREAKTranscriptItem.UserText(id = "msg_next", text = "Never mind")
        assertNull("Prompting again leaves only the record", actionableID(items))
        items.removeAt(items.lastIndex)

        assertNull("Nothing to act on while a run goes", actionableID(items, isAwaitingReply = true))

        // A stop is no failure: nothing to do about it.
        items[4] = LiNEBREAKTranscriptItem.RunError(id = "msg_reply-error", error = LiNEBREAKRunError(type = "aborted", message = "Aborted"))
        items.removeAt(items.lastIndex)
        assertNull(actionableID(items))
    }

    @Test fun editIsOfferedOnlyForTheReadersOwnWords() {
        val withImage = failedTurn.toMutableList()
        withImage.add(2, LiNEBREAKTranscriptItem.UserImages(id = "msg_ask-images", images = emptyList()))
        assertNull("An image couldn't come back with the words", editable(withImage))
        assertEquals(listOf(Action.TryAgain, Action.SwitchModel), actions(withImage))

        val fromAgent = failedTurn.toMutableList()
        fromAgent[2] = LiNEBREAKTranscriptItem.UserText(id = "msg_ask", text = "Tighten the drawer", source = LiNEBREAKPromptSource.ParentAgent)
        assertNull(editable(fromAgent))
    }

    @Test fun eachKindNamesItsWayForward() {
        fun error(type: String, message: String = "", status: Int? = null) = LiNEBREAKRunError(type = type, message = message, status = status)
        assertEquals(Action.SwitchModel, error("provider.quota").action)
        assertEquals(Action.SwitchModel, error("provider.auth").action)
        assertEquals(Action.Edit, error("provider.invalid-request", "Bad tool schema").action)
        assertEquals(Action.Compact, error("provider.invalid-request", "This model's maximum context length is 200000 tokens").action)
        assertEquals("The model is overloaded", error("provider.internal", "Overloaded", status = 529).line)
        assertEquals("The provider had a problem", error("provider.internal", "Internal server error", status = 500).line)
        assertEquals(Action.TryAgain, error("provider.timeout").action)
        assertEquals("The run stopped with an error", error("something.new").line)
        assertTrue(error("permission.rejected").isStop)
    }
}
