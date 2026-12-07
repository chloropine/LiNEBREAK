package cc.linebreak.feature.settings

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import cc.linebreak.devtools.DevTools
import cc.linebreak.devtools.DevToolsView
import cc.linebreak.devtools.playgrounds.MotionPlaygroundView

/**
 * Settings › Developer: `:devtools`' Developer screen (Developer Mode, Record Diagnostics, Demo
 * Troubleshooting, Tuning, Android's tools), with Settings' Playgrounds under Tuning.
 * Its sub-pages go back inside it; its main page's back pops Settings' stack.
 */
@Composable
fun DeveloperSettingsView(store: SettingsStore) {
    DevToolsView(
        DevTools.developerStore,
        Modifier.fillMaxSize(),
        onClose = { store.send(SettingsFeature.Action.BackTapped) },
        onOpenPlaygrounds = { store.send(SettingsFeature.Action.PagePushed(SettingsPage.Playgrounds)) },
    )
}

@Composable
fun PlaygroundsSettingsView(store: SettingsStore) {
    SettingsPageScaffold(title = "Playgrounds", store = store) {
        settingsSection(key = "playgrounds", footer = footerText("Try visual changes with built-in examples and no server.")) {
            SettingsRow("Motion", "sparkles", SettingsTint.Indigo, showsChevron = false) {
                store.send(SettingsFeature.Action.PagePushed(SettingsPage.MotionPlayground))
            }
        }
    }
}

/** Settings › Playgrounds › Motion. */
@Composable
fun MotionPlaygroundSettingsView(store: SettingsStore) {
    SettingsPageScaffold(title = "Motion", store = store) {
        item(key = "motion-playground") { MotionPlaygroundView() }
    }
}
