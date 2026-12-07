package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.ImmediateClock
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.composer.modelpicker.ModelDisplayNames
import cc.linebreak.feature.composer.DraftState
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.homeTest
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.session
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.snapshot
import cc.linebreak.server.*
import cc.linebreak.server.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.time.Instant

class HarnessCatchUpTests {
    @get:Rule val isolation = TestIsolationRule()
    private val codex = HarnessInfo("codex", "Codex", null, HarnessStatus.Ready, listOf("models"))
    private val claude = HarnessInfo("claude", "Claude", null, HarnessStatus.Ready, listOf("agents"))
    private val laptop = LiNEBREAKServer("https://laptop.test", "", "")
    private val studio = laptop.copy(url = "https://studio.test")
    private fun home(server: LiNEBREAKServer) = snapshot(
        listOf(session("ses_same", server.scopeKey, idle = 10)),
        projects = listOf(LiNEBREAKProject("p", server.scopeKey, "/work")),
    )

    @Test fun reconnectAndOffscreenEventsKeepCollidingTargetsSeparate() = homeTest { h ->
        val active = laptop.withHarness(codex)
        val remote = studio.withHarness(claude)
        h.setShared(ServerSharedKeys.savedServers, listOf(active, remote))
        val seen = mutableListOf<String>()
        val global = LiNEBREAKFormRequest("same", "global", "Consent", emptyList())
        val initial = h.state { HomeFeature.State(active, home(active)) }
        val store = h.store(initial) {
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                harnesses = { listOf(codex, claude) },
                homeSnapshot = { seen += it.scopeKey; home(it) },
                homeAttention = { target, _, _ -> if (target.scopeKey == remote.scopeKey) setOf("ses_same") else emptySet() },
                familyPendingRequests = { target, _, directory ->
                    assertEquals(remote.scopeKey, target.scopeKey)
                    assertEquals("/work", directory)
                    LiNEBREAKPendingRequests(emptyList(), listOf(global))
                },
            )
        }
        store.exhaustive = false
        for (machine in listOf(laptop, studio)) {
            store.send(Action.Harness(HarnessAction.Stream(machine, HomeConnectionFeature.Action.ServerConnected(machine))))
            store.receive({ (it as? Action.Harness)?.action is HarnessAction.Registry })
            repeat(2) { store.receive({ (it as? Action.Harness)?.action is HarnessAction.Loaded }) }
        }
        val targets = listOf(laptop, studio).flatMap { machine -> listOf(codex, claude).map(machine::withHarness) }
        assertEquals(targets.map { it.scopeKey }.toSet(), seen.toSet())
        for (target in targets) {
            val projection = store.state.harnessIndex.targets.getValue(target.scopeKey)
            assertEquals(target.scopeKey, projection.home.projects.single().name)
            assertEquals(target.scopeKey, projection.home.sessions.single().title)
            val state = h.state { HomeFeature.State(target, projection.home).persistingSnapshot(Instant.EPOCH) }
            val composer = h.sessionStore(requireNotNull(state.sessionDetail))
            composer.exhaustive = false
            val model = LiNEBREAKModel(modelID = "shared", providerID = "provider", name = target.scopeKey)
            composer.send(SessionFeature.Action.ModelsResponse(Result.success(LiNEBREAKModelCatalog(listOf(model), model))))
            h.composerPersistence.scheduleDraft(state.id, "ses_same", null, DraftState(text = target.scopeKey))
        }
        for (target in targets) {
            val model = LiNEBREAKModel(modelID = "shared", providerID = "provider", name = target.scopeKey)
            assertEquals(ModelDisplayNames(listOf(model)), initial.sessionDetail!!.modelDisplayNamesByServer.value[target.scopeKey])
            assertEquals(home(target).sessions, h.shared(ServerSharedKeys.cachedHomeSnapshots)[target.scopeKey]?.snapshot?.sessions)
            assertEquals(target.scopeKey, h.composerPersistence.loadDraft(target.scopeKey, "ses_same")?.draft?.text)
        }
        val event = LiNEBREAKServerEvent.AttentionChanged("global", "/work", claude.id)
        store.send(Action.Harness(HarnessAction.Stream(studio, HomeConnectionFeature.Action.ServerEvent(event))))
        store.receive({ (it as? Action.Harness)?.action is HarnessAction.Loaded })
        assertEquals(listOf(global), store.state.harnessIndex.targets.getValue(remote.scopeKey).globalForms["/work"])
        assertTrue(store.state.harnessIndex.targets.getValue(active.scopeKey).globalForms.isEmpty())
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.SessionRenamed("ses_same", "Off screen", claude.id)))
        store.receive({ (it as? Action.Harness)?.action is HarnessAction.Loaded })
        assertEquals(laptop.withHarness(claude).scopeKey, seen.last())
        assertEquals(initial.sessions, store.state.sessions)
        assertEquals(initial.sessionDetail, store.state.sessionDetail)
        val item = store.state.otherCatchUp.single { it.server.scopeKey == remote.scopeKey }
        store.send(Action.Harness(HarnessAction.Dismiss(item)))
        store.receive(Action.Delegate(HomeFeature.DelegateAction.SessionOnServerTapped(remote, "ses_same")))
    }
    @Test fun projectDeletedKeepsOpenAndOffscreenSessionsUntilTheirOwnEvents() = homeTest { h ->
        val active = laptop.withHarness(codex)
        val remote = laptop.withHarness(claude)
        val project = LiNEBREAKProject("p", "To remove", "/work/remove")
        val kept = LiNEBREAKProject("kept", "Keep", "/work/kept")
        val removedSession = session("ses_same", projectID = project.id, directory = project.directory)
        val anotherInProject = session("ses_another", projectID = project.id, directory = project.directory)
        val keptSession = session("ses_kept", projectID = kept.id, directory = kept.directory)
        val visible = snapshot(listOf(removedSession, anotherInProject, keptSession), active = setOf(removedSession.id), projects = listOf(project, kept))
        val elsewhere = snapshot(listOf(removedSession), projects = listOf(project))
        val initial = h.state {
            HomeFeature.State(active, visible).copy(
                sessionDetail = SessionFeature.State.session(server = active, session = removedSession, projects = visible.projects),
                harnessIndex = HarnessIndex(
                    registries = mapOf(active.persistenceID to listOf(codex, claude)),
                    targets = mapOf(remote.scopeKey to HarnessSnapshot(remote, elsewhere, setOf(removedSession.id), emptyMap())),
                    reading = setOf(remote.scopeKey),
                ),
            )
        }
        val store = h.store(initial) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                homeSnapshot = { target -> if (target.scopeKey == active.scopeKey) snapshot(listOf(keptSession), projects = listOf(kept)) else snapshot(emptyList()) },
                transcript = { _, _, _ -> emptyList() },
                homeAttention = { _, _, _ -> emptySet() },
            )
        }
        store.exhaustive = false
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.ProjectDeleted(project.id, claude.id)))
        assertTrue(store.state.harnessIndex.targets.getValue(remote.scopeKey).home.projects.isEmpty())
        store.send(Action.Harness(HarnessAction.Loaded(remote, HarnessSnapshot(remote, elsewhere, setOf(removedSession.id), emptyMap()))))
        assertTrue(store.state.harnessIndex.targets.getValue(remote.scopeKey).home.projects.isEmpty())
        assertEquals(elsewhere.sessions, store.state.harnessIndex.targets.getValue(remote.scopeKey).home.sessions)
        assertEquals(visible.projects, store.state.projects)
        assertEquals(removedSession.id, store.state.sessionDetail?.session?.id)

        store.send(Action.ServerEvent(LiNEBREAKServerEvent.SessionDeleted(removedSession.id, claude.id)))
        assertTrue(store.state.harnessIndex.targets.getValue(remote.scopeKey).home.sessions.isEmpty())
        assertEquals(removedSession.id, store.state.sessionDetail?.session?.id)

        store.send(Action.ServerEvent(LiNEBREAKServerEvent.ProjectDeleted(project.id, codex.id)))
        assertEquals(listOf(kept), store.state.projects)
        assertEquals(visible.sessions, store.state.sessions)
        assertEquals(removedSession.id, store.state.sessionDetail?.session?.id)
        // The folder may be gone, so the refreshed server list can omit the retained sessions.
        store.receive({ it is Action.SnapshotRefreshed })
        assertEquals(visible.sessions.map { it.id }.toSet(), store.state.sessions.map { it.id }.toSet())
        assertEquals(removedSession.id, store.state.sessionDetail?.session?.id)

        store.send(Action.ServerEvent(LiNEBREAKServerEvent.SessionDeleted(removedSession.id, codex.id)))
        assertEquals(setOf(anotherInProject.id, keptSession.id), store.state.sessions.map { it.id }.toSet())
        assertTrue(store.state.activeSessionIDs.isEmpty())
        assertNotNull(store.state.sessionDetail)
        assertNull(store.state.sessionDetail?.session)
        assertEquals(kept, store.state.sessionDetail?.draftProject)
    }

    @Test fun projectDialogDefaultsToRegistrationOnlyAndHidesDiskDeletionForProtectedProjects() = homeTest { h ->
        val server = laptop.withHarness(codex)
        val folder = LiNEBREAKProject("child", "Existing", "/work/child", deletableFolder = true)
        val root = LiNEBREAKProject("root", "Work", "/work")
        val keptSession = session("ses_kept", projectID = folder.id, directory = folder.directory)
        val initial = h.state {
            HomeFeature.State(server, snapshot(listOf(keptSession), projects = listOf(root, folder))).copy(
                sessionDetail = SessionFeature.State.session(server, keptSession, projects = listOf(root, folder)),
            )
        }
        val calls = mutableListOf<Triple<String, Boolean, Boolean>>()
        val store = h.store(initial) {
            this[Clock] = TestClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                deleteProject = { target, id, onDisk, sessions ->
                    assertEquals(server.scopeKey, target.scopeKey)
                    calls += Triple(id, onDisk, sessions)
                },
            )
        }
        store.exhaustive = false
        store.send(Action.Projects(ProjectAction.DeleteRequested(laptop.withHarness(claude).scopeKey, folder)))
        assertNull(store.state.projectDeletion)
        store.send(Action.Projects(ProjectAction.DeleteRequested(server.scopeKey, root)))
        assertFalse(store.state.projectDeletion!!.project.deletableFolder)
        store.send(Action.Projects(ProjectAction.FolderToggled(true)))
        assertFalse(store.state.projectDeletion!!.deleteFolder)
        store.send(Action.Projects(ProjectAction.SessionsToggled(true)))
        assertTrue(store.state.projectDeletion!!.deleteSessions)
        store.send(Action.Projects(ProjectAction.Cancelled))

        store.send(Action.Projects(ProjectAction.DeleteRequested(server.scopeKey, folder)))
        val request = store.state.projectDeletion!!
        assertTrue(request.project.deletableFolder)
        assertFalse(request.deleteFolder)
        assertFalse(request.deleteSessions)
        store.send(Action.Projects(ProjectAction.Confirmed))
        store.receive({ (it as? Action.Projects)?.action is ProjectAction.Deleted })
        assertEquals(listOf(Triple(folder.id, false, false)), calls)
        assertEquals(listOf(root), store.state.projects)
        assertEquals(listOf(keptSession), store.state.sessions)
        assertEquals(keptSession.id, store.state.sessionDetail?.session?.id)
        assertNull(store.state.projectDeletion)
    }

    @Test fun selectedProjectCheckboxesDeleteSessionsEvenIfTheProjectEventArrivesFirst() = homeTest { h ->
        val server = laptop.withHarness(codex)
        val folder = LiNEBREAKProject("child", "Existing", "/work/child", deletableFolder = true)
        val root = LiNEBREAKProject("root", "Work", "/work")
        val removedSession = session("ses_child", projectID = folder.id, directory = folder.directory)
        val home = snapshot(listOf(removedSession), projects = listOf(root, folder))
        val initial = h.state {
            HomeFeature.State(server, home).copy(
                sessionDetail = SessionFeature.State.session(server, removedSession, projects = home.projects),
            )
        }
        val calls = mutableListOf<Triple<String, Boolean, Boolean>>()
        val response = kotlinx.coroutines.CompletableDeferred<Unit>()
        val store = h.store(initial) {
            this[Clock] = ImmediateClock()
            this[LiNEBREAKClient] = LiNEBREAKClient.testValue.copy(
                homeSnapshot = { snapshot(emptyList(), projects = listOf(root)) },
                homeAttention = { _, _, _ -> emptySet() },
                deleteProject = { target, id, onDisk, sessions ->
                    assertEquals(server.scopeKey, target.scopeKey)
                    calls += Triple(id, onDisk, sessions)
                    response.await()
                },
            )
        }
        store.exhaustive = false
        store.send(Action.Projects(ProjectAction.DeleteRequested(server.scopeKey, folder)))
        store.send(Action.Projects(ProjectAction.FolderToggled(true)))
        assertFalse(store.state.projectDeletion!!.deleteSessions)
        store.send(Action.Projects(ProjectAction.SessionsToggled(true)))
        assertTrue(store.state.projectDeletion!!.deleteFolder)
        store.send(Action.Projects(ProjectAction.Confirmed))
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.ProjectDeleted(folder.id, codex.id)))
        assertTrue(store.state.projectDeletion!!.sending)
        assertEquals(removedSession.id, store.state.sessionDetail?.session?.id)
        response.complete(Unit)
        store.receive({ (it as? Action.Projects)?.action is ProjectAction.Deleted })
        assertEquals(listOf(Triple(folder.id, true, true)), calls)
        assertEquals(listOf(root), store.state.projects)
        assertTrue(store.state.sessions.isEmpty())
        assertNotNull(store.state.sessionDetail)
        assertNull(store.state.sessionDetail?.session)
        assertEquals(root, store.state.sessionDetail?.draftProject)
        assertNull(store.state.projectDeletion)
    }
}
