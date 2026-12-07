package cc.linebreak.feature.session

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.media.AgentFileDestination
import cc.linebreak.feature.media.AgentImageKey
import cc.linebreak.feature.media.AgentImageSighting
import cc.linebreak.feature.media.TranscriptImagePreview
import cc.linebreak.feature.transcript.TranscriptEntry
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.AgentFileReference
import cc.linebreak.server.model.LiNEBREAKImageAttachment
import cc.linebreak.server.model.LiNEBREAKJSONValue
import cc.linebreak.server.model.LiNEBREAKToolCall
import cc.linebreak.server.model.LiNEBREAKTranscriptFile
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import android.graphics.Bitmap
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class SessionVisualMediaTests {
    @get:Rule val isolation = TestIsolationRule()
    private val server = LiNEBREAKServer("https://fixture.invalid", "", "")
    private val dir = "/project"
    private val hash = "b".repeat(64)
    private fun tool(path: String, images: List<LiNEBREAKImageAttachment> = emptyList(), videos: List<LiNEBREAKTranscriptFile> = emptyList()) =
        LiNEBREAKTranscriptItem.Tool("tool", LiNEBREAKToolCall("call", name = "read", status = LiNEBREAKToolCall.Status.Completed,
            input = LiNEBREAKJSONValue.Object(mapOf("path" to LiNEBREAKJSONValue.Str(path))), output = emptyList(), metadata = emptyMap(),
            images = images, videos = videos))

    @Test fun collectsAcrossRowsPreservingTappedPixelsAndFileAliases() {
        val bytes = byteArrayOf(1, 2)
        val items = listOf(
            LiNEBREAKTranscriptItem.UserImages("user", listOf(LiNEBREAKImageAttachment("att", bytes))),
            LiNEBREAKTranscriptItem.UserFiles("files", listOf(LiNEBREAKTranscriptFile("file", "shot.png", "image/png", "/project/img/shot.png"))),
            LiNEBREAKTranscriptItem.AssistantMarkdown("reply", "[picture](img/shot.png)\n\n[video](demo.mov)\n\n[notes](readme.md)"),
            tool("./demo.mov", listOf(LiNEBREAKImageAttachment("result", mediaHash = hash))),
        )
        val selected = AgentImageSighting(AgentImageKey(server.persistenceID, "$dir/img/shot.png"), "reply").mediaID
        val shown = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val preview = SessionVisualMedia.preview(TranscriptImagePreview(selected, shown, "shot.png"), items, server, dir)
        assertEquals(listOf("att", selected, "file:demo.mov", "result"), preview.pages.map { it.id })
        assertSame(shown, preview.pages[1].image)
        assertNull(preview.pages[1].file)
        assertSame(bytes, preview.pages[0].original)
        assertTrue(preview.pages[2].isVideo)
        assertEquals(hash, preview.pages[3].mediaHash)
    }

    @Test fun resolvesLinksAgainstTheDocumentWithoutRedirectingSiblingFiles() {
        val items = listOf(tool("clip.mp4"))
        fun open(path: String) = SessionVisualMedia.preview(AgentFileDestination(AgentFileReference(path), "$dir/docs"), items, server, dir)
        val existing = open("../clip.mp4")!!
        assertEquals("file:clip.mp4", existing.id)
        assertEquals(1, existing.pages.size)
        val inserted = open("clip.mp4")!!
        assertEquals(listOf("file:clip.mp4", "file:/project/docs/clip.mp4"), inserted.pages.map { it.id })
        assertEquals("$dir/docs", inserted.pages.last().file?.directory)
        assertNull(open("report.pdf"))
        assertNull(open("sound.m4a"))
    }

    @Test fun videoBlobToolResultDoesNotMasqueradeAsAMosaicImage() {
        val movie = LiNEBREAKTranscriptFile("demo", "clip.mov", "video/quicktime", mediaHash = hash)
        val item = tool("notes.md", videos = listOf(movie, movie))
        val entry = TranscriptEntry.Single(item)
        assertTrue(entry.toolImageAttachments.isEmpty())
        val card = entry.toolVideoReferences.single()
        val preview = SessionVisualMedia.preview(AgentFileDestination(card, dir), listOf(item), server, dir)!!
        assertEquals(card.zoomSourceID, preview.id)
        val page = preview.pages.single()
        assertEquals("clip.mov", page.label)
        assertTrue(page.isVideo)
        assertEquals(hash, page.file?.reference?.media?.hash)
    }
}
