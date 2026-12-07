package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.composer.ComposerPersistence
import cc.linebreak.feature.composer.PersistedSessionState
import cc.linebreak.feature.composer.modelpicker.ModelDisplayNames
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.homeTest
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.model.LiNEBREAKModel
import cc.linebreak.server.model.LiNEBREAKModelCatalog
import cc.linebreak.server.model.LiNEBREAKModelRef
import cc.linebreak.server.model.LiNEBREAKSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

/**
 * Home's half: a relaunched session keeps its waiting model pick, unless the server no longer
 * offers it.
 */
class SessionStatePersistenceTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "https://state.example", username = "", password = "")
    private val session = LiNEBREAKSession(id = "ses_state", serverTitle = "State", projectID = "proj", directory = "/tmp/state", updatedAt = Instant.EPOCH)
    private val pick = LiNEBREAKModelRef(id = "picked", providerID = "example")

    private fun <R> with(persistence: ComposerPersistence, block: () -> R): R =
        DependencyValues.withValues(DependencyValues.current.update { this[ComposerPersistence] = persistence }, block)

    @Test fun aRelaunchedSessionKeepsItsWaitingModelPick() = homeTest { h ->
        val persistence = ComposerPersistence.inMemory(debounce = 60.seconds)
        persistence.scheduleSessionState(server.persistenceID, session.id, PersistedSessionState.Update(pendingModel = pick, requests = null))
        val home = h.state { HomeFeature.State(server, LiNEBREAKHomeSnapshot(emptyList(), listOf(session), emptySet())) }
        val detail = h.state { home.makeDetail(session, cachedItems = emptyList()).second }
        val restored = h.state { with(persistence) { home.restoringPersistedPick(detail) } }
        assertEquals(pick, restored.pendingModel)
    }

    @Test fun aRestoredPickTheServerNoLongerOffersFallsBackToTheSessionsModel() = homeTest { h ->
        val sessionModel = LiNEBREAKModel(modelID = "session-model", providerID = "example", name = "Session")
        val modelled = session.copy(model = sessionModel.ref)
        val persistence = ComposerPersistence.inMemory(debounce = 60.seconds)
        persistence.scheduleSessionState(server.persistenceID, session.id, PersistedSessionState.Update(pendingModel = pick, requests = null))
        val home = h.state { HomeFeature.State(server, LiNEBREAKHomeSnapshot(emptyList(), listOf(modelled), emptySet())) }
        var detail = h.state { home.makeDetail(modelled, cachedItems = emptyList()).second }
        // Already listed without it: the pick isn't restored.
        detail = detail.copy(models = listOf(sessionModel))
        detail = h.state { with(persistence) { home.restoringPersistedPick(detail) } }
        assertNull(detail.pendingModel)

        // Restored before the list loaded, a refresh without it drops it.
        detail = detail.copy(models = emptyList(), isLoadingModels = false)
        detail = h.state { with(persistence) { home.restoringPersistedPick(detail) } }
        assertEquals(pick, detail.pendingModel)
        val store = h.sessionStore(detail) { this[ComposerPersistence] = persistence }
        store.send(SessionFeature.Action.ModelsResponse(Result.success(LiNEBREAKModelCatalog(listOf(sessionModel), sessionModel)))) {
            it.copy(models = listOf(sessionModel), pendingModel = null, currentModel = sessionModel.ref)
        }
        assertEquals(ModelDisplayNames(listOf(sessionModel)), store.state.modelDisplayNamesByServer.value[server.persistenceID])
        assertNull(persistence.loadSessionState(server.persistenceID, session.id))
    }
}
