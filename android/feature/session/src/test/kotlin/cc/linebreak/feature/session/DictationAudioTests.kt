package cc.linebreak.feature.session

import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.feature.composer.DictationClient
import cc.linebreak.feature.composer.DictationHoldRelease
import cc.linebreak.feature.session.SessionFeature.Action
import cc.linebreak.feature.session.SessionTestSupport.Harness
import cc.linebreak.feature.session.SessionTestSupport.LockIsolated
import cc.linebreak.feature.session.SessionTestSupport.append
import cc.linebreak.feature.session.SessionTestSupport.sessionTest
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKSession
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class DictationHoldReportingTests {
    private val server = LiNEBREAKServer(url = "http://127.0.0.1:9", username = "linebreak", password = "pw")
    private val session = LiNEBREAKSession(id = "ses_1", serverTitle = "Chat", projectID = "proj_1", directory = "/tmp/demo", updatedAt = Instant.EPOCH)

    private fun Harness.screen(): SessionFeature.State =
        state { SessionFeature.State.session(server = server, session = session, cachedItems = emptyList()).copy(isVisible = true) }

    @Test fun theComposerLetsAHeldSessionGo() = sessionTest { h ->
        val releases = LockIsolated(listOf<DictationHoldRelease>())
        val store = h.store(h.screen()) {
            this[UuidClient] = UuidClient.incrementing()
            this[DictationClient] = DictationClient(releaseHold = { releases.append(it) })
        }

        // Send with an empty draft still means the composer moved on.
        store.send(Action.SendTapped)
        store.send(Action.VisibilityChanged(false)) { it.copy(isVisible = false, isLoading = false) }
        store.finish()
        assertEquals(listOf(DictationHoldRelease.Sent, DictationHoldRelease.Left), releases.value)
    }
}
