package cc.linebreak.devtools.traces

import cc.linebreak.core.diagnostics.ProblemReportBuilder
import cc.linebreak.core.diagnostics.ProblemReportBundle
import cc.linebreak.core.store.StoreOf
import cc.linebreak.core.store.observe
import cc.linebreak.core.ui.LiNEBREAKFonts
import cc.linebreak.core.ui.LiNEBREAKPrimaryButton
import cc.linebreak.core.ui.LiNEBREAKShape
import cc.linebreak.core.ui.LiNEBREAKSurfaces
import cc.linebreak.core.ui.LiNEBREAKSwitchDefaults
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.devtools.traces.ProblemReportFeature.Action
import cc.linebreak.devtools.traces.ProblemReportFeature.State
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp

@Composable
fun ProblemReportHost(store: StoreOf<State, Action>) {
    LaunchedEffect(store) { store.send(Action.Task) }
    val report by store.observe { it.report }
    report?.let { ProblemReportSheet(it, store::send) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProblemReportSheet(report: State.Report, send: (Action) -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = { send(Action.Dismissed) },
        sheetState = sheetState,
        containerColor = LiNEBREAKTheme.colors.groupedCanvas,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.testTag("problem-report-sheet"),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp)
                .padding(top = 8.dp, bottom = 24.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Report a Problem",
                    style = LiNEBREAKTextStyles.title3.copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                TextButton(onClick = { send(Action.Dismissed) }, modifier = Modifier.testTag("problem-report-cancel")) {
                    Text("Close", style = LiNEBREAKTextStyles.body)
                }
            }

            val bundle = report.bundle
            if (bundle == null) {
                NoteField(report.note, !report.busy) { send(Action.NoteChanged(it)) }
                ScreenshotToggle(report.includesScreenshot, !report.busy) { send(Action.IncludeScreenshotChanged(it)) }
                Text(State.summaryLine, style = LiNEBREAKTextStyles.footnote, color = LiNEBREAKTheme.colors.secondaryText)
                LiNEBREAKPrimaryButton(
                    text = "Preview Report",
                    enabled = !report.busy,
                    onClick = { send(Action.PreviewTapped) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                val summary = remember(bundle) {
                    ProblemReportBuilder.summary(bundle.report, hasScreenshot = ProblemReportBundle.File.SCREENSHOT in bundle.files)
                }
                SelectionContainer {
                    Text(summary, style = LiNEBREAKTextStyles.footnote)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { send(Action.EditTapped) }, enabled = !report.busy) { Text("Edit") }
                    TextButton(onClick = { send(Action.CopyTapped) }, enabled = !report.busy) { Text("Copy") }
                    TextButton(onClick = { send(Action.ShareTapped) }, enabled = !report.busy) { Text("Share") }
                }
            }
            if (report.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            report.message?.let { message ->
                Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = LiNEBREAKTextStyles.footnote)
            }
        }
    }
}

@Composable
private fun NoteField(note: String, enabled: Boolean, onChange: (String) -> Unit) {
    TextField(
        value = note,
        onValueChange = onChange,
        enabled = enabled,
        placeholder = { Text("Note (optional)") },
        minLines = 3,
        maxLines = 6,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        shape = LiNEBREAKShape.panel,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
        modifier = Modifier.fillMaxWidth().testTag("problem-report-note"),
    )
}

@Composable
private fun ScreenshotToggle(isOn: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Surface(
        shape = LiNEBREAKShape.panel,
        color = LiNEBREAKSurfaces.color,
        border = LiNEBREAKSurfaces.border,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .toggleable(value = isOn, enabled = enabled, role = Role.Switch, onValueChange = onChange)
                .semantics { stateDescription = if (isOn) "On" else "Off" }
                .padding(horizontal = 14.dp)
                .testTag("problem-report-include-screenshot"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Include Screenshot", style = LiNEBREAKTextStyles.body, modifier = Modifier.weight(1f))
            Switch(checked = isOn, onCheckedChange = null, enabled = enabled, colors = LiNEBREAKSwitchDefaults.colors())
        }
    }
}
