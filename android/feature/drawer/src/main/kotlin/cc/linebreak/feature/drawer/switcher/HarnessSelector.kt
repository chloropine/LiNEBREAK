package cc.linebreak.feature.drawer.switcher

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.linebreak.core.store.StoreOf
import cc.linebreak.core.store.observe
import cc.linebreak.core.sharing.shared
import cc.linebreak.core.ui.*
import cc.linebreak.feature.drawer.*
import cc.linebreak.feature.drawer.R
import cc.linebreak.feature.drawer.icons.ProjectIconRequest
import cc.linebreak.feature.drawer.icons.ProjectIconLoader
import cc.linebreak.feature.drawer.list.rememberProjectIcon
import cc.linebreak.feature.drawer.style.DrawerTunables
import cc.linebreak.server.*

@Composable
internal fun HarnessSelector(store: StoreOf<HomeFeature.State, HomeFeature.Action>, onManage: () -> Unit, modifier: Modifier) {
    val current by store.observe { it.server }
    val status by store.observe { it.connection.displayedStatus }
    val registry by store.observe { it.harnessIndex.registries }
    val offline by store.observe { it.harnessIndex.offline }
    val saved by remember { shared(ServerSharedKeys.savedServers).flow }.collectAsState()
    val shown = registry[current.persistenceID]?.find { it.id == current.harnessID } ?: current.harness
    var open by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable(current.persistenceID) { mutableStateOf<String?>(current.persistenceID) }
    fun refresh() { store.send(HomeFeature.Action.Harness(HarnessAction.Refresh)) }
    Box(modifier) {
        Row(Modifier.heightIn(min = 48.dp).clickable(role = Role.DropdownList) {
            open = true
            refresh()
        }.semantics { heading() }.testTag(DrawerTitle.TAG),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HarnessIcon(current, shown)
            Text(shown?.name ?: current.harnessID ?: stringResource(R.string.drawer_select_harness),
                Modifier.weight(1f, fill = false), style = DrawerTunables.titleFont.font, maxLines = 1, overflow = TextOverflow.Ellipsis)
            LiNEBREAKIcon(SFSymbol.ChevronDown, null, size = 18.dp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (machine in drawerTitleServers(current, saved)) {
                val id = machine.persistenceID
                val installed = registry[id]
                val statusText = when {
                    id in offline || (id == current.persistenceID && status == HomeConnectionFeature.State.ConnectionStatus.disconnected) -> R.string.drawer_server_menu_unreachable
                    id == current.persistenceID && status == HomeConnectionFeature.State.ConnectionStatus.reconnecting -> R.string.drawer_server_menu_connecting
                    installed == null -> R.string.drawer_server_menu_connecting
                    installed.isEmpty() -> R.string.drawer_no_harness
                    else -> R.string.drawer_server_menu_connected
                }
                DropdownMenuItem(text = { Column { Text(machine.friendlyName); Text(stringResource(statusText), style = LiNEBREAKTextStyles.footnote) } },
                    trailingIcon = { LiNEBREAKIcon(if (expanded == id) SFSymbol.ChevronUp else SFSymbol.ChevronDown, null) },
                    onClick = { expanded = if (expanded == id) null else id })
                if (expanded == id) {
                    for (info in installed.orEmpty()) {
                        val readiness = when (info.status) {
                            HarnessStatus.Ready -> R.string.drawer_harness_ready
                            HarnessStatus.AuthRequired -> R.string.drawer_harness_auth_required
                            HarnessStatus.Unavailable -> R.string.drawer_harness_unavailable
                        }
                        val active = current.persistenceID == id && current.harnessID == info.id
                        DropdownMenuItem(
                            leadingIcon = { HarnessIcon(machine, info) },
                            text = { Column { Text(info.name); Text(stringResource(readiness), style = LiNEBREAKTextStyles.footnote) } },
                            trailingIcon = { if (active) LiNEBREAKIcon(SFSymbol.Checkmark, stringResource(R.string.drawer_row_selected)) },
                            enabled = id !in offline && info.status == HarnessStatus.Ready,
                            onClick = {
                                open = false
                                store.send(HomeFeature.Action.Delegate(HomeFeature.DelegateAction.ServerSwitchTapped(machine.withHarness(info))))
                            },
                        )
                    }
                    DropdownMenuItem(text = { Text(stringResource(R.string.drawer_refresh_harnesses)) },
                        leadingIcon = { LiNEBREAKIcon(SFSymbol.ArrowClockwise, null) }, onClick = {
                            refresh()
                            if (id == current.persistenceID) store.send(HomeFeature.Action.RetryConnectionTapped)
                        })
                }
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text(stringResource(R.string.drawer_server_manage)) }, onClick = { open = false; onManage() })
        }
    }
}

@Composable
private fun HarnessIcon(machine: LiNEBREAKServer, info: HarnessInfo?) {
    val request = remember(machine, info) {
        val source = info?.icon ?: return@remember null
        val gateway = machine.withHarness(null)
        val built = ProjectIconLoader.buildURLRequest(source, gateway) ?: return@remember null
        if (!built.second || !gateway.matchesOrigin(built.first.url)) return@remember null
        ProjectIconRequest(gateway, "harness:${info.id}", source)
    }
    val icon = rememberProjectIcon(request)
    val bundled = remember(machine.harnessID, info?.id, info?.icon) {
        BrandAssets.harnessAsset(info?.id ?: machine.harnessID, info?.icon)
    }
    when {
        icon != null -> Image(icon.bitmap.asImageBitmap(), null, Modifier.size(20.dp))
        bundled != null -> TemplateAssetImage(bundled, Modifier.size(20.dp))
        else -> LiNEBREAKIcon(SFSymbol.Terminal, null, size = 20.dp)
    }
}
