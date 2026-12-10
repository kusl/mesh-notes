package com.github.kusl.meshnotes.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkTextTest {

    private fun urls(text: String) = LinkText.find(text).map { it.url }

    @Test
    fun `http and https links are found, with sentence punctuation left out`() {
        assertEquals(listOf("https://example.org/a"), urls("See https://example.org/a."))
        assertEquals(listOf("https://example.org/a", "http://example.org/b"), urls("https://example.org/a, http://example.org/b!"))
        assertEquals(listOf("https://example.org/q?x=1&y=2"), urls("Is it https://example.org/q?x=1&y=2?"))
        assertEquals(listOf("https://example.org/x"), urls("(https://example.org/x)"))
        assertEquals(listOf("https://example.org/x"), urls("Quote: \"https://example.org/x\";"))
        assertEquals(listOf("HTTPS://EXAMPLE.ORG/Up"), urls("loud HTTPS://EXAMPLE.ORG/Up..."))
        assertEquals(listOf("https://example.org/end"), urls("https://example.org/end…"))
    }

    @Test
    fun `balanced brackets stay in the link`() {
        assertEquals(listOf("https://en.wikipedia.org/wiki/Mesh_(networking)"), urls("Read https://en.wikipedia.org/wiki/Mesh_(networking)."))
        assertEquals(listOf("https://en.wikipedia.org/wiki/Mesh_(networking)"), urls("(see https://en.wikipedia.org/wiki/Mesh_(networking))"))
        assertEquals(listOf("https://example.org/a[1]"), urls("https://example.org/a[1]"))
        assertEquals(listOf("https://example.org/a"), urls("[https://example.org/a]"))
    }

    @Test
    fun `spans index the original text, which is never changed`() {
        val text = "Two: https://github.com/kusl/mesh-notes and https://www.youtube.com/watch?v=IKiKCSvWaEw."
        val spans = LinkText.find(text)
        assertEquals(2, spans.size)
        for (s in spans) assertEquals(s.url, text.substring(s.start, s.end))
        assertEquals("https://www.youtube.com/watch?v=IKiKCSvWaEw", spans[1].url)
    }

    @Test
    fun `things that only look like links are not`() {
        assertEquals(emptyList<String>(), urls("https:// nothing"))
        assertEquals(emptyList<String>(), urls("ftp://example.org/file"))
        assertEquals(emptyList<String>(), urls("xhttps://example.org"))
        assertEquals(emptyList<String>(), urls("https://..."))
        assertEquals(emptyList<String>(), urls("plain words only"))
    }

    @Test
    fun `previews are for distinct https links only`() {
        val text = "http://plain.example.org https://example.org/a https://example.org/a. https://example.org/b"
        assertEquals(listOf("https://example.org/a", "https://example.org/b"), LinkText.previewUrls(text))
        val many = (1..20).joinToString(" ") { "https://example.org/$it" }
        assertEquals(LinkText.MAX_PREVIEWS_PER_NOTE, LinkText.previewUrls(many).size)
    }

    @Test
    fun `domains come from the host without www`() {
        assertEquals("youtube.com", LinkText.domain("https://www.youtube.com/watch?v=IKiKCSvWaEw"))
        assertEquals("github.com", LinkText.domain("https://GitHub.com/kusl/mesh-notes"))
        assertEquals("sub.example.org", LinkText.domain("https://sub.example.org"))
        assertNull(LinkText.domain("not a url"))
    }

    @Test
    fun `untrusted text is cleaned and bounded`() {
        assertEquals("a b c", TextSanitizer.clean("  a\n\tb\u0000\u0007  c  ", 50))
        assertEquals("evil", TextSanitizer.clean("e‮vi​l", 50))
        val long = TextSanitizer.clean("x".repeat(500), 200)
        assertEquals(200, long.length)
        assertTrue(long.endsWith("…"))
        // A surrogate pair is never split.
        val emoji = TextSanitizer.clean("a".repeat(198) + "😀😀", 200)
        assertTrue(emoji.length <= 200)
        assertTrue(!Character.isHighSurrogate(emoji[emoji.length - 2]))
        assertNull(TextSanitizer.cleanOrNull(" ​ ", 10))
    }
}
