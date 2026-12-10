package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.store.TestStore
import cc.linebreak.feature.composer.DictationFeature
import cc.linebreak.feature.composer.modelpicker.ModelDisplayNames
import cc.linebreak.feature.system.liveactivity.DictationActivityAttributes
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.session.DraftProjectOrder
import cc.linebreak.feature.session.ListedDirectory
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.currentLevelScale
import cc.linebreak.feature.session.currentModelName
import cc.linebreak.feature.session.effectiveDirectory
import cc.linebreak.feature.session.recentProjects
import cc.linebreak.feature.session.setTyped
import cc.linebreak.feature.session.taskIdentity
import cc.linebreak.core.store.PresentationAction
import cc.linebreak.feature.settings.SettingsFeature.SettingsDelegate
import cc.linebreak.feature.settings.SettingsFeature
import cc.linebreak.feature.settings.whatsnew.WhatsNewEntry
import cc.linebreak.feature.settings.whatsnew.WhatsNewFeature
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import cc.linebreak.server.model.LiNEBREAKModel
import cc.linebreak.server.model.LiNEBREAKModelCatalog
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.model.LiNEBREAKSession
import java.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class NewSessionDraftTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "http://localhost:9", username = "", password = "")
    private val projects = (1..7).map { LiNEBREAKProject(id = "p$it", name = "project-$it", directory = "/srv/code/project-$it") }

    /** Nothing in these tests may create a session or send a prompt. */
    private fun noSends(client: LiNEBREAKClient) = client.copy(
        createSession = { _, _, _ -> throw AssertionError("Choosing a project must not create a session") },
        sendPrompt = { _, _, _, _, _, _, _ -> throw AssertionError("Choosing a project must not send") },
    )

    @Test
    fun aNewDraftVisitRestoresCurrentProjectRecency() {
        var home = HomeFeature.State(server, LiNEBREAKHomeSnapshot(projects = projects, sessions = emptyList(), activeSessionIDs = emptySet()))
        // Home keeps the state it returns.
        val first = home.makeDraft().let { (next, draft) -> home = next; draft }
        var order = DraftProjectOrder()
        order = order.update(first.recentProjects, chosen = first.draftProject, identity = first.taskIdentity)
        val original = order.projects

        home = home.copy(
            sessions = listOf(
                LiNEBREAKSession(
                    id = "ses_recent", serverTitle = "Recent", projectID = projects[6].id,
                    directory = projects[6].directory, updatedAt = Instant.ofEpochSecond(100),
                ),
            ),
        )
        val next = home.makeDraft().let { (state, draft) -> home = state; draft }
        assertNotEquals(first.taskIdentity, next.taskIdentity)
        // A refresh within the original visit must still leave its slots alone.
        order = order.update(next.recentProjects, chosen = null, identity = first.taskIdentity)
        assertEquals(original, order.projects)
        order = order.update(next.recentProjects, chosen = next.draftProject, identity = next.taskIdentity)
        assertEquals(next.recentProjects, order.projects)
        assertNotEquals(original, order.projects)
    }

    @Test
    fun aDraftOpenedInAFolderStartsThere() {
        val project = LiNEBREAKProject(id = "p1", name = "project-1", directory = "/srv/code/project-1")
        val home = HomeFeature.State(server, LiNEBREAKHomeSnapshot(projects = listOf(project), sessions = emptyList(), activeSessionIDs = emptySet()))
        val known = home.makeDraft(directory = "/srv/code/project-1").second
        assertEquals(project, known.draftProject)
        val folder = home.makeDraft(directory = "/srv/scratch").second
        assertEquals(
            "Not the first project",
            LiNEBREAKProject(id = "folder:/srv/scratch", name = "scratch", directory = "/srv/scratch"),
            folder.draftProject,
        )
        assertEquals(project, home.makeDraft().second.draftProject)
    }

    /**
     * Every entry point that opens a fresh draft from an existing draft advances `taskIdentity`
     * so the screen's task runs once and loads `models`.
     */
    @Test
    fun everyDraftFromADraftGetsAFreshTaskIdentityAndLoadsModels() = runTest {
        val model = LiNEBREAKModel(modelID = "cirrus-4", providerID = "opencode", name = "Cirrus 4", variants = listOf("low", "high"))
        val prior = LiNEBREAKSession(
            id = "ses_prior", serverTitle = "Prior session", projectID = projects[0].id, directory = projects[0].directory,
            updatedAt = Instant.EPOCH, model = model.ref("high"),
        )
        val catalog = LiNEBREAKModelCatalog(models = listOf(model), defaultModel = model)
        val home = HomeFeature.State(server, LiNEBREAKHomeSnapshot(projects = listOf(projects[0], projects[1]), sessions = listOf(prior), activeSessionIDs = emptySet()))
        val initialIdentity = home.sessionDetail?.taskIdentity
        assertEquals(SessionFeature.State.TaskIdentity(serverID = server.persistenceID, visit = 1, sessionID = null), initialIdentity)
        assertNull("Not the prior session’s model: the server’s default comes with the catalog", home.sessionDetail?.currentModel)
        assertEquals("Model", home.sessionDetail?.currentModelName)

        val store = TestStore(home, HomeFeature(), this) {
            this[LiNEBREAKClient] = noSends(LiNEBREAKClient.testValue).copy(modelCatalog = { _, _ -> catalog })
        }
        fun HomeFeature.State.detail(update: (SessionFeature.State) -> SessionFeature.State) = copy(sessionDetail = update(sessionDetail!!))
        suspend fun runTaskAndLoadModels() {
            store.send(HomeFeature.Action.detail(SessionFeature.Action.Task)) { it.detail { d -> d.copy(isLoadingModels = true) } }
            store.receive(HomeFeature.Action.detail(SessionFeature.Action.AgentsRequested))
            store.receive(
                { it == HomeFeature.Action.detail(SessionFeature.Action.ModelsResponse(Result.success(catalog))) },
                "modelsResponse.success",
            ) {
                it.detail { d ->
                    d.copy(isLoadingModels = false, models = listOf(model), currentModel = model.ref, agentSelection = d.agentSelection.copy(defaultModel = model))
                }
            }
            store.receive(HomeFeature.Action.detail(SessionFeature.Action.AgentsResponse(Result.success(emptyList())))) {
                it.detail { d -> d.copy(agentSelection = d.agentSelection.copy(listedDirectory = ListedDirectory(d.effectiveDirectory))) }
            }
            assertEquals(ModelDisplayNames(listOf(model)), store.state.sessionDetail?.modelDisplayNamesByServer?.value?.get(server.persistenceID))
            assertEquals("Cirrus 4", store.state.sessionDetail?.currentModelName)
            assertNotNull(store.state.sessionDetail?.currentLevelScale)
        }
        // Built with the store's dependencies: the screen's `Shared` values are its store's references.
        fun draft(project: LiNEBREAKProject, listed: List<LiNEBREAKProject>, navigationID: Int) = store.withDependencies {
            SessionFeature.State.draft(
                server = server, draftProject = project, projects = listed, navigationID = navigationID,
            )
        }

        // 1. Initial draft runs .task and loads models.
        runTaskAndLoadModels()

        // 2. New Session from a draft gets a new taskIdentity and loads models when .task runs.
        store.send(HomeFeature.Action.NewSessionTapped) {
            it.copy(detailGeneration = 2, sessionDetail = draft(projects[0], listOf(projects[0], projects[1]), 2))
        }
        assertEquals(SessionFeature.State.TaskIdentity(server.persistenceID, 2, null), store.state.sessionDetail?.taskIdentity)
        assertNotEquals(initialIdentity, store.state.sessionDetail?.taskIdentity)
        runTaskAndLoadModels()

        // 3. What's New "Try It" from a draft gets a new taskIdentity and loads models. On Android
        // What's New lives in Settings, so Try It reaches Home as Settings' `TryWhatsNew` delegate.
        store.exhaustive = false
        store.send(HomeFeature.Action.WhatsNew(WhatsNewFeature.Action.ButtonTapped))
        store.exhaustive = true
        val tryIt = SettingsFeature.Action.Delegate(SettingsDelegate.TryWhatsNew(WhatsNewEntry.Destination.Prompt("Try this"), "math-and-diagrams"))
        store.send(HomeFeature.Action.SettingsScreen(PresentationAction.Presented(tryIt))) {
            it.copy(
                settings = null,
                drawerCloseRequests = 1,
                detailGeneration = 3,
                sessionDetail = draft(projects[0], listOf(projects[0], projects[1]), 3).setTyped("Try this"),
            )
        }
        assertEquals(SessionFeature.State.TaskIdentity(server.persistenceID, 3, null), store.state.sessionDetail?.taskIdentity)
        runTaskAndLoadModels()

        store.finish()
    }

    /**
     * When carried dictation keeps `navigationID` unchanged (`keepsIdentity`),
     * `visit` still advances on draft → draft and draft-created session → draft, so `taskIdentity`
     * changes, the task runs `stopSessionWork`, and `models` loads for the new draft.
     */
    @Test
    fun keepsIdentityMovesAdvanceVisitAndRunTask() = runTest {
        val model = LiNEBREAKModel(modelID = "cirrus-4", providerID = "opencode", name = "Cirrus 4", variants = listOf("low", "high"))
        val prior = LiNEBREAKSession(
            id = "ses_prior", serverTitle = "Prior session", projectID = projects[0].id, directory = projects[0].directory,
            updatedAt = Instant.EPOCH, model = model.ref("high"),
        )
        val created = LiNEBREAKSession(
            id = "ses_created", serverTitle = "Created session", projectID = projects[0].id, directory = projects[0].directory,
            updatedAt = Instant.EPOCH, model = model.ref("high"),
        )
        val catalog = LiNEBREAKModelCatalog(models = listOf(model), defaultModel = model)
        val listed = listOf(projects[0], projects[1])
        val recording = DictationFeature.State(phase = DictationFeature.Phase.Recording)
        fun HomeFeature.State.detail(update: (SessionFeature.State) -> SessionFeature.State) = copy(sessionDetail = update(sessionDetail!!))

        // 1. Carried dictation: draft -> draft keeps navigationID == 1, advances visit to 2, and runs the task.
        val home = HomeFeature.State(server, LiNEBREAKHomeSnapshot(projects = listed, sessions = listOf(prior), activeSessionIDs = emptySet()))
            .detail { it.copy(dictation = recording) }
        assertEquals(1, home.sessionDetail?.navigationID)
        assertEquals(1, home.sessionDetail?.visit)
        assertEquals(SessionFeature.State.TaskIdentity(server.persistenceID, 1, null), home.sessionDetail?.taskIdentity)
        val store = TestStore(home, HomeFeature(), backgroundScope) {
            this[LiNEBREAKClient] = noSends(LiNEBREAKClient.testValue).copy(modelCatalog = { _, _ -> catalog })
        }
        store.exhaustive = false
        store.send(HomeFeature.Action.NewSessionTapped)
        assertEquals(2, store.state.detailGeneration)
        assertEquals("The ifLet identity stays 1 so the recording's effect lives on", 1, store.state.sessionDetail?.navigationID)
        assertEquals(SessionFeature.State.TaskIdentity(server.persistenceID, 2, null), store.state.sessionDetail?.taskIdentity)
        assertEquals(true, store.state.sessionDetail?.inheritsLiveWork)
        assertEquals(DictationFeature.Phase.Recording, store.state.sessionDetail?.dictation?.phase)
        assertEquals(projects[0], store.state.sessionDetail?.draftProject)
        store.send(HomeFeature.Action.detail(SessionFeature.Action.Task))
        assertEquals(false, store.state.sessionDetail?.inheritsLiveWork)
        assertEquals(1, store.state.sessionDetail?.runWorkGeneration)
        store.receive({ it == HomeFeature.Action.detail(SessionFeature.Action.ModelsResponse(Result.success(catalog))) }, "modelsResponse")
        assertEquals(listOf(model), store.state.sessionDetail?.models)
        assertEquals(ModelDisplayNames(listOf(model)), store.state.sessionDetail?.modelDisplayNamesByServer?.value?.get(server.persistenceID))
        assertEquals("Cirrus 4", store.state.sessionDetail?.currentModelName)
        assertNotNull(store.state.sessionDetail?.currentLevelScale)

        // 2. Carried dictation on a draft-created session -> draft: navigationID 1, visit 3, the old
        // session's work stopped, models loaded for the new draft.
        val createdHome = HomeFeature.State(server, LiNEBREAKHomeSnapshot(projects = listed, sessions = listOf(prior), activeSessionIDs = emptySet()))
            .copy(detailGeneration = 2)
            .detail {
                it.copy(
                    navigationID = 1, visit = 2, draftBecameSessionID = created.id, session = created,
                    familySessions = listOf(created), familyRootID = created.id, dictation = recording,
                )
            }
        val createdSessionIdentity = createdHome.sessionDetail?.taskIdentity
        assertEquals(SessionFeature.State.TaskIdentity(server.persistenceID, 2, null), createdSessionIdentity)
        val createdStore = TestStore(createdHome, HomeFeature(), backgroundScope) {
            this[LiNEBREAKClient] = noSends(LiNEBREAKClient.testValue).copy(modelCatalog = { _, _ -> catalog })
            this[DateClient] = DateClient.constant(Instant.EPOCH)
        }
        createdStore.exhaustive = false
        createdStore.send(HomeFeature.Action.NewSessionTapped)
        assertEquals(3, createdStore.state.detailGeneration)
        assertEquals(DictationActivityAttributes.ContentState(title = "New session", startedAt = Instant.EPOCH), createdStore.state.dictationActivity)
        assertEquals(1, createdStore.state.sessionDetail?.navigationID)
        assertNull(createdStore.state.sessionDetail?.session)
        assertEquals(SessionFeature.State.TaskIdentity(server.persistenceID, 3, null), createdStore.state.sessionDetail?.taskIdentity)
        assertNotEquals(createdSessionIdentity, createdStore.state.sessionDetail?.taskIdentity)
        assertEquals(true, createdStore.state.sessionDetail?.inheritsLiveWork)
        createdStore.send(HomeFeature.Action.detail(SessionFeature.Action.Task))
        assertEquals(false, createdStore.state.sessionDetail?.inheritsLiveWork)
        assertEquals(1, createdStore.state.sessionDetail?.runWorkGeneration)
        createdStore.receive({ it == HomeFeature.Action.detail(SessionFeature.Action.ModelsResponse(Result.success(catalog))) }, "modelsResponse")
        assertEquals("Cirrus 4", createdStore.state.sessionDetail?.currentModelName)
        assertNotNull(createdStore.state.sessionDetail?.currentLevelScale)


    }
}
