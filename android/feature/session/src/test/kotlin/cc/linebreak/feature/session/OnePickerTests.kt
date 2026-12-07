package cc.linebreak.feature.session

import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.feature.composer.modelpicker.ModelDisplayNames
import cc.linebreak.feature.composer.modelpicker.ModelPickerEvent
import cc.linebreak.feature.session.SessionFeature.Action
import cc.linebreak.feature.session.SessionFeature.State
import cc.linebreak.feature.session.SessionFeatureTestsSendingSupport.assertEquals
import cc.linebreak.feature.session.SessionTestSupport.Harness
import cc.linebreak.feature.session.SessionTestSupport.HapticsRecorder
import cc.linebreak.feature.session.SessionTestSupport.LockIsolated
import cc.linebreak.feature.session.SessionTestSupport.receive
import cc.linebreak.feature.session.SessionTestSupport.sessionTest
import cc.linebreak.feature.session.SessionTestSupport.testServer
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.model.LiNEBREAKModel
import cc.linebreak.server.model.LiNEBREAKModelCatalog
import cc.linebreak.server.model.LiNEBREAKModelRef
import cc.linebreak.server.model.LiNEBREAKSession
import org.junit.Test
import java.time.Instant

class OnePickerTests {
    private val opusZen = LiNEBREAKModel("claude-opus-5-5", "opencode", "Claude Opus 5.5", variants = listOf("low", "medium", "high", "max"))
    private val sonnetAnthropic = LiNEBREAKModel("claude-sonnet-5-5", "anthropic", "Claude Sonnet 5.5", variants = listOf("low", "medium", "high"))
    private val astra = LiNEBREAKModel("gpt-6-astra", "openai", "GPT-6 Astra", variants = listOf("minimal", "low", "medium", "high", "xhigh"))
    private val carbon = LiNEBREAKModel("gemini-4-carbon", "console-google", "Gemini 4 Carbon", variants = listOf("low", "high"))
    private val haiku = LiNEBREAKModel("claude-haiku-5-5", "opencode", "Claude Haiku 5.5")
    private val halcyonLumen = LiNEBREAKModel("lumen-r1", "halcyon", "Lumen R1", variants = listOf("low", "high"))

    private val catalog: List<LiNEBREAKModel>
        get() = listOf(opusZen, haiku, sonnetAnthropic, astra, carbon, halcyonLumen)

    private fun Harness.makeState(model: LiNEBREAKModelRef?): State {
        val session = LiNEBREAKSession(
            id = "ses_one_picker",
            serverTitle = "One Picker Test",
            projectID = "proj_1",
            directory = "/tmp/project",
            updatedAt = Instant.EPOCH,
            model = model,
        )
        return state { State.session(server = testServer, session = session) }.copy(models = catalog)
    }

    @Test
    fun pickingAnInlineLevelPostsImmediatelyAndUpdatesTheComposerChip() = sessionTest { h ->
        val state = h.makeState(model = opusZen.ref(variant = "high"))
        val initial = state.copy(server = state.server.copy(harnessID = "codex"))
        initial.favoriteModelIDs.set(emptySet())
        initial.modelVariants.set(emptyMap())
        initial.recentModelIDs.set(listOf(opusZen.id))

        val haptics = HapticsRecorder()
        val switchedOnServer = LockIsolated<List<LiNEBREAKModelRef>>(emptyList())
        val catalogSnapshot = catalog
        val store = h.store(initial) {
            this[HapticsClient] = haptics.client
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                switchModel = { server, sessionID, model ->
                    assertEquals("codex", server.harnessID)
                    assertEquals("ses_one_picker", sessionID)
                    switchedOnServer.update { it + model }
                },
                modelCatalog = { _, _ -> LiNEBREAKModelCatalog(models = catalogSnapshot, defaultModel = opusZen) },
            )
        }

        // 1. Entry point `ModelButtonTapped` sets `.model` and refreshes catalog.
        store.send(Action.ModelButtonTapped) { it.copy(activePicker = State.ActivePicker.model) }
        store.receive(Action.ModelsResponse::class)
        assertEquals(ModelDisplayNames(catalogSnapshot), store.state.modelDisplayNamesByServer.value[initial.server.scopeKey])

        // 2. Favorite a model (swipe or hold): plays `.selection`.
        store.send(Action.ToggleFavoriteModel(astra))
        assertEquals(setOf(astra.id), store.state.favoriteModelIDs.value)
        assertEquals(listOf(Haptic.selection), haptics.log)

        // 3. The row dropdown applies both the model and its chosen variant without waiting for a send.
        val picked = astra.ref(variant = "xhigh")
        store.send(modelPickerAction(ModelPickerEvent.ModelLevelPicked(astra, "xhigh"))!!) {
            it.copy(currentModel = picked, pendingModel = picked)
        }
        store.receive(Action.ModelLevelResponse::class) {
            val applied = it.session!!.copy(model = picked)
            it.copy(session = applied, familySessions = listOf(applied), pendingModel = null)
        }
        assertEquals(mapOf(astra.id to "xhigh"), store.state.modelVariants.value)
        assertEquals(listOf(astra.id, opusZen.id), store.state.recentModelIDs.value)
        assertEquals(listOf(Haptic.selection, Haptic.selection), haptics.log)
        assertEquals("GPT-6 Astra · Extra High", store.state.modelPicker.currentModelLabel)
        assertEquals(State.ActivePicker.model, store.state.activePicker)
        assertEquals(listOf(picked), switchedOnServer.value)

        // 4. Re-picking the exact same model & level is a quiet no-op (no duplicate haptic), closing activePicker.
        store.send(Action.ModelPickedWithLevel(astra, "xhigh")) { it.copy(activePicker = null, pendingModel = picked) }
        assertEquals(listOf(Haptic.selection, Haptic.selection), haptics.log, "No-op pick plays no extra haptic")

        // 5. Closing clears any search text and `showsAllModels`.
        store.send(Action.Binding(BindingAction.ModelFilter("opus"))) { it.copy(modelFilter = "opus") }
        store.send(Action.ShowAllModelsToggled) { it.copy(showsAllModels = true) }
        store.send(Action.ModelListClosed) { it.copy(modelFilter = "", showsAllModels = false) }
        assertEquals(listOf(picked), switchedOnServer.value)
    }
}
