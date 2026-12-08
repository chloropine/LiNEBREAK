package cc.linebreak.feature.settings.update

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cc.linebreak.core.R as CoreR
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKPrimaryButton
import cc.linebreak.core.ui.LiNEBREAKRadius
import cc.linebreak.core.ui.LiNEBREAKSecondaryButton
import cc.linebreak.core.ui.LiNEBREAKShape
import cc.linebreak.core.ui.LiNEBREAKSheetHandle
import cc.linebreak.core.ui.LiNEBREAKSurfaces
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.feature.settings.R
import cc.linebreak.feature.settings.SettingsTint

/** Modal sheet for checking, applying, and tracking a remote gateway update and restart. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GatewayUpdateSheet(
    stage: GatewayUpdateStage,
    onCheck: () -> Unit,
    onUpdate: () -> Unit,
    onConfirmActiveSessions: () -> Unit,
    onCancelActiveSessions: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LiNEBREAKTheme.colors
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = LiNEBREAKShape.sheetTop,
        containerColor = colors.groupedCanvas,
        contentColor = colors.text,
        tonalElevation = 0.dp,
        dragHandle = { LiNEBREAKSheetHandle() },
        contentWindowInsets = { WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal) },
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp),
            shape = RoundedCornerShape(LiNEBREAKRadius.card),
            color = colors.groupedCard,
            border = LiNEBREAKSurfaces.border,
        ) {
            GatewayUpdateContent(
                stage = stage,
                onCheck = onCheck,
                onUpdate = onUpdate,
                onConfirmActiveSessions = onConfirmActiveSessions,
                onCancelActiveSessions = onCancelActiveSessions,
                onDismiss = onDismiss,
                modifier = Modifier.padding(20.dp),
            )
        }
    }
}

@Composable
private fun GatewayUpdateContent(
    stage: GatewayUpdateStage,
    onCheck: () -> Unit,
    onUpdate: () -> Unit,
    onConfirmActiveSessions: () -> Unit,
    onCancelActiveSessions: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LiNEBREAKTheme.colors
    val isDark = colors.isDark
    val (symbol, tint) = when (stage) {
        GatewayUpdateStage.Idle,
        GatewayUpdateStage.Checking,
        is GatewayUpdateStage.Updating,
        is GatewayUpdateStage.Restarting -> SFSymbol.ArrowDownCircleFill to colors.accent
        is GatewayUpdateStage.UpToDate,
        is GatewayUpdateStage.Updated -> SFSymbol.CheckmarkSealFill to SettingsTint.Green.color(isDark)
        is GatewayUpdateStage.Available -> SFSymbol.Sparkles to colors.accent
        GatewayUpdateStage.Unsupported,
        is GatewayUpdateStage.ConfirmActiveSessions,
        is GatewayUpdateStage.ManualRestartRequired -> SFSymbol.ExclamationmarkCircleFill to colors.warning
        is GatewayUpdateStage.Failed -> SFSymbol.ExclamationmarkTriangleFill to colors.danger
    }
    val heading = when (stage) {
        GatewayUpdateStage.Idle,
        GatewayUpdateStage.Checking -> stringResource(R.string.settings_update_checking)
        GatewayUpdateStage.Unsupported -> stringResource(R.string.settings_gateway_update_unsupported_title)
        is GatewayUpdateStage.UpToDate -> stringResource(R.string.settings_update_up_to_date_title)
        is GatewayUpdateStage.Available -> stringResource(R.string.settings_update_available_title)
        is GatewayUpdateStage.ConfirmActiveSessions -> stringResource(R.string.settings_gateway_update_active_sessions_title)
        is GatewayUpdateStage.Updating -> stringResource(R.string.settings_gateway_update_updating)
        is GatewayUpdateStage.Restarting -> stringResource(R.string.settings_gateway_update_restarting)
        is GatewayUpdateStage.Updated -> stringResource(R.string.settings_gateway_update_succeeded_title)
        is GatewayUpdateStage.ManualRestartRequired -> stringResource(R.string.settings_gateway_update_manual_restart_title)
        is GatewayUpdateStage.Failed -> stringResource(R.string.settings_update_failed_title)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("gateway-update-content"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .background(tint.copy(alpha = 0.14f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            LiNEBREAKIcon(symbol = symbol, contentDescription = null, size = 28.dp, tint = tint)
        }
        Text(
            heading,
            style = LiNEBREAKTextStyles.title3.copy(fontWeight = FontWeight.SemiBold),
            color = colors.text,
            textAlign = TextAlign.Center,
        )

        val versions = stage.versionTransition()
        if (versions != null) {
            Surface(
                shape = CircleShape,
                color = colors.inlineCodeFill,
                border = LiNEBREAKSurfaces.border,
            ) {
                Text(
                    stringResource(R.string.settings_update_version_transition, versions.first, versions.second),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    style = LiNEBREAKTextStyles.caption1.copy(fontFeatureSettings = "tnum"),
                    color = colors.secondaryText,
                )
            }
        }

        when (stage) {
            GatewayUpdateStage.Idle,
            GatewayUpdateStage.Checking -> {
                AnimatedUpdateProgressBar(
                    progress = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .testTag("gateway-update-progress-bar"),
                )
            }

            GatewayUpdateStage.Unsupported -> {
                Text(
                    stringResource(R.string.settings_gateway_update_unsupported_message),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                LiNEBREAKSecondaryButton(
                    text = stringResource(CoreR.string.common_done),
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is GatewayUpdateStage.UpToDate -> {
                Text(
                    stringResource(R.string.settings_gateway_update_up_to_date_message, stage.currentVersion),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                LiNEBREAKPrimaryButton(
                    text = stringResource(R.string.settings_update_check_action),
                    onClick = onCheck,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is GatewayUpdateStage.Available -> {
                ReleaseNotesBox(stage.status.notes.orEmpty())
                if (stage.status.canSelfUpdate) {
                    LiNEBREAKPrimaryButton(
                        text = stringResource(R.string.settings_gateway_update_action),
                        onClick = onUpdate,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        stringResource(R.string.settings_gateway_update_unsupported_message),
                        style = LiNEBREAKTextStyles.subheadline,
                        color = colors.secondaryText,
                        textAlign = TextAlign.Center,
                    )
                }
                LiNEBREAKSecondaryButton(
                    text = stringResource(R.string.settings_update_later_action),
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is GatewayUpdateStage.ConfirmActiveSessions -> {
                Text(
                    stringResource(R.string.settings_gateway_update_active_sessions_message),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                LiNEBREAKPrimaryButton(
                    text = stringResource(R.string.settings_gateway_update_continue_action),
                    onClick = onConfirmActiveSessions,
                    modifier = Modifier.fillMaxWidth(),
                )
                LiNEBREAKSecondaryButton(
                    text = stringResource(CoreR.string.common_cancel),
                    onClick = onCancelActiveSessions,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is GatewayUpdateStage.Updating -> {
                Text(
                    stringResource(R.string.settings_gateway_update_updating_message, stage.toVersion),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                AnimatedUpdateProgressBar(
                    progress = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .testTag("gateway-update-progress-bar"),
                )
            }

            is GatewayUpdateStage.Restarting -> {
                Text(
                    stringResource(R.string.settings_gateway_update_restarting_message),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                AnimatedUpdateProgressBar(
                    progress = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .testTag("gateway-update-progress-bar"),
                )
            }

            is GatewayUpdateStage.Updated -> {
                Text(
                    stringResource(R.string.settings_gateway_update_succeeded_message, stage.toVersion),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                LiNEBREAKPrimaryButton(
                    text = stringResource(CoreR.string.common_done),
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is GatewayUpdateStage.ManualRestartRequired -> {
                Text(
                    stringResource(R.string.settings_gateway_update_manual_restart_message, stage.toVersion),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                LiNEBREAKPrimaryButton(
                    text = stringResource(CoreR.string.common_done),
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is GatewayUpdateStage.Failed -> {
                val messageRes = when (stage.kind) {
                    GatewayUpdateFailureKind.CheckFailed -> R.string.settings_update_error_check
                    GatewayUpdateFailureKind.SelfUpdateUnsupported -> R.string.settings_gateway_update_unsupported_message
                    GatewayUpdateFailureKind.UpdateFailed -> R.string.settings_gateway_update_error_apply
                    GatewayUpdateFailureKind.ReconnectTimedOut -> R.string.settings_gateway_update_error_timeout
                }
                Text(
                    stringResource(messageRes),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.danger,
                    textAlign = TextAlign.Center,
                )
                when (stage.kind) {
                    GatewayUpdateFailureKind.CheckFailed,
                    GatewayUpdateFailureKind.ReconnectTimedOut -> LiNEBREAKPrimaryButton(
                        text = stringResource(R.string.settings_update_check_action),
                        onClick = onCheck,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    GatewayUpdateFailureKind.UpdateFailed -> LiNEBREAKPrimaryButton(
                        text = stringResource(R.string.settings_gateway_update_action),
                        onClick = onUpdate,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    GatewayUpdateFailureKind.SelfUpdateUnsupported -> Unit
                }
                LiNEBREAKSecondaryButton(
                    text = stringResource(CoreR.string.common_close),
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        Spacer(Modifier.height(2.dp))
    }
}

private fun GatewayUpdateStage.versionTransition(): Pair<String, String>? = when (this) {
    is GatewayUpdateStage.Available -> status.current to status.latest
    is GatewayUpdateStage.ConfirmActiveSessions -> status.current to status.latest
    is GatewayUpdateStage.Updating -> fromVersion to toVersion
    is GatewayUpdateStage.Restarting -> fromVersion to toVersion
    is GatewayUpdateStage.Updated -> fromVersion to toVersion
    is GatewayUpdateStage.ManualRestartRequired -> fromVersion to toVersion
    is GatewayUpdateStage.Failed -> if (fromVersion != null && toVersion != null) fromVersion to toVersion else null
    GatewayUpdateStage.Idle,
    GatewayUpdateStage.Checking,
    GatewayUpdateStage.Unsupported,
    is GatewayUpdateStage.UpToDate -> null
}
