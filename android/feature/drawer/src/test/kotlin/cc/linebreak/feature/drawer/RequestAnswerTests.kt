package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.ImmediateClock
import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.detail
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.homeTest
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.beginAnswering
import cc.linebreak.feature.session.formRequests
import cc.linebreak.feature.session.from
import cc.linebreak.feature.session.isAnsweringRequest
import cc.linebreak.feature.session.noteOpening
import cc.linebreak.feature.session.parkedComposer
import cc.linebreak.feature.session.permissionRequests
import cc.linebreak.feature.session.questionPageIndices
import cc.linebreak.feature.session.updateRequestDock
import cc.linebreak.feature.session.wantsRequestDock
import cc.linebreak.feature.session.withFormAnswers
import cc.linebreak.feature.session.withFormRequests
import cc.linebreak.feature.session.withQuestionPageIndices
import cc.linebreak.feature.session.withRequestArrivalsAreLive
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKFormRequest
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKPermissionRequest
import cc.linebreak.server.model.LiNEBREAKSession
import java.time.Instant
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RequestAnswerTests {
    @get:Rule val isolation = TestIsolationRule()

    private val session = LiNEBREAKSession(id = "ses_answer", serverTitle = "Answer", projectID = "proj", directory = "/tmp/answer", updatedAt = Instant.now())

    private fun SessionFeature.State.withPermissions(permissions: List<LiNEBREAKPermissionRequest>): SessionFeature.State =
        copy(requestDock = requestDock.copy(permissionRequests = permissions))

    @Test
    fun aSubagentsFoldedQuestionStaysFoldedWhenOpened() = homeTest { h ->
        val server = LiNEBREAKServer(url = "https://stack.example", username = "", password = "")
        val root = LiNEBREAKSession(id = "root", serverTitle = "root", projectID = "project", directory = "/project", updatedAt = Instant.ofEpochSecond(10), parentID = null)
        val child = LiNEBREAKSession(id = "child", serverTitle = "child", projectID = "project", directory = "/project", updatedAt = Instant.ofEpochSecond(20), parentID = "root")
        val question = Json { ignoreUnknownKeys = true }.decodeFromString(
            LiNEBREAKFormRequest.serializer(),
            """{"id":"frm_child","sessionID":"child","title":"Questions","metadata":{"kind":"question"},"fields":[{"key":"q0","type":"string","title":"A","options":[{"value":"x","label":"x"}]},{"key":"q1","type":"string","title":"B","options":[{"value":"y","label":"y"}]}]}""",
        )
        val pushed = h.state {
            HomeFeature.State(server, LiNEBREAKHomeSnapshot(projects = emptyList(), sessions = listOf(root, child), activeSessionIDs = emptySet()))
                .openingDetail(root, cachedItems = emptyList())
                .updatingDetail { detail ->
                    detail.copy(familySessions = listOf(root, child))
                        .withFormRequests(listOf(question))
                        .withFormAnswers(mapOf(question.id to question.defaultAnswers))
                        .withQuestionPageIndices(mapOf(question.id to 1))
                        .updateRequestDock { it.copy(collapsedRequestIDs = setOf(question.id)) }
                }
                .pushingSubagent(child)
        }
        val detail = pushed.subagentStack.last()
        assertEquals(listOf(question.id), detail.formRequests.map { it.id })
        assertEquals(setOf(question.id), detail.requestDock.collapsedRequestIDs)
        assertEquals(mapOf(question.id to 1), detail.questionPageIndices)
    }
}
