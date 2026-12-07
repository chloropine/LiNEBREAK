package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.store.PresentationAction
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.composer.PendingPrompt
import cc.linebreak.feature.composer.SharedComposerDraft
import cc.linebreak.feature.composer.SharedDraftTarget
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.Gate
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.Harness
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.LockIsolated
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.client
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.date
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.detail
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.homeTest
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.receiveBounded
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.receiveDetail
import cc.linebreak.feature.drawer.HomeFeatureTestSupport.snapshot
import cc.linebreak.feature.drawer.catchup.CatchUpFeature
import cc.linebreak.feature.media.BrowserFeature
import cc.linebreak.feature.session.BindingAction
import cc.linebreak.feature.session.FolderBrowserFeature
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.feature.session.SessionSheetFeature
import cc.linebreak.feature.session.ShellOutputFeature
import cc.linebreak.feature.session.beginAnswering
import cc.linebreak.feature.session.isAnsweringRequest
import cc.linebreak.feature.session.parkedComposer
import cc.linebreak.feature.session.permissionRequests
import cc.linebreak.feature.session.reconcileInvariants
import cc.linebreak.feature.session.withDraft
import cc.linebreak.feature.session.withPermissionRequests
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.LiNEBREAKServerEvent
import cc.linebreak.server.model.LiNEBREAKCompaction
import cc.linebreak.server.model.LiNEBREAKModel
import cc.linebreak.server.model.LiNEBREAKModelCatalog
import cc.linebreak.server.model.LiNEBREAKModelRef
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKPermissionRequest
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKSessionFamily
import cc.linebreak.server.model.LiNEBREAKShell
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Opening a subagent pushes it over its parent; going back pops it. */
class SubagentStackTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "https://stack.example", username = "", password = "")

    private fun session(id: String, parent: String? = null) =
        LiNEBREAKSession(id = id, serverTitle = id, projectID = "project", directory = "/project", updatedAt = date(10), parentID = parent)

    private val root get() = session("root")
    private val child get() = session("child", parent = "root")
    private val grandchild get() = session("grandchild", parent = "child")

    private fun userText(id: String, text: String) = LiNEBREAKTranscriptItem.UserText(id = id, text = text)
    private fun completedCompaction(id: String) =
        LiNEBREAKTranscriptItem.Compaction(id = id, info = LiNEBREAKCompaction(status = LiNEBREAKCompaction.Status.Completed))

    private fun Harness.home(listingChild: Boolean = false): HomeFeature.State = state {
        val listed = listOf(root, session("other")) + if (listingChild) listOf(child) else emptyList()
        var home = HomeFeature.State(server, snapshot(listed))
        home = home.copy(transcriptCache = mapOf(root.id to listOf(userText("root-message", "Inspect the build")), "other" to emptyList()))
        home = home.openingDetail(root, cachedItems = home.transcriptCache[root.id])
        home.updatingDetail {
            it.copy(
                familySessions = listOf(root, child, grandchild),
                familyReadAt = date(50),
                familyTranscriptCache = it.familyTranscriptCache + (child.id to listOf(userText("child-message", "Explore the repo"))),
            )
                .withDraft("A draft for the parent")
                .copy(hasLoadedPendingRequests = true)
                .withPermissionRequests(
                    listOf(
                        LiNEBREAKPermissionRequest(id = "root-permission", sessionID = root.id, action = "read", resources = listOf("/project/a")),
                        LiNEBREAKPermissionRequest(id = "grandchild-permission", sessionID = grandchild.id, action = "shell", resources = listOf("ls")),
                    ),
                )
        }
    }

    private fun stackClient(base: LiNEBREAKClient = client()) = base.copy(
        getSession = { _, id -> session(id) },
        transcript = { _, _, _ -> emptyList() },
        sessionFamily = { _, root -> LiNEBREAKSessionFamily(sessions = listOf(root), activeSessionIDs = emptySet()) },
        modelCatalog = { _, _ -> LiNEBREAKModelCatalog(models = emptyList(), defaultModel = null) },
        familyPendingRequests = { _, _, _ -> LiNEBREAKPendingRequests(permissions = emptyList(), forms = emptyList()) },
        pendingInputs = { _, _ -> emptyList() },
        runningShells = { _, _ -> emptyList() },
    )

    private fun Harness.stackStore(state: HomeFeature.State): TestStore<HomeFeature.State, Action> =
        store(state) {
            this[DateClient] = DateClient.constant(date(100))
            this[UuidClient] = UuidClient.incrementing()
            this[LiNEBREAKClient] = stackClient()
        }.also { it.exhaustive = false }

    /** Taps a subagent's card on the screen on top and lets Home push it. */
    private suspend fun open(id: String, store: TestStore<HomeFeature.State, Action>) {
        val top = store.state.subagentStack.lastOrNull()?.navigationID
        if (top != null) {
            store.send(Action.SubagentStack(top, SessionFeature.Action.SubagentTapped(id)))
            store.receiveBounded({ it is Action.SubagentStack && it.action is SessionFeature.Action.Delegate }, "subagentStack.delegate")
        } else {
            store.send(detail(SessionFeature.Action.SubagentTapped(id)))
            store.receiveDetail(SessionFeature.Action.Delegate::class)
        }
    }

    private fun HomeFeature.State.sharedDraftText(h: Harness, sessionID: String): String? =
        h.state { sharedDrafts[SharedDraftTarget(sessionID)]?.text }

    @Test
    fun openingASubagentPushesItOverTheUntouchedParent() = homeTest { h ->
        val store = h.stackStore(h.home())
        val parentID = store.state.sessionDetail!!.navigationID
        store.send(detail(SessionFeature.Action.SubagentTapped("child")))
        store.receiveBounded(
            { (it.detailAction as? SessionFeature.Action.Delegate)?.delegate is SessionFeature.Delegate.OpenSubagent },
            "sessionDetail.delegate.openSubagent",
        )

        assertEquals(1, store.state.subagentStack.size)
        val pushed = store.state.subagentStack.last()
        assertEquals("child", pushed.session?.id)
        assertNotEquals("a screen of its own", parentID, pushed.navigationID)
        assertEquals("its first frame comes from what the parent cached", listOf("child-message"), pushed.items.map { it.id })
        assertEquals("its own subagents, known already", listOf("child", "grandchild"), pushed.familySessions.map { it.id })
        assertEquals("its family's requests only", listOf("grandchild-permission"), pushed.permissionRequests.map { it.id })
        // The parent is exactly as it was, live underneath.
        assertEquals(parentID, store.state.sessionDetail?.navigationID)
        assertEquals("root", store.state.sessionDetail?.session?.id)
        assertEquals("A draft for the parent", store.state.sessionDetail?.draft)
        assertEquals(listOf("root-message"), store.state.sessionDetail?.items?.map { it.id })
        assertEquals("child", store.state.topDetail?.session?.id)
        // The drawer and its notices still follow the root.
        assertEquals(setOf("root"), store.state.openSessionIDs)
        h.skipInFlightEffects()
    }

    /**
     * A request in the child's family docks from the push; going back parks the message waiting
     * beside it, never the bar's answer.
     */
    @Test
    fun goingBackWhileAnsweringParksTheMessageNotTheAnswer() = homeTest { h ->
        val state = h.home()
        h.state { state.sharedDrafts[SharedDraftTarget("child")] = SharedComposerDraft(text = "Half a reply") }
        val store = h.stackStore(state)
        open("child", store)
        val childID = store.state.subagentStack.last().navigationID
        assertEquals("the grandchild's request docks at once", true, store.state.subagentStack.lastOrNull()?.isAnsweringRequest)
        assertEquals("Half a reply", store.state.subagentStack.lastOrNull()?.parkedComposer?.text)
        store.send(Action.SubagentStack(childID, SessionFeature.Action.Binding(BindingAction.Draft("Only in the workspace"))))
        store.send(Action.SubagentsPopped(0))
        assertEquals("Half a reply", store.state.sharedDraftText(h, "child"))
        h.skipInFlightEffects()
    }

    @Test
    fun goingBackPopsInstantlyAndKeepsTheChildsWorkForNextTime() = homeTest { h ->
        // No request in the child's family, so its composer is a message.
        val state = h.home().updatingDetail { detail -> detail.withPermissionRequests(detail.permissionRequests.filterNot { it.sessionID == "grandchild" }) }
        val store = h.stackStore(state)
        open("child", store)
        val childID = store.state.subagentStack.last().navigationID
        store.send(Action.SubagentStack(childID, SessionFeature.Action.Binding(BindingAction.Draft("Half a reply"))))
        store.send(Action.SubagentsPopped(0))

        assertTrue(store.state.subagentStack.isEmpty())
        assertEquals("A draft for the parent", store.state.sessionDetail?.draft)
        assertEquals("nothing reloads", listOf("root-message"), store.state.sessionDetail?.items?.map { it.id })
        assertEquals("Half a reply", store.state.sharedDraftText(h, "child"))
        // Pushed again: the parked draft comes back.
        open("child", store)
        assertEquals("Half a reply", store.state.subagentStack.lastOrNull()?.draft)
        h.skipInFlightEffects()
    }

    @Test
    fun nestedSubagentsPushFurtherAndPopOneAtATime() = homeTest { h ->
        val store = h.stackStore(h.home())
        open("child", store)
        val childID = store.state.subagentStack.last().navigationID
        open("grandchild", store)
        assertEquals(listOf("child", "grandchild"), store.state.subagentStack.map { it.session?.id })
        assertEquals(listOf("grandchild-permission"), store.state.subagentStack.lastOrNull()?.permissionRequests?.map { it.id })
        // Only the top screen announces a request's arrival with a haptic.
        assertEquals(true, store.state.sessionDetail?.isCovered)
        assertEquals(listOf(true, false), store.state.subagentStack.map { it.isCovered })

        store.send(Action.SubagentsPopped(1))
        assertEquals(listOf("child"), store.state.subagentStack.map { it.session?.id })
        assertEquals("the parent subagent is the same live screen", childID, store.state.subagentStack.lastOrNull()?.navigationID)
        assertEquals(listOf(false), store.state.subagentStack.map { it.isCovered })
        store.send(Action.SubagentsPopped(0))
        assertTrue(store.state.subagentStack.isEmpty())
        assertEquals(false, store.state.sessionDetail?.isCovered)
        h.skipInFlightEffects()
    }

    @Test
    fun switchingSessionsFromTheDrawerResetsTheStack() = homeTest { h ->
        val store = h.stackStore(h.home())
        open("child", store)
        store.send(Action.SessionTapped("other"))
        assertTrue(store.state.subagentStack.isEmpty())
        assertEquals("other", store.state.sessionDetail?.session?.id)

        // The row for the session on screen goes back to it, keeping it.
        store.send(Action.SessionTapped("root"))
        open("child", store)
        val rootID = store.state.sessionDetail?.navigationID
        store.send(Action.SessionTapped("root"))
        assertTrue(store.state.subagentStack.isEmpty())
        assertEquals(rootID, store.state.sessionDetail?.navigationID)
        h.skipInFlightEffects()
    }

    @Test
    fun aLinkToASubagentLandsWithItsParentUnderneath() = homeTest { h ->
        val state = h.home(listingChild = true).let { home -> h.state { home.openingDetail(session("other"), cachedItems = emptyList()) } }
        val store = h.stackStore(state)
        store.send(Action.SessionTapped("child"))
        store.receiveBounded({ it is Action.SessionTapped }, "sessionTapped")
        assertEquals("root", store.state.sessionDetail?.session?.id)
        assertEquals(listOf("child"), store.state.subagentStack.map { it.session?.id })
        assertEquals("root", store.state.lastViewedSessionIDs[server.persistenceID])
        h.skipInFlightEffects()
    }

    @Test
    fun rePushingASubagentAfterApplyingOrChangingItsModelDoesNotRestoreStaleFamilyPendingModel() = homeTest { h ->
        val staleModel = LiNEBREAKModel(modelID = "gpt-5.4", providerID = "openai", name = "GPT-5.4")
        val newerModel = LiNEBREAKModel(modelID = "claude-opus-4", providerID = "anthropic", name = "Claude Opus 4")
        val state = h.home(listingChild = true).let { home ->
            h.state {
                home.updatingDetail {
                    it.copy(
                        familyPendingModels = it.familyPendingModels + (child.id to staleModel.ref),
                    )
                }
            }
        }

        val store = h.stackStore(state)
        open("child", store)
        val firstChildID = store.state.subagentStack.last().navigationID
        assertEquals(staleModel.ref, store.state.subagentStack.lastOrNull()?.pendingModel)

        // Applying a choice on the pushed subagent updates both its screen and the session list.
        store.send(Action.SubagentStack(firstChildID, SessionFeature.Action.ModelPicked(newerModel)))
        store.send(Action.SubagentStack(firstChildID, SessionFeature.Action.ModelApplied(sessionID = "child", model = newerModel.ref)))
        assertNull(store.state.subagentStack.lastOrNull()?.pendingModel)
        assertEquals(newerModel.ref, store.state.subagentStack.lastOrNull()?.currentModel)
        assertEquals(newerModel.ref, store.state.sessions.firstOrNull { it.id == "child" }?.model)
        assertEquals(staleModel.ref, store.state.sessionDetail?.familyPendingModels?.get(child.id))

        // Popping and re-pushing the subagent uses its snapshot (currentModel == newerModel.ref,
        // pendingModel == null) instead of restoring parent.familyPendingModels[child.id].
        store.send(Action.SubagentsPopped(0))
        open("child", store)
        assertEquals(newerModel.ref, store.state.subagentStack.lastOrNull()?.currentModel)
        assertNull(store.state.subagentStack.lastOrNull()?.pendingModel)
        h.skipInFlightEffects()
    }

    @Test
    fun aPushedSubagentThatGoesAwayReturnsToItsParent() = homeTest { h ->
        val store = h.stackStore(h.home())
        open("child", store)
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.SessionDeleted(sessionID = "child")))
        assertTrue(store.state.subagentStack.isEmpty())
        assertEquals("root", store.state.sessionDetail?.session?.id)
        assertNull("popping a deleted subagent never saves it again", store.state.sessionSnapshots["child"])
        h.skipInFlightEffects()
    }

    /** Opening a subagent already pushed (a link) goes back to it; the root is never rebuilt as that subagent. */
    @Test
    fun openingAPushedSubagentAgainGoesBackToIt() = homeTest { h ->
        val store = h.stackStore(h.home(listingChild = true))
        val rootID = store.state.sessionDetail?.navigationID
        open("child", store)
        open("grandchild", store)
        assertEquals(listOf("child", "grandchild"), store.state.subagentStack.map { it.session?.id })
        store.send(Action.SessionTapped("child"))
        assertEquals(listOf("child"), store.state.subagentStack.map { it.session?.id })
        assertEquals("root", store.state.sessionDetail?.session?.id)
        assertEquals(rootID, store.state.sessionDetail?.navigationID)
        store.send(Action.SessionTapped("child"))
        assertEquals("the top again: nothing changes", listOf("child"), store.state.subagentStack.map { it.session?.id })
        assertEquals("root", store.state.sessionDetail?.session?.id)
        h.skipInFlightEffects()
    }

    @Test
    fun aCoveredParentKeepsReceivingItsLiveEvents() = homeTest { h ->
        val store = h.stackStore(h.home())
        open("child", store)
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.InputQueueChanged(sessionID = "root", inputID = null)))
        store.receiveDetail(SessionFeature.Action.InputQueueChanged::class)
        store.send(Action.ServerEvent(LiNEBREAKServerEvent.InputQueueChanged(sessionID = "child", inputID = null)))
        store.receiveBounded({ it is Action.SubagentStack }, "subagentStack")
        h.skipInFlightEffects()
    }

    @Test
    fun catchUpCardsStillSwapTheirFamilyInPlace() = homeTest { h ->
        val state = h.home().withCatchUp(CatchUpFeature.Stack(queue = listOf("root"), returnSessionID = null))
        val store = h.stackStore(state)
        store.send(detail(SessionFeature.Action.SubagentTapped("child")))
        store.receiveDetail(SessionFeature.Action.FamilyPicked::class)
        assertTrue(store.state.subagentStack.isEmpty())
        assertEquals("child", store.state.sessionDetail?.session?.id)
        h.skipInFlightEffects()
    }

    /**
     * A popped subagent's view stays in `SessionPageStack` for its pop animation and fires
     * callbacks after its state has already left `subagentStack`; late element actions must be
     * ignored without trapping in `forEach`, while in-flight subagent effects still cancel on pop.
     */
    @Test
    fun lateElementActionsAfterPopOrSessionSwitchDoNotTrapForEach() = homeTest { h ->
        val childSession = child
        val transcriptStarted = Gate()
        val transcriptCancelled = LockIsolated(false)
        val store = h.store(h.home()) {
            this[DateClient] = DateClient.constant(date(100))
            this[LiNEBREAKClient] = client().copy(
                getSession = { _, _ -> childSession },
                sessionFamily = { _, root -> LiNEBREAKSessionFamily(sessions = listOf(root), activeSessionIDs = emptySet()) },
                modelCatalog = { _, _ -> LiNEBREAKModelCatalog(models = emptyList(), defaultModel = null) },
                transcript = { _, sessionID, _ ->
                    if (sessionID == "child") {
                        transcriptStarted.yield()
                        suspendCancellableCoroutine<Unit> { continuation ->
                            continuation.invokeOnCancellation { transcriptCancelled.setValue(true) }
                        }
                    }
                    emptyList()
                },
                familyPendingRequests = { _, _, _ -> LiNEBREAKPendingRequests(permissions = emptyList(), forms = emptyList()) },
                pendingInputs = { _, _ -> emptyList() },
                runningShells = { _, _ -> emptyList() },
            )
        }
        store.exhaustive = false

        open("child", store)
        val childID = store.state.subagentStack.last().navigationID
        store.send(Action.SubagentStack(childID, SessionFeature.Action.Task))
        store.send(Action.SubagentStack(childID, SessionFeature.Action.FirstContentFrameRendered))
        // The frame's `.refreshRequested(.open)` waits for a drain.
        repeat(5) { store.skipReceivedActions() }
        transcriptStarted.await()

        store.send(Action.SubagentsPopped(0))
        assertTrue(store.state.subagentStack.isEmpty())
        assertTrue("popping the subagent cancels its in-flight effects", transcriptCancelled.value)
        assertEquals(setOf("child-message"), store.state.sessionSnapshots["child"]?.seenItemIDs)

        // Late actions from the departing subagent view or queued forwards:
        store.send(Action.SubagentStack(childID, SessionFeature.Action.VisibilityChanged(false)))
        store.send(Action.SubagentStack(childID, SessionFeature.Action.FirstContentFrameRendered))
        store.send(Action.SubagentStack(childID, SessionFeature.Action.WorkingRunElapsed(1)))
        assertTrue(store.state.subagentStack.isEmpty())

        // Same when a drawer session switch clears the subagent stack:
        open("child", store)
        assertEquals(setOf("child-message"), store.state.subagentStack.lastOrNull()?.newMessagesBaseline)
        val secondChildID = store.state.subagentStack.last().navigationID
        store.send(Action.SessionTapped("other"))
        assertTrue(store.state.subagentStack.isEmpty())
        store.send(Action.SubagentStack(secondChildID, SessionFeature.Action.VisibilityChanged(false)))
        assertTrue(store.state.subagentStack.isEmpty())
        h.skipInFlightEffects()
    }

    /**
     * Family navigation and sheet dismissals clear child state while views or debounced
     * tasks finish tearing down; late child actions must not trap `ifLet`.
     */
    @Test
    fun lateChildActionsAfterFamilySwitchOrDismissalDoNotTrapIfLet() = homeTest { h ->
        val clock = TestClock()
        val state = h.home().let { home ->
            h.state {
                home.updatingDetail {
                    it.copy(
                        sessionSheet = SessionSheetFeature.State(server = server, sessionID = "root"),
                        shellOutput = ShellOutputFeature.State(
                            server = server,
                            directory = "/project",
                            shell = LiNEBREAKShell(id = "sh_1", command = "ls", sessionID = "root"),
                        ),
                        folderBrowser = FolderBrowserFeature.State(server = server),
                    )
                }
            }
        }

        val store = h.store(state) {
            this[Clock] = clock
            this[UuidClient] = UuidClient.incrementing()
            this[DateClient] = DateClient.constant(date(100))
            this[LiNEBREAKClient] = stackClient()
        }
        store.exhaustive = false

        // Switching family members clears sessionSheet and shellOutput.
        store.send(detail(SessionFeature.Action.Browser(BrowserFeature.Action.Open("https://example.com"))))
        store.send(detail(SessionFeature.Action.FamilyPicked("child")))
        assertNull(store.state.sessionDetail?.sessionSheet)
        assertNull(store.state.sessionDetail?.shellOutput)

        // Clear folderBrowser as well and send late actions for each cleared child.
        store.send(detail(SessionFeature.Action.ProjectPickerDismissed))
        assertNull(store.state.sessionDetail?.folderBrowser)
        clock.advance(700.milliseconds)

        store.send(detail(SessionFeature.Action.SessionSheet(SessionSheetFeature.Action.FailureDismissed)))
        store.send(detail(SessionFeature.Action.ShellOutput(PresentationAction.Presented(ShellOutputFeature.Action.Task))))
        store.send(detail(SessionFeature.Action.ShellOutput(PresentationAction.Dismiss)))
        store.send(detail(SessionFeature.Action.FolderBrowser(PresentationAction.Presented(FolderBrowserFeature.Action.RoutesChanged(emptyList())))))
        store.send(detail(SessionFeature.Action.FolderBrowser(PresentationAction.Dismiss)))
        h.skipInFlightEffects()
    }
}
