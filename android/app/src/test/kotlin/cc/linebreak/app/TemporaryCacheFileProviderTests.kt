package cc.linebreak.app

import android.app.Application
import androidx.core.content.FileProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TemporaryCacheFileProviderTests {
    @Test
    fun configuredProvidersOpenTemporaryFilesFromCache() {
        val context = RuntimeEnvironment.getApplication()
        val paths = listOf(
            "agentfiles" to "AgentFiles/id/preview.pdf",
            "agentfiles.drag" to "AgentFiles/Drag/id/preview.png",
            "media.files" to "media-share/id/image.png",
            "media.files" to "movie-share/id/video.mp4",
            "sessionexport" to "Exports/id/session.json",
            "devtools.files" to "diagnostics/report.zip",
            "appupdates" to "updates/LiNEBREAK-0.1.3.apk",
        )
        for ((provider, path) in paths) {
            val file = File(context.cacheDir, path).apply {
                parentFile!!.mkdirs()
                writeText("temporary")
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.$provider", file)
            assertEquals("content", uri.scheme)
            assertEquals("temporary", context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() })
        }
    }

    @Test
    fun providersDoNotExposePersistentFilesOrThePrivateInboundShareQueue() {
        val context = RuntimeEnvironment.getApplication()
        for (file in listOf(File(context.filesDir, "AgentFiles/id/preview.pdf"), File(context.cacheDir, "Shares/id/share.json"))) {
            for (provider in listOf("agentfiles", "appupdates")) {
                assertThrows(IllegalArgumentException::class.java) {
                    FileProvider.getUriForFile(context, "${context.packageName}.$provider", file)
                }
            }
        }
    }
}
