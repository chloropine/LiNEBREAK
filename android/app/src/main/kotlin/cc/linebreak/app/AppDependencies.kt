package cc.linebreak.app

import android.media.AudioManager
import android.media.MediaActionSound
import cc.linebreak.core.capture.ScreenCaptureShutterSound
import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.sound.AudioSessionIdleState
import cc.linebreak.core.sound.AudioSessionOwner
import cc.linebreak.feature.system.update.AppUpdateClient
import cc.linebreak.feature.system.update.AppUpdateStore

internal object AppDependencies {
    fun install() {
        DependencyValues.installRoot {
            val shutter by lazy { MediaActionSound() }
            this[ScreenCaptureShutterSound] = ScreenCaptureShutterSound {
                val audio = dependency(AppContext).getSystemService(AudioManager::class.java)
                if (audio?.ringerMode == AudioManager.RINGER_MODE_NORMAL &&
                    dependency(AudioSessionOwner).withIdleState { it }
                ) {
                    shutter.play(MediaActionSound.SHUTTER_CLICK)
                }
            }
            this[AudioSessionIdleState] = object : AudioSessionIdleState {
                override fun <T> withIdleState(body: (isIdle: Boolean) -> T): T =
                    dependency(AudioSessionOwner).withIdleState(body)

                override fun onHolderActivating(stop: () -> Unit) =
                    dependency(AudioSessionOwner).onHolderActivating(stop)
            }
            this[AppUpdateClient] = AppUpdateClient.live(
                isEnabled = { !BuildConfig.DEBUG },
                currentVersion = { BuildConfig.VERSION_NAME },
            )
            this[AppUpdateStore] = AppUpdateStore()
        }
    }
}
