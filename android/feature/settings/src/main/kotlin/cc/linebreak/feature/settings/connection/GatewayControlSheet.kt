package cc.linebreak.feature.settings.connection

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cc.linebreak.core.R as CoreR
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.ui.LiNEBREAKAlertDialog
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKShape
import cc.linebreak.core.ui.LiNEBREAKSheetHandle
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.feature.settings.R
import cc.linebreak.feature.settings.SettingsDivider
import cc.linebreak.feature.settings.SettingsFooterText
import cc.linebreak.feature.settings.SettingsRowFrame
import cc.linebreak.feature.settings.SettingsRowText
import cc.linebreak.feature.settings.SettingsSection
import cc.linebreak.feature.settings.SettingsText
import cc.linebreak.feature.settings.update.awaitGatewayReconnect
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKGatewayControl
import cc.linebreak.server.model.LiNEBREAKServiceAction
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GatewayControlSheet(
    server: LiNEBREAKServer,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onReconnected: () -> Unit,
) {
    val client = dependency(LiNEBREAKClient)
    val scope = rememberCoroutineScope()
    val colors = LiNEBREAKTheme.colors
    var status by remember(server.persistenceID) { mutableStateOf<LiNEBREAKGatewayControl?>(null) }
    var error by remember(server.persistenceID) { mutableIntStateOf(0) }
    var notice by remember(server.persistenceID) { mutableIntStateOf(0) }
    var attempt by remember(server.persistenceID) { mutableIntStateOf(0) }
    var confirmation by remember(server.persistenceID) { mutableStateOf<LiNEBREAKServiceAction?>(null) }
    var running by remember(server.persistenceID) { mutableStateOf<LiNEBREAKServiceAction?>(null) }
    LaunchedEffect(server.persistenceID, attempt) {
        error = 0
        try {
            status = client.gatewayControl(server)
        } catch (failure: LiNEBREAKClientError) {
            error = controlError(failure)
        }
    }

    fun perform(action: LiNEBREAKServiceAction) {
        if (running != null) return
        confirmation = null
        running = action
        error = 0
        notice = 0
        scope.launch {
            try {
                val result = client.controlGatewayService(server, action)
                when (action) {
                    LiNEBREAKServiceAction.Reload -> notice = R.string.settings_control_reloaded
                    LiNEBREAKServiceAction.Stop -> {
                        status = null
                        notice = R.string.settings_control_stop_requested
                    }
                    LiNEBREAKServiceAction.Restart -> {
                        val info = awaitGatewayReconnect(server, client) { it.pid != result.pid }
                        if (info == null) {
                            error = R.string.settings_gateway_update_error_timeout
                        } else {
                            notice = R.string.settings_connection_status_connected
                            onReconnected()
                        }
                    }
                }
            } catch (failure: LiNEBREAKClientError) {
                error = controlError(failure)
            } finally {
                running = null
            }
        }
    }

    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        confirmValueChange = { it != SheetValue.Hidden || running == null },
    )
    ModalBottomSheet(
        onDismissRequest = { if (running == null) onDismiss() },
        sheetState = sheetState,
        contentWindowInsets = { WindowInsets.safeDrawing },
        containerColor = colors.groupedCanvas,
        dragHandle = { LiNEBREAKSheetHandle() },
        shape = LiNEBREAKShape.sheetTop,
    ) {
        Column(Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text(
                stringResource(R.string.settings_control_title),
                style = LiNEBREAKTextStyles.title2,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
            )
            status?.let { available ->
                SettingsSection {
                    SettingsRowFrame(enabled = running == null, onClick = onEdit) {
                        SettingsRowText(stringResource(R.string.settings_control_edit_config), null, Modifier.weight(1f))
                        LiNEBREAKIcon(SFSymbol.ChevronRight, null, size = 16.dp, tint = colors.tertiaryText)
                    }
                    SettingsDivider()
                    SettingsRowFrame(enabled = running == null, onClick = { perform(LiNEBREAKServiceAction.Reload) }) {
                        SettingsRowText(stringResource(R.string.settings_control_reload), null)
                    }
                    SettingsDivider()
                    SettingsRowFrame(
                        enabled = running == null && available.managedService,
                        onClick = { confirmation = LiNEBREAKServiceAction.Restart },
                    ) {
                        Text(
                            stringResource(R.string.settings_control_restart),
                            style = SettingsText.title,
                            color = if (available.managedService && running == null) colors.text else colors.secondaryText,
                        )
                    }
                    SettingsDivider()
                    SettingsRowFrame(
                        enabled = running == null && available.managedService,
                        onClick = { confirmation = LiNEBREAKServiceAction.Stop },
                    ) {
                        Text(
                            stringResource(R.string.settings_control_stop),
                            style = SettingsText.title,
                            color = if (available.managedService && running == null) colors.danger else colors.secondaryText,
                        )
                    }
                }
                if (!available.managedService) {
                    SettingsFooterText(stringResource(R.string.settings_control_managed_only), Modifier.padding(horizontal = 24.dp))
                }
            }
            if ((status == null && error == 0 && notice == 0) || running != null) {
                CircularProgressIndicator(Modifier.padding(24.dp))
                if (running == LiNEBREAKServiceAction.Restart) {
                    SettingsFooterText(stringResource(R.string.settings_gateway_update_restarting_message), Modifier.padding(horizontal = 24.dp))
                }
            }
            if (notice != 0) {
                SettingsFooterText(stringResource(notice), Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
            }
            if (error != 0) {
                SettingsFooterText(stringResource(error), Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
                if (status == null) TextButton(onClick = { attempt++ }, modifier = Modifier.padding(horizontal = 16.dp)) {
                    Text(stringResource(CoreR.string.common_retry))
                }
            }
        }
    }

    confirmation?.let { action ->
        val stopping = action == LiNEBREAKServiceAction.Stop
        val label = if (stopping) R.string.settings_control_stop else R.string.settings_control_restart
        LiNEBREAKAlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(stringResource(label)) },
            text = { Text(stringResource(if (stopping) R.string.settings_control_stop_confirm else R.string.settings_control_restart_confirm)) },
            confirmButton = {
                TextButton(onClick = { perform(action) }) {
                    Text(stringResource(label), color = if (stopping) colors.danger else colors.accent)
                }
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text(stringResource(CoreR.string.common_cancel)) } },
        )
    }
}

@StringRes
internal fun controlError(failure: LiNEBREAKClientError, saving: Boolean = false): Int = when (failure.statusCode) {
    403, 404 -> if (saving) R.string.settings_control_failed else R.string.settings_control_access
    409 -> if (saving) R.string.settings_control_config_changed else R.string.settings_control_busy
    412 -> R.string.settings_gateway_update_manual_restart_title
    422 -> R.string.settings_control_invalid_config
    501 -> R.string.settings_control_managed_only
    else -> R.string.settings_control_failed
}
