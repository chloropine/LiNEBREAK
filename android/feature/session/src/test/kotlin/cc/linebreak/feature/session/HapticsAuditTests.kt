package cc.linebreak.feature.session

import cc.linebreak.core.dependencies.Clock
import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.PasteboardClient
import cc.linebreak.core.dependencies.TestClock
import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.store.TestStore
import cc.linebreak.feature.composer.DictationClient
import cc.linebreak.feature.composer.DictationFeature
import cc.linebreak.feature.composer.LocationClient
import cc.linebreak.feature.composer.LocationClientError
import cc.linebreak.feature.composer.PendingPrompt
import cc.linebreak.feature.media.LinkMenuAction
import cc.linebreak.feature.media.OpenURLClient
import cc.linebreak.feature.session.SessionFeature.Action
import cc.linebreak.feature.session.SessionTestSupport.HapticsRecorder
import cc.linebreak.feature.session.SessionTestSupport.Harness
import cc.linebreak.feature.session.SessionTestSupport.LockIsolated
import cc.linebreak.feature.session.SessionTestSupport.append
import cc.linebreak.feature.session.SessionTestSupport.listed
import cc.linebreak.feature.session.SessionTestSupport.receive
import cc.linebreak.feature.session.SessionTestSupport.sessionTest
import cc.linebreak.feature.session.SessionTestSupport.settle
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKFormRequest
import cc.linebreak.server.model.LiNEBREAKModel
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKPermissionReply
import cc.linebreak.server.model.LiNEBREAKPermissionRequest
import cc.linebreak.server.model.LiNEBREAKProject
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKShell
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * The `SessionView.composerSwipeYields` / `performSwipeUpFocus` window and text-view checks of
 * `swipingUpOnTheComposerTapsAndRequestsFocusUnlessDictating` (its reducer half is here).
 */
class HapticsAuditTests {
    private val server = LiNEBREAKServer(url = "http://127.0.0.1:9", username = "linebreak", password = "pw")
    private val session = LiNEBREAKSession(id = "ses_1", serverTitle = "Chat", projectID = "proj_1", directory = "/tmp/demo", updatedAt = Instant.EPOCH)
    private val json = Json { ignoreUnknownKeys = true }

    private fun Harness.sessionState(isRunning: Boolean = false): SessionFeature.State =
        state { SessionFeature.State.session(server = server, session = session, cachedItems = emptyList(), isRunning = isRunning) }

    private fun Harness.sessionStore(
        state: SessionFeature.State?,
        log: HapticsRecorder,
        dependencies: DependencyValues.Builder.() -> Unit = {},
    ): TestStore<SessionFeature.State, Action> {
        val store = store(state ?: sessionState()) {
            this[UuidClient] = UuidClient.incrementing()
            this[HapticsClient] = log.client
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                sendPrompt = { _, _, _, _, _, _, _ -> },
                waitForIdle = { _, _ -> },
                getSession = { _, _ -> session },
                transcript = { _, _, _ -> emptyList() },
                pendingInputs = { _, _ -> emptyList() },
                familyPendingRequests = { _, _, _ -> LiNEBREAKPendingRequests(permissions = emptyList(), forms = emptyList()) },
            )
            dependencies()
        }
        store.exhaustive = false
        return store
    }

    private val HapticsRecorder.names: List<String> get() = log.map { it.name }

    /** The names played from here on. */
    private class Since(private val log: HapticsRecorder) {
        private var start = log.log.size
        fun reset() { start = log.log.size }
        val names: List<String> get() = log.log.drop(start).map { it.name }
    }

    private fun DependencyValues.Builder.dictation(
        start: suspend (Int) -> kotlinx.coroutines.channels.ReceiveChannel<String>,
        stop: suspend (Int) -> Unit = {},
        cancel: suspend (Int) -> Unit = {},
    ) {
        this[DictationClient] = DictationClient(start = start, stop = stop, cancel = cancel)
    }

    private val dictationReady: (Action) -> Boolean = { it == Action.dictationReady }

    @Test fun sendingSteeredOrQueuedIsOneTap() {
        for (action in listOf(Action.SendTapped, Action.QueueTapped)) sessionTest { h ->
            val log = HapticsRecorder()
            val store = h.sessionStore(h.sessionState().withDraft("Ship it"), log)
            store.send(action)
            assertEquals("$action", listOf("tap"), log.names)
            h.skipInFlightEffects()
        }
    }

    @Test fun aFailedSendIsAnError() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.sessionStore(null, log)
        store.send(
            Action.PromptFailed(
                sessionID = session.id,
                error = LiNEBREAKClientError(message = "Offline"),
                pending = PendingPrompt(messageID = "msg_1", text = "Ship it", attachments = emptyList(), requestEpoch = 1),
            ),
        )
        assertEquals(listOf("error"), log.names)
        h.skipInFlightEffects()
    }

    private val permission: LiNEBREAKPermissionRequest
        get() = json.decodeFromString(
            LiNEBREAKPermissionRequest.serializer(),
            """{"id":"per_1","sessionID":"ses_1","action":"shell","resources":["git status"],"source":{"type":"tool","messageID":"msg_1","id":"call_1"}}""",
        )

    @Test fun answeringARequestIsOneSuccessNotATapAndASuccess() = sessionTest { h ->
        val permission = permission
        val log = HapticsRecorder()
        val store = h.sessionStore(null, log) {
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(replyPermission = { _, _, _, _, _, _ -> })
        }
        // A request that arrives while the session is open docks with a single attention tap.
        store.send(Action.PendingRequestsResponse(session.id, Result.success(LiNEBREAKPendingRequests(permissions = emptyList(), forms = emptyList()))))
        store.send(Action.PendingRequestsResponse(session.id, Result.success(LiNEBREAKPendingRequests(permissions = listOf(permission), forms = emptyList()))))
        assertNull(store.state.activePicker)
        assertEquals(permission.id, store.state.dockRequestID)
        assertEquals(listOf("attention"), log.names)
        store.send(Action.permissionReplyTapped(permission.id, LiNEBREAKPermissionReply.Once))
        store.receive({ (it as? Action.RequestDock)?.action is cc.linebreak.feature.composer.RequestDockFeature.Action.ResponseFinished }, "requestResponseFinished")
        assertEquals(listOf("attention", "success"), log.names)
        h.skipInFlightEffects()
    }

    @Test fun aCoveredScreenLeavesTheArrivalToTheScreenOnTop() = sessionTest { h ->
        val permission = permission
        val log = HapticsRecorder()
        val store = h.sessionStore(h.sessionState().copy(isCovered = true), log)
        store.send(Action.PendingRequestsResponse(session.id, Result.success(LiNEBREAKPendingRequests(permissions = emptyList(), forms = emptyList()))))
        store.send(Action.PendingRequestsResponse(session.id, Result.success(LiNEBREAKPendingRequests(permissions = listOf(permission), forms = emptyList()))))
        assertEquals(permission.id, store.state.dockRequestID)
        assertTrue(log.names.isEmpty())
        h.skipInFlightEffects()
    }

    @Test fun anIncompleteFormIsAnError() = sessionTest { h ->
        val form = json.decodeFromString(
            LiNEBREAKFormRequest.serializer(),
            """{"id":"frm_1","sessionID":"ses_1","title":"Deploy","fields":[{"key":"note","type":"string","title":"Note","required":true}]}""",
        )
        val log = HapticsRecorder()
        val store = h.sessionStore(null, log)
        store.send(Action.PendingRequestsResponse(session.id, Result.success(LiNEBREAKPendingRequests(permissions = emptyList(), forms = listOf(form)))))
        val since = Since(log)
        store.send(Action.formSubmitTapped(form.id))
        assertNotNull(store.state.requestErrors[form.id])
        assertEquals(listOf("error"), since.names)
        h.skipInFlightEffects()
    }

    @Test fun dictationStartsWithATapAndLocksWithASelection() = sessionTest { h ->
        val log = HapticsRecorder()
        val transcripts = Channel<String>(Channel.UNLIMITED)
        val store = h.sessionStore(null, log) {
            this[DateClient] = DateClient.constant(Instant.ofEpochSecond(1_000))
            dictation(start = { transcripts }, stop = { transcripts.close() })
        }
        store.send(Action.micPressBegan)
        store.receive(dictationReady, "dictationReady")
        store.send(Action.micPressLocked)
        assertEquals(listOf("tap", "selection"), log.names)
        transcripts.close()
        h.skipInFlightEffects()
    }

    @Test fun armingAHeldMicCrossesAThresholdAndDisarmingTicks() = sessionTest { h ->
        val log = HapticsRecorder()
        val transcripts = Channel<String>(Channel.UNLIMITED)
        val store = h.sessionStore(null, log) {
            dictation(start = { transcripts }, stop = { transcripts.close() })
        }
        store.send(Action.micPressBegan)
        store.receive(dictationReady, "dictationReady")
        val since = Since(log)
        store.send(Action.micPressArmed(DictationFeature.Hold.Arm.Lock))
        store.send(Action.micPressArmed(DictationFeature.Hold.Arm.Lock))
        store.send(Action.micPressArmed(null))
        store.send(Action.micPressArmed(DictationFeature.Hold.Arm.Cancel))
        // Arming crosses a threshold and disarming ticks, the same for lock and cancel.
        assertEquals(listOf("threshold", "selection", "threshold"), since.names)
        transcripts.close()
        h.skipInFlightEffects()
    }

    @Test fun cancellingDictationBacksOut() = sessionTest { h ->
        val log = HapticsRecorder()
        val transcripts = Channel<String>(Channel.UNLIMITED)
        val store = h.sessionStore(null, log) {
            dictation(start = { transcripts }, stop = { transcripts.close() }, cancel = { transcripts.close() })
        }
        store.send(Action.micPressBegan)
        store.receive(dictationReady, "dictationReady")
        store.send(Action.micPressLocked)
        val since = Since(log)
        store.send(Action.micPressCancelled)
        assertEquals(listOf("cancel"), since.names)
        transcripts.close()
        h.skipInFlightEffects()
    }

    @Test fun stopBacksOut() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.sessionStore(h.sessionState(isRunning = true), log) {
            this[Clock] = TestClock()
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(interrupt = { _, _ -> true })
        }
        store.send(Action.InterruptTapped)
        assertEquals(listOf("cancel"), log.names)
        h.skipInFlightEffects()
    }

    @Test fun pickingAModelIsASelection() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.sessionStore(null, log)
        val model = LiNEBREAKModel(modelID = "m1", providerID = "p1", name = "Model One")
        store.send(Action.ModelPicked(model))
        assertEquals(listOf("selection"), log.names)
        h.skipInFlightEffects()
    }

    @Test fun aDictatedSendTapsOnceAtThePress() = sessionTest { h ->
        val log = HapticsRecorder()
        val transcripts = Channel<String>(Channel.UNLIMITED)
        val store = h.sessionStore(null, log) {
            this[DateClient] = DateClient.constant(Instant.ofEpochSecond(1_000))
            dictation(start = { transcripts }, stop = {
                transcripts.send("Ship it")
                transcripts.close()
            })
        }
        store.send(Action.micPressBegan)
        store.receive(dictationReady, "dictationReady")
        store.send(Action.micPressLocked)
        val since = Since(log)
        store.send(Action.dictationSendTapped)
        store.receive(Action.DeferredSendReady::class)
        assertEquals(listOf("tap"), since.names)
        h.skipInFlightEffects()
    }

    @Test fun reChoosingTheCurrentModelOrLevelIsQuiet() = sessionTest { h ->
        val log = HapticsRecorder()
        val model = LiNEBREAKModel(modelID = "m1", providerID = "p1", name = "Model One", variants = listOf("low", "high"))
        val store = h.sessionStore(h.sessionState().copy(currentModel = model.ref("high")), log)
        store.send(Action.ModelPicked(model))
        store.send(Action.VariantPicked("high"))
        assertTrue(log.names.isEmpty())
        store.send(Action.VariantPicked("low"))
        assertEquals(listOf("selection"), log.names)
        h.skipInFlightEffects()
    }

    private val projects = listOf("linebreak-client", "linebreak-chat").map { LiNEBREAKProject(id = it, name = it, directory = "/srv/$it") }

    private fun Harness.newSessionStore(log: HapticsRecorder, picker: Boolean = false): TestStore<SessionFeature.State, Action> {
        var state = state { SessionFeature.State.draft(server = server, draftProject = projects[0], projects = projects) }
        if (picker) state = state.openProjectPicker()
        state.agentSelection.isEnabled.set(false)
        return store(state) { this[HapticsClient] = log.client }
    }

    @Test fun pickingAnotherRecentProjectIsASelectionAndTheChosenOneIsQuiet() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.newSessionStore(log)
        store.send(Action.DraftProjectTapped(projects[0]))
        assertTrue("The project already chosen is a no-op", log.names.isEmpty())
        store.send(Action.DraftProjectTapped(projects[1])) { it.copy(draftProject = projects[1]) }
        store.receive(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse }, "agentsResponse") { it.listed() }
        assertEquals(listOf("selection"), log.names)
        store.send(Action.DraftProjectTapped(projects[1]))
        assertEquals(listOf("selection"), log.names)
        store.finish()
    }

    @Test fun allProjectsOpensQuietlyAndAPickInsideItIsASelection() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.newSessionStore(log)
        store.send(Action.ProjectButtonTapped) { it.openProjectPicker() }
        assertTrue("Opening the sheet is navigation", log.names.isEmpty())
        store.send(Action.ProjectPicked(projects[1])) { it.copy(draftProject = projects[1], activePicker = null) }
        store.receive(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse }, "agentsResponse") { it.listed() }
        assertEquals(listOf("selection"), log.names)
        store.finish()
    }

    @Test fun pickingTheChosenProjectInTheSheetIsQuiet() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.newSessionStore(log, picker = true)
        store.send(Action.ProjectPicked(projects[0])) { it.copy(activePicker = null) }
        assertTrue(log.names.isEmpty())
        store.finish()
    }

    @Test fun aSystemActionMovingTheDraftIsQuiet() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.newSessionStore(log)
        store.send(Action.ProjectPicked(projects[1])) { it.copy(draftProject = projects[1]) }
        store.receive(Action.AgentsRequested)
        store.receive({ it is Action.AgentsResponse }, "agentsResponse") { it.listed() }
        assertTrue("Moving the draft from a system action produces no press feedback", log.names.isEmpty())
        store.finish()
    }

    /** The reducer half. */
    @Test fun swipingUpOnTheComposerTapsAndRequestsFocusUnlessDictating() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.sessionStore(null, log)
        store.send(Action.ComposerSwipedUp) { it.copy(composerFocusRequest = 1) }
        assertEquals(listOf("tap"), log.names)

        // While dictating, the folded bar owns the composer: swipe-up does nothing.
        val dictatingStore = h.sessionStore(h.sessionState().withDictationPhase(DictationFeature.Phase.Recording), log)
        dictatingStore.send(Action.ComposerSwipedUp)
        assertEquals(0, dictatingStore.state.composerFocusRequest)
        assertEquals(listOf("tap"), log.names)
        h.skipInFlightEffects()
    }

    @Test fun compactingCompletesWithSuccessAndForkingNavigatesQuietly() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.store(SessionSheetFeature.State(server = server, sessionID = session.id), { SessionSheetFeature() }) {
            this[HapticsClient] = log.client
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(compactSession = { _, _ -> })
        }
        store.exhaustive = false
        store.send(SessionSheetFeature.Action.CompactTapped)
        store.receive({ it is SessionSheetFeature.Action.CompactFinished }, "compactFinished")
        assertEquals(listOf("success"), log.names)
        store.send(SessionSheetFeature.Action.ForkFinished(Result.success(session)))
        assertEquals(listOf("success"), log.names)
        store.skipReceivedActions()
        h.skipInFlightEffects()
    }

    @Test fun copyingPlaysATapWhileOpeningLocationSettingsStaysQuiet() = sessionTest { h ->
        val log = HapticsRecorder()
        val copied = LockIsolated(listOf<String>())
        val copiedURLs = LockIsolated(listOf<String>())
        val opened = LockIsolated(listOf<String>())
        val state = h.sessionState().withLocationError(LocationClientError.Denied.message)
        val store = h.sessionStore(state, log) {
            this[PasteboardClient] = PasteboardClient(setURL = { copiedURLs.append(it) }, setString = { copied.append(it) })
            this[OpenURLClient] = OpenURLClient(open = { opened.append(it); true })
            this[LocationClient] = LocationClient(current = { throw LocationClientError.Denied }, openSettings = { opened.append("app-settings:") })
        }
        store.send(Action.CopyTextTapped(""))
        assertTrue("An empty copy is a no-op", log.names.isEmpty())
        store.send(Action.CopyTextTapped("markdown reply"))
        assertEquals(listOf("markdown reply"), copied.value)
        assertEquals(listOf("tap"), log.names)
        store.send(Action.LinkMenu(LinkMenuAction.Copy, "https://linebreak.cc/docs"))
        assertEquals(listOf("https://linebreak.cc/docs"), copiedURLs.value)
        assertEquals(listOf("tap", "tap"), log.names)
        store.send(Action.SessionInfoTapped)
        assertEquals(SessionFeature.State.ActivePicker.session, store.state.activePicker)
        assertEquals("Opening the session sheet from the title taps", listOf("tap", "tap", "tap"), log.names)
        store.send(Action.locationSettingsTapped)
        assertNull(store.state.locationError)
        settle()
        assertEquals(1, opened.value.size)
        assertEquals("Opening location settings is navigation, so quiet", listOf("tap", "tap", "tap"), log.names)
        h.skipInFlightEffects()

        reopened { h2 ->
            val sheetStore = h2.store(SessionSheetFeature.State(server = server, sessionID = session.id), { SessionSheetFeature() }) {
                this[HapticsClient] = log.client
                this[PasteboardClient] = PasteboardClient(setURL = {}, setString = { copied.append(it) })
            }
            sheetStore.send(SessionSheetFeature.Action.CopySessionIDTapped)
            sheetStore.finish()
            assertEquals(listOf("markdown reply", session.id), copied.value)
            assertEquals(listOf("tap", "tap", "tap", "tap"), log.names)

            val shellState = ShellOutputFeature.State(
                server = server,
                directory = session.directory,
                shell = LiNEBREAKShell(id = "sh_1", command = "ls", sessionID = session.id, status = LiNEBREAKShell.Status.Exited),
            ).copy(output = "README.md\n")
            val shellStore = h2.store(shellState, { ShellOutputFeature() }) {
                this[HapticsClient] = log.client
                this[PasteboardClient] = PasteboardClient(setURL = {}, setString = { copied.append(it) })
            }
            shellStore.send(ShellOutputFeature.Action.CopyOutputTapped)
            shellStore.finish()
            assertEquals("README.md\n", copied.value.last())
            assertEquals(listOf("tap", "tap", "tap", "tap", "tap"), log.names)
        }
    }

    @Test fun quotingSelectedTextPlaysOneTap() = sessionTest { h ->
        val log = HapticsRecorder()
        val store = h.sessionStore(null, log)
        store.send(Action.QuoteTextTapped("Keep the existing parser boundary"))
        assertEquals(listOf("tap"), log.names)
        store.send(Action.QuoteTextTapped("   "))
        assertEquals(listOf("tap"), log.names)
        h.skipInFlightEffects()
    }

    private suspend fun reopened(block: suspend (Harness) -> Unit) {
        kotlinx.coroutines.coroutineScope {
            val harness = Harness(this)
            try {
                block(harness)
            } finally {
                harness.skipInFlightEffects()
            }
        }
    }
}
