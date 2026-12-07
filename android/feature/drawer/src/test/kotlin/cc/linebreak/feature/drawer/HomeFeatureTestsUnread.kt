package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.date
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.homeTest
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.snapshot
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.transcript.SessionSeenWatermark
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKSession
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Opening or marking a session read clears its unread indicator at once. */
class HomeFeatureTestsUnread {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "http://localhost:9", username = "", password = "")

    private fun session(id: String, title: String, updatedAt: Instant, idle: Long? = null, viewed: Long? = null) =
        LiNEBREAKSession(id = id, serverTitle = title, projectID = "p", directory = "/project", updatedAt = updatedAt, idleMilliseconds = idle, viewedMilliseconds = viewed)

    private fun key(id: String) = "${server.persistenceID}|$id"

    @Test
    fun markReadClearsServerUnreadIndicatorBeforeReceiptCompletes() = homeTest { h ->
        val session = session("ses_unread", "Unread", Instant.now(), idle = 2_000, viewed = 1_000)
        val store = h.store(h.state { HomeFeature.State(server, snapshot(listOf(session))) }) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(viewSession = { _, _, _ -> throw LiNEBREAKClientError("Offline") })
        }
        assertEquals(HomeFeature.State.Indicator.unread, store.state.indicator(session))
        store.send(Action.MarkRead(session.id)) {
            it.copy(
                sessions = listOf(it.sessions[0].copy(viewedMilliseconds = 2_000)),
                locallyViewedMilliseconds = it.locallyViewedMilliseconds + (session.id to 2_000L),
                sessionReadDates = it.sessionReadDates + (key(session.id) to session.updatedAt),
            ).settingSeenWatermark(SessionSeenWatermark(itemID = null, viewedMilliseconds = 2_000), session.id)
        }
        assertEquals(HomeFeature.State.Indicator.none, store.state.indicator(store.state.sessions[0]))
        store.finish()
    }

    @Test
    fun openingSessionClearsUnreadInTheSelectionStep() = homeTest { h ->
        val session = session("ses_open", "Open me", date(10), idle = 2_000, viewed = 1_000)
        val state = h.state {
            HomeFeature.State(server, snapshot(listOf(session)))
                .copy(transcriptCache = mapOf(session.id to emptyList()))
                .updatingManuallyUnreadSessionKeys { it + key(session.id) }
        }
        val store = h.store(state) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(viewSession = { _, _, _ -> throw LiNEBREAKClientError("Offline") })
        }

        store.send(Action.SessionTapped(session.id)) {
            val viewed = session.copy(viewedMilliseconds = 2_000)
            it.copy(
                sessions = listOf(viewed),
                locallyViewedMilliseconds = it.locallyViewedMilliseconds + (session.id to 2_000L),
                lastViewedSessionIDs = it.lastViewedSessionIDs + (server.persistenceID to session.id),
                sessionReadDates = it.sessionReadDates + (key(session.id) to session.updatedAt),
                manuallyUnreadSessionKeys = it.manuallyUnreadSessionKeys - key(session.id),
                detailGeneration = 2,
                sessionDetail = h.state {
                    SessionFeature.State.session(server, session, cachedItems = emptyList(), navigationID = 2)
                        .copy(newMessagesBaseline = emptySet(), newMessagesUnread = true)
                },
            )
        }
        assertEquals(HomeFeature.State.Indicator.none, store.state.indicator(store.state.sessions[0]))
        store.finish()
    }

    @Test
    fun openSessionReadsAgainWhenItsScreenBecomesVisible() = homeTest { h ->
        val session = session("ses_open", "Open me", date(10), idle = 1_000, viewed = 1_000)
        val state = h.state {
            HomeFeature.State(server, snapshot(listOf(session))).copy(transcriptCache = mapOf(session.id to emptyList()))
        }
        val store = h.store(state) {
            this[Clock] = TestClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(viewSession = { _, _, _ -> throw LiNEBREAKClientError("Offline") })
        }
        store.exhaustive = false
        store.send(Action.SessionTapped(session.id))
        store.send(Action.detail(SessionFeature.Action.VisibilityChanged(false)))

        store.send(Action.SnapshotRefreshed(snapshot(listOf(session.copy(updatedAt = date(20), idleMilliseconds = 2_000)))))
        assertEquals(HomeFeature.State.Indicator.unread, store.state.indicator(store.state.sessions[0]))

        store.send(Action.detail(SessionFeature.Action.VisibilityChanged(true)))
        assertEquals(HomeFeature.State.Indicator.none, store.state.indicator(store.state.sessions[0]))
        h.skipInFlightEffects()
    }
}
