package cc.linebreak.feature.settings

import cc.linebreak.core.sharing.SharedStore
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.server.LiNEBREAKServer
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class HomeChildFeatureTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "https://home.example", username = "", password = "")

    /** Automatic also asks the connected server's voice models, so a call knows before it starts whether the server or this phone takes it. */
}
