package cc.linebreak.core.tuning

import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.sharing.SharedKey
import android.content.pm.ApplicationInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect

/** [isEnabled] is a debuggable build or one not installed by Google Play. */
object InternalBuild {
    val isDebug: Boolean by lazy {
        runCatching { dependency(AppContext).applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 }.getOrDefault(false)
    }

    val isEnabled: Boolean by lazy {
        isDebug || runCatching {
            val context = dependency(AppContext)
            detect(isDebug = false, installingPackageName = context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName)
        }.getOrDefault(false)
    }

    /** Google Play's installer stands in for the App Store receipt. */
    fun detect(isDebug: Boolean, installingPackageName: String?): Boolean = isDebug || installingPackageName != PLAY_STORE

    private const val PLAY_STORE = "com.android.vending"
}

/** Live tuning is available in debug builds. */
object TuningAccess {
    /** Debug lab runs set this (intent extra `tuning-as-release`) to check the gate. Ignored outside debug builds. */
    @Volatile var actsAsReleaseOverride: Boolean = false

    val actsAsRelease: Boolean get() = InternalBuild.isDebug && actsAsReleaseOverride

    val isAvailable: Boolean get() = InternalBuild.isDebug && !actsAsRelease
}

/** The Tuning switch, kept across launches. */
object TuningSharedKeys {
    val tuningEnabled: SharedKey<Boolean> = SharedKey.appStorage("tuning-enabled", false)
}

/**
 * Names what's on screen for the tuning panel, which then lists only this context's groups (unless
 * All is on). Put it once in a screen's root composable.
 */
@Composable
fun TuningContextEffect(context: TuningContext, isPlayground: Boolean = false) {
    LaunchedEffect(context, isPlayground) {
        if (!isPlayground) TuningStore.shared.setContext(context)
    }
}

