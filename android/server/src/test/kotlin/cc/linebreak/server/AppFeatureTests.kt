package cc.linebreak.server

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.live.ServerInfoPayload
import cc.linebreak.server.live.request
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.testing.WireFixture
import cc.linebreak.server.testing.WireFixture.Reply
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

class AppFeatureTests {
    @get:Rule val isolation = TestIsolationRule()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private suspend fun expectClientError(block: suspend () -> Unit): LiNEBREAKClientError {
        try {
            block()
        } catch (error: LiNEBREAKClientError) {
            return error
        }
        throw AssertionError("Expected an LiNEBREAKClientError")
    }

    @Test
    fun homeCacheWrittenByEarlierBuildsStillDecodes() {
        val legacy = """{"serverID":"kit|https://saved.example","version":"1.2.3","snapshot":{"projects":[],"sessions":[],"activeSessionIDs":[]}}"""
        val cache = json.decodeFromString(CachedHomeSnapshot.serializer(), legacy)
        assertEquals(
            CachedHomeSnapshot(
                serverID = "kit|https://saved.example",
                snapshot = LiNEBREAKHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()),
            ),
            cache,
        )
    }

    @Test
    fun v2PairingLinkDecodesOriginAndOneTimeCode() {
        assertEquals(
            LiNEBREAKPairingLink(origin = "http://10.0.10.26:4196", code = "Ab3_x-9Q"),
            LiNEBREAKPairingLink.decode("  http://10.0.10.26:4196/auth/connect/Ab3_x-9Q\n"),
        )
        assertEquals("https://box.example", LiNEBREAKPairingLink.decode("https://box.example/auth/connect/code")?.origin)
        assertEquals(true, LiNEBREAKPairingLink.decode("http://127.0.0.1:4096/auth/connect/code")?.isLoopback)
    }

    /** Pairing links as people copy them. */
    @Test
    fun copiedPairingLinksDecode() {
        val link = "https://abcdefghijklmnop.qrstuvwxyz12.opentunnel.xyz/auth/connect/Ab3_x-9QAb3_x-9QAb3_x-"
        val expected = LiNEBREAKPairingLink.decode(link)!!
        val line = "  $link"
        for (copy in listOf(
            line.take(80) + "\n" + line.drop(80), // an 80-column terminal's wrap, inside the code
            link.chunked(29).joinToString("\n  "), // the TUI's /pair box
            link.take(50) + "\r\n" + link.drop(50),
            "\n  Open a link to connect. Links work once and expire in 5 minutes.\n\n$line\n\n  Over SSH? Forward the port.\n",
            "Pair with: $link (expires in 5 min)",
            "$link.",
            "<$link>",
            "\"$link\"",
            "[link]($link)",
        )) {
            assertEquals(copy, expected, LiNEBREAKPairingLink.decodeCopied(copy))
        }
        // The TUI lists one link per address: one link with every address; loopback is never redeemed.
        val listed = LiNEBREAKPairingLink.decodeCopied("Links\nhttp://127.0.0.1:4096/auth/connect/Ab3_x-9QAb3_x-9QAb3_x-\n$link")
        assertEquals(listOf("http://127.0.0.1:4096", expected.origin), listed?.candidateOrigins)
        assertEquals(listOf(expected.origin), listed?.redeemOrigins)
        for (text in listOf(
            "hello",
            "see https://example.com/docs.",
            "https://box.example/auth/connect/code?next=/",
            "https://evil.example/?u=https://box.example/auth/connect/code",
        )) {
            assertNull(text, LiNEBREAKPairingLink.decodeCopied(text))
        }
    }

    @Test
    fun rejectsMalformedPairingLinks() {
        for (link in listOf(
            "ftp://box.example/auth/connect/code",
            "https://box.example/auth/connect/",
            "https://box.example/auth/connect/code/extra",
            "https://box.example/connect/code",
            "https://box.example/auth/connect/code?next=/",
            "https://box.example/auth/connect/code#frag",
            "https://user:pass@box.example/auth/connect/code",
            "https://box.example/auth/connect/co%2Fde",
        )) {
            assertNull(link, LiNEBREAKPairingLink.decode(link))
        }
    }

    @Test
    fun pairingPayloadListsEveryAddressInOrder() {
        assertEquals(
            LiNEBREAKPairingLink(origin = "http://192.168.1.10:4096", code = "Ab3_x-9Q", alternateOrigins = listOf("http://100.64.0.3:4096")),
            LiNEBREAKPairingLink.decode("""{"code":"Ab3_x-9Q","urls":["http://192.168.1.10:4096","http://100.64.0.3:4096"]}"""),
        )
        val duplicated = LiNEBREAKPairingLink.decode(
            """{"code":"abc","urls":["HTTP://192.168.1.10:4096","https://box.example","http://192.168.1.10:4096/"]}""",
        )
        assertEquals("http://192.168.1.10:4096", duplicated?.origin)
        assertEquals(listOf("http://192.168.1.10:4096", "https://box.example"), duplicated?.candidateOrigins)
        assertEquals(true, LiNEBREAKPairingLink.decode("""{"code":"abc","urls":["http://127.0.0.1:4096"]}""")?.isLoopback)
        assertEquals(false, LiNEBREAKPairingLink.decode("""{"code":"abc","urls":["http://127.0.0.1:4096","http://10.0.0.2:4096"]}""")?.isLoopback)
    }

    @Test
    fun rejectsMalformedPairingPayloads() {
        for (payload in listOf(
            """{"code":"ab/c","urls":["http://192.168.1.10:4096"]}""",
            """{"code":"åbc","urls":["http://192.168.1.10:4096"]}""",
            """{"code":"","urls":["http://192.168.1.10:4096"]}""",
            """{"code":"abc","urls":[]}""",
            """{"code":"abc"}""",
            """{"urls":["http://192.168.1.10:4096"]}""",
            """{"code":"abc","urls":["ftp://192.168.1.10:4096"]}""",
            """{"code":"abc","urls":["http://192.168.1.10:4096","not a url"]}""",
            """{"code":"abc","urls":["http://192.168.1.10:4096","https://box.example/api"]}""",
            """{"code":"abc","urls":["http://user:pass@192.168.1.10:4096"]}""",
            """{"code":"abc","urls":["http://192.168.1.10:4096?x=1"]}""",
            """{"code":"abc","urls":"http://192.168.1.10:4096"}""",
            """{"code":"abc","urls":["http://192.168.1.10:4096"]""",
        )) {
            assertNull(payload, LiNEBREAKPairingLink.decode(payload))
        }
    }

    @Test
    fun customSchemePairingDeepLinksDecodeEveryReachableAddress() {
        val single = LiNEBREAKPairingLink.decode("linebreak://pair?code=Ab3_x-9Q&url=https://mini-trial.taila8e7c7.ts.net:4196")
        assertEquals(LiNEBREAKPairingLink(origin = "https://mini-trial.taila8e7c7.ts.net:4196", code = "Ab3_x-9Q"), single)

        val multiple = LiNEBREAKPairingLink.decode(
            "linebreak://pair?code=Ab3_x-9Q&url=http://192.168.1.10:4196&url=https://mini-trial.taila8e7c7.ts.net:4196/",
        )
        assertEquals(
            LiNEBREAKPairingLink(
                origin = "http://192.168.1.10:4196", code = "Ab3_x-9Q",
                alternateOrigins = listOf("https://mini-trial.taila8e7c7.ts.net:4196"),
            ),
            multiple,
        )

        val pathForm = LiNEBREAKPairingLink.decode(
            "linebreak://connect/Ab3_x-9Q?urls=%5B%22https%3A%2F%2Fmini-trial.taila8e7c7.ts.net%3A4196%22%5D",
        )
        assertEquals(LiNEBREAKPairingLink(origin = "https://mini-trial.taila8e7c7.ts.net:4196", code = "Ab3_x-9Q"), pathForm)

        val roundTrip = multiple!!.deepLinkURL
        assertEquals("linebreak", URI(roundTrip).scheme)
        assertEquals(multiple, LiNEBREAKPairingLink.decode(roundTrip))
        assertTrue(LiNEBREAKPairingLink.shouldHandleOpenURL(roundTrip))
    }

    @Test
    fun rejectsCredentialBearingOrMalformedPairingLinksButStillInterceptsEndpoint() {
        for (link in listOf(
            "linebreak://connect?url=https://mini-trial.taila8e7c7.ts.net:4196&username=linebreak&password=synthetic-pw",
            "linebreak://pair?code=Ab3_x-9Q&url=https://mini-trial.taila8e7c7.ts.net:4196&password=synthetic-pw",
            "linebreak://pair?code=Ab3_x-9Q&url=https://mini-trial.taila8e7c7.ts.net:4196&token=synthetic-token",
            "linebreak://user:pass@pair?code=Ab3_x-9Q&url=https://mini-trial.taila8e7c7.ts.net:4196",
            "linebreak://pair:4196?code=Ab3_x-9Q&url=https://mini-trial.taila8e7c7.ts.net:4196",
            "linebreak://pair/other?code=Ab3_x-9Q&url=https://mini-trial.taila8e7c7.ts.net:4196",
            "linebreak://pair?code=Ab3_x-9Q&url=ftp://mini-trial.taila8e7c7.ts.net:4196",
            "linebreak://pair?code=Ab3_x-9Q&url=https://mini-trial.taila8e7c7.ts.net:4196#frag",
            "linebreak://pair?code=Ab3_x-9Q",
            "https://linebreak.abc123.opentunnel.xyz/auth/connect/Ab3_x-9Q#frag",
            "https://linebreak.abc123.opentunnel.xyz/auth/connect/Ab3_x-9Q?extra=1",
            "https://linebreak.abc123.opentunnel.xyz/auth/connect/bad!code",
        )) {
            assertNull(link, LiNEBREAKPairingLink.decode(link))
            assertTrue(link, LiNEBREAKPairingLink.isPairingEndpoint(link))
            // The string checks apply to every link here.
            assertTrue(link, LiNEBREAKPairingLink.shouldHandleOpenURL(link))
            assertNull(link, LiNEBREAKPairingLink.shareableURL(link))
        }
    }

    @Test
    fun anUnusableAddressInAPairingCodeIsNamedWithoutItsSecrets() {
        val code = "Ab3_x-9QAb3_x-9QAb3_x-"
        // `linebreak pair --url` behind a reverse proxy at a path: the one address can't work.
        val withPath = """{"code":"$code","urls":["http://192.168.1.10:4096","https://box.example/linebreak"]}"""
        assertNull(LiNEBREAKPairingLink.decode(withPath))
        assertEquals(
            LiNEBREAKPairingLink.UnusableAddress("https://box.example/linebreak", "has a path, and the server must be at the root of its address"),
            LiNEBREAKPairingLink.unusableAddress(withPath),
        )
        val withSecrets = "linebreak://pair?code=$code&url=" + java.net.URLEncoder.encode("https://kit:hunter2@box.example/?token=abc", "UTF-8")
        assertNull(LiNEBREAKPairingLink.decode(withSecrets))
        assertEquals(
            LiNEBREAKPairingLink.UnusableAddress("https://box.example/", "includes a user name or password"),
            LiNEBREAKPairingLink.unusableAddress(withSecrets),
        )
        assertEquals("doesn’t start with http:// or https://", LiNEBREAKPairingLink.unusableAddress("""{"code":"$code","urls":["ftp://box.example"]}""")?.reason)
        assertEquals("has a port outside 1–65535", LiNEBREAKPairingLink.unusableAddress("""{"code":"$code","urls":["http://box.example:70000"]}""")?.reason)
        // Not a pairing code at all, a bad code, or nothing wrong with the addresses: no address to name.
        assertNull(LiNEBREAKPairingLink.unusableAddress("https://box.example/linebreak"))
        assertNull(LiNEBREAKPairingLink.unusableAddress("""{"code":"bad!code","urls":["https://box.example/linebreak"]}"""))
        assertNull(LiNEBREAKPairingLink.unusableAddress("""{"code":"$code","urls":["https://box.example"]}"""))
    }

    @Test
    fun alreadyUsedPairingCodeReportsClearErrorWithoutRetrying() = runTest {
        val consumed = AtomicBoolean(false)
        val fixture = WireFixture { request ->
            if (request.route != "GET /auth/connect/synth_code_1") return@WireFixture Reply.status(404)
            if (consumed.getAndSet(true)) {
                Reply.Json(401, """{"error":"invalid or expired code"}""")
            } else {
                Reply.Json(200, """{"username":"device-user","token":"1790000000.synthetic_token_signature"}""")
            }
        }
        try {
            val link = LiNEBREAKPairingLink.decode("linebreak://pair?code=synth_code_1&url=${fixture.server.url}")
            assertNotNull(link)
            // First redemption consumes the single-use code.
            val firstServer = LiNEBREAKClient.liveValue.redeemPairing(link!!)
            assertEquals("device-user", firstServer.username)
            assertTrue(firstServer.usesPairingToken)
            assertEquals("1790000000.synthetic_token_signature", firstServer.password)
            assertEquals(1, fixture.requests.count { it.path == "/auth/connect/synth_code_1" })

            // A second attempt (e.g. after a browser preview consumed the code) fails once with 401 and no retry.
            val error = expectClientError { LiNEBREAKClient.liveValue.redeemPairing(link) }
            assertEquals(401, error.statusCode)
            assertEquals("This pairing code expired or was already used. Run `linebreak pair` again.", error.message)
            assertEquals(2, fixture.requests.count { it.path == "/auth/connect/synth_code_1" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun pairingRedemptionPrefersTheCodesAddressesAndKeepsReportedOnesAsFallbacks() = runTest {
        val tunnel = "https://k7f3m2qz9x.opentunnel.dev"
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /auth/connect/synth_code_2" -> Reply.Json(200, """{"username":"device-user","token":"1790000000.synthetic_token_signature"}""")
                "GET /api/info" -> Reply.Json(
                    200,
                    """{"version":"2.0.0","pid":1,"urls":["http://127.0.0.1:4096","http://192.168.1.10:4096","$tunnel/"],"paths":{"tmp":"/tmp"}}""",
                )
                else -> Reply.status(404)
            }
        }
        try {
            // `linebreak pair --url <address>`: the code lists only the address the person chose.
            val link = LiNEBREAKPairingLink.decode("""{"code":"synth_code_2","urls":["${fixture.server.url}"]}""")
            val server = LiNEBREAKClient.liveValue.redeemPairing(link!!)
            assertEquals(fixture.server.url, server.url)
            assertEquals(listOf(fixture.server.url), server.preferredURLs)
            assertEquals("Reported addresses stay as fallbacks, without loopback", listOf("http://192.168.1.10:4096", tunnel), server.alternateURLs)
            // The fixture's name is an internet address, so the LAN one isn't held back; the tunnel is.
            assertEquals(listOf(fixture.server.url, "http://192.168.1.10:4096"), server.firstAttemptURLs)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun pairingRedemptionRejectsRedirectsWhileOrdinaryRequestsFollowRedirectsAsBefore() = runTest {
        val redirectTarget = WireFixture(scheme = "https") { Reply.Json(200, """{"username":"device-user","token":"1790000000.redirected_token_signature"}""") }
        val targetURL = redirectTarget.server.url
        val redirectSource = WireFixture(scheme = "https") { request ->
            when (request.route) {
                "GET /auth/connect/synth_redirect" ->
                    Reply.Json(302, "", headers = mapOf("Location" to "$targetURL/auth/connect/synth_redirect"))
                else -> Reply.status(404)
            }
        }
        val ordinaryTarget = WireFixture(scheme = "http") {
            Reply.Json(200, """{"version":"2.0.0","pid":1,"urls":[],"paths":{"tmp":"/tmp"}}""")
        }
        val ordinaryTargetURL = ordinaryTarget.server.url
        val ordinaryRedirectSource = WireFixture(scheme = "https") {
            Reply.Json(302, "", headers = mapOf("Location" to "$ordinaryTargetURL/api/info"))
        }
        try {
            val link = LiNEBREAKPairingLink.decode("linebreak://pair?code=synth_redirect&url=${redirectSource.server.url}")!!
            val error = expectClientError { LiNEBREAKClient.liveValue.redeemPairing(link) }
            assertEquals(302, error.statusCode)
            assertEquals(1, redirectSource.requests.size)
            assertTrue("Single-use pairing redemption must never follow a redirect", redirectTarget.requests.isEmpty())

            // Ordinary requests keep the default redirect handling.
            request<ServerInfoPayload>("/api/info", server = ordinaryRedirectSource.server)
            assertEquals(1, ordinaryRedirectSource.requests.size)
            assertEquals(1, ordinaryTarget.requests.size)

            // An address probe doesn't: a redirect is a captive portal, not the server.
            expectClientError { LiNEBREAKClient.liveValue.health(ordinaryRedirectSource.server) }
            assertEquals(2, ordinaryRedirectSource.requests.size)
            assertEquals(1, ordinaryTarget.requests.size)
        } finally {
            redirectTarget.close()
            redirectSource.close()
            ordinaryTarget.close()
            ordinaryRedirectSource.close()
        }
    }

    @Test
    fun pairedServersAreRecognisedByTheirSessionToken() {
        assertTrue(LiNEBREAKServer(url = "http://a", username = "linebreak", password = "1792565443.Xr2dC8pLq0Z_vY4mN7bK1sA9eT3uW6jH5fG").usesPairingToken)
        assertFalse(LiNEBREAKServer(url = "http://a", username = "linebreak", password = "onboarding-test").usesPairingToken)
    }

    @Test
    fun reachabilityRanksPublicThenTailscaleThenLANThenLoopback() {
        val urls = listOf(
            "http://127.0.0.1:4102", "http://10.0.10.15:4102", "http://192.168.139.3:4102", "http://172.28.0.1:4102",
            "http://100.84.220.87:4102", "https://box.ts.net:4102", "http://203.0.113.9:4102",
        )
        val ranked = urls.withIndex()
            .sortedWith(compareBy({ LiNEBREAKServer.reachabilityRank(it.value) }, { it.index }))
            .map { it.value }
        assertEquals(
            listOf(
                "http://203.0.113.9:4102",
                "https://box.ts.net:4102",
                "http://100.84.220.87:4102",
                "http://10.0.10.15:4102",
                "http://192.168.139.3:4102",
                "http://172.28.0.1:4102",
                "http://127.0.0.1:4102",
            ),
            ranked,
        )
    }
}
