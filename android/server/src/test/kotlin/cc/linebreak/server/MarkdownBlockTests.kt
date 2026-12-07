package cc.linebreak.server

import cc.linebreak.core.testing.TestIsolationRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test

class MarkdownBlockTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun markdownImageClientDecodesDataURIAndCachesInIsolatedTestScope() = runTest {
        val client = LiNEBREAKClient.testValue
        val server = LiNEBREAKServer(url = "http://localhost:4096", username = "", password = "")
        val dataURI = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
        val key = LiNEBREAKClient.markdownImageKey(server, "/tmp", dataURI)
        assertEquals("${server.persistenceID}|/tmp|$dataURI", key)
        assertNull(client.cachedMarkdownImage(key))
        val loaded = client.markdownImage(server, "/tmp", dataURI, null)
        assertNotNull(loaded)
        assertSame(loaded, client.cachedMarkdownImage(key))
        assertNull("Each test client has its own cache", LiNEBREAKClient.testValue.cachedMarkdownImage(key))
    }
}
