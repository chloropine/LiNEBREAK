package cc.linebreak.feature.settings

import cc.linebreak.core.sharing.shared
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.SharedStore
import cc.linebreak.core.sound.SoundEffectsClient
import cc.linebreak.core.sound.soundEffectsSend
import cc.linebreak.core.sound.soundEffectsVolume
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.LiNEBREAKServer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SoundEffectsTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun settingsPrepareTheSoundsAndSampleTheVolume() = runTest {
        val shared = SettingsTestShared()
        val log = Locked(listOf<String>())
        val haptics = HapticsRecorder()
        val server = LiNEBREAKServer(url = "http://localhost:9", username = "", password = "")
        val store = TestStore(HomeSettingsFeature.State(server = server), HomeSettingsFeature(), this) {
            this[SharedStore] = shared.store
            this[HapticsClient] = haptics.client
            this[SoundEffectsClient] = SoundEffectsClient(
                play = { effect -> log.update { it + "sound.${effect.rawValue}" } },
                prepare = { log.update { it + "sound.prepare" } },
            )
        }

        store.send(HomeSettingsFeature.Action.SoundEffectsChanged(true))
        assertEquals(listOf("sound.prepare"), log.value)
        assertTrue(shared.get(SharedKeys.soundEffects))

        store.send(HomeSettingsFeature.Action.SoundEffectsVolumeChanged(0.4))
        assertEquals(listOf("sound.prepare", "sound.replyDone"), log.value)
        assertEquals(0.4, shared.get(SharedKeys.soundEffectsVolume), 0.0)
        store.send(HomeSettingsFeature.Action.SoundEffectsVolumeChanged(0.4))
        assertEquals("an unchanged level plays no sample", listOf("sound.prepare", "sound.replyDone"), log.value)
        store.send(HomeSettingsFeature.Action.SoundEffectsVolumeChanged(3.0))
        assertEquals(1.0, shared.get(SharedKeys.soundEffectsVolume), 0.0)

        store.send(HomeSettingsFeature.Action.SoundEffectsSendChanged(true))
        assertTrue(shared.get(SharedKeys.soundEffectsSend))

        store.send(HomeSettingsFeature.Action.SoundEffectsChanged(false))
        assertEquals(listOf("sound.prepare", "sound.replyDone", "sound.replyDone"), log.value)
        assertEquals(emptyList<String>(), haptics.value)
        store.finish()
    }
}
