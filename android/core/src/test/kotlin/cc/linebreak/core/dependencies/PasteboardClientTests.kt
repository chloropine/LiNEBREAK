package cc.linebreak.core.dependencies

import android.content.ClipboardManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PasteboardClientTests {
    @Test fun copiedLinksPutTheFullUrlInTheClipboardText() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val clipboard = context.getSystemService(ClipboardManager::class.java)!!
        val url = "https://example.com:8443/files/a%20b?download=1#preview"
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            withDependenciesSuspending({ this[AppContext] = context }) {
                PasteboardClient.liveValue.setURL(url)
                assertEquals(url, clipboard.primaryClip!!.getItemAt(0).text?.toString())
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
