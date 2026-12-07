package cc.linebreak.app

import kotlinx.coroutines.CoroutineScope
import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.files.LiNEBREAKCachePruner
import cc.linebreak.core.haptics.AudioSessionHaptics
import cc.linebreak.core.log.AppLog
import cc.linebreak.core.scene.ActiveScene
import cc.linebreak.devtools.DevTools
import cc.linebreak.feature.media.AgentImageSizeCache
import cc.linebreak.feature.session.AgentActivityLedger
import cc.linebreak.feature.transcript.markdown.withMarkdownStream
import cc.linebreak.server.EventBatcherHooks
import cc.linebreak.server.retry.AppPhases
import android.app.Application
import androidx.core.os.UserManagerCompat
import androidx.work.Configuration
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.material3.ComposeMaterial3Flags
import androidx.compose.material3.ExperimentalMaterial3Api
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.devtools.DevToolsClient
import cc.linebreak.feature.settings.AppVersion
import cc.linebreak.feature.system.liveactivity.DictationLiveActivityClient
import cc.linebreak.feature.system.share.ShareHandoffStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import android.util.Log
import java.time.Instant

/**
 * Process entry. Installs the application context as the one process-wide override; no synchronous
 * disk reads beyond what the first frame needs.
 */
class LiNEBREAKApplication : Application(), Configuration.Provider {
    private val launchScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Some devices report a locked user while storage is readable (issuetracker.google.com/578572401).
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setInitializationExceptionHandler { error ->
                if (UserManagerCompat.isUserUnlocked(this)) throw error
                AppLog.app.error { "WorkManager skipped its start-up checks: user locked" }
            }
            .build()

    @OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
    override fun onCreate() {
        super.onCreate()
        // Compose Foundation 1.12.1 crashes on mouse presses after the last of multiple selectable texts.
        ComposeFoundationFlags.isMouseSelectionBetweenTextEnabled = false
        // Material3 1.5.0 throws an uncatchable Throwable during lookahead/relayout anchor races (b/477038695).
        ComposeMaterial3Flags.isAnchoredDraggableComponentsStrictOffsetCheckEnabled = false
        DependencyValues.installRoot { this[AppContext] = applicationContext }
        // The batcher prepares streaming Markdown and records every event into the agent activity
        // ledger.
        DependencyValues.installRoot {
            val markdown = this[EventBatcherHooks].withMarkdownStream()
            this[EventBatcherHooks] = EventBatcherHooks(
                prepareMarkdown = markdown.prepareMarkdown,
                record = { event ->
                    markdown.record(event)
                    AgentActivityLedger.shared.record(event)
                },
            )
        }
        // Foreground/background phases for retries and reconnects, from the first activity start.
        AppPhases.install(this)
        // The app's windows, from the first activity: the one in use and the one a URL opens beside.
        ActiveScene.install(this)
        if (BuildConfig.DEBUG) AppLog.minimumPriority = Log.DEBUG
        DevTools.install()
        AppDependencies.install()
        // Open in New Window (tablet multi-instance windows).
        SceneWindows.install()
        // Record whether dictation is active in haptics diagnostics.
        AudioSessionHaptics.isDictating = { SceneWindows.all.any { it.isResolved && it.store.state.home?.dictationActivity != null } }
        // Version, distribution, model, system.
        val device = dependency(DevToolsClient).device()
        AppLog.app.notice { "Launch: ${AppVersion.current.label}, ${device.distribution}, ${device.model}, ${device.system}" }
        // A recording or a followed run never outlives its process: end any ongoing
        // notification a killed process left behind.
        val dictationActivity = dependency(DictationLiveActivityClient)
        launchScope.launch { dictationActivity.endAll() }
        launchScope.launch(Dispatchers.IO) {
            val now = Instant.now()
            ShareHandoffStore.maintain(filesDir, cacheDir, now)
            LiNEBREAKCachePruner.prune(cacheDir, now.toEpochMilli())
            AgentImageSizeCache.live.warm()
        }
    }
}
