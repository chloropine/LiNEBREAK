package cc.linebreak.feature.system.update

import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.DependencyKey
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.asContextElement
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.log.AppLog
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.shared
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.time.Duration
import java.time.Instant

/**
 * Coordinates automatic release update checks (every 24 h), manual checks from Settings,
 * verified APK downloads, and unknown-sources permission before launching the Android installer.
 */
class AppUpdateStore(
    private val client: () -> AppUpdateClient = { dependency(AppUpdateClient) },
    private val now: () -> Instant = { dependency(DateClient).now() },
    scope: CoroutineScope? = null,
) {
    private val coroutineScope: CoroutineScope by lazy {
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
    private val lock = Any()
    private val _state = MutableStateFlow(AppUpdateState())
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    private var cleanedOnLaunch = false
    private var checkedOnLaunch = false

    fun checkOnLaunch() {
        val currentClient = client()
        if (!currentClient.isEnabled()) return
        if (checkedOnLaunch) return

        val currentStage = _state.value.stage
        when (currentStage) {
            is AppUpdateStage.Checking,
            is AppUpdateStage.Downloading,
            is AppUpdateStage.Verifying,
            is AppUpdateStage.ReadyToInstall,
            is AppUpdateStage.NeedsInstallPermission,
            is AppUpdateStage.Installing -> return
            else -> Unit
        }

        checkedOnLaunch = true
        if (!cleanedOnLaunch) {
            cleanedOnLaunch = true
            currentClient.cleanupOldApks()
        }

        launchCheck(currentClient, userInitiated = false)
    }

    fun checkIfDue() {
        val currentClient = client()
        if (!currentClient.isEnabled()) return

        val currentStage = _state.value.stage
        when (currentStage) {
            is AppUpdateStage.Checking,
            is AppUpdateStage.Downloading,
            is AppUpdateStage.Verifying,
            is AppUpdateStage.ReadyToInstall,
            is AppUpdateStage.NeedsInstallPermission,
            is AppUpdateStage.Installing -> return
            else -> Unit
        }

        if (!cleanedOnLaunch) {
            cleanedOnLaunch = true
            currentClient.cleanupOldApks()
        }

        val currentTime = now()
        val lastChecked = shared(SharedKeys.appUpdateLastCheckedAt).value
        if (lastChecked != null && Duration.between(lastChecked, currentTime) < CHECK_INTERVAL) {
            return
        }

        launchCheck(currentClient, userInitiated = false)
    }

    fun checkNow() {
        val currentClient = client()
        if (!currentClient.isEnabled()) return
        when (_state.value.stage) {
            is AppUpdateStage.Downloading,
            is AppUpdateStage.Verifying,
            is AppUpdateStage.Installing -> return
            else -> Unit
        }
        launchCheck(currentClient, userInitiated = true)
    }

    private fun launchCheck(currentClient: AppUpdateClient, userInitiated: Boolean) {
        val previous = synchronized(lock) { checkJob }
        previous?.cancel()
        val runningVersion = currentClient.currentVersion()
        if (userInitiated) {
            _state.update { it.copy(stage = AppUpdateStage.Checking) }
        }
        val job = coroutineScope.launch(DependencyValues.current.asContextElement()) {
            try {
                val release = currentClient.fetchLatestRelease()
                shared(SharedKeys.appUpdateLastCheckedAt).set(now())
                if (release != null && SemVer.isNewer(release.version, runningVersion)) {
                    val dismissed = shared(SharedKeys.appUpdateDismissedVersion).value == release.version
                    _state.update { current ->
                        current.copy(
                            stage = AppUpdateStage.Available(runningVersion, release),
                            promptVisible = if (userInitiated) current.promptVisible else !dismissed,
                        )
                    }
                } else if (userInitiated) {
                    _state.update { it.copy(stage = AppUpdateStage.UpToDate(runningVersion), promptVisible = false) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.app.info { "Update check skipped: ${error.javaClass.simpleName}" }
                if (userInitiated) {
                    _state.update {
                        it.copy(stage = AppUpdateStage.Failed(runningVersion, release = null, kind = AppUpdateFailureKind.CheckFailed))
                    }
                }
            }
        }
        synchronized(lock) { checkJob = job }
    }

    fun startDownload() {
        val currentClient = client()
        if (!currentClient.isEnabled()) return
        val (currentVersion, release) = when (val stage = _state.value.stage) {
            is AppUpdateStage.Available -> stage.currentVersion to stage.release
            is AppUpdateStage.Failed -> {
                val release = stage.release ?: return
                stage.currentVersion to release
            }
            else -> return
        }
        synchronized(lock) { downloadJob }?.cancel()
        _state.update {
            it.copy(
                stage = AppUpdateStage.Downloading(
                    currentVersion = currentVersion,
                    release = release,
                    bytesReceived = 0L,
                    totalBytes = release.apkSize,
                ),
            )
        }
        val job = coroutineScope.launch(DependencyValues.current.asContextElement()) {
            try {
                val file = currentClient.downloadAndVerify(
                    release,
                    { received, total ->
                        _state.update { current ->
                            val downloading = current.stage as? AppUpdateStage.Downloading
                            if (downloading != null && downloading.release.version == release.version) {
                                current.copy(
                                    stage = downloading.copy(
                                        bytesReceived = received,
                                        totalBytes = maxOf(total, received),
                                    ),
                                )
                            } else {
                                current
                            }
                        }
                    },
                    {
                        _state.update { current ->
                            if (current.stage is AppUpdateStage.Downloading) {
                                current.copy(stage = AppUpdateStage.Verifying(currentVersion, release))
                            } else {
                                current
                            }
                        }
                    },
                )
                _state.update {
                    it.copy(stage = AppUpdateStage.ReadyToInstall(currentVersion, release, file.absolutePath))
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(stage = AppUpdateStage.Available(currentVersion, release)) }
            } catch (_: AppUpdateChecksumException) {
                _state.update {
                    it.copy(stage = AppUpdateStage.Failed(currentVersion, release, AppUpdateFailureKind.ChecksumMismatch))
                }
            } catch (error: Exception) {
                AppLog.app.info { "Update download failed: ${error.javaClass.simpleName}" }
                _state.update {
                    it.copy(stage = AppUpdateStage.Failed(currentVersion, release, AppUpdateFailureKind.DownloadFailed))
                }
            }
        }
        synchronized(lock) { downloadJob = job }
    }

    fun cancelDownload() {
        synchronized(lock) {
            downloadJob?.cancel()
            downloadJob = null
        }
        _state.update { current ->
            when (val stage = current.stage) {
                is AppUpdateStage.Downloading -> current.copy(stage = AppUpdateStage.Available(stage.currentVersion, stage.release))
                is AppUpdateStage.Verifying -> current.copy(stage = AppUpdateStage.Available(stage.currentVersion, stage.release))
                else -> current
            }
        }
    }

    fun confirmInstall() {
        val currentClient = client()
        if (!currentClient.isEnabled()) return
        val (currentVersion, release, apkPath) = when (val stage = _state.value.stage) {
            is AppUpdateStage.ReadyToInstall -> Triple(stage.currentVersion, stage.release, stage.apkPath)
            is AppUpdateStage.NeedsInstallPermission -> Triple(stage.currentVersion, stage.release, stage.apkPath)
            is AppUpdateStage.Installing -> Triple(stage.currentVersion, stage.release, stage.apkPath)
            is AppUpdateStage.Failed -> {
                val release = stage.release ?: return
                val path = stage.apkPath ?: return
                Triple(stage.currentVersion, release, path)
            }
            else -> return
        }
        val file = File(apkPath)
        if (!file.isFile) {
            _state.update { it.copy(stage = AppUpdateStage.Available(currentVersion, release)) }
            return
        }
        if (currentClient.canRequestPackageInstalls()) {
            launchInstaller(currentClient, currentVersion, release, file)
        } else {
            _state.update {
                it.copy(stage = AppUpdateStage.NeedsInstallPermission(currentVersion, release, apkPath))
            }
        }
    }

    fun requestInstallPermissionAndContinue() {
        val currentClient = client()
        if (!currentClient.isEnabled()) return
        val (currentVersion, release, apkPath) = when (val stage = _state.value.stage) {
            is AppUpdateStage.NeedsInstallPermission -> Triple(stage.currentVersion, stage.release, stage.apkPath)
            is AppUpdateStage.Failed -> {
                if (stage.kind != AppUpdateFailureKind.PermissionDenied) return
                val release = stage.release ?: return
                val path = stage.apkPath ?: return
                Triple(stage.currentVersion, release, path)
            }
            else -> return
        }
        val file = File(apkPath)
        if (!file.isFile) {
            _state.update { it.copy(stage = AppUpdateStage.Available(currentVersion, release)) }
            return
        }
        coroutineScope.launch(DependencyValues.current.asContextElement()) {
            val granted = currentClient.requestInstallPermission() || currentClient.canRequestPackageInstalls()
            if (granted) {
                launchInstaller(currentClient, currentVersion, release, file)
            } else {
                _state.update {
                    it.copy(
                        stage = AppUpdateStage.Failed(
                            currentVersion,
                            release,
                            AppUpdateFailureKind.PermissionDenied,
                            apkPath,
                        ),
                    )
                }
            }
        }
    }

    private fun launchInstaller(
        currentClient: AppUpdateClient,
        currentVersion: String,
        release: AppUpdateRelease,
        file: File,
    ) {
        if (currentClient.launchApkInstaller(file)) {
            _state.update {
                it.copy(stage = AppUpdateStage.Installing(currentVersion, release, file.absolutePath))
            }
        } else {
            _state.update {
                it.copy(
                    stage = AppUpdateStage.Failed(
                        currentVersion,
                        release,
                        AppUpdateFailureKind.InstallLaunchFailed,
                        file.absolutePath,
                    ),
                )
            }
        }
    }

    /** Hides the update notification without marking the version permanently dismissed. */
    fun hidePrompt() {
        _state.update { it.copy(promptVisible = false) }
    }

    fun dismissPrompt() {
        val version = when (val stage = _state.value.stage) {
            is AppUpdateStage.Available -> stage.release.version
            is AppUpdateStage.ReadyToInstall -> stage.release.version
            is AppUpdateStage.NeedsInstallPermission -> stage.release.version
            is AppUpdateStage.Installing -> stage.release.version
            else -> null
        }
        if (version != null) {
            shared(SharedKeys.appUpdateDismissedVersion).set(version)
        }
        _state.update { it.copy(promptVisible = false) }
    }

    companion object Key : DependencyKey<AppUpdateStore> {
        val CHECK_INTERVAL: Duration = Duration.ofHours(24)

        override val liveValue: AppUpdateStore by lazy { AppUpdateStore() }
        override val testValue: AppUpdateStore
            get() = AppUpdateStore(
                now = { Instant.EPOCH },
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            )
    }
}
