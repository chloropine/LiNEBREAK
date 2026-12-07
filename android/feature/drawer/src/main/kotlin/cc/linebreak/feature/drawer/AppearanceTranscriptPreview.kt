package cc.linebreak.feature.drawer

import cc.linebreak.core.strings.localized
import cc.linebreak.feature.media.TranscriptMetrics
import cc.linebreak.feature.transcript.LocalTranscriptLayoutTuning
import cc.linebreak.feature.transcript.LocalTranscriptRowContext
import cc.linebreak.feature.transcript.RowProps
import cc.linebreak.feature.transcript.TranscriptDisclosureState
import cc.linebreak.feature.transcript.TranscriptEntry
import cc.linebreak.feature.transcript.TranscriptLayoutTuning
import cc.linebreak.feature.transcript.TranscriptRowContext
import cc.linebreak.feature.transcript.user.TranscriptMessageRow
import cc.linebreak.feature.transcript.user.UserMessageRun
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.LiNEBREAKTranscriptItem
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

/**
 * The real transcript rows behind Settings › Appearance › Themes: a user bubble and an assistant
 * Markdown reply with inline code and a code band, drawn by `TranscriptMessageRow` at real
 * transcript spacing. `:feature:settings` sits beside `:feature:transcript`, so Home provides this
 * through `LocalAppearanceTranscriptPreview`; Settings themes it, caps its type and labels it.
 */
internal val AppearanceTranscriptPreviewRows: @Composable () -> Unit = {
    val disclosure = remember { TranscriptDisclosureState() }
    val context = remember(disclosure) {
        TranscriptRowContext(server = previewServer, sessionID = null, directory = null, disclosure = disclosure, send = {})
    }
    CompositionLocalProvider(
        LocalTranscriptRowContext provides context,
        LocalTranscriptLayoutTuning provides previewTuning,
    ) {
        Column(Modifier.fillMaxWidth()) {
            previewEntries.forEach { entry ->
                TranscriptMessageRow(
                    rowID = entry.id,
                    entry = entry,
                    queued = null,
                    failure = null,
                    deliveryNote = null,
                    props = RowProps(),
                    run = UserMessageRun.alone,
                    revealArrival = null,
                    // At the readable width on a wider window.
                    modifier = Modifier
                        .fillMaxWidth()
                        .wrapContentWidth()
                        .widthIn(max = TranscriptMetrics.readableColumnWidth)
                        .fillMaxWidth()
                        .padding(horizontal = TranscriptMetrics.contentGutter),
                )
            }
        }
    }
}

private val previewServer = LiNEBREAKServer(url = "http://127.0.0.1:4096", username = "", password = "")

private val previewTuning = TranscriptLayoutTuning()

private val previewEntries: List<TranscriptEntry>
    get() = listOf(
    TranscriptEntry.UserGroup(
        groupID = "msg_preview_user",
        items = listOf(
            LiNEBREAKTranscriptItem.UserText(
                id = "msg_preview_user",
                text = localized(R.string.drawer_appearance_preview_user_text),
            ),
        ),
        startsTurn = false,
    ),
    TranscriptEntry.Single(
        LiNEBREAKTranscriptItem.AssistantMarkdown(
            id = "msg_preview_assistant",
            text = localized(R.string.drawer_appearance_preview_assistant_text) + "\n\n" + """
                |```swift
                |struct SessionSummary: Equatable {
                |  var title: String
                |  var isRunning: Bool
                |  var detail = "A deliberately long line to inspect horizontal scrolling on a narrow phone display"
                |}
                |```
            """.trimMargin(),
        ),
    ),
)
