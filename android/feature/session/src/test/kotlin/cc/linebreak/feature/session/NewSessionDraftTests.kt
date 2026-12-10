package cc.linebreak.feature.session

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.ImmediateClock
import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.store.PresentationAction
import cc.linebreak.feature.composer.PromptOutbox
import cc.linebreak.feature.composer.UndeliveredPrompts
import cc.linebreak.feature.session.FolderBrowserFeature.Listing
import cc.linebreak.feature.session.FolderBrowserFeature.Route
import cc.linebreak.feature.session.SessionFeature.Action
import cc.linebreak.feature.session.SessionTestSupport.Harness
import cc.linebreak.feature.session.SessionTestSupport.LockIsolated
import cc.linebreak.feature.session.SessionTestSupport.append
import cc.linebreak.feature.session.SessionTestSupport.increment
import cc.linebreak.feature.session.SessionTestSupport.listed
import cc.linebreak.feature.session.SessionTestSupport.receive
import cc.linebreak.feature.session.SessionTestSupport.sessionTest
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKDirectoryListing
import cc.linebreak.server.model.LiNEBREAKOutgoingAttachment
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * A new session's project: the recent projects above the composer, the Project sheet, and folders
 * browsed on the server.
 */
class NewSessionDraftTests {
    private val server = LiNEBREAKServer(url = "http://localhost:9", username = "", password = "")
    private val projects = (1..7).map { LiNEBREAKProject(id = "p$it", name = "project-$it", directory = "/srv/code/project-$it") }
    private val start = Route(path = null)

    private fun Harness.draft(project: LiNEBREAKProject? = null, text: String = ""): SessionFeature.State = state {
        SessionFeature.State.draft(server = server, draftProject = project ?: projects[0], projects = projects).withDraft(text)
    }.also { it.agentSelection.isEnabled.set(false) }

    /** Failed at the end of the test. */
    private val issues = LockIsolated(listOf<String>())

    private fun draftTest(block: suspend kotlinx.coroutines.CoroutineScope.(Harness) -> Unit) = sessionTest { h ->
        block(h)
        assertEquals(emptyList<String>(), issues.value)
    }

    /** Nothing in these tests may create a session or send a prompt. */
    private fun DependencyValues.Builder.noSends() {
        this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
            createSession = { _, _, _ ->
                issues.append("Choosing a project must not create a session")
                throw LiNEBREAKClientError(message = "Unexpected")
            },
            sendPrompt = { _, _, _, _, _, _, _ -> issues.append("Choosing a project must not send") },
        )
    }

    private fun listing(directory: String, folders: List<String>) = LiNEBREAKDirectoryListing(directory = directory, folders = folders)

    private fun folderAction(action: FolderBrowserFeature.Action): Action = Action.FolderBrowser(PresentationAction.Presented(action))

    private fun SessionFeature.State.updateFolderBrowser(transform: (FolderBrowserFeature.State) -> FolderBrowserFeature.State) =
        copy(folderBrowser = folderBrowser?.let(transform))

    private val listed: (Action) -> Boolean = {
        it is Action.FolderBrowser && (it.action as? PresentationAction.Presented)?.action is FolderBrowserFeature.Action.Listed
    }

    // region Recent projects

    @Test fun visibleProjectSlotsSurviveRecencyRefreshesAndRepeatedPicks() = draftTest { h ->
        var order = DraftProjectOrder()
        val identity = h.draft().taskIdentity
        order = order.update(projects.take(5), chosen = projects[0], identity = identity)
        val original = order.projects.map { it.directory }
        order = order.update(projects.take(5).reversed(), chosen = projects[3], identity = identity)
        assertEquals(original, order.projects.map { it.directory })

        // A folder outside the five replaces only the last slot, rather than
        // pushing four visible rows down. Selecting a retained row keeps it there.
        order = order.update(listOf(projects[6]) + projects.take(4), chosen = projects[6], identity = identity)
        assertEquals(listOf("p1", "p2", "p3", "p4", "p7"), order.projects.map { it.id })
        order = order.update(projects.take(5), chosen = projects[1], identity = identity)
        assertEquals(listOf("p1", "p2", "p3", "p4", "p7"), order.projects.map { it.id })
        order = order.update(projects.take(5), chosen = projects[4], identity = identity)
        assertEquals(listOf("p1", "p2", "p3", "p4", "p5"), order.projects.map { it.id })
    }

    @Test fun visibleProjectSlotsUseDirectoryIdentityAndFillAnInitiallyEmptyDraft() = draftTest { h ->
        var order = DraftProjectOrder()
        val identity = h.draft().taskIdentity
        order = order.update(emptyList(), chosen = null, identity = identity)
        order = order.update(emptyList(), chosen = projects[0], identity = identity)
        order = order.update(projects.take(5), chosen = projects[0], identity = identity)
        val renamed = LiNEBREAKProject(id = "new-id", name = "Renamed", directory = projects[2].directory)
        order = order.update(listOf(renamed) + projects, chosen = renamed, identity = identity)
        assertEquals(5, order.projects.size)
        assertEquals(renamed, order.projects[2])
    }

    /**
     * The Project sheet lists a folder once even when the server has it
     * under two projects.
     */
    @Test fun projectSheetListsEachFolderOnce() = draftTest { h ->
        val root = LiNEBREAKProject(id = "global", name = "/", directory = "/")
        val rootAgain = LiNEBREAKProject(id = "root-git", name = "/", directory = "/")
        val copy = LiNEBREAKProject(id = "p1-again", name = "project-1", directory = projects[0].directory)
        var state = h.draft().copy(projects = listOf(root, projects[0], rootAgain, copy, projects[1]))
        assertEquals(listOf("global", "p1", "p2"), state.filteredProjects.map { it.id })
        state = state.copy(projectFilter = "project")
        assertEquals(listOf("p1", "p2"), state.filteredProjects.map { it.id })
    }

    @Test fun aServerChangeDropsEveryPreviousProjectSlot() = draftTest { h ->
        val first = h.draft()
        val otherServer = LiNEBREAKServer(url = "http://localhost:10", username = "", password = "")
        var next = h.state { SessionFeature.State.draft(server = otherServer, draftProject = null, projects = emptyList(), visit = first.visit) }
        assertEquals(first.taskIdentity.visit, next.taskIdentity.visit)
        assertNotEquals(first.taskIdentity, next.taskIdentity)
        var order = DraftProjectOrder()
        order = order.update(first.recentProjects, chosen = first.draftProject, identity = first.taskIdentity)

        // An empty snapshot must clear old folders immediately, even before loading.
        order = order.update(next.recentProjects, chosen = next.draftProject, identity = next.taskIdentity)
        assertTrue(order.projects.isEmpty())
        val folder = LiNEBREAKProject.folder("/other-server/work", emptyList())
        next = next.copy(projects = listOf(folder), draftProject = folder)
        order = order.update(next.recentProjects, chosen = next.draftProject, identity = next.taskIdentity)
        assertEquals(listOf(folder), order.projects)

        // Switching directly between populated drafts resets all five slots too.
        order = order.update(first.recentProjects, chosen = first.draftProject, identity = first.taskIdentity)
        assertEquals(first.recentProjects, order.projects)
        order = order.update(next.recentProjects, chosen = next.draftProject, identity = next.taskIdentity)
        assertEquals(listOf(folder), order.projects)
    }

    @Test fun theListShowsTheFiveMostRecentProjects() = draftTest { h ->
        assertEquals(listOf("p1", "p2", "p3", "p4", "p5"), h.draft().recentProjects.map { it.id })
        assertEquals("A recent choice keeps its place", listOf("p1", "p2", "p3", "p4", "p5"), h.draft(projects[3]).recentProjects.map { it.id })
    }

    @Test fun aChosenProjectOutsideTheFiveLeadsTheList() = draftTest { h ->
        assertEquals(listOf("p7", "p1", "p2", "p3", "p4"), h.draft(projects[6]).recentProjects.map { it.id })
        val folder = LiNEBREAKProject.folder("/srv/scratch", projects)
        assertEquals(listOf("scratch", "project-1", "project-2", "project-3", "project-4"), h.draft(folder).recentProjects.map { it.name })
    }

    @Test fun aFolderAlreadyListedByDirectoryIsntListedTwice() = draftTest { h ->
        val twin = projects.toMutableList().apply { add(2, LiNEBREAKProject(id = "other-id", name = "project-2 copy", directory = projects[1].directory)) }
        var state = h.draft().copy(projects = twin)
        assertEquals("One row per directory", listOf("p1", "p2", "p3", "p4", "p5"), state.recentProjects.map { it.id })
        state = state.copy(draftProject = LiNEBREAKProject(id = "folder:/srv/code/project-2", name = "project-2", directory = projects[1].directory))
        assertEquals(
            "A folder that is a listed project's directory keeps its place",
            listOf("p1", "p2", "p3", "p4", "p5"),
            state.recentProjects.map { it.id },
        )
    }

    @Test fun onceTheFirstSendLeavesTheProjectStays() = draftTest { h ->
        val state = h.draft(projects[0]).copy(
            outboxDraftID = "msg_first",
            items = listOf(LiNEBREAKTranscriptItem.UserText(id = "msg_first", text = "Fix the build")),
            activePicker = SessionFeature.State.ActivePicker.project,
            folderBrowser = FolderBrowserFeature.State(server = server),
        )
        assertFalse(state.canChooseProject)
        val store = h.store(state) { noSends() }
        // A pick that lands mid-flight closes the sheet and changes nothing.
        store.send(Action.ProjectPicked(projects[3])) { it.copy(activePicker = null) }
        assertEquals(projects[0], store.state.draftProject)
        store.send(Action.ProjectButtonTapped)
        assertNull(store.state.activePicker)
        store.finish()
    }

    @Test fun theSessionArrivingClosesTheProjectSheet() = draftTest { h ->
        val state = h.draft(projects[0]).openProjectPicker()
        val initialIdentity = state.taskIdentity
        val created = LiNEBREAKSession(id = "ses_new", serverTitle = "New session", projectID = "p1", directory = projects[0].directory, updatedAt = SessionTestSupport.distantPast)
        val store = h.store(state) {
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                getSession = { _, _ -> created },
                familyPendingRequests = { _, _, _ -> LiNEBREAKPendingRequests(permissions = emptyList(), forms = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false
        store.send(Action.SessionCreated(created))
        assertEquals(
            "A draft becoming its created session keeps its taskIdentity so .task does not re-run",
            initialIdentity,
            store.state.taskIdentity,
        )
        assertNull(store.state.activePicker)
        store.send(Action.ProjectPickerDismissed)
        assertNull(store.state.folderBrowser)
        assertFalse(store.state.canChooseProject)
        h.skipInFlightEffects()
    }

    @Test fun pickingARecentProjectChangesOnlyTheDraftsProject() = draftTest { h ->
        val store = h.store(h.draft(text = "Keep this")) { noSends() }
        store.send(Action.DraftProjectTapped(projects[2])) { it.copy(draftProject = projects[2]) }
        store.receive(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse }, "agentsResponse") { it.listed() }
        assertEquals("Keep this", store.state.draft)
        assertNull(store.state.session)
        assertTrue(store.state.items.isEmpty())
        store.finish()
    }

    // endregion

    // region The Project sheet

    @Test fun cancellingTheProjectSheetKeepsTheDraft() = draftTest { h ->
        val image = LiNEBREAKOutgoingAttachment(data = byteArrayOf(1), mime = "image/png")
        val state = h.draft(projects[1], text = "Half a thought").withPendingAttachments(listOf(image))
        val store = h.store(state) { noSends() }
        store.send(Action.ProjectButtonTapped) {
            it.copy(activePicker = SessionFeature.State.ActivePicker.project, folderBrowser = FolderBrowserFeature.State(server = server))
        }
        // A folder pushed, then the sheet swiped away.
        store.send(folderAction(FolderBrowserFeature.Action.RoutesChanged(listOf(start)))) {
            it.updateFolderBrowser { browser -> browser.copy(routes = listOf(start)) }
        }
        // The stack stays as it was while the sheet slides away, then goes.
        store.send(Action.Binding(BindingAction.ActivePicker(null))) { it.copy(activePicker = null) }
        store.send(Action.ProjectPickerDismissed) { it.copy(folderBrowser = null) }
        assertEquals("Half a thought", store.state.draft)
        assertEquals(listOf(image), store.state.pendingAttachments)
        assertEquals(projects[1], store.state.draftProject)
        store.finish()
    }

    @Test fun reopeningTheSheetStartsAtTheTop() = draftTest { h ->
        val state = h.draft().copy(
            projectFilter = "har",
            activePicker = SessionFeature.State.ActivePicker.project,
            folderBrowser = FolderBrowserFeature.State(server = server, routes = listOf(start, Route(path = "/srv"))),
        )
        val store = h.store(state)
        store.send(Action.Binding(BindingAction.ActivePicker(null))) { it.copy(activePicker = null) }
        store.send(Action.ProjectPickerDismissed) { it.copy(folderBrowser = null) }
        store.send(Action.ProjectButtonTapped) {
            it.copy(
                activePicker = SessionFeature.State.ActivePicker.project,
                projectFilter = "",
                folderBrowser = FolderBrowserFeature.State(server = server),
            )
        }
        store.finish()
    }

    // endregion

    // region Folders on the server

    @Test fun projectCreationValidatesTheNameAndSelectsTheRegisteredProject() = draftTest { h ->
        val created = LiNEBREAKProject("prj_created", "Release notes", "/srv/code/Release notes")
        val calls = LockIsolated(emptyList<Triple<String, String, String>>())
        val state = h.draft(text = "Keep this").openProjectPicker().updateFolderBrowser {
            it.copy(routes = listOf(start), listings = mapOf(start to Listing.Loaded(listing("/srv/code", emptyList()))))
        }
        val store = h.store(state) {
            noSends()
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(createProject = { server, parent, name ->
                calls.append(Triple(server.scopeKey, parent, name))
                created
            })
        }
        store.exhaustive = false
        store.send(folderAction(FolderBrowserFeature.Action.NewProjectTapped(start)))
        for (invalid in listOf("", " ", ".", " .. ", "nested/child", "nested\\child", "broken\nname")) {
            store.send(folderAction(FolderBrowserFeature.Action.ProjectNameChanged(invalid)))
            store.send(folderAction(FolderBrowserFeature.Action.CreateProjectConfirmed))
            assertFalse(store.state.folderBrowser!!.creation!!.canSubmit)
        }
        assertTrue(calls.value.isEmpty())
        store.send(folderAction(FolderBrowserFeature.Action.ProjectNameChanged("  Release notes  ")))
        store.send(folderAction(FolderBrowserFeature.Action.CreateProjectConfirmed))
        store.receive({ (it as? Action.FolderBrowser)?.action.let { action ->
            (action as? PresentationAction.Presented)?.action is FolderBrowserFeature.Action.ProjectCreated
        } }, "project created")
        assertEquals(listOf(created.directory), (store.state.folderBrowser!!.listings[start] as Listing.Loaded).listing.folders)
        store.receive(Action.ProjectPicked(created))
        store.receive(Action.Delegate(SessionFeature.Delegate.ProjectCreated(server.scopeKey, created)))
        assertEquals(listOf(Triple(server.scopeKey, "/srv/code", created.name)), calls.value)
        assertEquals(created, store.state.draftProject)
        assertTrue(created in store.state.projects)
        assertEquals("Keep this", store.state.draft)
        assertNull(store.state.activePicker)
    }

    @Test fun projectNameConflictLeavesTheDialogOpenWithTheName() = draftTest { h ->
        val state = h.draft().openProjectPicker().updateFolderBrowser {
            it.copy(routes = listOf(start), listings = mapOf(start to Listing.Loaded(listing("/srv/code", emptyList()))))
        }
        val store = h.store(state) {
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(createProject = { _, _, _ ->
                throw LiNEBREAKClientError(message = "Exists", statusCode = 409)
            })
        }
        store.exhaustive = false
        store.send(folderAction(FolderBrowserFeature.Action.NewProjectTapped(start)))
        store.send(folderAction(FolderBrowserFeature.Action.ProjectNameChanged("existing")))
        store.send(folderAction(FolderBrowserFeature.Action.CreateProjectConfirmed))
        store.receive({ (it as? Action.FolderBrowser)?.action.let { action ->
            (action as? PresentationAction.Presented)?.action is FolderBrowserFeature.Action.ProjectCreated
        } }, "project conflict")
        val dialog = store.state.folderBrowser!!.creation!!
        assertEquals("existing", dialog.name)
        assertEquals(409, dialog.error?.statusCode)
        assertTrue(dialog.canSubmit)
        assertEquals(state.draftProject, store.state.draftProject)
    }

    @Test fun browsingReadsOnlyTheFoldersOpened() = draftTest { h ->
        val reads = LockIsolated(listOf<String?>())
        val state = h.draft().openProjectPicker()
        val store = h.store(state) {
            noSends()
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                listDirectory = { _, path ->
                    reads.append(path)
                    if (path == null) {
                        LiNEBREAKDirectoryListing(directory = "/srv", folders = listOf("/srv/code", "/srv/notes"))
                    } else {
                        LiNEBREAKDirectoryListing(directory = path, folders = listOf("/srv/code/lantern"))
                    }
                },
            )
        }
        // Opening the sheet reads nothing.
        assertTrue(reads.value.isEmpty())
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(start))) {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loading)) }
        }
        store.receive(listed, "listed") {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loaded(listing("/srv", listOf("/srv/code", "/srv/notes"))))) }
        }
        val code = Route(path = "/srv/code")
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(code))) {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (code to Listing.Loading)) }
        }
        store.receive(listed, "listed") {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (code to Listing.Loaded(listing("/srv/code", listOf("/srv/code/lantern"))))) }
        }
        // Coming back up shows what it showed.
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(start)))
        assertEquals(listOf(null, "/srv/code"), reads.value)
        store.finish()
    }

    @Test fun aFolderThatFailsToListOffersTryAgain() = draftTest { h ->
        val attempts = LockIsolated(0)
        val state = h.draft().openProjectPicker()
        val store = h.store(state) {
            noSends()
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                listDirectory = { _, _ ->
                    if (attempts.increment() == 1) throw LiNEBREAKClientError(message = "The server couldn’t list this folder", statusCode = 500)
                    LiNEBREAKDirectoryListing(directory = "/srv", folders = emptyList())
                },
            )
        }
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(start))) {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loading)) }
        }
        store.receive(listed, "listed") {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Failed("The server couldn’t list this folder"))) }
        }
        // An unlisted folder can't be chosen, and appearing again doesn't retry on its own.
        store.send(folderAction(FolderBrowserFeature.Action.SelectTapped(start)))
        store.send(folderAction(FolderBrowserFeature.Action.FolderAppeared(start)))
        assertEquals(1, attempts.value)
        store.send(folderAction(FolderBrowserFeature.Action.RetryTapped(start))) {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loading)) }
        }
        store.receive(listed, "listed") {
            it.updateFolderBrowser { b -> b.copy(listings = b.listings + (start to Listing.Loaded(listing("/srv", emptyList())))) }
        }
        assertEquals("A failure leaves the draft's project alone", projects[0], store.state.draftProject)
        store.finish()
    }

    @Test fun choosingAFolderMakesItTheDraftsProjectWithoutCreatingASession() = draftTest { h ->
        val lantern = Route(path = "/srv/code/lantern")
        val state = h.draft(text = "Fix the build").openProjectPicker().updateFolderBrowser {
            it.copy(routes = listOf(start, lantern), listings = it.listings + (lantern to Listing.Loaded(listing("/srv/code/lantern", emptyList()))))
        }
        val store = h.store(state) { noSends() }
        val folder = LiNEBREAKProject(id = "folder:/srv/code/lantern", name = "lantern", directory = "/srv/code/lantern")
        store.send(folderAction(FolderBrowserFeature.Action.SelectTapped(lantern)))
        store.receive(
            {
                it is Action.FolderBrowser &&
                    (it.action as? PresentationAction.Presented)?.action is FolderBrowserFeature.Action.Delegate
            },
            "folderBrowser.delegate.selected",
        )
        store.receive(Action.ProjectPicked::class) {
            it.copy(draftProject = folder, activePicker = null)
        }
        store.receive(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse }, "agentsResponse") { it.listed() }
        store.send(Action.ProjectPickerDismissed) { it.copy(folderBrowser = null) }
        assertNull(store.state.session)
        assertEquals("Fix the build", store.state.draft)
        assertEquals(folder, store.state.recentProjects.first())
        store.finish()
    }

    @Test fun theTitleMenuClimbsOnlyWithinTheWorkspace() = draftTest { h ->
        val code = Route(path = "/srv/code")
        val nested = Route(path = "/srv/code/lantern")
        val state = FolderBrowserFeature.State(
            server = server,
            routes = listOf(start, code, nested),
            listings = mapOf(start to Listing.Loaded(listing("/srv", listOf("/srv/code")))),
        )
        val store = h.store(state, { FolderBrowserFeature() })
        assertEquals(listOf("/srv", "/srv/code"), store.state.ancestors(nested))
        store.send(FolderBrowserFeature.Action.AncestorTapped("/"))
        store.send(FolderBrowserFeature.Action.AncestorTapped("/srv-other"))
        store.send(FolderBrowserFeature.Action.AncestorTapped("/srv/code")) { it.copy(routes = listOf(start, code)) }
        store.send(FolderBrowserFeature.Action.AncestorTapped("/srv")) { it.copy(routes = listOf(start)) }
        assertTrue(store.state.ancestors(start).isEmpty())
        store.send(FolderBrowserFeature.Action.RoutesChanged(listOf(start, Route("/srv-other"))))
        store.finish()
    }

    @Test fun theFolderErrorReturnsDirectlyToTheWorkspaceRoot() = draftTest { h ->
        val route = Route(path = "/srv/inaccessible")
        val root = Listing.Loaded(listing("/srv", listOf(requireNotNull(route.path))))
        val state = FolderBrowserFeature.State(
            server = server,
            routes = listOf(start, route),
            listings = mapOf(start to root, route to Listing.Loading),
        )
        val store = h.store(state, { FolderBrowserFeature() })
        store.send(FolderBrowserFeature.Action.Listed(route, Result.failure(LiNEBREAKClientError("Forbidden", 403)))) {
            it.copy(listings = it.listings + (route to Listing.Failed("Forbidden", outsideWorkspace = true)))
        }
        store.send(FolderBrowserFeature.Action.WorkspaceRootTapped) {
            it.copy(routes = listOf(start), listings = mapOf(start to root))
        }
        store.finish()
    }

    private fun DependencyValues.Builder.sendWorld(
        createSession: suspend (directory: String, id: String?) -> LiNEBREAKSession,
        getSession: suspend (id: String) -> LiNEBREAKSession,
    ) {
        this[UuidClient] = UuidClient.incrementing()
        this[Clock] = ImmediateClock()
        this[UndeliveredPrompts] = UndeliveredPrompts()
        this[PromptOutbox] = PromptOutbox()
        this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
            transcript = { _, _, _ -> throw LiNEBREAKClientError("Missing", statusCode = 404) },
            sendPrompt = { _, _, _, _, _, _, _ -> },
            waitForIdle = { _, _ -> awaitCancellation() },
            createSession = { _, directory, id -> createSession(directory, id) },
            familyPendingRequests = { _, _, _ -> LiNEBREAKPendingRequests(permissions = emptyList(), forms = emptyList()) },
            pendingInputs = { _, _ -> emptyList() },
            getSession = { _, id -> getSession(id) },
        )
    }

    @Test fun theFirstSendCreatesTheSessionInTheChosenFolder() = draftTest { h ->
        val created = LockIsolated(listOf<String>())
        val state = h.draft(text = "Find the flaky test").copy(draftProject = LiNEBREAKProject.folder("/srv/code/lantern", projects))
        val store = h.store(state) {
            sendWorld(
                createSession = { directory, id ->
                    created.append(directory)
                    LiNEBREAKSession(id = id ?: "ses_new", serverTitle = "New session", projectID = "global", directory = directory, updatedAt = SessionTestSupport.distantPast)
                },
                getSession = { id ->
                    LiNEBREAKSession(id = id, serverTitle = "New session", projectID = "global", directory = "/srv/code/lantern", updatedAt = SessionTestSupport.distantPast)
                },
            )
        }
        store.exhaustive = false
        store.send(Action.SendTapped)
        assertFalse("The send has left: the list and chip go, and picks wait", store.state.canChooseProject)
        store.receive(Action.SessionCreated::class, timeout = 2.seconds)
        assertEquals("One session, in the folder", listOf("/srv/code/lantern"), created.value)
        assertEquals("/srv/code/lantern", store.state.session?.directory)
        h.skipInFlightEffects()
    }

    /**
     * A send made while a call's session is still being created (the call
     * ended quickly) creates that same session, never a second one.
     */
    /**
     * Deleting a draft's only send, which failed, makes it unsent again: its
     * project can change.
     */
    @Test fun deletingTheOnlyFailedSendFreesTheProject() = draftTest { h ->
        val store = h.store(h.draft(text = "Find the flaky test")) {
            this[UuidClient] = UuidClient.incrementing()
            this[Clock] = ImmediateClock()
            this[UndeliveredPrompts] = UndeliveredPrompts()
            this[PromptOutbox] = PromptOutbox()
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                createSession = { _, _, _ -> throw LiNEBREAKClientError(message = "No such folder", statusCode = 400) },
            )
        }
        store.exhaustive = false
        store.send(Action.SendTapped)
        store.receive(Action.PromptFailed::class, timeout = 2.seconds)
        assertFalse(store.state.canChooseProject)
        val id = store.state.failedSends.firstOrNull()?.id
        store.send(Action.FailedSendDeleteTapped(id ?: ""))
        assertTrue(store.state.canChooseProject)
        store.send(Action.ProjectPicked(projects[2]))
        assertEquals(projects[2], store.state.draftProject)
    }

    @Test fun aDraftWithoutAProjectOpensTheSheetInsteadOfSending() = draftTest { h ->
        val state = h.state { SessionFeature.State.draft(server = server, draftProject = null, projects = emptyList()).withDraft("Keep this") }
        val store = h.store(state) { noSends() }
        store.send(Action.SendTapped) {
            it.copy(activePicker = SessionFeature.State.ActivePicker.project, folderBrowser = FolderBrowserFeature.State(server = server))
        }
        assertEquals("Keep this", store.state.draft)
        assertTrue(store.state.recentProjects.isEmpty())
        store.finish()
    }

    // endregion
}
