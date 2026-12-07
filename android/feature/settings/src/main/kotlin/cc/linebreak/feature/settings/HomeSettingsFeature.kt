package cc.linebreak.feature.settings

import cc.linebreak.core.dependencies.Dependency
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.core.sharing.SharedKey
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.TranscriptVerbosity
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.sound.SoundEffect
import cc.linebreak.core.sound.SoundEffectsClient
import cc.linebreak.core.sound.soundEffectsSend
import cc.linebreak.core.sound.soundEffectsVolume
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.Reducer
import cc.linebreak.core.ui.AppTheme
import cc.linebreak.core.ui.AppearanceColorScheme
import cc.linebreak.core.ui.ThemeSharedKeys
import cc.linebreak.server.LiNEBREAKServer
import java.util.Locale

/**
 * Moved down to `:feature:settings`: preferences and their platform effects. Every write goes
 * through [setShared], which skips unchanged values.
 *
 * Developer Mode and Demo Call Audio are written by `:devtools`' `DevToolsFeature` instead.
 */
class HomeSettingsFeature : Reducer<HomeSettingsFeature.State, HomeSettingsFeature.Action> {
    /** Home's current server, the sidebar flag is a shared key. */
    data class State(val server: LiNEBREAKServer? = null)

    sealed interface Action {
        data object SidebarToggled : Action
        data class HideUnusedModelsChanged(val on: Boolean) : Action
        data class SoundEffectsChanged(val on: Boolean) : Action
        data class InAppBrowserChanged(val on: Boolean) : Action
        data class SoundEffectsVolumeChanged(val volume: Double) : Action
        /** Settings › General › Sound Effects › Send Sound. */
        data class SoundEffectsSendChanged(val on: Boolean) : Action
        data class AppThemeChanged(val theme: AppTheme) : Action
        data class AppearanceColorSchemeChanged(val scheme: AppearanceColorScheme) : Action
        /** Settings › Language: null follows the system. */
        data class AppLanguageChanged(val locale: Locale?) : Action
        data class ReturnKeySendsChanged(val on: Boolean) : Action
        data class ShowThinkingChanged(val on: Boolean) : Action
        data class TranscriptVerbosityChanged(val verbosity: TranscriptVerbosity) : Action
        data class AgentSelectionChanged(val on: Boolean) : Action
        data class DictationChanged(val on: Boolean) : Action
        /** Agent Selection: the agent new sessions start with ("" is the server's). */
        data class DefaultAgentChanged(val id: String) : Action
    }

    private val haptics by Dependency(HapticsClient)
    private val appLanguage by Dependency(AppLanguageClient)
    private val soundEffects by Dependency(SoundEffectsClient)

    private fun <T> setShared(key: SharedKey<T>, next: T): Boolean {
        val current = shared(key)
        if (current.value == next) return false
        current.set(next)
        return true
    }

    override fun reduce(state: State, action: Action): Reduced<State, Action> {
        when (action) {
            Action.SidebarToggled -> shared(SharedKeys.sidebarShown).update { !it }
            is Action.HideUnusedModelsChanged -> setShared(SharedKeys.hideUnusedModels, action.on)
            is Action.SoundEffectsChanged -> {
                if (setShared(SharedKeys.soundEffects, action.on) && action.on) soundEffects.prepare()
            }
            is Action.InAppBrowserChanged -> setShared(SharedKeys.inAppBrowser, action.on)
            is Action.SoundEffectsVolumeChanged ->
                // Each new level plays a sample at it.
                if (setShared(SharedKeys.soundEffectsVolume, action.volume.coerceIn(0.0, 1.0))) {
                    soundEffects.play(SoundEffect.replyDone)
                }
            is Action.SoundEffectsSendChanged -> setShared(SharedKeys.soundEffectsSend, action.on)
            is Action.AppThemeChanged ->
                // The theme cross-fades in place: LiNEBREAKAppTheme observes the key.
                if (setShared(ThemeSharedKeys.appTheme, action.theme)) haptics.play(Haptic.selection)
            is Action.AppearanceColorSchemeChanged ->
                if (setShared(ThemeSharedKeys.appearanceColorScheme, action.scheme)) haptics.play(Haptic.selection)
            is Action.AppLanguageChanged -> {
                val client = appLanguage
                if (client.current() == action.locale) return Reduced(state)
                haptics.play(Haptic.selection)
                return Reduced(state, Effect.run { client.set(action.locale) })
            }
            is Action.ReturnKeySendsChanged -> setShared(SharedKeys.returnKeySends, action.on)
            is Action.ShowThinkingChanged -> setShared(SharedKeys.showThinking, action.on)
            is Action.TranscriptVerbosityChanged -> setShared(SharedKeys.transcriptVerbosity, action.verbosity)
            is Action.AgentSelectionChanged -> setShared(SharedKeys.agentSelection, action.on)
            is Action.DictationChanged -> setShared(SharedKeys.dictation, action.on)
            is Action.DefaultAgentChanged -> setShared(SharedKeys.defaultAgentID, action.id)

        }
        return Reduced(state, Effect.none())
    }
}
