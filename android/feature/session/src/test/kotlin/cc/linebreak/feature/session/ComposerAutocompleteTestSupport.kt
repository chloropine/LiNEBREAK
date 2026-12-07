package cc.linebreak.feature.session

import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.store.TestStore
import cc.linebreak.feature.composer.AutocompleteItem
import cc.linebreak.feature.composer.ComposerAutocompleteChip
import cc.linebreak.feature.composer.PromptOutbox
import cc.linebreak.feature.composer.UndeliveredPrompts
import cc.linebreak.feature.session.SessionTestSupport.Harness
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKAutocompleteAgent
import cc.linebreak.server.model.LiNEBREAKAutocompleteCommand
import cc.linebreak.server.model.LiNEBREAKAutocompleteFile
import cc.linebreak.server.model.LiNEBREAKAutocompleteSkill
import cc.linebreak.server.model.LiNEBREAKPendingRequests
import cc.linebreak.server.model.LiNEBREAKSession
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import java.time.Instant
import java.util.UUID

internal object ComposerAutocompleteTestSupport {
    val server = LiNEBREAKServer(url = "http://localhost:9", username = "linebreak", password = "pw")
    val session = LiNEBREAKSession(
        id = "ses_autocomplete",
        serverTitle = "Composer Autocomplete",
        projectID = "proj_1",
        directory = "/Users/kit/code/linebreak-client",
        updatedAt = Instant.ofEpochSecond(1_000),
    )

    val sampleSkills = listOf(
        LiNEBREAKAutocompleteSkill(id = "kit-motion", name = "kit-motion", description = "Continuity, spring palette & tunables"),
        LiNEBREAKAutocompleteSkill(id = "puckett", name = "puckett", description = "Interface Craft alignment & edges"),
        LiNEBREAKAutocompleteSkill(id = "effect", name = "effect", description = "Effect v4 services, layers & schemas"),
    )

    val sampleAgents = listOf(
        LiNEBREAKAutocompleteAgent(id = "explore", name = "explore", description = "Fast codebase exploration", mode = "subagent", hidden = false),
        LiNEBREAKAutocompleteAgent(id = "general", name = "general", description = "Multi-step subagent work", mode = "subagent", hidden = false),
        LiNEBREAKAutocompleteAgent(id = "compaction", name = "compaction", description = "Internal compaction", mode = "subagent", hidden = true),
    )

    val sampleCommands = listOf(
        LiNEBREAKAutocompleteCommand(name = "review", description = "Review uncommitted or branch changes"),
        LiNEBREAKAutocompleteCommand(name = "compact", description = "Summarize earlier turns in this session"),
        LiNEBREAKAutocompleteCommand(name = "clear", description = "Start a fresh session in this folder"),
    )

    val sampleFiles = listOf(
        LiNEBREAKAutocompleteFile(
            relativePath = "ui/SessionView.kt",
            absolutePath = "/Users/kit/code/linebreak-client/ui/SessionView.kt",
            directory = "/Users/kit/code/linebreak-client",
        ),
        LiNEBREAKAutocompleteFile(
            relativePath = "ui/SessionFeature.swift",
            absolutePath = "/Users/kit/code/linebreak-client/ui/SessionFeature.swift",
            directory = "/Users/kit/code/linebreak-client",
        ),
    )

    /** The suffix's decimal digits as hex digits. */
    fun chip(suffix: Int, item: AutocompleteItem): ComposerAutocompleteChip =
        ComposerAutocompleteChip(item, id = UUID.fromString("00000000-0000-0000-0000-%012d".format(suffix)))

    fun Harness.makeStore(
        state: SessionFeature.State? = null,
        exhaustive: Boolean = true,
        configureState: (SessionFeature.State) -> SessionFeature.State = { it },
        configureDependencies: DependencyValues.Builder.() -> Unit = {},
    ): TestStore<SessionFeature.State, SessionFeature.Action> {
        val initial = configureState(
            state ?: this@makeStore.state {
                SessionFeature.State.session(
                    server = server,
                    session = session,
                    cachedItems = listOf(LiNEBREAKTranscriptItem.UserText(id = "msg_existing", text = "Earlier")),
                    initialTranscriptRequestIsExternal = true,
                )
            },
        )
        val store = store(initial) {
            this[UuidClient] = UuidClient.incrementing()
            this[DateClient] = DateClient.constant(Instant.ofEpochSecond(2_000))
            this[UndeliveredPrompts] = UndeliveredPrompts()
            this[PromptOutbox] = PromptOutbox()
            this[LiNEBREAKClient] = this[LiNEBREAKClient].copy(
                pendingInputs = { _, _ -> emptyList() },
                familyPendingRequests = { _, _, _ -> LiNEBREAKPendingRequests(permissions = emptyList(), forms = emptyList()) },
                getSession = { _, _ -> session },
                transcript = { _, _, _ -> emptyList() },
                runningShells = { _, _ -> emptyList() },
            )
            configureDependencies()
        }
        store.exhaustive = exhaustive
        return store
    }
}
