package cc.linebreak.core.haptics

import cc.linebreak.core.testing.TestIsolationRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AudioSessionHapticsTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun traceLineIsContentFreeAndNamesWhatMutesHaptics() {
        val audio = AudioSessionHaptics.AudioState(
            category = "PlayAndRecord", mode = "VoiceChat", allowsHaptics = false, dictating = true, otherAudio = false,
        )
        assertEquals(
            "haptic_impact app=active audio=PlayAndRecord/VoiceChat allow=0 dictating=1 other=0",
            AudioSessionHaptics.traceLine(kind = "impact", appActive = true, audio = audio),
        )
    }
}
