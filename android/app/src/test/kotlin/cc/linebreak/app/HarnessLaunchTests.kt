package cc.linebreak.app

import cc.linebreak.core.sharing.shared
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.session.isDraft
import cc.linebreak.server.HarnessInfo
import cc.linebreak.server.HarnessStatus
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.ServerSharedKeys
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.preferredHarness
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class HarnessLaunchTests {
    @get:Rule val isolation = TestIsolationRule()

    private val shared = AppTestShared()
    private val server = LiNEBREAKServer(url = "http://127.0.0.1:4096", username = "operator", password = "fixture")
    private val unavailable = HarnessInfo("claude", "Claude", null, HarnessStatus.Unavailable, emptyList())
    private val ready = HarnessInfo("codex", "Codex", null, HarnessStatus.Ready, emptyList())
    private val other = HarnessInfo("opencode", "OpenCode", null, HarnessStatus.Ready, emptyList())
    private val registry = listOf(unavailable, ready, other)

    @Test fun launchSelectsTheFirstReadyHarness() = runTest {
        launchesOn(saved = server, expected = ready)
    }

    @Test fun launchRestoresTheSavedHarness() = runTest {
        launchesOn(saved = server.withHarness(other), expected = other)
    }

    @Test fun launchRecoversWhenTheSavedHarnessIsGone() = runTest {
        launchesOn(saved = server.copy(harnessID = "removed"), expected = ready)
    }

    @Test fun whenNoneAreReadyTheFirstRegistryEntryIsSelected() {
        val selected = server.preferredHarness(listOf(unavailable, ready.copy(status = HarnessStatus.AuthRequired)))
        assertEquals(unavailable, selected.harness)
        assertEquals(false, selected.needsHarnessSelection)
        assertEquals(false, selected.canWrite)
    }

    private suspend fun TestScope.launchesOn(saved: LiNEBREAKServer, expected: HarnessInfo) {
        shared.run { shared(ServerSharedKeys.savedServer).set(saved) }
        val state = shared.appState().withoutHome()
        val store = shared.appStore(state, this) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                health = {},
                harnesses = { gateway ->
                    assertNull(gateway.harnessID)
                    registry
                },
                homeSnapshot = { target ->
                    assertEquals(expected.id, target.harnessID)
                    LiNEBREAKHomeSnapshot(emptyList(), emptyList(), emptySet())
                },
            )
        }
        store.exhaustive = false
        store.send(AppFeature.Action.Task)
        store.receiveCase<AppFeature.Action.HealthResponse>()
        store.receiveCase<AppFeature.Action.HomeResponse>()
        assertEquals(expected.id, store.state.home?.server?.harnessID)
        assertEquals(expected.id, store.state.savedServer.value?.harnessID)
        assertEquals(true, store.state.home?.sessionDetail?.isDraft)
        assertNull(store.state.home?.drawerOpenRequest)
        store.finish()
    }
}
