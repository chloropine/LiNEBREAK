package cc.linebreak.feature.settings

import android.net.Uri
import cc.linebreak.core.downloads.DownloadLocation
import cc.linebreak.core.downloads.Downloads
import cc.linebreak.core.sharing.SharedKeys
import cc.linebreak.core.sharing.SharedStore
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GeneralSettingsTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun generalTogglesUsePersistedPreferencesAndNavigateBack() = runTest {
        val preferences = SettingsTestShared()
        val store = TestStore(SettingsFeature.State(), SettingsFeature(), this) {
            this[SharedStore] = preferences.store
        }
        store.send(SettingsFeature.Action.PagePushed(SettingsPage.General)) { it.copy(path = listOf(SettingsPage.General)) }
        assertTrue(preferences.get(SharedKeys.inAppBrowser))
        store.send(SettingsFeature.Action.Settings(HomeSettingsFeature.Action.InAppBrowserChanged(false)))
        assertFalse(preferences.get(SharedKeys.inAppBrowser))
        assertTrue(preferences.store.contains(SharedKeys.inAppBrowser))

        store.send(SettingsFeature.Action.Settings(HomeSettingsFeature.Action.HideUnusedModelsChanged(true)))
        store.send(SettingsFeature.Action.Settings(HomeSettingsFeature.Action.SoundEffectsChanged(true)))
        store.send(SettingsFeature.Action.Settings(HomeSettingsFeature.Action.InAppBrowserChanged(true)))
        assertTrue(preferences.get(SharedKeys.hideUnusedModels))
        assertTrue(preferences.get(SharedKeys.soundEffects))
        assertTrue(preferences.get(SharedKeys.inAppBrowser))
        store.send(SettingsFeature.Action.BackTapped) { it.copy(path = emptyList()) }
        store.finish()
    }

    @Test
    fun generalDisplaysSelectedFolderAndResetsIt() = runTest {
        val tree = Uri.parse("content://linebreak.test.documents/tree/selected")
        val folder = DownloadLocation.Folder("Project files")
        val store = TestStore(SettingsFeature.State(path = listOf(SettingsPage.General)), SettingsFeature(), this) {
            this[Downloads] = Downloads(select = {
                assertEquals(tree, it)
                folder
            })
        }
        store.send(SettingsFeature.Action.DownloadFolderPicked(tree)) { it.copy(downloadLocationUpdating = true) }
        store.receive(SettingsFeature.Action.DownloadLocationLoaded(folder)) {
            it.copy(downloadLocation = folder, downloadLocationUpdating = false)
        }
        store.send(SettingsFeature.Action.ResetDownloadLocation) { it.copy(downloadLocationUpdating = true) }
        store.receive(SettingsFeature.Action.DownloadLocationLoaded(DownloadLocation.Default)) {
            it.copy(downloadLocation = DownloadLocation.Default, downloadLocationUpdating = false)
        }
        store.finish()
    }
}
