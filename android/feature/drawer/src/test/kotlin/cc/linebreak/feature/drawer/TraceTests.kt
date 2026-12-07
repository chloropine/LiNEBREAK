package cc.linebreak.feature.drawer

import cc.linebreak.core.diagnostics.ProblemReportBuilder
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class ProblemReportContextTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun noReportOutputCarriesTheServerAddressOrUsername() {
        val secret = LiNEBREAKServer(url = "https://secret-box.ts.net:4096", username = "kituser", password = "pw")
        val home = HomeFeature.State(secret, LiNEBREAKHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()))
        val fromHome = home.problemReportContext
        assertEquals(ProblemReportBuilder.serverKey(secret.persistenceID), fromHome.serverID)
        val output = fromHome.toString()
        assertFalse(output, output.contains("://"))
        assertFalse(output.contains("kituser"))
        assertFalse(output.contains("secret-box"))
    }
}
