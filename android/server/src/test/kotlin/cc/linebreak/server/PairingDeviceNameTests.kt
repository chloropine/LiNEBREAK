package cc.linebreak.server

import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.internal.WireJson
import cc.linebreak.server.live.PairingSessionPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/** The pairing response's optional `device: { name }` names a newly paired computer. */
class PairingDeviceNameTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun decode(json: String): PairingSessionPayload = PairingSessionPayload.decode(WireJson.parseToJsonElement(json))

    @Test
    fun readsTheDeviceNameWhenTheServerReportsOne() {
        assertEquals("Kit’s MacBook Pro", decode("""{"username":"device-user","token":"t","device":{"name":"  Kit’s MacBook Pro "}}""").deviceName)
    }

    @Test
    fun todaysServersAndOddDevicesStillPair() {
        for (json in listOf(
            """{"username":"device-user","token":"t"}""",
            """{"username":"device-user","token":"t","device":null}""",
            """{"username":"device-user","token":"t","device":{}}""",
            """{"username":"device-user","token":"t","device":{"name":""}}""",
            """{"username":"device-user","token":"t","device":{"name":42}}""",
            """{"username":"device-user","token":"t","device":"mac"}""",
        )) {
            val payload = decode(json)
            assertEquals(json, "t", payload.token)
            assertNull(json, payload.deviceName)
        }
    }

    @Test
    fun pairingRequiresAnExplicitUsername() {
        for (json in listOf("""{"token":"t"}""", """{"token":"t","username":" "}""")) {
            val error = org.junit.Assert.assertThrows(LiNEBREAKClientError::class.java) { decode(json) }
            assertEquals("The LiNEBREAK pairing response is missing a non-blank username.", error.message)
        }
    }

    @Test
    fun aNameTheUserGaveWinsOverTheReportedOne() {
        val saved = LiNEBREAKServer(url = "https://abc.opentunnel.xyz", username = "linebreak", password = "1780000000.old", name = "Desk")
        val paired = LiNEBREAKServer(url = saved.url, username = "linebreak", password = "1790000000.new").copy(name = "Kit’s MacBook Pro")
        assertEquals("Desk", paired.keepingLocalSettings(listOf(saved)).name)
        val unnamed = saved.copy(name = null)
        assertEquals("Kit’s MacBook Pro", paired.keepingLocalSettings(listOf(unnamed)).name)
        assertEquals("Kit’s MacBook Pro", paired.keepingLocalSettings(emptyList()).name)
    }
}
