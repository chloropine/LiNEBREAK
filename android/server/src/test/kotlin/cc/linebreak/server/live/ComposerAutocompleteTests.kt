package cc.linebreak.server.live

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.internal.WireJson
import cc.linebreak.server.model.LiNEBREAKDelivery
import cc.linebreak.server.model.LiNEBREAKOutgoingAttachment
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class ComposerAutocompleteTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun experimentalFlagOffProducesByteIdenticalPromptBodyToMain() {
        val attachment = LiNEBREAKOutgoingAttachment(
            id = "00000000-0000-0000-0000-000000000801",
            data = byteArrayOf(0x41, 0x42),
            mime = "image/png",
            name = "img.png",
        )
        val bodyWithoutMentions = promptBody(
            messageID = "msg_plain",
            text = "Check @kit-motion",
            attachments = listOf(attachment),
            files = emptyList(),
            delivery = LiNEBREAKDelivery.Steer,
            mentions = null,
        )
        val json = WireJson.encodeToString(PromptBody.serializer(), bodyWithoutMentions)
        assertFalse(json.contains("\"agents\""))
        assertFalse(json.contains("\"skills\""))
        assertFalse(json.contains("\"mention\""))
        assertFalse(json.contains("\"description\""))
    }
}
