package cc.linebreak.feature.drawer

import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.settings.HomeSettingsFeature
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Home owns the sidebar toggle (`reducePreferences`, `State.isWindowLocal`). */
class MultipleWindowsTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "http://127.0.0.1:9", username = "linebreak", password = "pw")

    @Test
    fun aFurtherWindowKeepsItsOwnSidebar() = runTest {
        // A further window's Home holds its sidebar in memory; toggling it leaves the saved
        // setting the first window reads alone.
        val home = HomeFeature.State(server, LiNEBREAKHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()))
            .copy(isWindowLocal = true, isSidebarShown = true)
        val store = TestStore(home, HomeFeature(), this)
        store.withDependencies { shared(SharedKeys.sidebarShown).set(true) }
        store.send(HomeFeature.Action.Settings(HomeSettingsFeature.Action.SidebarToggled)) { it.copy(isSidebarShown = false) }
        assertEquals(true, store.withDependencies { shared(SharedKeys.sidebarShown).value })
        store.finish()
    }
}
