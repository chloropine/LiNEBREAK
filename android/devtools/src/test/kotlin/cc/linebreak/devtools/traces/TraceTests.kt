package cc.linebreak.devtools.traces

import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.PasteboardClient
import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.diagnostics.DiagnosticsEvent
import cc.linebreak.core.diagnostics.ProblemReportBundle
import cc.linebreak.core.diagnostics.ProblemReportContext
import cc.linebreak.core.log.AppLog
import cc.linebreak.core.store.TestStore
import cc.linebreak.core.testing.TestIsolationRule
import cc.linebreak.devtools.DevToolsClient
import cc.linebreak.devtools.DevToolsFeature
import cc.linebreak.devtools.Troubleshooting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.UUID

private fun event(
    name: String,
    at: Double = 0.0,
    wall: Instant = Instant.ofEpochSecond(1_000),
    kind: DiagnosticsEvent.Kind = DiagnosticsEvent.Kind.Mark,
): DiagnosticsEvent = DiagnosticsEvent(id = UUID.randomUUID(), kind = kind, monotonicSeconds = at, wallDate = wall, name = name)

class ProblemReportTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun preparesCopiesAndSharesTheReportLocally() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        val context = ProblemReportContext(serverID = "mobile|https://private.example", screen = "Session")
        val note = "Menu closes unexpectedly"
        val screenshot = byteArrayOf(1, 2, 3)
        val written = Channel<ProblemReportBundle>(Channel.UNLIMITED)
        val clipboard = Channel<String>(Channel.UNLIMITED)
        val shared = Channel<Pair<File, String>>(Channel.UNLIMITED)
        val archive = File("diagnostics.zip")
        val store = TestStore(ProblemReportFeature.State(), ProblemReportFeature(), scope) {
            this[UuidClient] = UuidClient.incrementing()
            this[DateClient] = DateClient { Instant.EPOCH }
            this[ProblemReportCapture] = ProblemReportCapture { screenshot }
            this[PasteboardClient] = PasteboardClient(setURL = {}, setString = { clipboard.send(it) })
            this[DevToolsClient] = DevToolsClient(
                appLog = { listOf("Local diagnostic log") },
                writeBundle = { bundle -> written.send(bundle); archive },
                shareFile = { file, mime -> shared.send(file to mime) },
            )
        }
        store.exhaustive = false
        try {
            store.send(ProblemReportFeature.Action.ReportProblemTapped(context))
            store.send(ProblemReportFeature.Action.NoteChanged(note))
            store.send(ProblemReportFeature.Action.IncludeScreenshotChanged(true))
            store.send(ProblemReportFeature.Action.PreviewTapped)
            store.receive({ it is ProblemReportFeature.Action.Prepared })
            val bundle = requireNotNull(store.state.report?.bundle)
            assertEquals(note, bundle.report.note)
            assertArrayEquals(screenshot, bundle.files[ProblemReportBundle.File.SCREENSHOT])
            assertTrue(written.tryReceive().isFailure)
            assertTrue(clipboard.tryReceive().isFailure)

            store.send(ProblemReportFeature.Action.CopyTapped)
            val text = clipboard.receive()
            assertTrue(text.contains(note))
            assertTrue(text.contains("Local diagnostic log"))
            assertFalse(text.contains("private.example"))
            store.receive({ it is ProblemReportFeature.Action.WorkFinished })

            store.send(ProblemReportFeature.Action.ShareTapped)
            assertEquals(bundle, written.receive())
            assertEquals(archive to "application/zip", shared.receive())
            store.receive({ it is ProblemReportFeature.Action.WorkFinished })
            store.finish()
        } finally {
            scope.cancel()
        }
    }
}

class DiagnosticsPrivacyTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test
    fun appLogOmitsVoiceFilterAndKeepsDictationUnderAll() {
        assertFalse("voice" in DevToolsFeature.logCategories)
        val dictation = "2026-10-18T12:00:00Z info ${AppLog.audio.category}: dictation_service_started"
        val state = DevToolsFeature.State(logLines = listOf(dictation))
        assertEquals(listOf(dictation), DevToolsFeature.filteredLog(state))
    }

    /**
     * Application state is whether an activity is resumed; a secure first responder is a
     * `FLAG_SECURE` window.
     */
    @Test
    fun screenshotsOnlyInTheForegroundAndAwayFromCredentials() {
        assertTrue(WindowSnapshot.isAllowed(isActive = true, credentialSurfaces = 0, isSecureWindow = false))
        assertFalse(WindowSnapshot.isAllowed(isActive = false, credentialSurfaces = 0, isSecureWindow = false))
        assertFalse(WindowSnapshot.isAllowed(isActive = true, credentialSurfaces = 1, isSecureWindow = false))
        assertFalse(WindowSnapshot.isAllowed(isActive = true, credentialSurfaces = 0, isSecureWindow = true))
    }

    @Test
    fun diagnosticsIndexesMetricsByRequest() {
        val metrics = event("network_metrics", kind = DiagnosticsEvent.Kind.NetworkMetrics).copy(requestID = "r1")
        val end = event("request_end", kind = DiagnosticsEvent.Kind.RequestEnd).copy(requestID = "r1")
        assertEquals("network_metrics", Troubleshooting.metricsByRequest(listOf(end, metrics))["r1"]?.name)
    }
}
