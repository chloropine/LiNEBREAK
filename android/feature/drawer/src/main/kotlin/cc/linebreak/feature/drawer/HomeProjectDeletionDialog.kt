package cc.linebreak.feature.drawer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import cc.linebreak.core.R as CoreR
import cc.linebreak.core.store.StoreOf
import cc.linebreak.core.store.observe
import cc.linebreak.core.ui.LiNEBREAKAlertDialog
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeature.State

@Composable
internal fun HomeProjectDeletionDialog(store: StoreOf<State, Action>) {
    val request by store.observe { state -> state.projectDeletion?.takeIf { it.scopeKey == state.server.scopeKey } }
    val deletion = request ?: return
    val colors = LiNEBREAKTheme.colors
    val dismiss = { store.send(Action.Projects(ProjectAction.Cancelled)) }
    LiNEBREAKAlertDialog(
        title = { Text(stringResource(CoreR.string.common_delete_project)) },
        onDismissRequest = dismiss,
        properties = DialogProperties(dismissOnBackPress = !deletion.sending, dismissOnClickOutside = !deletion.sending),
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(deletion.project.name, style = LiNEBREAKTextStyles.headline, color = colors.text)
                    Text(deletion.project.directory, style = LiNEBREAKTextStyles.footnote, color = colors.secondaryText)
                }
                Text(stringResource(R.string.drawer_delete_project_description))
                Column {
                    DeleteProjectOption(
                        label = stringResource(R.string.drawer_delete_project_sessions),
                        description = stringResource(R.string.drawer_delete_project_sessions_description),
                        checked = deletion.deleteSessions,
                        enabled = !deletion.sending,
                        onToggle = { store.send(Action.Projects(ProjectAction.SessionsToggled(it))) },
                    )
                    if (deletion.project.deletableFolder) {
                        DeleteProjectOption(
                            label = stringResource(R.string.drawer_delete_project_folder),
                            checked = deletion.deleteFolder,
                            enabled = !deletion.sending,
                            onToggle = { store.send(Action.Projects(ProjectAction.FolderToggled(it))) },
                        )
                    }
                }
                deletion.error?.let { Text(it, color = colors.destructive) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !deletion.sending,
                onClick = { store.send(Action.Projects(ProjectAction.Confirmed)) },
            ) {
                Text(stringResource(CoreR.string.common_delete), color = if (deletion.sending) colors.secondaryText else colors.destructive)
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !deletion.sending) { Text(stringResource(CoreR.string.common_cancel)) }
        },
    )
}

@Composable
private fun DeleteProjectOption(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    description: String? = null,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onToggle)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, color = LiNEBREAKTheme.colors.text)
            if (description != null) {
                Text(description, style = LiNEBREAKTextStyles.footnote, color = LiNEBREAKTheme.colors.secondaryText)
            }
        }
    }
}
