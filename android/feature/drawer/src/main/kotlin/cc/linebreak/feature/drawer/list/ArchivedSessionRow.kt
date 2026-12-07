package cc.linebreak.feature.drawer.list

import cc.linebreak.feature.drawer.otherCatchUp

import cc.linebreak.core.store.StoreOf
import cc.linebreak.core.store.observe
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.core.ui.linebreakTapTarget
import cc.linebreak.feature.drawer.HomeFeature
import cc.linebreak.feature.drawer.ArchivedSessionsFeature
import cc.linebreak.feature.drawer.ArchivedSessionsRow
import cc.linebreak.feature.drawer.R
import cc.linebreak.feature.drawer.catchUpSessions
import cc.linebreak.feature.drawer.style.DrawerHeaderScrollState
import cc.linebreak.feature.drawer.style.DrawerTunables
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.time.Instant
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The drawer's sessions as an inbox, one item per session. Tapping opens the session; holding it
 * chooses it ([DrawerSelection]).
 *
 * A sideways swipe stays the drawer's, as in any navigation drawer; the actions are in selection
 * mode's bar. Archived sessions are a page of their own ([ArchivedEntryRow], [ArchivedPage]).
 */
@Composable
internal fun ArchivedSessionsSessionRow(
    row: ArchivedSessionsRow,
    now: Instant,
    checked: Boolean?,
    select: () -> Unit,
    held: () -> Unit,
) {
    val colors = LiNEBREAKTheme.colors
    val hold = remember(row.id) { DrawerRowHoldState() }
    val currentSelect by rememberUpdatedState(select)
    val currentHeld by rememberUpdatedState(held)
    // While the drawer selects, the chosen rows' tint stands in for the open session's.

    val checkedTint = checkedRowTint()
    val checkedTintAlpha = rememberCheckedTintAlpha(checked == true)
    val selectLabel = stringResource(R.string.drawer_row_select_action)
    val selectedText = stringResource(R.string.drawer_row_selected)
    val notSelectedText = stringResource(R.string.drawer_row_not_selected)
    Box(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                val tintAlpha = checkedTintAlpha()
                if (tintAlpha > 0f) drawRect(checkedTint.copy(alpha = checkedTint.alpha * tintAlpha))
            }
            .drawerRowInteraction(
                interaction = DrawerRowInteraction(
                    sessionID = row.id,
                    reorderable = false,
                    select = { currentSelect() },
                    pressed = {},
                    held = { currentHeld() },
                ),
                hold = hold,
                list = { null },
                row = { null },
            )
            .semantics(mergeDescendants = true) {
                testTag = "archived-row-${row.id}"
                role = Role.Button
                onClick { currentSelect(); true }
                if (checked == null) onLongClick(selectLabel) { currentHeld(); true }
                when (checked) {
                    true -> stateDescription = selectedText
                    false -> stateDescription = notSelectedText
                    null -> Unit
                }
            },
    ) {
        ArchivedSessionsRowView(row, now, checked)
    }
}

/** Dot, title and age, project, then what the session needs. */
@Composable
internal fun ArchivedSessionsRowView(row: ArchivedSessionsRow, now: Instant, checked: Boolean?) {
    val colors = LiNEBREAKTheme.colors
    val age = ArchivedSessionsRow.age(row.updatedAt, now)
    val description = listOfNotNull(row.project, age).joinToString(", ")
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = ArchivedSessionsMetrics.edge, vertical = 10.dp)
            .clearAndSetSemantics {
                contentDescription = row.title
                stateDescription = description
            },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // The check takes the unread dot's place while the drawer selects.
        SelectionLead(
            checked = checked,
            restWidth = 8.dp,
            selectWidth = 18.dp,
            checkSize = 18.dp,
            modifier = Modifier.padding(top = 2.dp).height(18.dp),
        ) {

        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            // Text + Spacer(minLength: 8) + age. The title takes all the width the age leaves (a
            // second weighted spacer would cap it at half), so the age stays trailing.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    row.title,
                    style = LiNEBREAKTextStyles.body,

                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(age, style = LiNEBREAKTextStyles.footnote.copy(fontFeatureSettings = "tnum"), color = colors.secondaryText)
            }
            row.project?.let { project ->
                Text(project, style = LiNEBREAKTextStyles.subheadline, color = colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

        }
    }
}

internal object ArchivedSessionsMetrics {
    val edge = 20.dp
}
