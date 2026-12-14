package cc.linebreak.feature.settings.connection

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.linebreak.core.R as CoreR
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.store.observe
import cc.linebreak.core.ui.LiNEBREAKAlertDialog
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.LiNEBREAKTopBar
import cc.linebreak.feature.media.AgentCodeView
import cc.linebreak.feature.settings.R
import cc.linebreak.feature.settings.SettingsFeature
import cc.linebreak.feature.settings.SettingsStore
import cc.linebreak.server.LiNEBREAKClient
import cc.linebreak.server.LiNEBREAKClientError
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKGatewayConfig
import cc.linebreak.server.model.LiNEBREAKServiceAction
import kotlinx.coroutines.launch

@Composable
internal fun GatewayConfigPage(store: SettingsStore) {
    val server by store.observe { it.server }
    val close = { store.send(SettingsFeature.Action.BackTapped) }
    server?.let {
        key(it.persistenceID) { GatewayConfigEditor(it, close) }
    }
}

@Composable
private fun GatewayConfigEditor(server: LiNEBREAKServer, close: () -> Unit) {
    val client = dependency(LiNEBREAKClient)
    val scope = rememberCoroutineScope()
    val colors = LiNEBREAKTheme.colors
    // Keep source and draft in memory with the page, including any credentials in the TOML.
    var config by remember { mutableStateOf<LiNEBREAKGatewayConfig?>(null) }
    var error by remember { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    var working by remember { mutableStateOf(false) }
    var pendingReload by remember { mutableStateOf(false) }
    LaunchedEffect(attempt) {
        error = 0
        try {
            config = client.gatewayConfig(server)
        } catch (failure: LiNEBREAKClientError) {
            error = controlError(failure)
        }
    }
    val current = config
    val draft = remember(current?.revision) { current?.let { TextFieldState(it.text) } }
    val canSave = current != null && draft != null && !working && !pendingReload && !draft.text.contentEquals(current.text)
    BackHandler(enabled = working) {}
    Column(Modifier.fillMaxSize().background(colors.canvas).navigationBarsPadding().imePadding()) {
        LiNEBREAKTopBar(
            title = { Text(current?.path?.substringAfterLast('/') ?: "config.toml", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            centerTitle = true,
            navigation = {
                TextButton(onClick = close, enabled = !working) { Text(stringResource(CoreR.string.common_cancel)) }
            },
            actions = {
                TextButton(
                    enabled = canSave,
                    onClick = {
                        if (current != null && draft != null && !working) {
                            val text = draft.text.toString()
                            working = true
                            error = 0
                            scope.launch {
                                try {
                                    config = client.saveGatewayConfig(server, text, current.revision)
                                    pendingReload = true
                                } catch (failure: LiNEBREAKClientError) {
                                    error = controlError(failure, saving = true)
                                } finally {
                                    working = false
                                }
                            }
                        }
                    },
                ) { Text(stringResource(CoreR.string.common_save)) }
            },
        )
        if (error != 0 && !pendingReload) {
            Text(
                stringResource(error),
                style = LiNEBREAKTextStyles.subheadline,
                color = colors.danger,
                modifier = Modifier.padding(16.dp),
            )
        }
        when {
            current != null && draft != null -> {
                Text(
                    current.path,
                    style = LiNEBREAKTextStyles.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
                AgentCodeView(draft, editable = !working && !pendingReload, modifier = Modifier.weight(1f))
            }
            error != 0 -> TextButton(onClick = { attempt++ }, modifier = Modifier.padding(horizontal = 16.dp)) {
                Text(stringResource(CoreR.string.common_retry))
            }
            else -> CircularProgressIndicator(Modifier.padding(24.dp))
        }
    }
    if (pendingReload && current != null) {
        LiNEBREAKAlertDialog(
            onDismissRequest = { if (!working) close() },
            title = { Text(stringResource(if (current.restartRequired) R.string.settings_gateway_update_manual_restart_title else R.string.settings_control_reload)) },
            text = {
                val message = when {
                    error != 0 -> error
                    current.restartRequired -> R.string.settings_control_config_restart
                    else -> R.string.settings_control_reload_saved
                }
                Text(stringResource(message))
            },
            confirmButton = {
                if (current.restartRequired) {
                    TextButton(onClick = close) { Text(stringResource(CoreR.string.common_done)) }
                } else {
                    TextButton(
                        enabled = !working,
                        onClick = {
                            working = true
                            error = 0
                            scope.launch {
                                try {
                                    client.controlGatewayService(server, LiNEBREAKServiceAction.Reload)
                                    close()
                                } catch (failure: LiNEBREAKClientError) {
                                    error = controlError(failure)
                                } finally {
                                    working = false
                                }
                            }
                        },
                    ) { Text(stringResource(R.string.settings_control_reload)) }
                }
            },
            dismissButton = if (current.restartRequired) null else ({
                TextButton(onClick = close, enabled = !working) { Text(stringResource(R.string.settings_update_later_action)) }
            }),
        )
    }
}
