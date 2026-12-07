package cc.linebreak.feature.composer.modelpicker

import cc.linebreak.core.motion.Motion
import cc.linebreak.core.motion.MotionRollDirection
import cc.linebreak.core.motion.MotionTransition
import cc.linebreak.core.motion.rememberReduceMotion
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.core.ui.excludedFromDrawerPan
import cc.linebreak.core.ui.linebreakTapTarget
import cc.linebreak.feature.composer.R
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * One Picker's composer chip, the provider's mark, the short model name and the level word dimmed
 * ([OnePickerTunables.LEVEL_ALPHA]). A tap opens One Picker. The name rolls (a few dp of travel, a
 * slight scale and blur) only when [ModelKey] changes, so a level change rolls the word alone, and
 * the chip's width eases with them; neither animates while the picker is shown. Its root-dp frame
 * goes to [OnePickerController.chipFrame].
 *
 * TalkBack: one "Choose model" button whose value is the name and level; on an adjustable model it
 * is also a slider whose steps send [ModelPickerEvent.ModelRowLevelChanged]. Material 3 Expressive:
 * no button chrome of its own, as the composer's other chips.
 *
 * [targetDrop]: how far its target sits below its ink (the composer's `pickerTargetDrop`).
 * [besideAgent]: the chip shares the row with the agent chip and hides the default level.
 */
@Composable
fun OnePickerChip(
    state: ModelPickerState,
    controller: OnePickerController,
    onEvent: (ModelPickerEvent) -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    isEnabled: Boolean = true,
    targetDrop: Dp = 0.dp,
    besideAgent: Boolean = false,
) {
    val reduceMotion = rememberReduceMotion()
    val density = LocalDensity.current
    val chooseModelDescription = stringResource(R.string.composer_model_choose_description)
    val key = OnePickerChip.ModelKey(state)
    val scale = state.currentLevelScale
    val levelLabel = state.currentChipLevelLabel
    val animates = !controller.isShown
    val model = state.currentModelInfo
    val level = state.currentLevel
    val value = listOfNotNull(key.shortName, levelLabel).joinToString(", ")

    Row(
        modifier
            .excludedFromDrawerPan()
            .onGloballyPositioned { coordinates ->
                val bounds = coordinates.boundsInRoot()
                if (bounds.width > 0f) {
                    controller.chipFrame = Rect(
                        bounds.left / density.density,
                        bounds.top / density.density,
                        bounds.right / density.density,
                        bounds.bottom / density.density,
                    )
                }
            }
            // The target sits [targetDrop] below the ink: the chip's touch and TalkBack bounds move
            // down and its ink moves back up.
            .offset(y = targetDrop)
            .clickable(enabled = isEnabled, role = Role.Button) { onOpen() }
            .linebreakTapTarget()
            .heightIn(min = 48.dp)
            .animateContentSize(if (animates) Motion.layout.animation(reduceMotion = reduceMotion) else snap())
            .clearAndSetSemantics {
                contentDescription = chooseModelDescription
                stateDescription = value
                role = Role.Button
                onClick { if (isEnabled) onOpen(); isEnabled }
                if (scale != null && model != null) {
                    val index = scale.index(level)
                    progressBarRangeInfo = ProgressBarRangeInfo(index.toFloat(), 0f..(scale.count - 1).toFloat(), steps = (scale.count - 2).coerceAtLeast(0))
                    setProgress { target ->
                        val delta = target.roundToInt() - index
                        if (delta == 0) return@setProgress false
                        onEvent(ModelPickerEvent.ModelRowLevelChanged(model, scale.stepped(level, if (delta > 0) 1 else -1)))
                        true
                    }
                }
            }
            .testTag("composer-model")
            .offset(y = -targetDrop),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Only the name gives way when the chip runs out of room: weighted, it's measured after
        // them and ellipsizes into what's left.
        OnePickerChipRoll(key, animates, reduceMotion, label = "onePickerName", modifier = Modifier.weight(1f, fill = false)) { rolled ->
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                val providerID = state.currentModel?.providerID ?: model?.providerID
                if (OnePickerTunables.CHIP_SHOWS_LOGO && !providerID.isNullOrBlank()) {
                    OnePickerProviderMark(
                        providerID = providerID,
                        canonical = model?.canonicalProviderID,
                        size = 15.dp,
                        tint = LiNEBREAKTheme.colors.secondaryText,
                    )
                }
                Text(
                    rolled.shortName,
                    style = ChipTextStyle,
                    color = LiNEBREAKTheme.colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        if (level != null || (scale != null && !besideAgent)) {
            if (scale != null && OnePickerTunables.CHIP_SHOWS_ARC) {
                AnimatedLevelArc(scale, level, size = 14.5.dp, color = LiNEBREAKTheme.colors.text.copy(alpha = 0.78f))
            }
            if (OnePickerTunables.CHIP_SHOWS_LEVEL_WORD && levelLabel != null) {
                // Measured last: a short row ellipsizes the quieter level word before the name, not
                // a hard clip at the row's edge.
                OnePickerChipRoll(levelLabel, animates, reduceMotion, label = "onePickerLevel", modifier = Modifier.weight(1f, fill = false)) { word ->
                    Text(
                        "· $word",
                        style = ChipTextStyle,
                        color = LiNEBREAKTheme.colors.text.copy(alpha = OnePickerTunables.LEVEL_ALPHA.toFloat()),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (OnePickerTunables.CHIP_SHOWS_CHEVRON) {
            LiNEBREAKIcon(SFSymbol.ChevronDown, null, size = 11.dp, tint = LiNEBREAKTheme.colors.secondaryText)
        }
    }
}

/** Names [OnePickerChip]'s identity: what changes it rolls the name. */
object OnePickerChip {
    /**
     * The chip rolls its name only when the model, its label or its mark changes, never for a level
     * change or the catalogue arriving with the same label.
     */
    data class ModelKey(val id: String, val shortName: String, val icon: String?) {
        constructor(state: ModelPickerState) : this(
            id = state.currentModel?.let { "${it.providerID}/${it.id}" } ?: "none",
            shortName = state.currentModelShortName,
            icon = (state.currentModel?.providerID ?: state.currentModelInfo?.providerID)?.takeIf(String::isNotBlank)?.let { providerID ->
                OnePickerProviderMark.resolvedAssetName(providerID, state.currentModelInfo?.canonicalProviderID)
                    ?: "fallback:${OnePickerProviderMark.fallbackInitial(providerID)}"
            },
        )
    }
}

private val ChipTextStyle: TextStyle get() = LiNEBREAKTextStyles.subheadline.copy(fontWeight = FontWeight.Medium)

/**
 * The incoming label rolls up from below on the frame the outgoing one rolls away
 * (`motionRoll`), its width following on `layout`; under Reduce Motion, a cross-fade. Not
 * animated ([animates] false: the picker is open) the value is swapped at once.
 */
@Composable
internal fun <T> OnePickerChipRoll(
    target: T,
    animates: Boolean,
    reduceMotion: Boolean,
    label: String,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit,
) {
    val density = LocalDensity.current
    AnimatedContent(
        targetState = target,
        modifier = modifier,
        transitionSpec = {
            if (!animates) {
                (fadeIn(snap()) togetherWith fadeOut(snap())).using(SizeTransform(clip = false) { _, _ -> snap() })
            } else {
                val size = SizeTransform(clip = false) { _, _ -> Motion.layout.animation(reduceMotion = reduceMotion) }
                MotionTransition.roll(MotionRollDirection.Up, reduceMotion, density).content.using(size)
            }
        },
        contentAlignment = Alignment.CenterStart,
        label = label,
    ) { value ->
        content(value)
    }
}
