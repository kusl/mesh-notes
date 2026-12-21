package com.github.kusl.meshnotes.core

import com.github.kusl.meshnotes.share.ShareInbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedTextTest {
    @Test
    fun aBareLinkBecomesTheNote() {
        assertEquals("https://youtu.be/abc", SharedText.draft(null, "  https://youtu.be/abc \n"))
    }

    @Test
    fun aTitleGoesAboveTheLink() {
        assertEquals("A video\nhttps://youtu.be/abc", SharedText.draft("A video", "https://youtu.be/abc"))
    }

    @Test
    fun aTitleAlreadyInTheTextIsNotRepeated() {
        assertEquals("A video https://youtu.be/abc", SharedText.draft("A video", "A video https://youtu.be/abc"))
    }

    @Test
    fun aSubjectAloneIsKept() {
        assertEquals("Just a title", SharedText.draft("Just a title", null))
    }

    @Test
    fun nothingSharedGivesNoDraft() {
        assertNull(SharedText.draft(null, null))
        assertNull(SharedText.draft("  ", "\n"))
    }

    @Test
    fun longTextIsCutToTheNoteLimit() {
        assertEquals(Records.MAX_TEXT_LENGTH, SharedText.draft(null, "x".repeat(Records.MAX_TEXT_LENGTH + 50))!!.length)
    }

    @Test
    fun cuttingTextNeverSplitsAnEmoji() {
        val text = "x".repeat(Records.MAX_TEXT_LENGTH - 1) + "\uD83D\uDE00" // one emoji straddling the limit
        val cut = Records.clampText(text)
        assertEquals(Records.MAX_TEXT_LENGTH - 1, cut.length)
        assertEquals(cut, SharedText.draft(null, text))
        assertEquals("ab", Records.clampText("ab", 5))
    }

    @Test
    fun sharedTextGoesAfterWhatWasTyped() {
        assertEquals("https://a", SharedText.append("  ", "https://a"))
        assertEquals("my thoughts\nhttps://a", SharedText.append("my thoughts\n\n", "https://a"))
    }

    @Test
    fun theInboxHandsTextOutOnceAndJoinsSharesThatArriveTogether() {
        val inbox = ShareInbox()
        inbox.offer("https://a")
        inbox.offer("https://b")
        assertEquals("https://a\nhttps://b", inbox.take())
        assertNull(inbox.take())
        assertNull(inbox.pending.value)
    }
}
