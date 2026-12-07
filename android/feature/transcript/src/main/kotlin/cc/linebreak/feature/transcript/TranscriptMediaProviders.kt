package cc.linebreak.feature.transcript

import cc.linebreak.core.dependencies.PasteboardClient
import cc.linebreak.core.dependencies.dependency
import cc.linebreak.core.haptics.Haptic
import cc.linebreak.core.haptics.HapticsClient
import cc.linebreak.feature.media.AgentFileMarkdown
import cc.linebreak.feature.media.LinkMenuAction
import cc.linebreak.feature.media.LinkShareSheet
import cc.linebreak.feature.media.LocalAgentFileMarkdown
import cc.linebreak.feature.media.OpenURLClient
import cc.linebreak.feature.transcript.markdown.LiNEBREAKMarkdownBlock
import cc.linebreak.feature.transcript.markdown.ui.InlineLinkStyle
import cc.linebreak.feature.transcript.markdown.ui.LocalInlineLinkStyle
import cc.linebreak.feature.transcript.markdown.ui.MarkdownBlocksView
import cc.linebreak.feature.transcript.markdown.ui.MarkdownLinks
import cc.linebreak.server.LiNEBREAKServer
import cc.linebreak.server.model.AgentFileReference
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * What `:feature:media` draws with the transcript's renderer, provided once at the app root:
 * Markdown files in the file viewer render as a reply does.
 */
@Composable
fun TranscriptMediaProviders(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalAgentFileMarkdown provides AgentFileMarkdownRenderer, content = content)
}

/**
 * A Markdown file's page: the document as history (no reveal), file cards rather than image
 * previews, links as written. File links push the file; web links open in the browser, and hold
 * menus act on the link here.
 */
private val AgentFileMarkdownRenderer: AgentFileMarkdown = { source, server, directory, onOpenFile ->
    AgentFileMarkdownDocument(source, server, directory, onOpenFile)
}

@Composable
private fun AgentFileMarkdownDocument(
    source: String,
    server: LiNEBREAKServer,
    directory: String?,
    onOpenFile: (AgentFileReference) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val blocks = remember(source) { LiNEBREAKMarkdownBlock.blocks(source) }
    val context = remember(server, directory, onOpenFile) {
        TranscriptRowContext(
            server = server,
            sessionID = null,
            directory = directory,
            disclosure = TranscriptDisclosureState(),
            send = { action -> perform(action, scope, onOpenFile) },
            imagePreviews = false,
        )
    }
    CompositionLocalProvider(
        LocalTranscriptRowContext provides context,
        LocalInlineLinkStyle provides InlineLinkStyle.Today,
    ) {
        MarkdownBlocksView(blocks, revealItem = null)
    }
}

/** The document's links and copies, outside a session. */
private fun perform(action: TranscriptAction, scope: CoroutineScope, onOpenFile: (AgentFileReference) -> Unit) {
    when (action) {
        is TranscriptAction.OpenFile -> onOpenFile(action.file)
        is TranscriptAction.LinkTapped -> {
            val file = MarkdownLinks.fileReference(action.url)
            if (file != null) onOpenFile(file) else scope.launch { dependency(OpenURLClient).open(action.url) }
        }
        is TranscriptAction.LinkMenu -> when (action.action) {
            LinkMenuAction.OpenInSafari -> scope.launch { dependency(OpenURLClient).openInBrowser(action.url) }
            LinkMenuAction.OpenInApp, LinkMenuAction.OpenInAppBrowser -> scope.launch { dependency(OpenURLClient).open(action.url) }
            LinkMenuAction.Copy -> scope.launch { dependency(PasteboardClient).setURL(action.url) }
            LinkMenuAction.Share -> dependency(LinkShareSheet).present(action.url)
            LinkMenuAction.OpenSession, LinkMenuAction.CopySessionID -> Unit
        }
        // A code block's Copy button (Android), as `SessionFeature` handles it in a session.
        is TranscriptAction.CopyTextTapped -> {
            if (action.text.isNotEmpty()) {
                dependency(HapticsClient).play(Haptic.tap)
                scope.launch { dependency(PasteboardClient).setString(action.text) }
            }
        }
        else -> Unit
    }
}
