package cc.linebreak.feature.composer

import cc.linebreak.core.motion.rememberReduceMotion
import cc.linebreak.core.ui.LiNEBREAKButtonMenu
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKIconSize
import cc.linebreak.core.ui.LiNEBREAKMinTapTarget
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.feature.composer.modelpicker.OnePickerChipRoll
import cc.linebreak.feature.composer.plusmenu.findActivity
import cc.linebreak.server.model.LiNEBREAKAutocompleteAgent
import android.os.SystemClock
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Agent Selection (`SharedKeys.agentSelection`): choose the primary agent (Build, Plan,
// or a custom one) from the composer.

object AgentPickerSharedKeys {
    /** The agent new sessions start with (an agent ID); empty is the server's default. Declared in `:core` (Settings writes it). */
    val defaultAgentID = cc.linebreak.core.sharing.SharedKeys.defaultAgentID

    /** The agent picked in each session (session ID → agent ID). Declared in `:server`. */
    val sessionAgents = cc.linebreak.server.ServerSharedKeys.sessionAgents

    /** The primary agents last listed, for Settings' Default Agent. Declared in `:server`. */
    val knownPrimaryAgents = cc.linebreak.server.ServerSharedKeys.knownPrimaryAgents
}

/**
 * The agent chip beside the model chip, only while Agent Selection is on ([isEnabled]). [isFolded]
 * hides it as the composer folds.
 */
@Composable
fun ComposerAgentChip(
    isEnabled: Boolean,
    name: String,
    currentID: String?,
    agents: List<LiNEBREAKAutocompleteAgent>,
    onOpen: () -> Unit,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    isFolded: Boolean = false,
    targetDrop: Dp = 0.dp,
) {
    if (!isEnabled) return
    AgentChip(
        name = name,
        currentID = currentID,
        agents = agents,
        onOpen = onOpen,
        onPick = onPick,
        modifier = if (isFolded) modifier.alpha(0f).clearAndSetSemantics {} else modifier,
        enabled = !isFolded,
        targetDrop = targetDrop,
    )
}

/**
 * The current agent's name, opening a menu of the server's primary agents. [targetDrop]: how far
 * its target sits below its ink (the composer's `pickerTargetDrop`).
 */
@Composable
fun AgentChip(
    name: String,
    currentID: String?,
    agents: List<LiNEBREAKAutocompleteAgent>,
    onOpen: () -> Unit,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    targetDrop: Dp = 0.dp,
) {
    var open by remember { mutableStateOf(false) }
    var closedAt by remember { mutableLongStateOf(0L) }
    // Mounted as the composer expands: the list is fresh before it opens.
    LaunchedEffect(Unit) { onOpen() }
    val chooseAgentDescription = stringResource(R.string.composer_agent_choose_description)
    val secondary = LiNEBREAKTheme.colors.secondaryText
    val reduceMotion = rememberReduceMotion()
    AgentMenuBackHandler(enabled = open) { open = false }
    // The chip moves its target down and its ink back up; the menu hangs from the ink.
    Box(modifier.offset(y = targetDrop)) {
        Row(
            Modifier
                .clickable(enabled = enabled, role = Role.Button) {
                    // A tap on the chip while the menu is open has already closed it as an outside tap.
                    if (SystemClock.uptimeMillis() - closedAt > 500) open = !open
                }
                .heightIn(min = 48.dp)
                .clearAndSetSemantics {
                    contentDescription = chooseAgentDescription
                    stateDescription = name
                    role = Role.DropdownList
                }
                .testTag("composer-agent")
                .offset(y = -targetDrop),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val style = LiNEBREAKTextStyles.subheadline.copy(fontWeight = FontWeight.Medium)
            OnePickerChipRoll(name, animates = true, reduceMotion, label = "agentName") { rolled ->
                Text(rolled, style = style, color = LiNEBREAKTheme.colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 96.dp))
            }
            LiNEBREAKIcon(SFSymbol.ChevronDown, null, size = 11.dp, tint = secondary)
        }
        Box(Modifier.matchParentSize().offset(y = -targetDrop)) {
            AgentMenu(
                open = open,
                agents = agents,
                currentID = currentID,
                onDismiss = {
                    open = false
                    closedAt = SystemClock.uptimeMillis()
                },
                onPick = { id ->
                    open = false
                    onPick(id)
                },
            )
        }
    }
}

/** The agents in the composer's button menu, scrolled to the current one. */
@Composable
private fun AgentMenu(
    open: Boolean,
    agents: List<LiNEBREAKAutocompleteAgent>,
    currentID: String?,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val density = LocalDensity.current
    val currentIndex = agents.indexOfFirst { it.id == currentID }
    LiNEBREAKButtonMenu(
        expanded = open,
        onDismissRequest = onDismiss,
        initialScroll = { viewportPx ->
            val rowPx = with(density) { LiNEBREAKMinTapTarget.roundToPx() }
            var initial = (currentIndex + 1) * rowPx - viewportPx + rowPx / 2
            initial = initial.coerceAtMost(currentIndex * rowPx)
            maxOf(0, initial)
        },
    ) {
        if (agents.isEmpty()) {
            AgentMenuRow(stringResource(R.string.composer_agent_loading), isOn = false, enabled = false) {}
        }
        for (agent in agents) {
            AgentMenuRow(agent.displayName, isOn = agent.id == currentID, enabled = true) {
                onPick(agent.id)
            }
        }
    }
}

@Composable
private fun AgentMenuRow(
    title: String,
    isOn: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = { Box(Modifier.size(LiNEBREAKIconSize.small)) { if (isOn) LiNEBREAKIcon(SFSymbol.Checkmark, null, size = LiNEBREAKIconSize.small) } },
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.semantics { selected = isOn },
        contentPadding = MenuDefaults.DropdownMenuItemContentPadding,
    )
}

// The menu's popup doesn't take focus, so back goes to the activity; overlay priority runs it before the keyboard's.
@Composable
private fun AgentMenuBackHandler(enabled: Boolean, onBack: () -> Unit) {
    val activity = LocalContext.current.findActivity() ?: return
    val currentOnBack by rememberUpdatedState(onBack)
    DisposableEffect(activity, enabled) {
        if (!enabled) return@DisposableEffect onDispose { }
        val callback = OnBackInvokedCallback { currentOnBack() }
        activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        onDispose { activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback) }
    }
}
