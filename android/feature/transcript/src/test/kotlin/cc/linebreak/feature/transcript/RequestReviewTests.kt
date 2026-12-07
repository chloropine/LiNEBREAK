package cc.linebreak.feature.transcript

import cc.linebreak.feature.transcript.rows.QuestionRowSummary
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.model.LiNEBREAKToolCall
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Test

class RequestReviewTests {
    private fun call(json: String): LiNEBREAKToolCall {
        val items = LiNEBREAKClient.decodeTranscript("""{"data":[{"id":"msg_a","type":"assistant","content":[$json]}]}""".toByteArray())
        return (items.firstOrNull() as? LiNEBREAKTranscriptItem.Tool)?.call ?: throw AssertionError("Not a tool call: $items")
    }

    @Test
    fun settledQuestionsReadAsOneQuietRow() {
        val question = """{"question":"May I bring Slack forward?","header":"Send in Slack","options":[]}"""
        val answered = call("""{"type":"tool","id":"c1","name":"question","state":{"status":"completed","input":{"questions":[$question]},"metadata":{"answers":[["Bring Slack forward"]]}}}""")
        val summary = QuestionRowSummary(questions = requireNotNull(answered.questions), call = answered)
        assertEquals("Send in Slack, Bring Slack forward", summary.spoken)
        assertEquals("Bring Slack forward", summary.answer(0))

        val dismissed = call("""{"type":"tool","id":"c2","name":"question","state":{"status":"error","input":{"questions":[$question,$question]},"error":{"type":"tool.execution","message":"Draft it instead"}}}""")
        val declined = QuestionRowSummary(questions = requireNotNull(dismissed.questions), call = dismissed)
        assertEquals("2 questions, Dismissed", declined.spoken)
        assertEquals("Draft it instead", declined.answer(1))

        val pending = call("""{"type":"tool","id":"c3","name":"question","state":{"status":"running","input":{"questions":[$question]}}}""")
        val entries = TranscriptEntry.build(listOf(LiNEBREAKTranscriptItem.Tool(id = "t3", call = pending), LiNEBREAKTranscriptItem.Tool(id = "t1", call = answered)))
        assertEquals(listOf("t1"), entries.map { it.id })
    }
}
