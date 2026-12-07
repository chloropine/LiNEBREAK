package cc.linebreak.feature.settings

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import cc.linebreak.core.downloads.DownloadLocation
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.observe
import cc.linebreak.core.R as CoreR

@Composable
internal fun GeneralSettingsView(store: SettingsStore) {
    val location by store.observe { it.downloadLocation }
    val updating by store.observe { it.downloadLocationUpdating }
    val failed by store.observe { it.downloadLocationError }
    val hasServer by store.observe { it.server != null }
    val hideModels by remember { shared(SharedKeys.hideUnusedModels).flow }.collectAsState()
    val sound by remember { shared(SharedKeys.soundEffects).flow }.collectAsState()
    val browser by remember { shared(SharedKeys.inAppBrowser).flow }.collectAsState()

    fun send(action: HomeSettingsFeature.Action) = store.send(SettingsFeature.Action.Settings(action))

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) store.send(SettingsFeature.Action.DownloadFolderPicked(uri))
    }
    LifecycleResumeEffect(store) {
        store.send(SettingsFeature.Action.RefreshDownloadLocation)
        onPauseOrDispose {}
    }

    val folder = (location as? DownloadLocation.Folder)?.name ?: stringResource(R.string.settings_download_default)
    val feedback = when {
        failed -> stringResource(R.string.settings_download_folder_failed)
        location == DownloadLocation.Unavailable -> stringResource(R.string.settings_download_folder_unavailable)
        else -> null
    }

    val downloadTitle = stringResource(R.string.settings_download_location)
    val returnFocus = rememberSettingsReturnFocus(store, SettingsPage.General)

    SettingsPageScaffold(title = stringResource(R.string.settings_general_title), store = store) {
        settingsSection(
            key = "downloads",
            header = downloadTitle,
            footer = feedback?.let(::footerText),
        ) {
            SettingsRow(
                title = folder,
                symbol = "folder",
                tint = SettingsTint.Gray,
            )
            SettingsDivider(inset = true)
            SettingsButtonRow(
                title = stringResource(R.string.settings_download_choose_folder),
                enabled = !updating,
                onClick = {
                    try {
                        picker.launch(null)
                    } catch (_: ActivityNotFoundException) {
                        store.send(SettingsFeature.Action.DownloadFolderPickerFailed)
                    } catch (_: SecurityException) {
                        store.send(SettingsFeature.Action.DownloadFolderPickerFailed)
                    }
                },
            )
            if (location != DownloadLocation.Default) {
                SettingsDivider(inset = true)
                SettingsButtonRow(
                    title = stringResource(R.string.settings_download_reset),
                    enabled = !updating,
                    onClick = { store.send(SettingsFeature.Action.ResetDownloadLocation) },
                )
            }
        }
        settingsSection(key = "models") {
            SettingsToggleRow(
                title = stringResource(CoreR.string.core_hide_unused_models),
                checked = hideModels,
                symbol = "eye.slash",
                tint = SettingsTint.Blue,
                onCheckedChange = { send(HomeSettingsFeature.Action.HideUnusedModelsChanged(it)) },
            )
            if (hideModels && hasServer) {
                SettingsDivider(inset = true)
                SettingsRow(
                    title = stringResource(R.string.settings_models_title),
                    symbol = "cpu",
                    tint = SettingsTint.Teal,
                    modifier = returnFocus.on(SettingsPage.Models),
                    onClick = {
                        returnFocus.opened(SettingsPage.Models)
                        store.send(SettingsFeature.Action.PagePushed(SettingsPage.Models))
                    },
                )
            }
        }
        settingsSection(key = "sound") {
            SettingsToggleRow(
                title = stringResource(CoreR.string.core_sound_effects),
                checked = sound,
                symbol = "speaker.wave.2.fill",
                tint = SettingsTint.Purple,
                onCheckedChange = { send(HomeSettingsFeature.Action.SoundEffectsChanged(it)) },
            )
            if (sound) {
                SettingsDivider(inset = true)
                SoundEffectsSettingsRows(::send)
            }
        }
        settingsSection(key = "browser") {
            SettingsToggleRow(
                title = stringResource(CoreR.string.core_in_app_browser),
                checked = browser,
                symbol = "safari",
                tint = SettingsTint.Orange,
                onCheckedChange = { send(HomeSettingsFeature.Action.InAppBrowserChanged(it)) },
            )
        }
    }
}
