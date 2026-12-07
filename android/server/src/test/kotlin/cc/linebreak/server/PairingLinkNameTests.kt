package cc.linebreak.server

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.testing.WireFixture
import cc.linebreak.server.testing.WireFixture.Reply
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/** A pairing QR payload or deep link's optional `name` names the server it pairs. */
class PairingLinkNameTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun theQRPayloadAndDeepLinkCarryAName() {
        val qr = LiNEBREAKPairingLink.decode("""{"code":"abc","urls":["https://box.example"],"name":" Workshop "}""")!!
        assertEquals("Workshop", qr.name)
        val deepLink = LiNEBREAKPairingLink.decode("linebreak://pair?code=abc&url=https://box.example&name=Workshop")
        assertEquals(qr, deepLink)
        assertEquals("Workshop", qr.normalizedForRedemption.server.name)
        // Sharing keeps it.
        assertEquals(qr, LiNEBREAKPairingLink.decode(qr.deepLinkURL))
    }

    @Test
    fun withoutANameNothingChanges() {
        for (text in listOf(
            """{"code":"abc","urls":["https://box.example"]}""",
            """{"code":"abc","urls":["https://box.example"],"name":"  "}""",
            "linebreak://pair?code=abc&url=https://box.example",
            "linebreak://pair?code=abc&url=https://box.example&name=",
        )) {
            val link = LiNEBREAKPairingLink.decode(text)
            assertEquals(text, LiNEBREAKPairingLink(origin = "https://box.example", code = "abc"), link)
            assertEquals(text, LiNEBREAKPairingLink.decode("linebreak://pair?code=abc&url=https://box.example")!!.deepLinkURL, link!!.deepLinkURL)
        }
    }

    @Test
    fun otherAndRepeatedParametersAreStillRejected() {
        for (text in listOf(
            "linebreak://pair?code=abc&url=https://box.example&name=A&name=B",
            "linebreak://pair?code=abc&url=https://box.example&name=A&label=B",
        )) {
            assertNull(text, LiNEBREAKPairingLink.decode(text))
        }
    }

    @Test
    fun theLinksNameWinsOverTheComputersButNotTheUsers() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /auth/connect/abc" -> Reply.Json(200, """{"username":"device-user","token":"1790000000.synthetic_token_signature","device":{"name":"exe-vm"}}""")
                else -> Reply.status(404)
            }
        }
        try {
            val link = LiNEBREAKPairingLink.decode("linebreak://pair?code=abc&url=${fixture.server.url}&name=Workshop")!!
            val paired = LiNEBREAKClient.liveValue.redeemPairing(link)
            assertEquals("Workshop", paired.name)
            assertEquals("Workshop", paired.keepingLocalSettings(emptyList()).name)
            val renamed = LiNEBREAKServer(url = paired.url, username = "linebreak", password = "1780000000.old", name = "Desk")
            assertEquals("Desk", paired.keepingLocalSettings(listOf(renamed)).name)
        } finally {
            fixture.close()
        }
    }
}
