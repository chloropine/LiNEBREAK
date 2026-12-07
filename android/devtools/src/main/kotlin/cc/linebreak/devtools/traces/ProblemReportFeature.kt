package cc.linebreak.devtools.traces

import cc.linebreak.core.dependencies.DateClient
import cc.linebreak.core.dependencies.PasteboardClient
import cc.linebreak.core.dependencies.UuidClient
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.diagnostics.DiagnosticsRecorder
import cc.linebreak.core.diagnostics.ProblemReportBuilder
import cc.linebreak.core.diagnostics.ProblemReportBundle
import cc.linebreak.core.diagnostics.ProblemReportContext
import cc.linebreak.core.store.Effect
import cc.linebreak.core.store.Reduced
import cc.linebreak.core.store.Reducer
import cc.linebreak.core.store.cancellable
import cc.linebreak.core.tuning.InternalBuild
import cc.linebreak.devtools.DevToolsClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

class ProblemReportFeature : Reducer<ProblemReportFeature.State, ProblemReportFeature.Action> {
    data class State(
        val crashedLastRun: Boolean = false,
        val report: Report? = null,
    ) {
        data class Report(
            val id: UUID,
            val context: ProblemReportContext,
            val note: String = "",
            val includesScreenshot: Boolean = false,
            val bundle: ProblemReportBundle? = null,
            val busy: Boolean = false,
            val message: String? = null,
        )

        companion object {
            val summaryLine: String
                get() = "App logs from the last ${DiagnosticsRecorder.retentionMinutes} minutes, this session’s ID, app version and device model"
        }
    }

    sealed interface Action {
        data object Task : Action
        data class ReportProblemTapped(val context: ProblemReportContext) : Action
        data class NoteChanged(val note: String) : Action
        data class IncludeScreenshotChanged(val isOn: Boolean) : Action
        data object PreviewTapped : Action
        data object EditTapped : Action
        data object CopyTapped : Action
        data object ShareTapped : Action
        data object Dismissed : Action
        data class Prepared(val id: UUID, val bundle: ProblemReportBundle) : Action
        data class WorkFinished(val id: UUID, val message: String? = null) : Action
    }

    private enum class CancelID { Work }

    override fun reduce(state: State, action: Action): Reduced<State, Action> {
        val report = state.report
        return when (action) {
            Action.Task -> {
                if (reportsCrashes && dependency(DiagnosticsRecorder).takeUnexpectedEnd()) {
                    Reduced(state.copy(crashedLastRun = true))
                } else {
                    Reduced(state)
                }
            }

            is Action.ReportProblemTapped -> Reduced(
                state.copy(report = State.Report(dependency(UuidClient).next(), action.context)),
                Effect.cancel(CancelID.Work),
            )

            is Action.NoteChanged -> update(state) { copy(note = action.note) }
            is Action.IncludeScreenshotChanged -> update(state) { copy(includesScreenshot = action.isOn) }
            Action.EditTapped -> update(state) { copy(bundle = null, message = null) }
            Action.PreviewTapped -> {
                if (report == null || report.busy || report.bundle != null) Reduced(state)
                else prepare(state, report)
            }

            Action.CopyTapped, Action.ShareTapped -> {
                val bundle = report?.bundle
                if (report == null || report.busy || bundle == null) Reduced(state)
                else export(state, report, bundle, copy = action == Action.CopyTapped)
            }

            is Action.Prepared -> {
                if (report == null || report.id != action.id) Reduced(state)
                else Reduced(state.copy(report = report.copy(bundle = action.bundle, busy = false)))
            }

            is Action.WorkFinished -> {
                if (report == null || report.id != action.id) Reduced(state)
                else Reduced(state.copy(report = report.copy(busy = false, message = action.message)))
            }

            Action.Dismissed -> Reduced(state.copy(report = null), Effect.cancel(CancelID.Work))
        }
    }

    private fun update(state: State, change: State.Report.() -> State.Report): Reduced<State, Action> {
        val report = state.report
        return Reduced(if (report == null || report.busy) state else state.copy(report = report.change()))
    }

    private fun prepare(state: State, report: State.Report): Reduced<State, Action> {
        val recorder = dependency(DiagnosticsRecorder)
        val client = dependency(DevToolsClient)
        val capture = dependency(ProblemReportCapture)
        val now = dependency(DateClient).now()
        return Reduced(
            state.copy(report = report.copy(busy = true, message = null)),
            Effect.run<Action>(onError = { _, send -> send(Action.WorkFinished(report.id, "Couldn’t prepare report")) }) { send ->
                val screenshot = if (report.includesScreenshot) capture.screenshot() else null
                val bundle = withContext(Dispatchers.Default) {
                    ProblemReportBuilder.make(
                        id = report.id,
                        note = report.note,
                        crashedLastRun = state.crashedLastRun,
                        context = report.context,
                        device = client.device(),
                        now = now,
                        events = recorder.snapshot(),
                        appLog = client.appLog(),
                        previousRun = recorder.previousRunEvents(),
                        screenshot = screenshot,
                    )
                }
                send(Action.Prepared(report.id, bundle))
            }.cancellable(CancelID.Work, cancelInFlight = true),
        )
    }

    private fun export(state: State, report: State.Report, bundle: ProblemReportBundle, copy: Boolean): Reduced<State, Action> {
        val pasteboard = dependency(PasteboardClient)
        val client = dependency(DevToolsClient)
        return Reduced(
            state.copy(report = report.copy(busy = true, message = null)),
            Effect.run<Action>(onError = { _, send -> send(Action.WorkFinished(report.id, "Couldn’t export report")) }) { send ->
                if (copy) {
                    val text = withContext(Dispatchers.Default) { ProblemReportBuilder.attachment(bundle) }
                    pasteboard.setString(text)
                } else {
                    client.shareFile(client.writeBundle(bundle), "application/zip")
                }
                send(Action.WorkFinished(report.id, if (copy) "Copied" else null))
            }.cancellable(CancelID.Work, cancelInFlight = true),
        )
    }

    companion object {
        @Volatile var labCrashReport: Boolean = false
        val reportsCrashes: Boolean get() = !InternalBuild.isDebug || labCrashReport
    }
}
