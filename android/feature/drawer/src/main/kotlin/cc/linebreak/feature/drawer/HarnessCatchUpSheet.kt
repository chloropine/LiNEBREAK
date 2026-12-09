package cc.linebreak.feature.drawer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.linebreak.core.store.StoreOf
import cc.linebreak.core.store.observe
import cc.linebreak.core.ui.BrandAssets
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKIconButton
import cc.linebreak.core.ui.LiNEBREAKIconButtonStyle
import cc.linebreak.core.ui.TemplateAssetImage
import cc.linebreak.core.ui.LiNEBREAKShape
import cc.linebreak.core.ui.LiNEBREAKSheetHandle
import cc.linebreak.core.ui.LiNEBREAKSurfaces
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.feature.drawer.HomeFeature.Action
import cc.linebreak.feature.drawer.HomeFeature.State
import cc.linebreak.feature.drawer.HomeFeature.State.Indicator
import cc.linebreak.server.friendlyName
import java.text.NumberFormat
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HarnessCatchUpSheet(store: StoreOf<State, Action>) {
    val shown by store.observe { it.harnessIndex.showsCatchUp }
    if (!shown) return
    val targets by store.observe { it.catchUpTargets }
    val colors = LiNEBREAKTheme.colors
    val sheet = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val scope = rememberCoroutineScope()
    fun dismiss(target: CatchUpTarget? = null) {
        store.send(Action.Harness(HarnessAction.Dismiss(target)))
    }

    ModalBottomSheet(
        onDismissRequest = { dismiss() },
        sheetState = sheet,
        shape = LiNEBREAKShape.sheetTop,
        containerColor = colors.groupedCanvas,
        contentColor = colors.text,
        tonalElevation = 0.dp,
        dragHandle = { LiNEBREAKSheetHandle() },
        contentWindowInsets = { WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal) },
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.drawer_catch_up_title),
                        modifier = Modifier.weight(1f, fill = false).semantics { heading() },
                        style = LiNEBREAKTextStyles.title2,
                    )
                    CatchUpCount(targets.size)
                }
                LiNEBREAKIconButton(
                    symbol = SFSymbol.Xmark,
                    contentDescription = stringResource(R.string.drawer_catch_up_leave_description),
                    style = LiNEBREAKIconButtonStyle.Standard,
                    onClick = {
                        scope.launch {
                            sheet.hide()
                            if (!sheet.isVisible) dismiss()
                        }
                    },
                )
            }
            if (targets.isEmpty()) {
                Text(
                    stringResource(R.string.drawer_catch_up_all_caught_up),
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(targets, key = { it.server.scopeKey + "|" + it.session.id }) { target ->
                        CatchUpSessionCard(target, onClick = { dismiss(target) })
                    }
                }
            }
        }
    }
}

@Composable
private fun CatchUpCount(count: Int) {
    val locale = LocalConfiguration.current.locales[0]
    val digits = remember(locale, count) { NumberFormat.getIntegerInstance(locale).format(count) }
    val label = pluralStringResource(R.plurals.drawer_catch_up_session_count, count, count)
    Surface(
        shape = CircleShape,
        color = LiNEBREAKTheme.colors.groupedCard,
        contentColor = LiNEBREAKTheme.colors.secondaryText,
        border = LiNEBREAKSurfaces.border,
    ) {
        Text(
            digits,
            modifier = Modifier.clearAndSetSemantics { contentDescription = label }.padding(horizontal = 10.dp, vertical = 4.dp),
            style = LiNEBREAKTextStyles.caption1,
        )
    }
}

@Composable
private fun CatchUpSessionCard(target: CatchUpTarget, onClick: () -> Unit) {
    val colors = LiNEBREAKTheme.colors
    val status = when (target.indicator) {
        Indicator.attention -> stringResource(R.string.drawer_row_needs_input_state)
        Indicator.unread -> stringResource(R.string.drawer_row_unread_state)
        else -> null
    }
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().semantics { status?.let { stateDescription = it } },
        shape = LiNEBREAKShape.card,
        color = colors.groupedCard,
        contentColor = colors.text,
        border = LiNEBREAKSurfaces.border,
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    target.session.title,
                    modifier = Modifier.weight(1f),
                    style = LiNEBREAKTextStyles.headline,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                when (target.indicator) {
                    Indicator.attention -> LiNEBREAKIcon(
                        SFSymbol.ExclamationmarkCircleFill,
                        contentDescription = null,
                        size = 16.dp,
                        tint = colors.warning,
                    )
                    Indicator.unread -> Box(Modifier.size(8.dp).background(colors.signal, CircleShape))
                    else -> Unit
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                val harnessID = target.server.harness?.id ?: target.server.harnessID
                val harness = target.server.harness?.name ?: target.server.harnessID
                if (harness != null) {
                    val harnessAsset = BrandAssets.harnessAsset(harnessID, target.server.harness?.icon)
                    Surface(shape = CircleShape, color = colors.groupedCanvas, border = LiNEBREAKSurfaces.border) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (harnessAsset != null) {
                                TemplateAssetImage(harnessAsset, Modifier.size(12.dp), tint = colors.text)
                            }
                            Text(
                                harness,
                                color = colors.text,
                                style = LiNEBREAKTextStyles.caption1,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Text(
                    listOf(target.projectName, target.server.friendlyName).filter(String::isNotBlank).distinct().joinToString(" · "),
                    style = LiNEBREAKTextStyles.caption1,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
