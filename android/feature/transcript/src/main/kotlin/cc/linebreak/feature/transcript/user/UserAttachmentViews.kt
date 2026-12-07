package cc.linebreak.feature.transcript.user

import cc.linebreak.core.files.AttachmentFileType
import cc.linebreak.core.ui.LiNEBREAKIcon
import cc.linebreak.core.ui.LiNEBREAKIconSize
import cc.linebreak.core.ui.SFSymbol
import cc.linebreak.core.ui.drawerPanHorizontalScroller
import cc.linebreak.feature.media.mediaZoomSource
import cc.linebreak.feature.transcript.LocalTranscriptRowContext
import cc.linebreak.feature.transcript.R
import cc.linebreak.feature.transcript.TranscriptAction
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import cc.linebreak.core.ui.LiNEBREAKTextStyles
import cc.linebreak.core.ui.LiNEBREAKTheme
import cc.linebreak.feature.media.FileAttachmentCard
import cc.linebreak.feature.media.FileAttachmentDetail
import cc.linebreak.feature.media.TranscriptImagePreview
import cc.linebreak.feature.media.TranscriptMetrics
import cc.linebreak.server.model.AgentFileReference
import cc.linebreak.server.model.LiNEBREAKImageAttachment
import cc.linebreak.server.model.LiNEBREAKTranscriptFile
import cc.linebreak.server.model.PastedText
import cc.linebreak.server.model.PastedTextSummary
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import cc.linebreak.core.ui.LiNEBREAKFonts
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The user bubble's colour. */
@Composable
internal fun cardFill(): Color = LiNEBREAKTheme.colors.userBubble

/**
 * Sent files on a user message, trailing like the message's images. An uploaded file opens in the
 * viewer from the server's copy.
 */
@Composable
internal fun TranscriptFileChips(
    files: List<LiNEBREAKTranscriptFile>,
    onOpen: ((AgentFileReference) -> Unit)?,
    trailingCorners: UserSurfaceCorners = UserSurfaceCorners.round,
    modifier: Modifier = Modifier,
) {
    // A row that fits sits at the end, one that doesn't starts at its first card.
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        val scroll = rememberScrollState()
        Row(
            Modifier.drawerPanHorizontalScroller(scroll).horizontalScroll(scroll),
            horizontalArrangement = Arrangement.spacedBy(TranscriptMetrics.clustered),
        ) {
            for (file in files) {
                val corners = if (file.id == files.last().id) trailingCorners else UserSurfaceCorners.round
                val text = file.text
                val summary = file.pasted
                if (text != null && summary != null) {
                    PastedTextCard(file.id, text, summary, corners)
                } else if (file.isUnavailable || (file.mediaHash != null && file.mediaViewerReference == null && file.path == null)) {
                    TranscriptMediaFileChip(file, corners)
                } else {
                    FileChip(file, onOpen, corners)
                }
            }
        }
    }
}

@Composable
private fun FileChip(file: LiNEBREAKTranscriptFile, onOpen: ((AgentFileReference) -> Unit)?, corners: UserSurfaceCorners) {
    val typeLabel = AttachmentFileType.label(file.name, file.mime)
    val ref = file.path?.let { AgentFileReference(it) } ?: file.mediaViewerReference
    val shape = corners.shape(TranscriptMetrics.cardCornerRadius)
    val open = if (onOpen != null && ref != null) ({ onOpen(ref) }) else null
    val attachedFileDescription = stringResource(R.string.transcript_attached_file_description, file.name)
    val openFileLabel = stringResource(R.string.transcript_file_open_click_label)
    FileAttachmentCard(
        name = file.name,
        symbolName = AttachmentFileType.symbolName(file.name, file.mime),
        modifier = Modifier
            .then(
                if (ref != null && open != null) {
                    Modifier.transcriptDragSource(
                        TranscriptDragPayload.AgentFile(ref, mime = file.mime, displayName = file.name),
                        cornerRadius = TranscriptMetrics.cardCornerRadius,
                    )
                } else Modifier,
            )
            .clip(shape)
            .background(cardFill(), shape)
            .then(if (open != null && ref != null) Modifier.mediaZoomSource(ref.zoomSourceID, TranscriptMetrics.cardCornerRadius)
                .clickable(onClickLabel = openFileLabel, onClick = open) else Modifier)
            .semantics(mergeDescendants = true) {
                contentDescription = attachedFileDescription
                stateDescription = typeLabel
            },
    ) { FileAttachmentDetail(typeLabel) }
}

/**
 * A long paste's card: its name, length and first lines fading out. A tap opens the whole text in
 * the Pasted Text viewer, zooming out of the card (its zoom source is `pasted-<file id>`); the
 * session presents it for [TranscriptAction.OpenPastedText].
 */
@Composable
internal fun PastedTextCard(id: String, text: String, summary: PastedTextSummary, corners: UserSurfaceCorners) {
    val shape = corners.shape(TranscriptMetrics.cardCornerRadius)
    val send = LocalTranscriptRowContext.current.send
    val sourceID = "pasted-$id"
    val open = { send(TranscriptAction.OpenPastedText(text, summary, sourceID)) }
    Column(
        Modifier
            .transcriptDragSource(TranscriptDragPayload.PastedText(text, PastedText.NAME), cornerRadius = TranscriptMetrics.cardCornerRadius)
            .width(240.dp)
            .clip(shape)
            .background(cardFill(), shape)
            .mediaZoomSource(sourceID, TranscriptMetrics.cardCornerRadius)
            .clickable(onClickLabel = stringResource(R.string.transcript_pasted_text_open_click_label), onClick = open)
            .padding(horizontal = TranscriptMetrics.standard, vertical = 10.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = PastedText.title
                stateDescription = summary.summary
                role = Role.Button
            },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            LiNEBREAKIcon("doc.plaintext", contentDescription = null, size = smallGlyph(LiNEBREAKTextStyles.subheadline) + 2.dp, tint = LiNEBREAKTheme.colors.secondaryText)
            Text(
                PastedText.title,
                style = LiNEBREAKTextStyles.subheadline.copy(fontWeight = FontWeight.Medium),
                color = LiNEBREAKTheme.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // The spacer gives way before the title does.
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                summary.length,
                style = LiNEBREAKTextStyles.caption1.copy(fontFeatureSettings = "tnum"),
                color = LiNEBREAKTheme.colors.secondaryText,
                maxLines = 1,
            )
        }
        // The text goes on past the card.
        Column(
            Modifier
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    drawRect(
                        Brush.verticalGradient(0.45f to Color.Black, 1f to Color.Black.copy(alpha = 0.25f)),
                        blendMode = BlendMode.DstIn,
                    )
                },
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            for (line in summary.preview) {
                Text(
                    line,
                    style = LiNEBREAKTextStyles.caption2.copy(fontFamily = LiNEBREAKFonts.monospace),
                    color = LiNEBREAKTheme.colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * A shared location's card: a map, its place and address, and its coordinates. Tapping opens the
 * maps link.
 */
@Composable
internal fun SharedLocationCard(
    location: SharedLocation,
    isPending: Boolean,
    corners: UserSurfaceCorners,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = location.place ?: location.address ?: stringResource(R.string.transcript_location_shared)
    val subtitle = if (location.place != null) location.address else null
    val openInMapsLabel = stringResource(R.string.transcript_location_open_in_maps)
    val locationDescription = if (subtitle != null) {
        stringResource(R.string.transcript_location_description_with_address, title, subtitle)
    } else {
        stringResource(R.string.transcript_location_description, title)
    }
    val shape = corners.shape(TranscriptMetrics.cardCornerRadius)
    val blue = Color(0xFF0A84FF)
    Column(
        modifier
            .width(260.dp)
            .graphicsLayer { alpha = if (isPending) 0.6f else 1f }
            .clip(shape)
            .background(cardFill())
            .clickable(onClickLabel = openInMapsLabel) { onOpen(location.googleMapsURL) }
            .clearAndSetSemantics {
                contentDescription = locationDescription
                role = Role.Button
                onClick(openInMapsLabel) { onOpen(location.googleMapsURL); true }
            },
    ) {
        // A still map under the pin. Android has no MapKit snapshot (the composer's
        // `LocationClient.snapshot` seam is empty too), so the tile and pin alone.
        Box(
            Modifier
                .fillMaxWidth()
                .height(120.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(16.dp).background(Color.White, CircleShape))
            LiNEBREAKIcon(SFSymbol.MappinCircleFill, contentDescription = null, size = LiNEBREAKIconSize.large, tint = Color(0xFFFF3B30))
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 0.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                LiNEBREAKIcon("location.fill", contentDescription = null, size = smallGlyph(LiNEBREAKTextStyles.caption1), tint = blue)
                Text(
                    title,
                    style = LiNEBREAKTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = LiNEBREAKTheme.colors.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (subtitle != null) {
                Text(subtitle, style = LiNEBREAKTextStyles.caption1, color = LiNEBREAKTheme.colors.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(
                location.coordinateText + (location.accuracyText?.let { " · $it" } ?: ""),
                style = LiNEBREAKTextStyles.caption2.copy(fontFamily = LiNEBREAKFonts.monospace),
                color = LiNEBREAKTheme.colors.tertiaryText,
                maxLines = 1,
            )
        }
    }
}

/**
 * A message's images, trailing: 200 alone, 130 each when several; up to three fit the column, more
 * scroll, starting at the first image.
 */
@Composable
internal fun UserMessageImages(
    messageID: String?,
    images: List<LiNEBREAKImageAttachment>,
    isPending: Boolean,
    trailing: UserSurfaceCorners,
    onPreview: (TranscriptImagePreview) -> Unit,
    modifier: Modifier = Modifier,
) {
    val side = if (images.size > 1) 130.dp else 200.dp
    val strip: @Composable (Modifier) -> Unit = { stripModifier ->
        Row(stripModifier, horizontalArrangement = Arrangement.spacedBy(TranscriptMetrics.clustered)) {
            // By position: a steering message's images are the phone's copies (local IDs) until
            // it's delivered, and keeping the views through that swap lets them undim and move.
            images.forEachIndexed { index, attachment ->
                // Only the strip's trailing image meets the run's other surfaces.
                val corners = if (index == images.size - 1) trailing else UserSurfaceCorners.round
                UserImageAttachmentTile(messageID, images, attachment, index, side, corners, isPending, onPreview)
            }
        }
    }
    Box(
        modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = if (isPending) 0.6f else 1f },
        contentAlignment = Alignment.CenterEnd,
    ) {
        // A strip that fits sits at the end, one that doesn't starts at its first image.
        if (images.size <= 3) {
            strip(Modifier)
        } else {
            val scroll = rememberScrollState()
            strip(Modifier.drawerPanHorizontalScroller(scroll).horizontalScroll(scroll))
        }
    }
}
