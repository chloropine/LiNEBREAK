package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.ImmediateClock
import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.homeTest
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.WorkingRun
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant

class SessionFeatureTestsSending {
    @get:Rule val isolation = TestIsolationRule()

    private val testServer = LiNEBREAKServer(url = "http://localhost:9", username = "", password = "")

    private fun testSession(id: String, title: String) =
        LiNEBREAKSession(id = id, serverTitle = title, projectID = "p", directory = "/project", updatedAt = Instant.now())

    /**
     * Each session screen counts its runs from 1, so a token from the number alone collided: the
     * next session's Starting Up and finale read the last one's times and skipped.
     */
    @Test
    fun twoSessionsInARowEachGetStartingUpAndAFinale() = homeTest { h ->
        val first = testSession(id = "ses_a", title = "A")
        val second = testSession(id = "ses_b", title = "B")
        var home = h.state { HomeFeature.State(testServer, LiNEBREAKHomeSnapshot(projects = emptyList(), sessions = listOf(first, second), activeSessionIDs = emptySet())) }
        val tokens = mutableListOf<Set<String>>()

        suspend fun run(detail: SessionFeature.State, session: LiNEBREAKSession): SessionFeature.State {
            val user = LiNEBREAKTranscriptItem.UserText(id = "msg_user_${session.id}", text = "Check")
            val answered = listOf(user, LiNEBREAKTranscriptItem.AssistantMarkdown(id = "msg_reply_${session.id}-text-0", text = ""))
            val store = h.sessionStore(detail.copy(items = listOf(user))) {
                this[UuidClient] = UuidClient.incrementing()
                this[Clock] = ImmediateClock()
                this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                    getSession = { _, _ -> session },
                    transcript = { _, _, _ -> answered },
                    message = { _, _, _ -> answered },
                    pendingInputs = { _, _ -> emptyList() },
                    familyPendingRequests = { _, _, _ -> LiNEBREAKPendingRequests(permissions = emptyList()) },
                )
            }
            store.exhaustive = false
            store.send(SessionFeature.Action.ExternalRunStateChanged(isRunning = true))
            val start = store.state.workingRun.startID
            assertNotNull("${session.title}: Starting Up", start)
            store.send(SessionFeature.Action.TranscriptResponse(sessionID = session.id, result = Result.success(answered)))
            store.send(SessionFeature.Action.ExternalRunStateChanged(isRunning = false))
            val finale = store.state.workingRun.finale
            assertEquals("${session.title}: a finale", WorkingRun.Finale.Kind.done, finale?.kind)
            tokens += listOfNotNull(start, finale?.id).map { WorkingRun.token(navigationID = store.state.navigationID, id = it) }.toSet()
            return store.state
        }

        home = h.state { home.openingDetail(first, cachedItems = emptyList()) }
        home = home.copy(sessionDetail = run(home.sessionDetail!!, first))
        home = h.state { home.openingDetail(second, cachedItems = emptyList()) }
        home = home.copy(sessionDetail = run(home.sessionDetail!!, second))
        assertTrue("Each session's runs time themselves", tokens[0].intersect(tokens[1]).isEmpty())

        h.skipInFlightEffects()
    }
}
