package cc.linebreak.core.ui

import cc.linebreak.core.motion.motionPress
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.max

/** Android's minimum touch target (Material / Android accessibility). */
val LiNEBREAKMinTapTarget: Dp = 48.dp

/**
 * The one owner of a control's hit shape: at least [minSize] both ways, content centred. Put it
 * after `clickable`. [accessibility] merges the content into one TalkBack node.
 */
fun Modifier.linebreakTapTarget(minSize: Dp = LiNEBREAKMinTapTarget, accessibility: Boolean = true): Modifier {
    val minimum = max(LiNEBREAKMinTapTarget.value, minSize.value).dp
    val target = this.layout { measurable, constraints ->
        val min = minimum.roundToPx()
        val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
        val width = max(placeable.width, min).coerceIn(constraints.minWidth, constrainMax(constraints.maxWidth))
        val height = max(placeable.height, min).coerceIn(constraints.minHeight, constrainMax(constraints.maxHeight))
        layout(width, height) {
            placeable.place((width - placeable.width) / 2, (height - placeable.height) / 2)
        }
    }
    return if (accessibility) target.semantics(mergeDescendants = true) {} else target
}

private fun constrainMax(max: Int) = if (max == Constraints.Infinity) Int.MAX_VALUE else max

enum class LiNEBREAKIconButtonStyle {
    /** Bare glyph. */
    Standard,

    /** A standalone control: the desktop's neutral icon button. */
    Circle,
}

/**
 * An icon control with the 48 dp target built in. [size] is the visible face; [tint] fills
 * [LiNEBREAKIconButtonStyle.Circle].
 */
@Composable
fun LiNEBREAKIconButton(
    symbol: SFSymbol,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: LiNEBREAKIconButtonStyle = LiNEBREAKIconButtonStyle.Circle,
    size: Dp = LiNEBREAKMinTapTarget,
    iconSize: Dp = LiNEBREAKIconSize.medium,
    tint: Color? = null,
    enabled: Boolean = true,
) {
    val interactions = remember { MutableInteractionSource() }
    val face = modifier.size(max(size.value, LiNEBREAKMinTapTarget.value).dp).motionPress(interactions)
    when (style) {
        LiNEBREAKIconButtonStyle.Standard -> IconButton(onClick = onClick, modifier = face, enabled = enabled, interactionSource = interactions) {
            LiNEBREAKIcon(symbol, contentDescription = contentDescription, size = iconSize)
        }
        LiNEBREAKIconButtonStyle.Circle -> {
            val container = tint ?: LiNEBREAKSurfaces.neutralFill
            OutlinedIconButton(
                onClick = onClick,
                modifier = face,
                enabled = enabled,
                shape = LiNEBREAKShape.card,
                colors = IconButtonDefaults.outlinedIconButtonColors(
                    containerColor = container,
                    contentColor = tint?.highContrastForeground() ?: LiNEBREAKTheme.colors.text,
                ),
                border = if (tint == null) LiNEBREAKSurfaces.border else null,
                interactionSource = interactions,
            ) {
                LiNEBREAKIcon(symbol, contentDescription = contentDescription, size = iconSize)
            }
        }
    }
}
