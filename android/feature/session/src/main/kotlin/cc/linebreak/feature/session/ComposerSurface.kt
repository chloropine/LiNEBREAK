package cc.linebreak.feature.session

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import cc.linebreak.core.motion.Motion
import cc.linebreak.core.motion.rememberReduceMotion
import cc.linebreak.core.ui.LiNEBREAKSurfaces
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.floating
import kotlin.math.min

/** The request panel extends upward without changing the height reserved for the composer. */
@Composable
internal fun ComposerPanelSurface(
    modifier: Modifier,
    panel: (@Composable () -> Unit)?,
    panelExtent: () -> Float,
    panelReveal: () -> Float,
    panelShown: Boolean,
    content: @Composable () -> Unit,
) {
    val reduceMotion = rememberReduceMotion()
    val color = LiNEBREAKTheme.colors.floating
    val border = LiNEBREAKTheme.colors.border
    val corner = ComposerTunables.cornerRadius
    val fullAlpha by animateFloatAsState(if (panelShown) 1f else 0f, Motion.reducedFadeSpec(), label = "surfaceFull")

    Layout(modifier = modifier, content = {
        Box(Modifier.layoutId(SurfaceSlot.Surface)) {
            if (reduceMotion) {
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = 1f - fullAlpha }
                    .paintComposerSurface({ TopInsetRect(panelExtent(), corner) }, color, border))
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = fullAlpha }
                    .paintComposerSurface({ RoundedCornerShape(corner.dp) }, color, border))
            } else {
                Box(Modifier.fillMaxSize().paintComposerSurface(
                    { TopInsetRect((panelExtent() - panelReveal()).coerceAtLeast(0f), corner) }, color, border,
                ))
            }
        }
        Box(Modifier.layoutId(SurfaceSlot.Content)) { content() }
        if (panel != null) {
            Box(Modifier.layoutId(SurfaceSlot.Panel).graphicsLayer {
                shape = BottomRevealShape(min(panelReveal(), panelExtent()), 28f)
                clip = true
            }.then(if (panelShown) Modifier else Modifier.blockTouches())) { panel() }
        }
    }) { measurables, constraints ->
        val bar = measurables.first { it.layoutId == SurfaceSlot.Content }.measure(constraints.copy(minHeight = 0))
        val panelContent = measurables.firstOrNull { it.layoutId == SurfaceSlot.Panel }
            ?.measure(Constraints(minWidth = bar.width, maxWidth = bar.width))
        val extent = panelExtent().dp.roundToPx()
        val surface = measurables.first { it.layoutId == SurfaceSlot.Surface }
            .measure(Constraints.fixed(bar.width, bar.height + extent))
        layout(bar.width, bar.height) {
            surface.place(0, -extent)
            bar.place(0, 0)
            panelContent?.place(0, -panelContent.height)
        }
    }
}

private enum class SurfaceSlot { Surface, Content, Panel }

private fun Modifier.paintComposerSurface(shape: () -> Shape, color: Color, border: Color = Color.Unspecified): Modifier = graphicsLayer {
    this.shape = shape()
    shadowElevation = LiNEBREAKSurfaces.raisedShadow.toPx()
    clip = false
}.drawBehind {
    val outline = shape().createOutline(size, layoutDirection, this)
    drawOutline(outline, color)
    if (border.isSpecified) drawOutline(outline, border, style = Stroke(1.dp.toPx()))
}

class TopInsetRect(private val inset: Float, private val cornerRadius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val top = min(inset * density.density, size.height)
        val radius = min(cornerRadius * density.density, min(size.width, size.height - top) / 2).coerceAtLeast(0f)
        return Outline.Rounded(RoundRect(0f, top, size.width, size.height, CornerRadius(radius)))
    }

    override fun equals(other: Any?) = other is TopInsetRect && other.inset == inset && other.cornerRadius == cornerRadius
    override fun hashCode() = inset.hashCode() * 31 + cornerRadius.hashCode()
}

/** The bottom [height] dp of a frame, its top corners rounded: a panel revealed from the bar up. */
private class BottomRevealShape(private val height: Float, private val cornerRadius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val h = min(height * density.density, size.height)
        val top = size.height - h
        val r = min(cornerRadius * density.density, h / 2).coerceAtLeast(0f)
        // Below the fold's rounded edge the sides stay open: a panel's control reaching past its
        // sides onto the surface's corner arc (the request panel's ×) isn't cut in half.
        val path = Path().apply {
            addRoundRect(RoundRect(0f, top, size.width, size.height, topLeftCornerRadius = CornerRadius(r), topRightCornerRadius = CornerRadius(r)))
            if (h > r) addRect(Rect(-size.width, top + r, size.width * 2, size.height))
        }
        return Outline.Generic(path)
    }

    override fun equals(other: Any?) = other is BottomRevealShape && other.height == height && other.cornerRadius == cornerRadius
    override fun hashCode() = height.hashCode() * 31 + cornerRadius.hashCode()
}
