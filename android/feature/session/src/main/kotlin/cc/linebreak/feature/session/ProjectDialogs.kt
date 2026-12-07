package cc.linebreak.feature.session

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import cc.linebreak.core.R as CoreR
import cc.linebreak.core.ui.LiNEBREAKAlertDialog
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKTextField
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol

@Composable
fun ProjectRowMenu(
    onClick: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    val label = stringResource(CoreR.string.common_delete_project)
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var expanded by remember { mutableStateOf(false) }
    val open = {
        focus.clearFocus()
        keyboard?.hide()
        expanded = true
    }
    Box(modifier) {
        val clickable = if (onClick == null && onDelete == null) Modifier else Modifier.combinedClickable(
            role = Role.Button,
            onClick = onClick ?: open,
            onLongClick = if (onDelete == null) null else open,
            onLongClickLabel = label,
        )
        content(clickable)
        if (onDelete != null) {
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(
                    text = { Text(label, color = LiNEBREAKTheme.colors.destructive) },
                    leadingIcon = { LiNEBREAKIcon(SFSymbol.Trash, contentDescription = null, tint = LiNEBREAKTheme.colors.destructive) },
                    onClick = {
                        expanded = false
                        onDelete()
                    },
                )
            }
        }
    }
}

@Composable
internal fun CreateProjectDialog(creation: FolderBrowserFeature.Creation, send: (FolderBrowserFeature.Action) -> Unit) {
    val invalid = creation.name.isNotEmpty() && !FolderBrowserFeature.validProjectName(creation.name)
    val error = when {
        invalid -> stringResource(R.string.session_project_name_invalid)
        creation.error?.statusCode == 409 -> stringResource(R.string.session_project_exists)
        else -> creation.error?.message
    }
    val dismiss = { send(FolderBrowserFeature.Action.CreateProjectCancelled) }
    LiNEBREAKAlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(dismissOnBackPress = !creation.sending, dismissOnClickOutside = !creation.sending),
        title = { Text(stringResource(R.string.session_project_new)) },
        text = {
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(creation.parentDirectory, style = LiNEBREAKTextStyles.footnote, color = LiNEBREAKTheme.colors.secondaryText)
                LiNEBREAKTextField(
                    value = creation.name,
                    onValueChange = { send(FolderBrowserFeature.Action.ProjectNameChanged(it)) },
                    modifier = Modifier.fillMaxWidth(),
                    label = stringResource(R.string.session_project_name),
                    enabled = !creation.sending,
                    singleLine = true,
                    isError = error != null,
                    supportingText = error,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        if (creation.canSubmit) {
                            focus.clearFocus()
                            keyboard?.hide()
                            send(FolderBrowserFeature.Action.CreateProjectConfirmed)
                        }
                    }),
                )
            }
        },
        confirmButton = {
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            TextButton(
                enabled = creation.canSubmit,
                onClick = {
                    focus.clearFocus()
                    keyboard?.hide()
                    send(FolderBrowserFeature.Action.CreateProjectConfirmed)
                },
            ) { Text(stringResource(R.string.session_project_create)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss, enabled = !creation.sending) { Text(stringResource(CoreR.string.common_cancel)) }
        },
    )
}
