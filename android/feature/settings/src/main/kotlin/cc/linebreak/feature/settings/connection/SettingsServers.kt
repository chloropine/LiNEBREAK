package cc.linebreak.feature.settings.connection

import cc.linebreak.core.ui.LiNEBREAKTextField
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.ui.AlertTextFields
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.R as CoreR
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.feature.settings.ConnectionStatus
import cc.linebreak.feature.settings.R
import cc.linebreak.feature.settings.SettingsButtonRow
import cc.linebreak.feature.settings.SettingsDivider
import cc.linebreak.feature.settings.SettingsFeature.SettingsDelegate
import cc.linebreak.feature.settings.SettingsRowFrame
import cc.linebreak.feature.settings.SettingsSection
import cc.linebreak.feature.settings.SettingsText
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.ServerSharedKeys
import cc.linebreak.server.friendlyName
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import cc.linebreak.core.ui.LiNEBREAKAlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Saved servers, most recent first, with the one in use even if it was never saved, and its live
 * copy (a rename shows at once).
 */
internal fun switchableServers(current: LiNEBREAKServer, saved: List<LiNEBREAKServer>): List<LiNEBREAKServer> {
    if (saved.any { it.persistenceID == current.persistenceID }) {
        return saved.map { if (it.persistenceID == current.persistenceID) current else it }
    }
    return listOf(current) + saved
}

/**
 * Settings' saved servers, the one in use checked, a tap switches, and each has Rename, Edit
 * (address, password, headers) and Remove; Add Server pairs or takes an address. It lives on the
 * server page, which the connection card and the drawer's Manage Servers… open. The scanner and the
 * forms present over Settings (Home's), so Cancel returns here.
 *
 * @param status Home's connection: the server in use couldn't connect (a rejected password, an
 *   address that answers nothing), so its edit is offered outright.
 * @param offersEditCurrent false when the page above already offers its own edit (a refused password).
 * @param send Home's server actions.
 * @param onSwitch switching returns to the connection card, which shows it.
 */
@Composable
fun SettingsServersSection(
    current: LiNEBREAKServer,
    status: ConnectionStatus,
    connectionErrorMessage: String?,
    send: (SettingsDelegate) -> Unit,
    onSwitch: (LiNEBREAKServer) -> Unit,
    modifier: Modifier = Modifier,
    offersEditCurrent: Boolean = true,
) {
    val savedServers by remember { shared(ServerSharedKeys.savedServers).flow }.collectAsState()
    var renaming by remember { mutableStateOf<LiNEBREAKServer?>(null) }
    var nameDraft by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<LiNEBREAKServer?>(null) }
    // A steady order, so rows never move as servers are used.
    val servers = remember(current, savedServers) {
        switchableServers(current, savedServers).sortedWith { a, b -> localizedStandardCompare(a.friendlyName, b.friendlyName) }
    }

    SettingsSection(modifier, header = stringResource(R.string.settings_servers_header)) {
        servers.forEachIndexed { index, server ->
            if (index > 0) SettingsDivider()
            SettingsServerRow(
                server = server,
                isCurrent = server.persistenceID == current.persistenceID,
                onSwitch = onSwitch,
                onRename = {
                    nameDraft = server.name ?: ""
                    renaming = server
                },
                onEdit = { send(SettingsDelegate.EditServer(server)) },
                onRemove = { removing = server },
            )
        }
        if (offersEditCurrent && (connectionErrorMessage != null || status == ConnectionStatus.disconnected)) {
            SettingsDivider()
            SettingsButtonRow(
                stringResource(R.string.settings_servers_edit_server, current.friendlyName),
                onClick = { send(SettingsDelegate.EditServer(current)) },
                symbol = SFSymbol.ExclamationmarkTriangle,
            )
        }
        SettingsDivider()
        AddServerRow(send)
    }

    renaming?.let { server ->
        LiNEBREAKAlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text(stringResource(R.string.settings_server_rename_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.settings_servers_rename_message, cc.linebreak.core.ui.ThisDevice.name))
                    LiNEBREAKTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it },
                        placeholder = server.friendlyName,
                        trailingIcon = AlertTextFields.clearButton(nameDraft) { nameDraft = "" },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    renaming = null
                    send(SettingsDelegate.RenameServer(server, nameDraft))
                }) { Text(stringResource(CoreR.string.common_save)) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(stringResource(CoreR.string.common_cancel)) } },
        )
    }

    removing?.let { server ->
        LiNEBREAKAlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.settings_servers_remove_title, server.friendlyName)) },
            text = { Text(stringResource(R.string.settings_servers_remove_message, cc.linebreak.core.ui.ThisDevice.name)) },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    send(SettingsDelegate.RemoveServer(server))
                }) { Text(stringResource(R.string.settings_servers_remove_server), color = LiNEBREAKTheme.colors.destructive) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(CoreR.string.common_cancel)) } },
        )
    }
}

/** One saved server: name and address, the current one checked; its options in a menu (and on long press). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SettingsServerRow(
    server: LiNEBREAKServer,
    isCurrent: Boolean,
    onSwitch: (LiNEBREAKServer) -> Unit,
    onRename: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    var menuShown by remember { mutableStateOf(false) }
    val name = server.friendlyName
    val currentServerState = stringResource(R.string.settings_servers_current_server_state, server.host)
    val switchLabel = stringResource(R.string.settings_servers_switch_label)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .combinedClickable(
                    role = Role.Button,
                    onLongClick = { menuShown = true },
                    onClick = { if (!isCurrent) onSwitch(server) },
                )
                .clearAndSetSemantics {
                    contentDescription = name
                    stateDescription = if (isCurrent) currentServerState else server.host
                    if (!isCurrent) onClick(label = switchLabel) { onSwitch(server); true }
                }
                .heightIn(min = 52.dp)
                .padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    style = SettingsText.title,
                    color = LiNEBREAKTheme.colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    server.host,
                    style = SettingsText.summary,
                    color = LiNEBREAKTheme.colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
            if (isCurrent) {
                LiNEBREAKIcon(
                    SFSymbol.Checkmark,
                    contentDescription = null,
                    size = 20.dp,
                    tint = LiNEBREAKTheme.colors.selection,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
        Box(Modifier.padding(end = 4.dp)) {
            IconButton(onClick = { menuShown = true }, modifier = Modifier.size(48.dp)) {
                LiNEBREAKIcon(SFSymbol.EllipsisCircle, contentDescription = stringResource(R.string.settings_servers_options_description, name))
            }
            DropdownMenu(expanded = menuShown, onDismissRequest = { menuShown = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.settings_servers_rename_menu)) },
                    leadingIcon = { LiNEBREAKIcon(SFSymbol.Pencil, contentDescription = null) },
                    onClick = {
                        menuShown = false
                        onRename()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.settings_servers_edit_menu)) },
                    leadingIcon = { LiNEBREAKIcon(SFSymbol.SliderHorizontal3, contentDescription = null) },
                    onClick = {
                        menuShown = false
                        onEdit()
                    },
                )
                // The server in use can't be removed; switch away first.
                if (!isCurrent) {
                    val red = LiNEBREAKTheme.colors.destructive
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.settings_servers_remove_menu), color = red) },
                        leadingIcon = { LiNEBREAKIcon(SFSymbol.Trash, contentDescription = null, tint = red) },
                        onClick = {
                            menuShown = false
                            onRemove()
                        },
                    )
                }
            }
        }
    }
}

/** Add Server: a menu of Scan Pairing Code and Enter Address. */
@Composable
private fun AddServerRow(send: (SettingsDelegate) -> Unit) {
    var menuShown by remember { mutableStateOf(false) }
    Box {
        SettingsRowFrame(onClick = { menuShown = true }) {
            Text(stringResource(R.string.settings_servers_add_server), style = SettingsText.title, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
        }
        DropdownMenu(expanded = menuShown, onDismissRequest = { menuShown = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.settings_servers_scan_pairing_code)) },
                leadingIcon = { LiNEBREAKIcon(SFSymbol.QrcodeViewfinder, contentDescription = null) },
                onClick = {
                    menuShown = false
                    send(SettingsDelegate.PairServer)
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.settings_servers_enter_address)) },
                leadingIcon = { LiNEBREAKIcon(SFSymbol.Keyboard, contentDescription = null) },
                onClick = {
                    menuShown = false
                    send(SettingsDelegate.AddServer)
                },
            )
        }
    }
}

/**
 * Foundation's `localizedStandardCompare`: case- and diacritic-insensitive, numbers compared by value
 * (“Mac 2” before “Mac 10”). (Was in the removed `servers/ServerTitleFeature.kt`; the drawer's
 * server menu keeps its own copy.)
 */
private fun localizedStandardCompare(a: String, b: String): Int {
    val collator = java.text.Collator.getInstance().apply { strength = java.text.Collator.PRIMARY }
    val left = chunks(a)
    val right = chunks(b)
    for (i in 0 until minOf(left.size, right.size)) {
        val x = left[i]
        val y = right[i]
        val result = if (x.first().isDigit() && y.first().isDigit()) {
            x.trimStart('0').length.compareTo(y.trimStart('0').length).takeIf { it != 0 } ?: x.trimStart('0').compareTo(y.trimStart('0'))
        } else {
            collator.compare(x, y)
        }
        if (result != 0) return result
    }
    return left.size.compareTo(right.size)
}

private fun chunks(text: String): List<String> {
    val out = ArrayList<String>()
    val current = StringBuilder()
    for (c in text) {
        if (current.isNotEmpty() && current.last().isDigit() != c.isDigit()) {
            out += current.toString()
            current.clear()
        }
        current.append(c)
    }
    if (current.isNotEmpty()) out += current.toString()
    return out
}
