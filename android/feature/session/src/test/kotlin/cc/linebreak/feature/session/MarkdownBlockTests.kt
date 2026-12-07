package cc.linebreak.feature.session

import cc.linebreak.core.ui.AppTheme
import cc.linebreak.core.ui.LiNEBREAKColors
import org.junit.Assert.assertEquals
import org.junit.Test

/** `.primary`/`.secondary` are the palette's text and secondary text. */
class MarkdownBlockTests {
    @Test
    fun increaseContrastUsesSecondaryOnHeaderProjectLine() {
        for (theme in listOf(AppTheme.System, AppTheme.LiNEBREAK)) {
            for (isDark in listOf(false, true)) {
                val standard = LiNEBREAKColors.resolve(theme, isDark, highContrast = false)
                assertEquals(standard.text.copy(alpha = 0.75f), headerProjectColor(standard))
                val increased = LiNEBREAKColors.resolve(theme, isDark, highContrast = true)
                assertEquals(increased.secondaryText, headerProjectColor(increased))
            }
        }
    }
}
