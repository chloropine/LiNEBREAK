package cc.linebreak.app

import cc.linebreak.core.sharing.shared
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.Reducer
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.feature.drawer.HomeFeature
import cc.linebreak.feature.settings.SettingsFeature
import cc.linebreak.feature.settings.whatsnew.WhatsNewEntry
import cc.linebreak.feature.settings.whatsnew.WhatsNewFeature
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKHomeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** What's New is Settings' page on Android, so `isSettingsShown` is `settings != null`. */
class WhatsNewTryItTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = LiNEBREAKServer(url = "http://localhost:9", username = "", password = "")
    private val shared = AppTestShared()
    private val note = WhatsNewEntry.smaller("example", "2026-12-05", "Example", "sparkles", "Example change.")

    /** What's New pushed over the drawer. */
    private fun home(): HomeFeature.State {
        val page = SettingsFeature.State.whatsNew(server)
        return HomeFeature.State(server, LiNEBREAKHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()))
            .copy(settings = page.copy(whatsNew = page.whatsNew.copy(entries = listOf(note), isPresented = true)))
    }

    /** A Home replacement (a server switched from the server page) keeps the page when the push stays up, and otherwise marks what was read seen. */
    @Test
    fun whatsNewSurvivesAHomeReplacement() = shared.run {
        val seenIDs = shared(WhatsNewFeature.seenIDsKey)
        seenIDs.set(emptySet())
        val other = LiNEBREAKServer(url = "http://localhost:10", username = "", password = "")
        fun replacing(keepsSettings: Boolean): AppFeature.State {
            val start = home()
            val settings = start.settings!!
            val state = AppFeature.State.initial().copy(
                home = start.copy(settings = settings.copy(whatsNew = settings.whatsNew.copy(wasViewed = true))),
            )
            val reducer = WhatsNewAcrossHomes(Reducer { s, _ ->
                val replaced = HomeFeature.State(other, LiNEBREAKHomeSnapshot(projects = emptyList(), sessions = emptyList(), activeSessionIDs = emptySet()))
                Reduced(s.copy(home = replaced.copy(settings = if (keepsSettings) SettingsFeature.State(server = other) else null)))
            })
            return reducer.reduce(state, AppFeature.Action.Task).state
        }

        val kept = replacing(keepsSettings = true)
        assertEquals(true, kept.home?.settings?.whatsNew?.isPresented)
        assertEquals(true, kept.home?.settings?.whatsNew?.wasViewed)
        assertTrue("Still being read", seenIDs.value.isEmpty())

        val left = replacing(keepsSettings = false)
        assertNull(left.home?.settings?.whatsNew)
        assertEquals("Read, then taken away: seen", setOf(note.id), seenIDs.value)
    }
}
