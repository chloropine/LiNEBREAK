package cc.linebreak.feature.transcript.user

import cc.linebreak.feature.transcript.TranscriptEntry
import cc.linebreak.server.model.LiNEBREAKTranscriptFile
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Test

class PromptPresentationTests {
    @Test fun fileOnlyMessagesHaveNoBubble() {
        val items = listOf<LiNEBREAKTranscriptItem>(
            LiNEBREAKTranscriptItem.UserFiles(
                "msg_2-files",
                listOf(LiNEBREAKTranscriptFile(id = "msg_2-file-0", name = "clip.mov", mime = "video/quicktime", path = "/tmp/a/clip.mov")),
            ),
        )
        assertEquals("msg_2", TranscriptEntry.build(items).first().userMessageID)
    }
}
