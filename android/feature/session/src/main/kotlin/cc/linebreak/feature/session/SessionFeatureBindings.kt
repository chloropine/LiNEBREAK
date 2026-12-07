package cc.linebreak.feature.session

import cc.linebreak.feature.composer.DraftState
import cc.linebreak.feature.composer.ComposerQuote
import cc.linebreak.feature.composer.ComposerCommandOutcome
import cc.linebreak.feature.composer.ComposerAutocompleteOutcome
import cc.linebreak.feature.composer.ComposerAutocompleteEnvironment
import cc.linebreak.feature.composer.ComposerAutocompleteHost
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.PresentationAction
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.Reducer
import cc.linebreak.core.store.cancellable
import cc.linebreak.feature.session.SessionFeature.Action
import cc.linebreak.feature.session.SessionFeature.State
import cc.linebreak.feature.composer.ComposerAutocompleteAction
import cc.linebreak.feature.composer.ComposerAutocompleteReducer
import cc.linebreak.feature.composer.DictationFeature
import cc.linebreak.feature.transcript.markdown.MarkdownQuote
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.model.LiNEBREAKProject
import kotlin.time.Duration.Companion.seconds

// Composer bindings and the Project sheet's folders.

/**
 * The view's two-way bindings, as explicit setter actions. [bindingReducer] writes the field first,
 * then the core chain reacts.
 */
sealed interface BindingAction {
    /** `$store.draft`: the composer's text. Written through [withDraft]. */
    data class Draft(val value: String) : BindingAction
    /** `$store.activePicker`: a sheet presented or dismissed. */
    data class ActivePicker(val value: State.ActivePicker?) : BindingAction
    /** `$store.modelFilter`: the model picker's search. */
    data class ModelFilter(val value: String) : BindingAction
    /** `$store.projectFilter`: the Project sheet's search. */
    data class ProjectFilter(val value: String) : BindingAction
}

/** Applies a binding's value before the rest of the body sees the action. */
internal val bindingReducer: Reducer<State, Action> = Reducer { state, action ->
    val binding = (action as? Action.Binding)?.action ?: return@Reducer Reduced(state)
    Reduced(
        when (binding) {
            is BindingAction.Draft -> state.withDraft(binding.value)
            is BindingAction.ActivePicker -> state.copy(activePicker = binding.value)
            is BindingAction.ModelFilter -> state.copy(modelFilter = binding.value)
            is BindingAction.ProjectFilter -> state.copy(projectFilter = binding.value)
        },
    )
}

/** Composer bindings and the Project sheet's folders. Null: the action passes on. */
internal fun SessionFeature.reduceComposerBindings(state: State, action: Action): Reduced<State, Action>? = when (action) {
    is Action.CopyTextTapped -> {
        if (action.text.isEmpty()) {
            Reduced(state)
        } else {
            haptics.play(Haptic.tap)
            val pasteboard = pasteboard
            val text = action.text
            Reduced(state, Effect.run { pasteboard.setString(text) })
        }
    }

    is Action.QuoteTextTapped -> {
        // A request's answer is plain text, so it takes the quote as Markdown.
        if (state.isAnsweringRequest) {
            val quoted = MarkdownQuote.blockquote(action.text)
            if (quoted == null) {
                Reduced(state)
            } else {
                val base = if (state.hasLiveDictation) state.composerWithoutDictation.text else state.draft
                var next = state.setTyped(MarkdownQuote.append(quoted, base)).applyBarEdit()
                next = next.copy(composerFocusRequest = next.composerFocusRequest + 1)
                haptics.play(Haptic.tap)
                Reduced(next)
            }
        } else {
            val cleaned = ComposerQuote.cleaned(action.text)
            if (cleaned == null) {
                Reduced(state)
            } else {
                val quote = ComposerQuote(id = uuid.next().toString(), text = cleaned)
                var next = state.withPendingQuotes(state.pendingQuotes + quote).withUndoSnapshot(null)
                next = next.copy(composerFocusRequest = next.composerFocusRequest + 1)
                haptics.play(Haptic.tap)
                Reduced(next)
            }
        }
    }

    is Action.ModelApplied -> Reduced(state.modelApplied(action.model, action.sessionID))

    is Action.Binding -> when (action.action) {
        is BindingAction.Draft -> draftEdited(state)
        else -> Reduced(state)
    }

    is Action.Autocomplete -> {
        val edit = action.action
        if (edit is ComposerAutocompleteAction.TextEdited) {
            // The binding's edit and the caret it left, in one pass.
            val edited = draftEdited(if (state.draft != edit.text) state.withDraft(edit.text) else state)
            val caret = edit.caret
            if (caret is ComposerAutocompleteAction.CaretUpdate.Moved) {
                val moved = reduceAutocomplete(ComposerAutocompleteAction.CaretChanged(caret.offset), edited.state)
                Reduced(moved.state, Effect.merge(edited.effect, moved.effect))
            } else {
                edited
            }
        } else {
            reduceAutocomplete(edit, state)
        }
    }

    // Folders are browsed only while the Project sheet is open. Cleared once it has gone, so its
    // stack never changes while it slides away.
    Action.ProjectPickerDismissed ->
        Reduced(if (state.activePicker != State.ActivePicker.project) state.copy(folderBrowser = null) else state)

    is Action.FolderBrowser -> {
        val delegate = ((action.action as? PresentationAction.Presented)?.action as? FolderBrowserFeature.Action.Delegate)?.delegate
        when (delegate) {
            is FolderBrowserFeature.Delegate.Selected ->
                Reduced(state, Effect.send(Action.ProjectPicked(LiNEBREAKProject.folder(delegate.directory, state.projects))))
            is FolderBrowserFeature.Delegate.Created -> if (delegate.scopeKey != state.server.scopeKey) {
                Reduced(state)
            } else {
                val project = delegate.project
                val projects = state.projects.filterNot { it.id == project.id || it.directory == project.directory } + project
                Reduced(state.copy(projects = projects), Effect.concatenate(
                    Effect.send(Action.ProjectPicked(project)),
                    Effect.send(Action.Delegate(SessionFeature.Delegate.ProjectCreated(delegate.scopeKey, project))),
                ))
            }
            null -> Reduced(state)
        }
    }

    Action.ComposerSwipedUp -> {
        if (state.hasLiveDictation || state.dictationHold != null) {
            Reduced(state)
        } else {
            haptics.play(Haptic.tap)
            Reduced(state.copy(composerFocusRequest = state.composerFocusRequest + 1))
        }
    }

    // Everything else goes on down the chain.
    else -> null
}

// region Composer autocomplete

/** The slice of the session's state the autocomplete reducer reads. */
internal val State.autocompleteHost: ComposerAutocompleteHost
    get() = ComposerAutocompleteHost(
        draft = draft,
        server = server,
        effectiveDirectory = effectiveDirectory,
        isAnsweringRequest = isAnsweringRequest,
        sessionID = session?.id,
        projects = projects,
    )

/** The clients, cancel IDs and session actions every autocomplete reducer call takes. */
internal fun SessionFeature.autocompleteEnvironment(): ComposerAutocompleteEnvironment<Action> = ComposerAutocompleteEnvironment(
    client = linebreakClient,
    clock = clock,
    uuid = uuid,
    haptics = haptics,
    cancelCatalogID = SessionFeature.CancelID.AutocompleteCatalog,
    cancelCommandsID = SessionFeature.CancelID.AutocompleteCommands,
    cancelFilesID = SessionFeature.CancelID.AutocompleteFiles,
    cancelSessionsID = SessionFeature.CancelID.AutocompleteSessions,
    cancelAutoRunID = SessionFeature.CancelID.AutocompleteAutoRun,
    cancelCommandWaitID = SessionFeature.CancelID.AutocompleteCommandWait,
    embed = Action::Autocomplete,
    sendTapped = { Action.SendTapped },
    refreshRequestedOpen = { Action.RefreshRequested(RefreshReason.Open) },
    replyCompleted = { Action.ReplyCompleted(it) },
)

/**
 * Applies one autocomplete reduce to the session: its state, the draft it edited, and the
 * session-field half of `commandFinished`.
 */
internal fun applyAutocomplete(state: State, outcome: ComposerAutocompleteOutcome<Action>): Reduced<State, Action> {
    var next = state.copy(autocomplete = outcome.autocomplete)
    if (outcome.draft != next.draft) next = next.withDraft(outcome.draft)
    when (val command = outcome.command) {
        ComposerCommandOutcome.Succeeded -> if (next.session != null) next = next.copy(pendingModel = null)
        is ComposerCommandOutcome.Failed -> {
            next = next.copy(isAwaitingReply = false)
            (command.failure.draft as? DraftState)?.let { next = next.keepAsDraft(it) }
            next = next.withDictationError(command.failure.error.message)
        }
        null -> Unit
    }
    return Reduced(next, outcome.effect)
}

// endregion

/**
 * The draft changed in the field. A keyboard edit mid-dictation wins: stop transcribing rather than
 * letting the next volatile result clobber what the user typed. Return's newline alone is a send,
 * not a new answer.
 */
private fun SessionFeature.draftEdited(state: State): Reduced<State, Action> {
    var next = state
    if (!next.isOnlyReturn(next.draft)) next = next.applyBarEdit()
    next = next.clearEditedUndoDraft()
    val stop = stopDictation(next)
    val autocomplete = applyAutocomplete(
        stop.state,
        ComposerAutocompleteReducer.draftChanged(stop.state.autocomplete, stop.state.autocompleteHost, autocompleteEnvironment()),
    )
    return Reduced(autocomplete.state, Effect.merge(stop.effect, autocomplete.effect))
}

private fun SessionFeature.reduceAutocomplete(action: ComposerAutocompleteAction, state: State): Reduced<State, Action> =
    applyAutocomplete(state, ComposerAutocompleteReducer.reduce(action, state.autocomplete, state.autocompleteHost, autocompleteEnvironment()))
