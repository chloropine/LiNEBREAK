package cc.linebreak.server.model

import cc.linebreak.core.ui.appFormattingLocale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.text.NumberFormat
import java.util.Locale

class RequestReviewTests {
    @Test fun typedNumbersReadMidEntryTextAndLocaleSeparators() {
        val us = Locale.forLanguageTag("en-US")
        val de = Locale.forLanguageTag("de-DE")
        val fr = Locale.forLanguageTag("fr-FR")
        assertEquals(LiNEBREAKFormValue.Number(1.0), LiNEBREAKFormValue.typedNumber("1.", us))
        assertEquals(LiNEBREAKFormValue.Number(1.5), LiNEBREAKFormValue.typedNumber("1.5", us))
        assertEquals(LiNEBREAKFormValue.Number(1234.5), LiNEBREAKFormValue.typedNumber("1,234.5", us))
        assertEquals(LiNEBREAKFormValue.Number(1.0), LiNEBREAKFormValue.typedNumber("1,", de))
        assertEquals(LiNEBREAKFormValue.Number(1234.5), LiNEBREAKFormValue.typedNumber("1.234,5", de))
        assertEquals(LiNEBREAKFormValue.Number(1234.5), LiNEBREAKFormValue.typedNumber(NumberFormat.getInstance(fr).format(1234.5), fr))
        assertEquals(LiNEBREAKFormValue.Number(1234.5), LiNEBREAKFormValue.typedNumber(NumberFormat.getInstance(appFormattingLocale()).format(1234.5)))
        assertNull(LiNEBREAKFormValue.typedNumber("", us))
        assertNull(LiNEBREAKFormValue.typedNumber("abc", us))
    }
}
