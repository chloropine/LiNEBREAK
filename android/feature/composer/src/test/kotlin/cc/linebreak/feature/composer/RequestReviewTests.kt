package cc.linebreak.feature.composer

import cc.linebreak.server.model.LiNEBREAKFormOption
import cc.linebreak.server.model.LiNEBREAKFormValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The answer-reading helpers the dock owns. */
class RequestReviewTests {
    // MARK: Reading answers

    @Test fun dockAnswersReadOtherAndReadiness() {
        val options = listOf(LiNEBREAKFormOption(value = "Parking", label = "Parking"))
        assertEquals("7:50", RequestDockAnswer.customText(LiNEBREAKFormValue.Str("7:50"), options))
        assertEquals("", RequestDockAnswer.customText(LiNEBREAKFormValue.Str("Parking"), options))
        assertEquals("Sam", RequestDockAnswer.customText(LiNEBREAKFormValue.Strings(listOf("Parking", "Sam")), options))
        assertFalse(RequestDockAnswer.hasAnswer(LiNEBREAKFormValue.Str("  ")))
        assertFalse(RequestDockAnswer.hasAnswer(LiNEBREAKFormValue.Strings(emptyList())))
        assertFalse(RequestDockAnswer.hasAnswer(null))
        assertTrue(RequestDockAnswer.hasAnswer(LiNEBREAKFormValue.Strings(listOf("Parking"))))
        assertTrue(RequestDockAnswer.isSelected("true", LiNEBREAKFormValue.Boolean(true)))
    }
}
