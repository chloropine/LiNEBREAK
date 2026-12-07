package cc.linebreak.server

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.retry.ServerContact
import cc.linebreak.server.testing.WireFixture
import cc.linebreak.server.testing.WireFixture.Reply
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** These catch missing identity on the transport paths that bypass perform. */
class PassiveNetworkWireTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun finalImageResponseOriginNeverEstablishesUnrelatedServerContact() = runTest {
        for (serverRead in listOf(true, false)) {
            val final = "http://redirect-${UUID.randomUUID().toString().lowercase()}.invalid/image.png".toHttpUrl()
            val fixture = WireFixture(scheme = "http", responseURL = final) { Reply.Json(200, "not an image") }
            try {
                val original = "http://${fixture.host}/api/fs/read/image.png".toHttpUrl()
                assertFalse(ServerContact.shared.hasAnsweredHTTPOrigin(original))
                assertFalse(ServerContact.shared.hasAnsweredHTTPOrigin(final))
                LiNEBREAKClient.liveValue.markdownImage(
                    fixture.server, if (serverRead) "/project" else null, if (serverRead) "image.png" else original.toString(), null,
                )
                assertEquals(1, fixture.requests.size)
                assertEquals(serverRead, ServerContact.shared.hasAnsweredHTTPOrigin(original))
                assertFalse("A final response URL is never remembered as first-party contact", ServerContact.shared.hasAnsweredHTTPOrigin(final))
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun explicitImageURLsStayExternalEvenOnTheServerOrigin() = runTest {
        for (scheme in listOf("https", "HTTPS")) {
            val fixture = WireFixture { Reply.Json(200, "not an image") }
            try {
                LiNEBREAKClient.liveValue.markdownImage(fixture.server, null, "$scheme://${fixture.host}/api/fs/read/private.png", null)
                val request = fixture.requests.first()
                assertTrue(request.header("X-LiNEBREAK-Op") == null && request.header("X-LiNEBREAK-Req") == null)
                assertNull(request.header("Authorization"))
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun serverMarkdownReadsCarryTaskIdentity() = runTest {
        val fixture = WireFixture { Reply.Json(200, "not an image") }
        try {
            LiNEBREAKClient.liveValue.markdownImage(fixture.server, "/test", "picture.png", null)
            val request = fixture.requests.first()
            assertNotNull(UUID.fromString(request.header("X-LiNEBREAK-Op")!!))
            assertNotNull(UUID.fromString(request.header("X-LiNEBREAK-Req")!!))
            assertEquals("1", request.header("X-LiNEBREAK-Attempt"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun streamConnectionsHaveIndependentIdentityNotInventedRetryNumbers() = runTest {
        val fixture = WireFixture { Reply.Json(200, "data: {\"type\":\"server.connected\"}\n\n") }
        try {
            repeat(2) {
                try {
                    LiNEBREAKClient.liveValue.events(fixture.server).collect()
                } catch (_: LiNEBREAKClientError) {
                    // EOF is the stream's expected terminal error.
                }
            }
            val requests = fixture.requests
            assertEquals(2, requests.size)
            assertTrue(requests.all { it.header("X-LiNEBREAK-Attempt") == null })
            assertNotEquals(requests[0].header("X-LiNEBREAK-Op"), requests[1].header("X-LiNEBREAK-Op"))
            assertNotEquals(requests[0].header("X-LiNEBREAK-Req"), requests[1].header("X-LiNEBREAK-Req"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun anExternalImageWithAServerShapedPathGetsNoCorrelationHeaders() = runTest {
        val server = WireFixture { Reply.status(404) }
        val external = WireFixture { Reply.Json(200, "not an image") }
        try {
            LiNEBREAKClient.liveValue.markdownImage(server.server, null, "https://${external.host}/api/fs/read/private.png", null)
            val request = external.requests.first()
            assertTrue(request.header("X-LiNEBREAK-Op") == null && request.header("X-LiNEBREAK-Req") == null)
            assertNull(request.header("Authorization"))
        } finally {
            server.close()
            external.close()
        }
    }
}
