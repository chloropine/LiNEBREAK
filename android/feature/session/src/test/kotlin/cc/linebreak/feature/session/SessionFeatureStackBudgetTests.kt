package cc.linebreak.feature.session

import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.feature.session.SessionFeature.Action
import cc.linebreak.feature.session.SessionFeature.State
import cc.linebreak.feature.session.SessionFeatureTestsSendingSupport.assertNull
import cc.linebreak.feature.session.SessionTestSupport.distantPast
import cc.linebreak.feature.session.SessionTestSupport.sessionTest
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import cc.linebreak.server.model.LiNEBREAKTranscriptPage
import org.junit.Test

/**
 * IOS paints the unused stack and measures how far a history page through `SessionFeature` wrote.
 * The JVM can't paint its stack, so this keeps the behaviour the probe guards.
 */
class SessionFeatureStackBudgetTests {
    companion object {
        /** Debug simulator: 582 KB with nested helpers, 187 KB run one by one. */
        const val BUDGET = 300 * 1024L
    }

    @Test
    fun historyPageThroughTheSessionReducerFitsItsStackBudget() = sessionTest { h ->
        val state = h.state {
            State.session(
                server = LiNEBREAKServer(url = "http://localhost:9", username = "", password = ""),
                session = LiNEBREAKSession(id = "ses_stack", serverTitle = "Stack", projectID = "p", directory = "/project", updatedAt = distantPast),
                cachedItems = listOf(LiNEBREAKTranscriptItem.UserText(id = "u1", text = "Hi")),
            )
        }.copy(earlierHistory = State.EarlierHistory.Loading(cursor = "older", reachedLoadedItems = true))
        val page = Action.EarlierHistoryResponse(
            sessionID = "ses_stack",
            generation = 0,
            cursor = "older",
            result = Result.success(LiNEBREAKTranscriptPage(items = listOf(LiNEBREAKTranscriptItem.UserText(id = "u0", text = "Earlier")), next = null)),
        )
        val values = h.values
        var failure: Throwable? = null
        val thread = Thread(null, {
            try {
                DependencyValues.withValues(values) { SessionFeature().reduce(state, page) }
            } catch (error: Throwable) {
                failure = error
            }
        }, "session-stack-budget", BUDGET)
        thread.start()
        thread.join()
        assertNull(failure, "A history page overflowed a ${BUDGET / 1024} KB stack: $failure")
    }
}
