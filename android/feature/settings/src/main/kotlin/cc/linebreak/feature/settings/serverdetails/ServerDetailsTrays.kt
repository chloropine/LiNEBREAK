package cc.linebreak.feature.settings.serverdetails

import androidx.compose.ui.res.pluralStringResource
import cc.linebreak.core.strings.localized
import cc.linebreak.core.R as CoreR
import cc.linebreak.feature.settings.R
import cc.linebreak.core.ui.LiNEBREAKContentUnavailable
import cc.linebreak.core.ui.LiNEBREAKSearchField
import cc.linebreak.core.ui.LiNEBREAKShape
import cc.linebreak.core.ui.LiNEBREAKSheetHandle
import cc.linebreak.core.ui.LiNEBREAKRadius
import cc.linebreak.core.motion.Motion
import cc.linebreak.core.motion.MotionRole
import cc.linebreak.core.motion.PageTransitions
import cc.linebreak.core.motion.rememberReduceMotion
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKIconButton
import cc.linebreak.core.ui.LiNEBREAKIconButtonStyle
import cc.linebreak.core.ui.LiNEBREAKPrimaryButton
import cc.linebreak.core.ui.LiNEBREAKSecondaryButton
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.feature.settings.SettingsDivider
import cc.linebreak.feature.settings.SettingsText
import cc.linebreak.feature.settings.SettingsTint
import cc.linebreak.server.model.LiNEBREAKAccount
import cc.linebreak.server.model.LiNEBREAKAutocompleteSkill
import cc.linebreak.server.model.LiNEBREAKMCPServer
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import cc.linebreak.core.ui.LiNEBREAKFonts
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * The sheet a Server Details tile or banner opens, one job per tray. Skills open full height; the
 * rest at half height first.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerDetailsTray(
    state: ServerDetailsFeature.State,
    tray: ServerDetailsFeature.Tray,
    send: (ServerDetailsFeature.Action) -> Unit,
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = if (tray == ServerDetailsFeature.Tray.Skills) {
            setOf(SheetValue.Hidden, SheetValue.Expanded)
        } else {
            setOf(SheetValue.Hidden, SheetValue.PartiallyExpanded, SheetValue.Expanded)
        },
    )
    val scope = rememberCoroutineScope()
    val close: () -> Unit = {
        scope.launch { sheetState.hide() }.invokeOnCompletion { send(ServerDetailsFeature.Action.TrayChanged(null)) }
    }
    ModalBottomSheet(
        onDismissRequest = { send(ServerDetailsFeature.Action.TrayChanged(null)) },
        sheetState = sheetState,
        contentWindowInsets = { WindowInsets.safeDrawing },
        containerColor = LiNEBREAKTheme.colors.groupedCanvas,
        dragHandle = { LiNEBREAKSheetHandle() },
        shape = LiNEBREAKShape.sheetTop,
    ) {
        when (tray) {
            ServerDetailsFeature.Tray.Mcp -> MCPServersTray(state, send, close)
            ServerDetailsFeature.Tray.Accounts -> {
                val catalog = state.currentCapabilities
                val accounts = catalog?.accounts.orEmpty()
                val signedIn = accounts.mapTo(mutableSetOf()) { it.integrationID }
                val unsigned = catalog?.integrations.orEmpty().filterKeys { it !in signedIn }
                AccountsTray(accounts, unsigned, close)
            }
            ServerDetailsFeature.Tray.Skills -> SkillsTray(state.currentCapabilities?.skills ?: emptyList(), close)
            is ServerDetailsFeature.Tray.Server -> MCPServerTray(state, tray.name, send, close, onBack = null)
        }
    }
}

/** The tray's inline title bar: Back inside the MCP list, the title and subtitle, Close. */
@Composable
private fun TrayHeader(title: String?, subtitle: String?, onClose: () -> Unit, onBack: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(48.dp)) {
            if (onBack != null) {
                LiNEBREAKIconButton(SFSymbol.ChevronBackward, contentDescription = stringResource(CoreR.string.common_back), onClick = onBack, style = LiNEBREAKIconButtonStyle.Standard)
            }
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            if (title != null) Text(title, style = LiNEBREAKTextStyles.headline, color = LiNEBREAKTheme.colors.text, maxLines = 1)
            if (subtitle != null) {
                Text(subtitle, style = LiNEBREAKTextStyles.footnote, color = LiNEBREAKTheme.colors.secondaryText, maxLines = 1)
            }
        }
        Box(Modifier.width(48.dp)) {
            LiNEBREAKIconButton(SFSymbol.Xmark, contentDescription = stringResource(CoreR.string.common_close), onClick = onClose, style = LiNEBREAKIconButtonStyle.Standard)
        }
    }
}

/** The inset-grouped card a tray's rows sit on. */
@Composable
private fun TrayCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.padding(horizontal = LiNEBREAKRadius.card).fillMaxWidth().clip(RoundedCornerShape(LiNEBREAKRadius.panel)).background(LiNEBREAKTheme.colors.groupedCard)) {
        content()
    }
}

// MCP servers

@Composable
private fun MCPServersTray(
    state: ServerDetailsFeature.State,
    send: (ServerDetailsFeature.Action) -> Unit,
    close: () -> Unit,
) {
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(enabled = detail != null) { detail = null }
    val reduceMotion = rememberReduceMotion()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val slidePx = with(LocalDensity.current) { PageTransitions.SlideDistance.roundToPx() }
    // The server's page comes and goes on Material's shared axis, as Settings' pages do.
    AnimatedContent(
        targetState = detail,
        transitionSpec = {
            val pushing = targetState != null
            if (pushing) {
                PageTransitions.forward(slidePx, rtl, reduceMotion)
            } else {
                PageTransitions.backward(slidePx, rtl, reduceMotion)
            }.using(
                // The sheet keeps its height through the move: it grows at once for a taller page
                // and shrinks only once the move is done.
                SizeTransform(clip = true) { initial, target ->
                    if (target.height >= initial.height) snap() else snap(delayMillis = Motion.millis(PageTransitions.DURATION_SECONDS))
                },
            )
        },
        label = "mcp-tray-push",
    ) { name ->
        // Each page is opaque and reaches to the sheet's bottom, as a NavigationStack page fills
        // its detent: the page beneath never shows through or below it. The sheet's clip
        // (SizeTransform) bounds the paint.
        val canvas = LiNEBREAKTheme.colors.groupedCanvas
        Box(
            Modifier
                .fillMaxWidth()
                .drawBehind { drawRect(canvas, size = Size(size.width, size.height + PageUnderpaint.toPx())) },
        ) {
            if (name != null) {
                MCPServerTray(state, name, send, close, onBack = { detail = null })
            } else {
                MCPServersList(state, send, close) { detail = it }
            }
        }
    }
}

/** How far below its content a tray page paints its canvas (more than any sheet is tall). */
private val PageUnderpaint = 2000.dp

@Composable
private fun MCPServersList(
    state: ServerDetailsFeature.State,
    send: (ServerDetailsFeature.Action) -> Unit,
    close: () -> Unit,
    open: (String) -> Unit,
) {
    val servers = state.mcpServers
    val connected = servers.count { it.status == LiNEBREAKMCPServer.Status.Connected }
    val reduceMotion = rememberReduceMotion()
    Column(Modifier.fillMaxWidth()) {
        TrayHeader(stringResource(R.string.settings_server_details_mcp), stringResource(R.string.settings_server_details_mcp_count, connected, servers.size), close)
        LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
            itemsIndexed(servers, key = { _, mcp -> mcp.name }) { index, mcp ->
                val shape = when {
                    servers.size == 1 -> RoundedCornerShape(LiNEBREAKRadius.panel)
                    index == 0 -> RoundedCornerShape(topStart = LiNEBREAKRadius.panel, topEnd = LiNEBREAKRadius.panel)
                    index == servers.lastIndex -> RoundedCornerShape(bottomStart = LiNEBREAKRadius.panel, bottomEnd = LiNEBREAKRadius.panel)
                    else -> RoundedCornerShape(0.dp)
                }
                Column(Modifier.animateItem(MotionRole.Layout.animation(reduceMotion = reduceMotion), MotionRole.Layout.animation(reduceMotion = reduceMotion, visibilityThreshold = IntOffset.VisibilityThreshold), MotionRole.Layout.animation(reduceMotion = reduceMotion)).padding(horizontal = 16.dp).clip(shape).background(LiNEBREAKTheme.colors.groupedCard)) {
                    MCPServerRow(
                        mcp = mcp,
                        onOpen = { open(mcp.name) },
                        action = { ServerDetailsFeature.Action.primaryAction(mcp)?.let(send) },
                    )
                    if (index != servers.lastIndex) SettingsDivider(inset = true)
                }
            }
        }
    }
}

@Composable
private fun MCPServerRow(mcp: LiNEBREAKMCPServer, onOpen: () -> Unit, action: () -> Unit) {
    val brand = ServerBrand.mcp(mcp.name)
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusRingTile(brand, mcp.status)
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(brand.name, style = SettingsText.title.copy(fontWeight = FontWeight.SemiBold), color = LiNEBREAKTheme.colors.text)
            Text(mcp.status.title, style = LiNEBREAKTextStyles.subheadline, color = mcp.status.tintColor())
        }
        if (mcp.status == LiNEBREAKMCPServer.Status.Pending) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }
        } else {
            CapsuleAction(actionTitle(mcp.status), actionKind(mcp.status), action)
        }
    }
}

internal fun actionTitle(status: LiNEBREAKMCPServer.Status): String = when (status) {
    is LiNEBREAKMCPServer.Status.NeedsAuth -> localized(R.string.settings_server_details_sign_in)
    is LiNEBREAKMCPServer.Status.Failed -> localized(CoreR.string.common_retry)
    LiNEBREAKMCPServer.Status.Connected -> localized(R.string.settings_server_details_disconnect)
    else -> localized(R.string.settings_server_details_connect)
}

internal fun actionKind(status: LiNEBREAKMCPServer.Status): CapsuleKind = when (status) {
    is LiNEBREAKMCPServer.Status.NeedsAuth -> CapsuleKind.Prominent
    is LiNEBREAKMCPServer.Status.Failed -> CapsuleKind.Inverse
    LiNEBREAKMCPServer.Status.Connected -> CapsuleKind.Neutral
    else -> CapsuleKind.Tinted
}

/** One MCP server: its status, the full error when it failed, and one action. */
@Composable
private fun MCPServerTray(
    state: ServerDetailsFeature.State,
    name: String,
    send: (ServerDetailsFeature.Action) -> Unit,
    close: () -> Unit,
    onBack: (() -> Unit)?,
) {
    val mcp = state.mcpServers.firstOrNull { it.name == name }
    Column(Modifier.fillMaxWidth()) {
        TrayHeader(null, null, close, onBack)
        if (mcp == null) {
            LiNEBREAKContentUnavailable(SFSymbol.ServerRack, stringResource(R.string.settings_server_details_server_removed), Modifier.fillMaxWidth().padding(vertical = 16.dp))
            return@Column
        }
        val brand = ServerBrand.mcp(mcp.name)
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(
                Modifier.semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusRingTile(brand, mcp.status, size = 48.dp)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(brand.name, style = LiNEBREAKTextStyles.title2.copy(fontWeight = FontWeight.Bold), color = LiNEBREAKTheme.colors.text)
                    Text(
                        mcp.status.title,
                        style = LiNEBREAKTextStyles.subheadline.copy(fontWeight = FontWeight.Medium),
                        color = mcp.status.tintColor(),
                    )
                }
            }

            when (mcp.status) {
                is LiNEBREAKMCPServer.Status.Failed -> mcp.errorText?.let { error ->
                    val red = SettingsTint.Red.color()
                    val shape = RoundedCornerShape(LiNEBREAKRadius.card)
                    SelectionContainer(
                        Modifier.fillMaxWidth().background(red.copy(alpha = 0.1f), shape).border(0.5.dp, red.copy(alpha = 0.25f), shape).padding(14.dp),
                    ) {
                        Text(
                            error,
                            style = LiNEBREAKTextStyles.footnote.copy(fontFamily = LiNEBREAKFonts.monospace),
                            color = LiNEBREAKTheme.colors.text,
                        )
                    }
                }
                is LiNEBREAKMCPServer.Status.NeedsAuth -> Text(
                    // Android opens the default browser.
                    stringResource(R.string.settings_server_details_mcp_sign_in_help, brand.name),
                    style = SettingsText.title,
                    color = LiNEBREAKTheme.colors.secondaryText,
                )
                else -> Unit
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.settings_server_details_config_name), style = LiNEBREAKTextStyles.subheadline, color = LiNEBREAKTheme.colors.secondaryText)
                Spacer(Modifier.weight(1f))
                Text(
                    mcp.name,
                    style = LiNEBREAKTextStyles.subheadline.copy(fontFamily = LiNEBREAKFonts.monospace),
                    color = LiNEBREAKTheme.colors.secondaryText,
                )
            }

            when (mcp.status) {
                LiNEBREAKMCPServer.Status.Pending -> LiNEBREAKSecondaryButton(onClick = {}, enabled = false, modifier = Modifier.fillMaxWidth()) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_server_details_connecting))
                }
                LiNEBREAKMCPServer.Status.Connected -> LiNEBREAKSecondaryButton(
                    stringResource(R.string.settings_server_details_disconnect),
                    onClick = { send(ServerDetailsFeature.Action.DisconnectTapped(mcp.name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                else -> LiNEBREAKPrimaryButton(
                    actionTitle(mcp.status),
                    onClick = { ServerDetailsFeature.Action.primaryAction(mcp)?.let(send) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// Accounts

@Composable
private fun AccountsTray(accounts: List<LiNEBREAKAccount>, unsigned: Map<String, String>, close: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        TrayHeader(stringResource(R.string.settings_server_details_accounts), null, close)
        if (accounts.isEmpty() && unsigned.isEmpty()) {
            LiNEBREAKContentUnavailable(SFSymbol.PersonCropCircle, stringResource(R.string.settings_server_details_no_accounts), Modifier.fillMaxWidth().padding(vertical = 16.dp))
            return@Column
        }
        LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
            if (accounts.isNotEmpty()) item(key = "accounts") {
                TrayCard {
                    Column {
                        accounts.forEachIndexed { index, account ->
                            AccountRow(account)
                            if (index != accounts.lastIndex) SettingsDivider(inset = true)
                        }
                    }
                }
            }
            if (unsigned.isNotEmpty()) item(key = "integrations") {
                TrayCard {
                    Column {
                        unsigned.values.forEachIndexed { index, name ->
                            if (index != 0) SettingsDivider(inset = true)
                            Text(name, style = LiNEBREAKTextStyles.body, modifier = Modifier.fillMaxWidth().padding(16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountRow(account: LiNEBREAKAccount) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BrandTile(ServerBrand.account(account), size = 36.dp, round = true)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(account.provider, style = SettingsText.title.copy(fontWeight = FontWeight.SemiBold), color = LiNEBREAKTheme.colors.text)
            account.subtitle?.let {
                Text(it, style = LiNEBREAKTextStyles.subheadline, color = LiNEBREAKTheme.colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Text(
            account.methodTitle,
            style = LiNEBREAKTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
            color = LiNEBREAKTheme.colors.secondaryText,
            modifier = Modifier.background(tertiarySystemFill(), CircleShape).padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

val LiNEBREAKAccount.methodTitle: String
    get() = when (method) {
        LiNEBREAKAccount.Method.OAuth -> localized(R.string.settings_server_details_sign_in)
        LiNEBREAKAccount.Method.Key -> localized(R.string.settings_server_details_api_key)
        LiNEBREAKAccount.Method.External -> localized(R.string.settings_server_details_external)
        LiNEBREAKAccount.Method.Environment -> localized(R.string.settings_server_details_environment)
    }

/** A Console workspace, a key's variable, or nothing for “default”. */
val LiNEBREAKAccount.subtitle: String?
    get() {
        if (method == LiNEBREAKAccount.Method.Environment) return if (label.isEmpty()) null else localized(R.string.settings_server_details_key_from_environment, label)
        return if (label.isEmpty() || label == "default") null else label
    }

// Skills

@Composable
private fun SkillsTray(skills: List<LiNEBREAKAutocompleteSkill>, close: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val shown = if (query.isEmpty()) {
        skills
    } else {
        skills.filter { it.name.contains(query, ignoreCase = true) || (it.description ?: "").contains(query, ignoreCase = true) }
    }
    Column(Modifier.fillMaxSize()) {
        TrayHeader(stringResource(R.string.settings_server_details_skills), pluralStringResource(R.plurals.settings_server_details_skill_count, skills.size, skills.size), close)
        LiNEBREAKSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.settings_server_details_search_skills),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
        if (shown.isEmpty()) {
            LiNEBREAKContentUnavailable(SFSymbol.BookClosed, stringResource(if (query.isEmpty()) R.string.settings_server_details_no_skills else R.string.settings_server_details_no_results), Modifier.fillMaxWidth().padding(vertical = 16.dp))
            return@Column
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
            itemsIndexed(shown, key = { _, skill -> skill.id }) { index, skill ->
                val shape = when {
                    shown.size == 1 -> RoundedCornerShape(LiNEBREAKRadius.panel)
                    index == 0 -> RoundedCornerShape(topStart = LiNEBREAKRadius.panel, topEnd = LiNEBREAKRadius.panel)
                    index == shown.lastIndex -> RoundedCornerShape(bottomStart = LiNEBREAKRadius.panel, bottomEnd = LiNEBREAKRadius.panel)
                    else -> RoundedCornerShape(0.dp)
                }
                Column(Modifier.padding(horizontal = 16.dp).clip(shape).background(LiNEBREAKTheme.colors.groupedCard)) {
                    Column(
                        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            skill.name,
                            style = SettingsText.title.copy(fontFamily = LiNEBREAKFonts.monospace, fontWeight = FontWeight.Medium),
                            color = LiNEBREAKTheme.colors.text,
                        )
                        val description = skill.description
                        if (!description.isNullOrEmpty()) {
                            Text(
                                description,
                                style = LiNEBREAKTextStyles.subheadline,
                                color = LiNEBREAKTheme.colors.secondaryText,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Start,
                            )
                        }
                    }
                    if (index != shown.lastIndex) SettingsDivider()
                }
            }
        }
    }
}
