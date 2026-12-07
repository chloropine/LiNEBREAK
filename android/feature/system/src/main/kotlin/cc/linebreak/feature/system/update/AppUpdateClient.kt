package cc.linebreak.feature.system.update

import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import cc.linebreak.core.dependencies.AppContext
import cc.linebreak.core.dependencies.DependencyKey
import cc.linebreak.core.dependencies.dependency
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

data class AppUpdateClient(
    /** Disabled in debug builds (`!BuildConfig.DEBUG`) so only release builds check for updates. */
    val isEnabled: () -> Boolean = { false },
    val currentVersion: () -> String = { "0.0.0" },
    val fetchLatestRelease: suspend () -> AppUpdateRelease? = { null },
    val downloadAndVerify: suspend (
        release: AppUpdateRelease,
        onProgress: (bytesReceived: Long, totalBytes: Long) -> Unit,
        onVerifying: () -> Unit,
    ) -> File = { _, _, _ -> throw IOException("Updates disabled in testValue") },
    val cleanupOldApks: () -> Unit = {},
    val canRequestPackageInstalls: () -> Boolean = { false },
    val requestInstallPermission: suspend () -> Boolean = { false },
    val launchApkInstaller: (File) -> Boolean = { false },
) {
    companion object Key : DependencyKey<AppUpdateClient> {
        private const val LATEST_RELEASE_URL = "https://api.github.com/repos/chloropine/LiNEBREAK/releases/latest"
        private const val DOWNLOAD_BASE_URL = "https://github.com/chloropine/LiNEBREAK/releases/download"
        private const val PROGRESS_STEP_BYTES = 64 * 1024L
        private val json = Json { ignoreUnknownKeys = true }

        override val liveValue: AppUpdateClient by lazy {
            live(isEnabled = { false }, currentVersion = { "0.0.0" })
        }

        override val testValue: AppUpdateClient get() = AppUpdateClient()

        fun live(
            isEnabled: () -> Boolean,
            currentVersion: () -> String,
        ): AppUpdateClient {
            val http by lazy {
                OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build()
            }

            fun context() = dependency(AppContext).applicationContext

            return AppUpdateClient(
                isEnabled = isEnabled,
                currentVersion = currentVersion,
                fetchLatestRelease = {
                    withContext(Dispatchers.IO) {
                        val request = Request.Builder()
                            .url(LATEST_RELEASE_URL)
                            .header("Accept", "application/vnd.github+json")
                            .header("User-Agent", "LiNEBREAK-Android/${currentVersion()}")
                            .build()
                        val call = http.newCall(request)
                        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
                        try {
                            call.execute().use { response ->
                                if (response.code == 404) return@withContext null
                                if (!response.isSuccessful) {
                                    throw IOException("GitHub returned HTTP ${response.code}")
                                }
                                val body = response.body.string()
                                parseRelease(json.decodeFromString(GitHubReleasePayload.serializer(), body))
                            }
                        } finally {
                            cancelHandle?.dispose()
                        }
                    }
                },
                downloadAndVerify = { release, onProgress, onVerifying ->
                    downloadAndVerifyApk(
                        http = http,
                        updatesDir = AppUpdateFileProvider.updatesDir(context()),
                        userAgent = "LiNEBREAK-Android/${currentVersion()}",
                        release = release,
                        onProgress = onProgress,
                        onVerifying = onVerifying,
                    )
                },
                cleanupOldApks = {
                    runCatching { clearDirectory(AppUpdateFileProvider.updatesDir(context())) }
                },
                canRequestPackageInstalls = {
                    context().packageManager.canRequestPackageInstalls()
                },
                requestInstallPermission = {
                    dependency(AppUpdateInstallPermissionClient).request()
                },
                launchApkInstaller = { file ->
                    runCatching {
                        val appContext = context()
                        val uri = FileProvider.getUriForFile(
                            appContext,
                            AppUpdateFileProvider.authority(appContext),
                            file,
                        )
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        appContext.startActivity(intent)
                        true
                    }.getOrDefault(false)
                },
            )
        }

        internal fun parseRelease(payload: GitHubReleasePayload): AppUpdateRelease? {
            if (payload.draft || payload.prerelease) return null
            val tag = payload.tag_name.trim()
            if (SemVer.parse(tag) == null) return null
            val version = tag.removePrefix("v").removePrefix("V")
            val apkName = "LiNEBREAK-$version.apk"
            val checksumName = "$apkName.sha256"
            val apkAsset = payload.assets.firstOrNull { it.name == apkName && it.size > 0L } ?: return null
            payload.assets.firstOrNull { it.name == checksumName && it.size > 0L } ?: return null
            val encodedTag = Uri.encode(tag)
            return AppUpdateRelease(
                tag = tag,
                version = version,
                notes = payload.body.orEmpty().trim(),
                apkName = apkName,
                apkSize = apkAsset.size,
                apkUrl = "$DOWNLOAD_BASE_URL/$encodedTag/${Uri.encode(apkName)}",
                checksumName = checksumName,
                checksumUrl = "$DOWNLOAD_BASE_URL/$encodedTag/${Uri.encode(checksumName)}",
            )
        }

        private suspend fun downloadAndVerifyApk(
            http: OkHttpClient,
            updatesDir: File,
            userAgent: String,
            release: AppUpdateRelease,
            onProgress: (Long, Long) -> Unit,
            onVerifying: () -> Unit,
        ): File = withContext(Dispatchers.IO) {
            if (!updatesDir.exists() && !updatesDir.mkdirs()) {
                throw IOException("Could not create update directory")
            }
            val finalFile = File(updatesDir, release.apkName)
            val partFile = File(updatesDir, "${release.apkName}.part")
            clearDirectory(updatesDir, keep = null)
            var promoted = false
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val apkRequest = Request.Builder()
                    .url(release.apkUrl)
                    .header("User-Agent", userAgent)
                    .build()
                val apkCall = http.newCall(apkRequest)
                val apkCancel = currentCoroutineContext()[Job]?.invokeOnCompletion { apkCall.cancel() }
                try {
                    apkCall.execute().use { response ->
                        if (!response.isSuccessful) throw IOException("Download returned HTTP ${response.code}")
                        val source = response.body.byteStream()
                        val buffer = ByteArray(16 * 1024)
                        var received = 0L
                        var lastReported = 0L
                        FileOutputStream(partFile).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = source.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue
                                received += read
                                if (received > release.apkSize) {
                                    throw IOException("Release APK exceeded expected size")
                                }
                                output.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                                if (received - lastReported >= PROGRESS_STEP_BYTES || received == release.apkSize) {
                                    lastReported = received
                                    onProgress(received, release.apkSize)
                                }
                            }
                        }
                        if (received != release.apkSize) {
                            throw IOException("Incomplete APK download")
                        }
                    }
                } finally {
                    apkCancel?.dispose()
                }

                onVerifying()
                val checksumRequest = Request.Builder()
                    .url(release.checksumUrl)
                    .header("User-Agent", userAgent)
                    .build()
                val checksumCall = http.newCall(checksumRequest)
                val checksumCancel = currentCoroutineContext()[Job]?.invokeOnCompletion { checksumCall.cancel() }
                val checksumBody = try {
                    checksumCall.execute().use { response ->
                        if (!response.isSuccessful) throw IOException("Checksum download returned HTTP ${response.code}")
                        response.body.string()
                    }
                } finally {
                    checksumCancel?.dispose()
                }
                val expected = parseSha256Checksum(checksumBody, release.apkName)
                    ?: throw AppUpdateChecksumException()
                val actual = digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
                if (actual != expected) {
                    throw AppUpdateChecksumException()
                }
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                promoted = true
                finalFile
            } finally {
                if (!promoted) {
                    partFile.delete()
                }
            }
        }

        private fun clearDirectory(dir: File, keep: File? = null) {
            dir.listFiles()?.forEach { child ->
                if (keep == null || child.canonicalPath != keep.canonicalPath) {
                    child.deleteRecursively()
                }
            }
        }
    }

    @Serializable
    internal data class GitHubReleasePayload(
        val tag_name: String = "",
        val body: String? = null,
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        val assets: List<GitHubAssetPayload> = emptyList(),
    )

    @Serializable
    internal data class GitHubAssetPayload(
        val name: String = "",
        val size: Long = 0L,
    )
}
