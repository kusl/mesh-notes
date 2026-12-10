package com.github.kusl.meshnotes.core

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HtmlMetaTest {

    private fun parse(bytes: ByteArray) = HtmlMeta.parse(String(bytes, HtmlHead.charset(bytes, null)))

    @Test
    fun `a YouTube watch page gives Open Graph values, not script strings or body tags`() {
        val meta = parse(HtmlFixtures.youtube)
        assertEquals("Mesh networking explained: notes that travel phone to phone", meta.title)
        assertEquals(
            "A walk through offline-first sharing: signed notes, local Wi-Fi discovery and why nothing ever needs a server. Chapters, links & sources in the comments.",
            meta.description,
        )
        assertEquals("YouTube", meta.siteName)
        assertEquals(listOf("https://i.ytimg.com/vi/IKiKCSvWaEw/maxresdefault.jpg", "https://i.ytimg.com/vi/IKiKCSvWaEw/hqdefault.jpg"), meta.imageCandidates)
    }

    @Test
    fun `a GitHub repository page`() {
        val meta = parse(HtmlFixtures.github)
        assertEquals("GitHub - kusl/mesh-notes: Offline-first Android notes with signed, mesh-relayed records", meta.title)
        assertEquals("Offline-first Android notes with signed, mesh-relayed records - kusl/mesh-notes", meta.description)
        assertEquals("GitHub", meta.siteName)
        assertEquals("https://opengraph.githubassets.com/7c4e3f0b2a1d9e8f/kusl/mesh-notes", meta.imageCandidates.first())
    }

    @Test
    fun `Twitter cards come second and plain HTML last`() {
        val twitter = HtmlMeta.parse(
            """<head><title>Plain</title><meta name="description" content="plain desc">
               <meta name="twitter:title" content="Bird title"><meta name="twitter:description" content="Bird desc">
               <meta name="twitter:image" content="/img.png"></head>""",
        )
        assertEquals("Bird title", twitter.title)
        assertEquals("Bird desc", twitter.description)
        assertEquals(listOf("/img.png"), twitter.imageCandidates)
        val plain = HtmlMeta.parse("<HEAD><TITLE>Only &amp; plain</TITLE><META NAME=description CONTENT='Single quoted &#x27;desc&#39;'></HEAD>")
        assertEquals("Only & plain", plain.title)
        assertEquals("Single quoted 'desc'", plain.description)
        assertNull(plain.siteName)
    }

    @Test
    fun `missing tags give an empty result`() {
        val meta = parse(HtmlFixtures.noMeta)
        assertNull(meta.title)
        assertNull(meta.description)
        assertTrue(meta.imageCandidates.isEmpty())
        assertEquals(PageMeta(), HtmlMeta.parse(""))
        assertEquals(PageMeta(), HtmlMeta.parse("<<<>>> &&& <meta"))
    }

    @Test
    fun `comments, styles and unterminated junk don't confuse the scanner`() {
        val meta = HtmlMeta.parse(
            """<head><!-- <meta property="og:title" content="commented"> --><style>meta{}</style>
               <meta property="og:title" content="Real">
               <meta property="og:title" content="Second loses">
               <meta property="og:description" content="unterminated""",
        )
        assertEquals("Real", meta.title)
        assertEquals("unterminated", meta.description)
    }

    @Test
    fun `entities decode safely`() {
        assertEquals("<b> & \"q\" ' ©", HtmlEntities.decode("&lt;b&gt; &amp; &quot;q&quot; &#39; &copy;"))
        assertEquals("� � A", HtmlEntities.decode("&#0; &#xD800; &#65;"))
        assertEquals("&unknown; & &;", HtmlEntities.decode("&unknown; & &;"))
        assertEquals("😀", HtmlEntities.decode("&#x1F600;"))
    }

    @Test
    fun `the head reader stops at the end of the head or the cap`() {
        val page = ("<html><head><title>t</title></head><body>" + "x".repeat(100_000) + "</body></html>").encodeToByteArray()
        val read = HtmlHead.read(ByteArrayInputStream(page), 512 * 1024)
        assertTrue(read.bytes.size < 20_000)
        assertFalse(read.truncated)
        val endless = ("<html><head>" + "<meta name=x content=y>".repeat(50_000)).encodeToByteArray()
        val capped = HtmlHead.read(ByteArrayInputStream(endless), 64 * 1024)
        assertEquals(64 * 1024, capped.bytes.size)
        assertTrue(capped.truncated)
    }

    @Test
    fun `charsets come from the header, then the page, then UTF-8`() {
        val latin = "<meta charset=\"windows-1252\"><title>café</title>".toByteArray(Charsets.ISO_8859_1)
        assertEquals("windows-1252", HtmlHead.charset(latin, null).name().lowercase())
        assertEquals("ISO-8859-1", HtmlHead.charset(latin, "text/html; charset=ISO-8859-1").name())
        assertEquals("UTF-8", HtmlHead.charset("<title>x</title>".encodeToByteArray(), "text/html; charset=bogus-charset").name())
        assertEquals("café", HtmlMeta.parse(String(latin, HtmlHead.charset(latin, null))).title)
    }
}
