package cc.linebreak.feature.system.update

import cc.linebreak.core.dependencies.withDependenciesSuspending
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.testing.TestIsolationRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateTests {
    @get:Rule val isolation = TestIsolationRule()
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun semVerParsesValidTagsAndOrdersPrecedence() {
        val v012 = SemVer.parse("v0.1.2")!!
        val v0110 = SemVer.parse("v0.1.10")!!
        assertTrue(v0110 > v012)
        assertTrue(SemVer.isNewer("v0.1.10", "0.1.2"))
        assertFalse(SemVer.isNewer("v0.1.2", "0.1.2"))
        assertFalse(SemVer.isNewer("v0.1.1", "0.1.2"))

        val rc1 = SemVer.parse("v1.0.0-rc.1")!!
        val rc2 = SemVer.parse("v1.0.0-rc.2")!!
        val final = SemVer.parse("1.0.0+release")!!
        assertTrue(rc2 > rc1)
        assertTrue(final > rc2)
        assertEquals(0, final.compareTo(SemVer.parse("1.0.0+other")!!))

        assertNull(SemVer.parse("latest"))
        assertNull(SemVer.parse("1.2"))
        assertNull(SemVer.parse("v01.2.3"))
        assertNull(SemVer.parse(""))
    }

    @Test
    fun parseSha256ChecksumAcceptsStandardFormatsAndRejectsMismatches() {
        val hex = "BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"
        val asset = "LiNEBREAK-0.1.3.apk"
        assertEquals(hex.lowercase(), parseSha256Checksum("$hex  $asset\n", asset))
        assertEquals(hex.lowercase(), parseSha256Checksum("$hex *$asset\r\n", asset))
        assertNull(parseSha256Checksum("$hex  other.apk\n", asset))
        assertNull(parseSha256Checksum("deadbeef  $asset\n", asset))
        assertNull(parseSha256Checksum("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz  $asset", asset))
    }

    @Test
    fun disabledBuildNeverCallsGitHubOrShowsPrompt() = runTest {
        var fetchCalls = 0
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val client = AppUpdateClient(
            isEnabled = { false },
            currentVersion = { "0.1.2" },
            fetchLatestRelease = {
                fetchCalls += 1
                release("0.9.0")
            },
        )
        withDependenciesSuspending({ this[AppUpdateClient] = client }) {
            val store = AppUpdateStore(
                client = { client },
                now = { Instant.ofEpochSecond(1_000_000) },
                scope = CoroutineScope(SupervisorJob() + dispatcher),
            )
            store.checkIfDue()
            store.checkNow()
            assertEquals(0, fetchCalls)
            assertEquals(AppUpdateStage.Idle, store.state.value.stage)
            assertFalse(store.state.value.promptVisible)
        }
    }

    @Test
    fun autoCheckThrottlesTo24HoursAndRespectsDismissal() = runTest {
        val fetches = AtomicInteger(0)
        var currentNow = Instant.ofEpochSecond(1_700_000_000)
        var offered = release("0.1.3")
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val client = AppUpdateClient(
            isEnabled = { true },
            currentVersion = { "0.1.2" },
            fetchLatestRelease = {
                fetches.incrementAndGet()
                offered
            },
        )
        withDependenciesSuspending({ this[AppUpdateClient] = client }) {
            val store = AppUpdateStore(
                client = { client },
                now = { currentNow },
                scope = CoroutineScope(SupervisorJob() + dispatcher),
            )

            // Initial auto-check discovers 0.1.3 and opens prompt.
            store.checkIfDue()
            assertEquals(1, fetches.get())
            val first = store.state.value
            assertTrue(first.stage is AppUpdateStage.Available)
            assertTrue(first.promptVisible)

            // Within 24h window: skipped.
            currentNow = currentNow.plusSeconds(3600)
            store.checkIfDue()
            assertEquals(1, fetches.get())

            // Dismissing suppresses future prompts for 0.1.3.
            store.dismissPrompt()
            assertFalse(store.state.value.promptVisible)
            assertEquals("0.1.3", shared(SharedKeys.appUpdateDismissedVersion).value)

            // Past 24h with same version: fetches quietly without re-prompting.
            currentNow = currentNow.plusSeconds(25 * 3600)
            store.checkIfDue()
            assertEquals(2, fetches.get())
            assertFalse(store.state.value.promptVisible)

            // Past 24h when a newer version ships: re-prompts.
            offered = release("0.1.4")
            currentNow = currentNow.plusSeconds(25 * 3600)
            store.checkIfDue()
            assertEquals(3, fetches.get())
            val latestStage = store.state.value.stage as AppUpdateStage.Available
            assertEquals("0.1.4", latestStage.release.version)
            assertTrue(store.state.value.promptVisible)
        }
    }

    @Test
    fun downloadVerifyAndInstallPermissionFlow() = runTest {
        val apkFile = temp.newFile("LiNEBREAK-0.1.3.apk").apply { writeText("apk-bytes") }
        var permissionGranted = false
        var requestPermissionResult = false
        var launchedFile: File? = null
        val stages = mutableListOf<AppUpdateStage>()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)

        val client = AppUpdateClient(
            isEnabled = { true },
            currentVersion = { "0.1.2" },
            fetchLatestRelease = { release("0.1.3", apkSize = 1024) },
            downloadAndVerify = { release, onProgress, onVerifying ->
                onProgress(512L, release.apkSize)
                stages += AppUpdateStage.Downloading("0.1.2", release, 512L, release.apkSize)
                onVerifying()
                apkFile
            },
            canRequestPackageInstalls = { permissionGranted },
            requestInstallPermission = {
                permissionGranted = requestPermissionResult
                requestPermissionResult
            },
            launchApkInstaller = { file ->
                launchedFile = file
                true
            },
        )

        withDependenciesSuspending({ this[AppUpdateClient] = client }) {
            val store = AppUpdateStore(
                client = { client },
                now = { Instant.ofEpochSecond(1_700_000_000) },
                scope = CoroutineScope(SupervisorJob() + dispatcher),
            )
            store.checkNow()
            assertTrue(store.state.value.stage is AppUpdateStage.Available)

            store.startDownload()
            assertTrue(stages.isNotEmpty())
            val ready = store.state.value.stage as AppUpdateStage.ReadyToInstall
            assertEquals(apkFile.absolutePath, ready.apkPath)

            // Missing permission routes to NeedsInstallPermission before launching installer.
            store.confirmInstall()
            assertTrue(store.state.value.stage is AppUpdateStage.NeedsInstallPermission)
            assertNull(launchedFile)

            // Denied in Android Settings surfaces PermissionDenied error.
            store.requestInstallPermissionAndContinue()
            val denied = store.state.value.stage as AppUpdateStage.Failed
            assertEquals(AppUpdateFailureKind.PermissionDenied, denied.kind)
            assertNull(launchedFile)

            // Granted in Android Settings immediately continues to APK installer.
            requestPermissionResult = true
            store.requestInstallPermissionAndContinue()
            assertTrue(store.state.value.stage is AppUpdateStage.Installing)
            assertEquals(apkFile.absolutePath, launchedFile?.absolutePath)
        }
    }

    @Test
    fun checkOnLaunchRunsWithin24HourThrottleAndHidePromptPreservesDismissalState() = runTest {
        val fetches = AtomicInteger(0)
        val currentNow = Instant.ofEpochSecond(1_700_000_000)
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val client = AppUpdateClient(
            isEnabled = { true },
            currentVersion = { "0.2.0" },
            fetchLatestRelease = {
                fetches.incrementAndGet()
                release("0.3.0")
            },
        )
        withDependenciesSuspending({ this[AppUpdateClient] = client }) {
            // Even when a recent check was recorded minutes ago, cold launch still checks.
            shared(SharedKeys.appUpdateLastCheckedAt).set(currentNow.minusSeconds(300))
            val store = AppUpdateStore(
                client = { client },
                now = { currentNow },
                scope = CoroutineScope(SupervisorJob() + dispatcher),
            )

            store.checkOnLaunch()
            assertEquals(1, fetches.get())
            assertTrue(store.state.value.stage is AppUpdateStage.Available)
            assertTrue(store.state.value.promptVisible)

            // Calling checkOnLaunch again in the same process does not re-fetch.
            store.checkOnLaunch()
            assertEquals(1, fetches.get())

            // Navigating to the update screen hides the banner without permanently dismissing the version.
            store.hidePrompt()
            assertFalse(store.state.value.promptVisible)
            assertNull(shared(SharedKeys.appUpdateDismissedVersion).value)
        }
    }

    @Test
    fun checksumMismatchSurfacesVerificationFailure() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val client = AppUpdateClient(
            isEnabled = { true },
            currentVersion = { "0.1.2" },
            fetchLatestRelease = { release("0.1.3") },
            downloadAndVerify = { _, onProgress, onVerifying ->
                onProgress(1024L, 1024L)
                onVerifying()
                throw AppUpdateChecksumException()
            },
        )
        withDependenciesSuspending({ this[AppUpdateClient] = client }) {
            val store = AppUpdateStore(
                client = { client },
                now = { Instant.ofEpochSecond(1_700_000_000) },
                scope = CoroutineScope(SupervisorJob() + dispatcher),
            )
            store.checkNow()
            store.startDownload()
            val failed = store.state.value.stage as AppUpdateStage.Failed
            assertEquals(AppUpdateFailureKind.ChecksumMismatch, failed.kind)
            assertEquals("0.1.3", failed.release?.version)
        }
    }

    private fun release(version: String, apkSize: Long = 1024L) = AppUpdateRelease(
        tag = "v$version",
        version = version,
        notes = "Fixes and improvements",
        apkName = "LiNEBREAK-$version.apk",
        apkSize = apkSize,
        apkUrl = "https://github.com/chloropine/LiNEBREAK/releases/download/v$version/LiNEBREAK-$version.apk",
        checksumName = "LiNEBREAK-$version.apk.sha256",
        checksumUrl = "https://github.com/chloropine/LiNEBREAK/releases/download/v$version/LiNEBREAK-$version.apk.sha256",
    )
}
