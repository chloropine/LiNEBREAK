package cc.linebreak.feature.transcript

import cc.linebreak.server.model.LiNEBREAKRunError
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Test

class LiNEBREAKClientDecodingTests {
    @Test
    fun aFailedRunShowsItsStepsErrorOnceNotTheIdleRepeat() {
        val error = LiNEBREAKRunError(type = "provider.content-filter", message = "Provider blocked the response")
        val items = listOf(
            LiNEBREAKTranscriptItem.UserText(id = "msg_u", text = "Fix it"),
            LiNEBREAKTranscriptItem.RunError(id = "msg_a-error", error = error),
            LiNEBREAKTranscriptItem.RunError(id = "msg_idle", error = LiNEBREAKRunError(type = error.type, message = error.message, beforeReply = true)),
            LiNEBREAKTranscriptItem.UserText(id = "msg_u2", text = "Try another way"),
            LiNEBREAKTranscriptItem.RunError(id = "msg_idle2", error = LiNEBREAKRunError(type = "provider.no-route", message = "", beforeReply = true)),
        )
        val ids = TranscriptEntry.build(items).mapNotNull { entry ->
            ((entry as? TranscriptEntry.Single)?.item as? LiNEBREAKTranscriptItem.RunError)?.id
        }
        assertEquals(listOf("msg_a-error", "msg_idle2"), ids)
    }
}
