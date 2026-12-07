package cc.linebreak.feature.session

import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.feature.composer.UndoSnapshot
import cc.linebreak.feature.media.MediaReferenceClient
import cc.linebreak.feature.media.MediaReferenceLoadResult
import cc.linebreak.feature.session.SessionFeature.Action
import cc.linebreak.feature.session.SessionTestSupport.receive
import cc.linebreak.feature.session.SessionTestSupport.sessionTest
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKImageAttachment
import cc.linebreak.server.model.LiNEBREAKOutgoingAttachment
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import cc.linebreak.server.testing.WireFixture
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID

/**
 * The session's part: re-sending a `media:<hash>` image restores it without its bytes, sends the
 * reference as is, and a revert loads the bytes.
 */
class MediaReferenceTests {
    private val hashA = "a1".repeat(32)
    private val pngData = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)

    @Test fun restoringAndResendingMediaReferenceHydratesAsyncOnRevert() = sessionTest { h ->
        val items = listOf(
            LiNEBREAKTranscriptItem.UserImages(
                id = "msg_1-images",
                images = listOf(
                    LiNEBREAKImageAttachment(
                        id = "msg_1-img-0", data = ByteArray(0), mediaHash = hashA, name = "diagram.png",
                        mime = "image/png", byteCount = pngData.size.toLong(),
                    ),
                ),
            ),
            LiNEBREAKTranscriptItem.UserText(id = "msg_1", text = "Resend this"),
        )
        val fixture = WireFixture { WireFixture.Reply.Json(202, """{"admitted":true,"id":"msg_2"}""") }
        try {
            val session = LiNEBREAKSession(id = "ses_1", serverTitle = "Chat", projectID = "p", directory = "/project", updatedAt = Instant.EPOCH)
            val sessionState = h.state { SessionFeature.State.session(server = fixture.server, session = session, cachedItems = items) }

            val restored = checkNotNull(h.state { sessionState.restoredPrompt("msg_1", UuidClient.incrementing()) })
            assertEquals("Resend this", restored.text)
            assertEquals(1, restored.attachments.size)
            assertTrue(restored.attachments[0].data.isEmpty())
            assertEquals(hashA, restored.attachments[0].mediaHash)

            // `promptURI` and `sendPrompt` send `media:<hash>` without re-uploading.
            assertEquals("media:$hashA", restored.attachments[0].promptURI)
            LiNEBREAKClient.liveValue.sendPrompt(fixture.server, "ses_1", restored.text, restored.attachments, emptyList(), "msg_2", LiNEBREAKDelivery.Steer)

            val requests = fixture.requests
            assertEquals(1, requests.size)
            assertEquals("experimental-media-uri", requests[0].header("X-LiNEBREAK-Capabilities"))
            val files = requests[0].json().getValue("files").jsonArray.map { file ->
                file.jsonObject.mapValues { it.value.jsonPrimitive.content }
            }
            assertEquals(listOf(mapOf("name" to "diagram.png", "uri" to "media:$hashA")), files)

            // `revertToHereTapped` checks only the memory cache synchronously; `stageRevert` then
            // loads the blob off the main thread and publishes it in `messageReverted`.
            val revertStore = h.store(sessionState) {
                this[UuidClient] = UuidClient.incrementing()
                this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(stageRevert = { _, _, _ -> })
                this[MediaReferenceClient] = MediaReferenceClient(
                    cachedData = { null },
                    unavailable = { _, _ -> false },
                    loader = { _, hash -> if (hash == hashA) MediaReferenceLoadResult.Loaded(pngData) else MediaReferenceLoadResult.Unavailable },
                )
            }

            revertStore.send(Action.RevertToHereTapped("msg_1")) { it.copy(isUndoingLastMessage = true) }
            revertStore.receive(Action.MessageReverted::class) {
                it.copy(isUndoingLastMessage = false)
                    .setRevertMessageID("msg_1")
                    .withDraft("Resend this")
                    .withPendingAttachments(
                        listOf(
                            LiNEBREAKOutgoingAttachment(
                                id = UUID(0, 0).toString(), data = pngData, mime = "image/png", name = "diagram.png",
                                mediaHash = hashA, byteCount = pngData.size.toLong(),
                            ),
                        ),
                    )
                    .withUndoSnapshot(UndoSnapshot(restoredDraft = "Resend this", priorDraft = "", attachmentIDs = setOf(UUID(0, 0))))
                    .copy(composerFocusRequest = 1)
            }
            revertStore.receive(Action.AcceptedTranscriptUpdated::class)
            revertStore.finish()
        } finally {
            fixture.close()
        }
    }
}
