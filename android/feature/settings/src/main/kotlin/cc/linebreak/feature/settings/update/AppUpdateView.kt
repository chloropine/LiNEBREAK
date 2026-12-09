package cc.linebreak.feature.settings.update

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.linebreak.core.R as CoreR
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.files.AttachmentFileType
import cc.linebreak.core.motion.rememberReduceMotion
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
import cc.linebreak.feature.settings.SettingsPageScaffold
import cc.linebreak.feature.settings.SettingsStore
import cc.linebreak.feature.settings.SettingsTint
import cc.linebreak.feature.settings.settingsSection
import cc.linebreak.feature.system.update.AppUpdateFailureKind
import cc.linebreak.feature.system.update.AppUpdateStage
import cc.linebreak.feature.system.update.AppUpdateState
import cc.linebreak.feature.system.update.AppUpdateStore
import kotlin.math.roundToInt

/** Settings page for checking, downloading, verifying, and installing release APK updates. */
@Composable
fun AppUpdateSettingsPage(store: SettingsStore) {
    val updateStore = remember { dependency(AppUpdateStore) }
    val updateState by updateStore.state.collectAsState()
    LaunchedEffect(Unit) {
        if (updateState.stage is AppUpdateStage.Idle) {
            updateStore.checkNow()
        }
    }
    SettingsPageScaffold(title = stringResource(R.string.settings_update_title), store = store) {
        settingsSection(key = "app-update-card") {
            AppUpdateContent(
                state = updateState,
                showLater = false,
                onCheck = updateStore::checkNow,
                onDownload = updateStore::startDownload,
                onCancelDownload = updateStore::cancelDownload,
                onConfirmInstall = updateStore::confirmInstall,
                onAllowUnknownSources = updateStore::requestInstallPermissionAndContinue,
                onDismiss = updateStore::dismissPrompt,
                modifier = Modifier.padding(20.dp),
            )
        }
    }
}

/**
 * Non-blocking notification banner shown after launch when a newer GitHub release is available.
 * Tapping Update takes the user to the App Update screen.
 */
@Composable
fun AppUpdateBanner(
    currentVersion: String,
    latestVersion: String,
    onUpdate: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LiNEBREAKTheme.colors
    Surface(
        modifier = modifier
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .widthIn(max = 520.dp)
            .fillMaxWidth()
            .testTag("app-update-banner"),
        shape = RoundedCornerShape(LiNEBREAKRadius.card),
        color = colors.groupedCard,
        contentColor = colors.text,
        border = LiNEBREAKSurfaces.border,
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .background(colors.accent.copy(alpha = 0.14f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                LiNEBREAKIcon(
                    symbol = SFSymbol.ArrowDownCircleFill,
                    contentDescription = null,
                    size = 18.dp,
                    tint = colors.accent,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    stringResource(R.string.settings_update_available_title),
                    style = LiNEBREAKTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stringResource(R.string.settings_update_version_transition, currentVersion, latestVersion),
                    style = LiNEBREAKTextStyles.caption1.copy(fontFeatureSettings = "tnum"),
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Button(
                onClick = onUpdate,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = Color.White,
                ),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier
                    .heightIn(min = 36.dp)
                    .testTag("app-update-banner-action"),
            ) {
                Text(
                    stringResource(R.string.settings_update_banner_action),
                    style = LiNEBREAKTextStyles.footnote.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(36.dp)
                    .testTag("app-update-banner-dismiss"),
            ) {
                LiNEBREAKIcon(
                    symbol = SFSymbol.Xmark,
                    contentDescription = stringResource(R.string.settings_update_later_action),
                    size = 16.dp,
                    tint = colors.secondaryText,
                )
            }
        }
    }
}

/** Modal update prompt presented when a new GitHub release APK is found on release builds. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppUpdateSheet(
    state: AppUpdateState,
    onCheck: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onConfirmInstall: () -> Unit,
    onAllowUnknownSources: () -> Unit,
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
            AppUpdateContent(
                state = state,
                showLater = true,
                onCheck = onCheck,
                onDownload = onDownload,
                onCancelDownload = onCancelDownload,
                onConfirmInstall = onConfirmInstall,
                onAllowUnknownSources = onAllowUnknownSources,
                onDismiss = onDismiss,
                modifier = Modifier.padding(20.dp),
            )
        }
    }
}

@Composable
private fun AppUpdateContent(
    state: AppUpdateState,
    showLater: Boolean,
    onCheck: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onConfirmInstall: () -> Unit,
    onAllowUnknownSources: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LiNEBREAKTheme.colors
    val isDark = colors.isDark
    val stage = state.stage
    val (symbol, tint) = when (stage) {
        AppUpdateStage.Idle,
        AppUpdateStage.Checking,
        is AppUpdateStage.Downloading,
        is AppUpdateStage.Verifying -> SFSymbol.ArrowDownCircleFill to colors.accent
        is AppUpdateStage.UpToDate -> SFSymbol.CheckmarkSealFill to SettingsTint.Green.color(isDark)
        is AppUpdateStage.Available -> SFSymbol.Sparkles to colors.accent
        is AppUpdateStage.ReadyToInstall,
        is AppUpdateStage.Installing -> SFSymbol.ArrowDownToLine to colors.accent
        is AppUpdateStage.NeedsInstallPermission -> SFSymbol.ExclamationmarkCircleFill to colors.warning
        is AppUpdateStage.Failed -> SFSymbol.ExclamationmarkTriangleFill to colors.danger
    }
    val heading = when (stage) {
        AppUpdateStage.Idle,
        AppUpdateStage.Checking -> stringResource(R.string.settings_update_checking)
        is AppUpdateStage.UpToDate -> stringResource(R.string.settings_update_up_to_date_title)
        is AppUpdateStage.Available -> stringResource(R.string.settings_update_available_title)
        is AppUpdateStage.Downloading -> stringResource(R.string.settings_update_downloading)
        is AppUpdateStage.Verifying -> stringResource(R.string.settings_update_verifying)
        is AppUpdateStage.ReadyToInstall -> stringResource(R.string.settings_update_ready_title)
        is AppUpdateStage.NeedsInstallPermission -> stringResource(R.string.settings_update_permission_title)
        is AppUpdateStage.Installing -> stringResource(R.string.settings_update_installing_title)
        is AppUpdateStage.Failed -> stringResource(R.string.settings_update_failed_title)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("app-update-content"),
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
            AppUpdateStage.Idle,
            AppUpdateStage.Checking -> {
                AnimatedUpdateProgressBar(
                    progress = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .testTag("update-progress-bar"),
                )
            }

            is AppUpdateStage.UpToDate -> {
                Text(
                    stringResource(R.string.settings_update_up_to_date_message, stage.currentVersion),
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

            is AppUpdateStage.Available -> {
                ReleaseNotesBox(stage.release.notes)
                LiNEBREAKPrimaryButton(
                    text = stringResource(R.string.settings_update_download_action),
                    onClick = onDownload,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showLater) {
                    LiNEBREAKSecondaryButton(
                        text = stringResource(R.string.settings_update_later_action),
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            is AppUpdateStage.Downloading -> {
                val percent = (stage.fraction * 100f).roundToInt().coerceIn(0, 100)
                val receivedText = remember(stage.bytesReceived) { AttachmentFileType.byteCount(stage.bytesReceived) }
                val totalText = remember(stage.totalBytes) { AttachmentFileType.byteCount(stage.totalBytes) }
                AnimatedUpdateProgressBar(
                    progress = stage.fraction,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .testTag("update-progress-bar"),
                )
                Text(
                    stringResource(R.string.settings_update_progress_bytes, percent, receivedText, totalText),
                    style = LiNEBREAKTextStyles.footnote.copy(fontFeatureSettings = "tnum"),
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LiNEBREAKSecondaryButton(
                        text = stringResource(CoreR.string.common_cancel),
                        onClick = onCancelDownload,
                        modifier = Modifier.weight(1f),
                    )
                    if (showLater) {
                        LiNEBREAKSecondaryButton(
                            text = stringResource(R.string.settings_update_later_action),
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            is AppUpdateStage.Verifying -> {
                AnimatedUpdateProgressBar(
                    progress = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .testTag("update-progress-bar"),
                )
                LiNEBREAKSecondaryButton(
                    text = stringResource(CoreR.string.common_cancel),
                    onClick = onCancelDownload,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is AppUpdateStage.ReadyToInstall -> {
                Text(
                    stringResource(R.string.settings_update_ready_message, stage.release.version),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                ReleaseNotesBox(stage.release.notes)
                LiNEBREAKPrimaryButton(
                    text = stringResource(R.string.settings_update_install_action),
                    onClick = onConfirmInstall,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showLater) {
                    LiNEBREAKSecondaryButton(
                        text = stringResource(R.string.settings_update_later_action),
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            is AppUpdateStage.NeedsInstallPermission -> {
                Text(
                    stringResource(R.string.settings_update_permission_message),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                LiNEBREAKPrimaryButton(
                    text = stringResource(R.string.settings_update_allow_permission_action),
                    onClick = onAllowUnknownSources,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showLater) {
                    LiNEBREAKSecondaryButton(
                        text = stringResource(R.string.settings_update_later_action),
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            is AppUpdateStage.Installing -> {
                Text(
                    stringResource(R.string.settings_update_installing_message),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                LiNEBREAKPrimaryButton(
                    text = stringResource(R.string.settings_update_install_action),
                    onClick = onConfirmInstall,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showLater) {
                    LiNEBREAKSecondaryButton(
                        text = stringResource(R.string.settings_update_later_action),
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            is AppUpdateStage.Failed -> {
                val messageRes = when (stage.kind) {
                    AppUpdateFailureKind.CheckFailed -> R.string.settings_update_error_check
                    AppUpdateFailureKind.DownloadFailed -> R.string.settings_update_error_download
                    AppUpdateFailureKind.ChecksumMismatch -> R.string.settings_update_error_checksum
                    AppUpdateFailureKind.PermissionDenied -> R.string.settings_update_error_permission
                    AppUpdateFailureKind.InstallLaunchFailed -> R.string.settings_update_error_install
                }
                Text(
                    stringResource(messageRes),
                    style = LiNEBREAKTextStyles.subheadline,
                    color = colors.danger,
                    textAlign = TextAlign.Center,
                )
                when (stage.kind) {
                    AppUpdateFailureKind.CheckFailed -> LiNEBREAKPrimaryButton(
                        text = stringResource(R.string.settings_update_check_action),
                        onClick = onCheck,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AppUpdateFailureKind.DownloadFailed,
                    AppUpdateFailureKind.ChecksumMismatch -> LiNEBREAKPrimaryButton(
                        text = stringResource(R.string.settings_update_download_action),
                        onClick = onDownload,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AppUpdateFailureKind.PermissionDenied -> LiNEBREAKPrimaryButton(
                        text = stringResource(R.string.settings_update_allow_permission_action),
                        onClick = onAllowUnknownSources,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AppUpdateFailureKind.InstallLaunchFailed -> LiNEBREAKPrimaryButton(
                        text = stringResource(R.string.settings_update_install_action),
                        onClick = onConfirmInstall,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (showLater) {
                    LiNEBREAKSecondaryButton(
                        text = stringResource(R.string.settings_update_later_action),
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        Spacer(Modifier.height(2.dp))
    }
}

@Composable
internal fun ReleaseNotesBox(notes: String) {
    if (notes.isBlank()) return
    val colors = LiNEBREAKTheme.colors
    val scroll = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.inlineCodeFill, RoundedCornerShape(LiNEBREAKRadius.card))
            .border(1.dp, colors.border, RoundedCornerShape(LiNEBREAKRadius.card))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            stringResource(R.string.settings_update_whats_new_header),
            style = LiNEBREAKTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
            color = colors.secondaryText,
        )
        Text(
            notes,
            style = LiNEBREAKTextStyles.footnote,
            color = colors.text,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 160.dp)
                .verticalScroll(scroll),
        )
    }
}

/**
 * Animated linear progress bar supporting both smooth determinate progress (with an animated
 * highlight sweep over the active bar) and an indeterminate sliding indicator during check/verify.
 */
@Composable
fun AnimatedUpdateProgressBar(
    progress: Float?,
    modifier: Modifier = Modifier,
) {
    val colors = LiNEBREAKTheme.colors
    val reducedMotion = rememberReduceMotion()
    val targetFraction = progress?.coerceIn(0f, 1f)
    val animatedFraction by animateFloatAsState(
        targetValue = targetFraction ?: 0f,
        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 220),
        label = "updateDownloadFraction",
    )
    val transition = rememberInfiniteTransition(label = "updateProgressMotion")
    val sheenPhase by transition.animateFloat(
        initialValue = -0.35f,
        targetValue = 1.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1250, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "updateSheenPhase",
    )
    val indeterminatePhase by transition.animateFloat(
        initialValue = -0.42f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "updateIndeterminatePhase",
    )
    val semanticsModifier = Modifier.semantics {
        progressBarRangeInfo = if (targetFraction == null) {
            ProgressBarRangeInfo.Indeterminate
        } else {
            ProgressBarRangeInfo(animatedFraction, 0f..1f)
        }
    }

    Canvas(
        modifier = modifier
            .height(10.dp)
            .clip(CircleShape)
            .background(colors.inlineCodeFill, CircleShape)
            .border(0.5.dp, colors.border, CircleShape)
            .then(semanticsModifier),
    ) {
        val radius = CornerRadius(size.height / 2f, size.height / 2f)
        if (targetFraction == null) {
            if (reducedMotion) {
                drawRoundRect(
                    color = colors.accent.copy(alpha = 0.55f),
                    cornerRadius = radius,
                )
            } else {
                val segmentWidth = size.width * 0.42f
                val startX = indeterminatePhase * size.width
                val clippedStart = startX.coerceIn(0f, size.width)
                val clippedEnd = (startX + segmentWidth).coerceIn(0f, size.width)
                if (clippedEnd > clippedStart) {
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            0f to colors.accent.copy(alpha = 0.45f),
                            0.5f to colors.accent,
                            1f to colors.accent.copy(alpha = 0.45f),
                            startX = startX,
                            endX = startX + segmentWidth,
                        ),
                        topLeft = Offset(clippedStart, 0f),
                        size = Size(clippedEnd - clippedStart, size.height),
                        cornerRadius = radius,
                    )
                }
            }
            return@Canvas
        }

        val fillWidth = size.width * animatedFraction
        if (fillWidth > 0f) {
            drawRoundRect(
                color = colors.accent,
                topLeft = Offset.Zero,
                size = Size(fillWidth, size.height),
                cornerRadius = radius,
            )
            if (!reducedMotion && animatedFraction in 0.02f..0.999f) {
                val sheenWidth = maxOf(fillWidth * 0.45f, size.height * 2f)
                val sheenStart = sheenPhase * fillWidth - sheenWidth / 2f
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        0f to Color.Transparent,
                        0.5f to Color.White.copy(alpha = 0.34f),
                        1f to Color.Transparent,
                        startX = sheenStart,
                        endX = sheenStart + sheenWidth,
                    ),
                    topLeft = Offset.Zero,
                    size = Size(fillWidth, size.height),
                    cornerRadius = radius,
                )
            }
        }
    }
}

private fun AppUpdateStage.versionTransition(): Pair<String, String>? = when (this) {
    is AppUpdateStage.Available -> currentVersion to release.version
    is AppUpdateStage.Downloading -> currentVersion to release.version
    is AppUpdateStage.Verifying -> currentVersion to release.version
    is AppUpdateStage.ReadyToInstall -> currentVersion to release.version
    is AppUpdateStage.NeedsInstallPermission -> currentVersion to release.version
    is AppUpdateStage.Installing -> currentVersion to release.version
    is AppUpdateStage.Failed -> release?.let { currentVersion to it.version }
    AppUpdateStage.Idle,
    AppUpdateStage.Checking,
    is AppUpdateStage.UpToDate -> null
}
