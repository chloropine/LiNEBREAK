package cc.linebreak.feature.transcript.links

import cc.linebreak.feature.media.LinkTextBlock
import cc.linebreak.feature.media.LinkTextRun
import cc.linebreak.feature.transcript.markdown.InlineText
import cc.linebreak.feature.transcript.markdown.LiNEBREAKMarkdownBlock

// The block type is this module's, above media, so the transcript maps each block into media's
// link-bearing text first.

/** The block's link-bearing text, as media's link readers take it. */
fun LiNEBREAKMarkdownBlock.linkTextBlock(): LinkTextBlock = when (val kind = kind) {
    is LiNEBREAKMarkdownBlock.Kind.Paragraph -> LinkTextBlock(id, prose = kind.text.linkTextRuns())
    is LiNEBREAKMarkdownBlock.Kind.NumberedItem -> LinkTextBlock(id, prose = kind.text.linkTextRuns())
    is LiNEBREAKMarkdownBlock.Kind.ListItem -> LinkTextBlock(id, prose = kind.text.linkTextRuns())
    is LiNEBREAKMarkdownBlock.Kind.Blockquote -> LinkTextBlock(id, prose = kind.text.linkTextRuns())
    is LiNEBREAKMarkdownBlock.Kind.Heading -> LinkTextBlock(id, prose = kind.text.linkTextRuns())
    is LiNEBREAKMarkdownBlock.Kind.Table -> LinkTextBlock(id, cells = (kind.header + kind.rows.flatten()).map { it.linkTextRuns() })
    else -> LinkTextBlock(id)
}

fun List<LiNEBREAKMarkdownBlock>.linkTextBlocks(): List<LinkTextBlock> = map { it.linkTextBlock() }

private fun InlineText.linkTextRuns(): List<LinkTextRun> = runs.map { LinkTextRun(it.text, it.link, it.code) }
