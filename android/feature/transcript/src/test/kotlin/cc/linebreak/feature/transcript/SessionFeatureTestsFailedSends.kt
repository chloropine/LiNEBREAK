package cc.linebreak.feature.transcript

import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKPendingInput
import cc.linebreak.server.model.LiNEBREAKQueuedInput
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionFeatureTestsFailedSends {
    companion object {
        const val SENT_ID = "msg_00000000000100000000000000"
    }

    @Test
    fun aFailedMessageRetriedMidRunKeepsItsRowIdentity() {
        val failed = TranscriptEntry.build(listOf(LiNEBREAKTranscriptItem.UserText(id = SENT_ID, text = "hello")))
        val pending = listOf(LiNEBREAKQueuedInput(input = LiNEBREAKPendingInput(id = SENT_ID, text = "hello", delivery = LiNEBREAKDelivery.Queue), images = emptyList()))
        val plan = TranscriptRowIdentityPlan.make(
            previousEntries = failed, previousQueued = emptyList(),
            previousEntryStableIDs = mapOf("user-$SENT_ID" to "row-1"), previousQueuedStableIDs = emptyMap(),
            entries = emptyList(), queued = pending,
        )
        assertEquals("row-1", plan.queuedStableIDs[SENT_ID])
    }
}
