package cc.linebreak.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingOpensDrawerAppTests {
    @Test
    fun aComputerSharingAnAddressWithASavedOneIsNotNew() {
        val saved = LiNEBREAKServer(url = "http://100.64.0.3:4096", username = "linebreak", password = "a")
        val paired = LiNEBREAKServer(
            url = "http://192.168.1.10:4096", username = "linebreak", password = "b", alternateURLs = listOf("http://100.64.0.3:4096"),
        )
        assertFalse(paired.isNewComputer(listOf(saved)))
        assertTrue(paired.isNewComputer(emptyList()))
        assertTrue(paired.isNewComputer(listOf(LiNEBREAKServer(url = "http://10.0.0.9:4096", username = "linebreak", password = "c"))))
    }
}
