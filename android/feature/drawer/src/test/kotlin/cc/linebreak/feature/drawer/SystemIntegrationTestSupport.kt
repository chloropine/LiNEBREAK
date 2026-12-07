package cc.linebreak.feature.drawer

import cc.linebreak.core.dependencies.DependencyValues
import cc.linebreak.core.sharing.SharedStore
import cc.linebreak.core.store.PresentationAction
import cc.linebreak.core.store.TestStore
import cc.linebreak.feature.composer.ComposerPersistence
import cc.linebreak.feature.session.SessionFeature
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation

internal class HomeTestContext(
    val shared: SharedStore = SharedStore.inMemory(),
    val composer: ComposerPersistence = ComposerPersistence.inMemory(),
) {
    private val pinned: DependencyValues.Builder.() -> Unit = {
        this[SharedStore] = shared
        this[ComposerPersistence] = composer
    }

    /** Runs [block] with these dependencies installed (builds state, writes settings). */
    fun <R> read(block: () -> R): R = DependencyValues.withValues(DependencyValues.testing().update(pinned), block)

    fun store(
        scope: CoroutineScope,
        initialState: () -> HomeFeature.State,
        dependencies: DependencyValues.Builder.() -> Unit = {},
    ): TestStore<HomeFeature.State, HomeFeature.Action> {
        val all: DependencyValues.Builder.() -> Unit = {
            pinned()
            dependencies()
        }
        val state = DependencyValues.withValues(DependencyValues.testing().update(all), initialState)
        return TestStore(state, HomeFeature(), scope, all)
    }
}

/** The open screen's action inside `.sessionDetail(.presented(x))`, if this is one. */
internal val HomeFeature.Action.detailAction: SessionFeature.Action?
    get() = ((this as? HomeFeature.Action.SessionDetail)?.action as? PresentationAction.Presented)?.action

/** A transcript read that never answers. */
internal val hangingTranscript: suspend (LiNEBREAKServer, String, Int) -> List<LiNEBREAKTranscriptItem> = { _, _, _ -> awaitCancellation() }
