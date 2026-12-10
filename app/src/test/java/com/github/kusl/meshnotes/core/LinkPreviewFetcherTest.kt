package com.github.kusl.meshnotes.core

import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LinkPreviewFetcherTest {
    private val youtubeUrl = "https://www.youtube.com/watch?v=IKiKCSvWaEw"
    private val githubUrl = "https://github.com/kusl/mesh-notes"
    private val ytImage = "https://i.ytimg.com/vi/IKiKCSvWaEw/maxresdefault.jpg"
    private val ghImage = "https://opengraph.githubassets.com/7c4e3f0b2a1d9e8f/kusl/mesh-notes"

    private val transport = TestHttpTransport()
    private val transcoder = FakeTranscoder()
    private fun fetcher(dns: DnsResolver = FakeDns.PUBLIC, limits: LinkPreviewFetcher.Limits = LinkPreviewFetcher.Limits()) =
        LinkPreviewFetcher(dns, PublicAddressPolicy, transport, transcoder, { 1_765_000_123_000L }, limits)

    private fun refused(url: String, permanent: Boolean, fragment: String? = null, f: LinkPreviewFetcher = fetcher()) {
        try {
            f.fetch(url)
            fail("Expected $url to fail")
        } catch (e: FetchException) {
            assertEquals(e.message, permanent, e.permanent)
            if (fragment != null) assertTrue(e.message, e.message!!.contains(fragment))
        }
    }

    @Test
    fun `YouTube and GitHub pages give full previews with thumbnails`() {
        transport.page(youtubeUrl, HtmlFixtures.youtube).image(ytImage, "JPEG-yt".encodeToByteArray())
        transport.page(githubUrl, HtmlFixtures.github).image(ghImage, "PNG-gh".encodeToByteArray(), "image/png")
        val yt = fetcher().fetch(youtubeUrl)
        assertEquals("Mesh networking explained: notes that travel phone to phone", yt.content.title)
        assertEquals("YouTube", yt.content.siteName)
        assertEquals("youtube.com", yt.content.domain)
        assertNull(yt.content.resolvedUrl)
        assertEquals(1_765_000_123_000L, yt.content.fetchedAtMs)
        val thumb = yt.thumbnail!!
        assertEquals(PreviewImage(thumb.sha256, thumb.webp.size.toLong(), 400, 225), yt.content.image)

        val gh = fetcher().fetch(githubUrl)
        assertEquals("GitHub - kusl/mesh-notes: Offline-first Android notes with signed, mesh-relayed records", gh.content.title)
        assertEquals("github.com", gh.content.domain)
        assertNotNull(gh.content.image)
        assertTrue(gh.content.description!!.length <= PreviewContent.MAX_DESCRIPTION)
    }

    @Test
    fun `the domain comes from where redirects ended, never from og url`() {
        val short = "https://youtu.be/IKiKCSvWaEw"
        val lying = HtmlFixtures.youtube.decodeToString().replace(
            "<meta property=\"og:url\" content=\"https://www.youtube.com/watch?v=IKiKCSvWaEw\">",
            "<meta property=\"og:url\" content=\"https://bank.example.com/login\">",
        ).encodeToByteArray()
        transport.redirect(short, youtubeUrl).page(youtubeUrl, lying)
        val preview = fetcher().fetch(short)
        assertEquals(short, preview.content.url)
        assertEquals(youtubeUrl, preview.content.resolvedUrl)
        assertEquals("youtube.com", preview.content.domain)
    }

    @Test
    fun `relative images resolve against the final URL and http images are refused`() {
        transport.page("https://example.org/a", "<head><meta property=og:image content=/pics/1.jpg></head>".encodeToByteArray())
            .image("https://example.org/pics/1.jpg", "JPEG".encodeToByteArray())
        assertNotNull(fetcher().fetch("https://example.org/a").content.image)
        transport.page("https://example.org/b", "<head><meta property=og:image content=http://img.example.org/1.jpg><title>B</title></head>".encodeToByteArray())
        val b = fetcher().fetch("https://example.org/b")
        assertEquals("B", b.content.title)
        assertNull(b.content.image)
        assertFalse(transport.requests.any { it.startsWith("http://") })
    }

    @Test
    fun `pages without metadata still give a card with the domain`() {
        transport.page("https://example.org/plain", HtmlFixtures.noMeta)
        val p = fetcher().fetch("https://example.org/plain")
        assertNull(p.content.title)
        assertNull(p.content.description)
        assertNull(p.content.image)
        assertEquals("example.org", p.content.domain)
    }

    @Test
    fun `dead links, timeouts and non-HTML fail with the right kind of error`() {
        transport.status("https://example.org/gone", 404)
        refused("https://example.org/gone", permanent = true, fragment = "404")
        transport.status("https://example.org/busy", 503)
        refused("https://example.org/busy", permanent = false, fragment = "503")
        transport.timeout("https://example.org/slow")
        refused("https://example.org/slow", permanent = false, fragment = "Timed out")
        refused("https://nowhere.example.net/", permanent = false, fragment = "resolve")
        transport.page("https://example.org/file.pdf", "%PDF".encodeToByteArray(), "application/pdf")
        refused("https://example.org/file.pdf", permanent = true, fragment = "Not an HTML page")
        refused("http://example.org/", permanent = true)
    }

    @Test
    fun `private and special addresses are refused before connecting`() {
        val targets = listOf("127.0.0.1", "169.254.169.254", "10.0.0.1", "100.64.0.1", "[fc00::1]", "[::ffff:127.0.0.1]", "[::1]", "0.0.0.0", "192.168.1.1", "172.16.5.5", "[fe80::1]", "224.0.0.1")
        for (t in targets) refused("https://$t/", permanent = true, fragment = "non-public")
        refused("https://metadata.example.org/latest", permanent = true, fragment = "169.254.169.254")
        // One bad address among good ones is enough to refuse: no DNS rebinding games.
        refused("https://rebind.example.org/", permanent = true, fragment = "10.0.0.7")
        assertTrue("No request may reach a refused host", transport.requests.isEmpty())
    }

    @Test
    fun `redirects to private addresses are refused at the hop`() {
        val targets = listOf("127.0.0.1", "169.254.169.254", "10.0.0.1", "100.64.0.1", "[fc00::1]", "[::ffff:127.0.0.1]")
        for ((i, t) in targets.withIndex()) {
            val start = "https://example.org/r$i"
            transport.redirect(start, "https://$t/admin")
            refused(start, permanent = true, fragment = "non-public")
        }
        assertEquals(targets.size, transport.requests.size) // only the public first hops were requested
    }

    @Test
    fun `redirect hops must stay on https, the standard port and without credentials`() {
        transport.redirect("https://example.org/1", "http://example.org/plain")
        refused("https://example.org/1", permanent = true, fragment = "https")
        transport.redirect("https://example.org/2", "https://example.org:8443/x")
        refused("https://example.org/2", permanent = true, fragment = "port")
        transport.redirect("https://example.org/3", "https://user:pw@example.org/x")
        refused("https://example.org/3", permanent = true, fragment = "password")
        transport.status("https://example.org/4", 302)
        refused("https://example.org/4", permanent = true, fragment = "Location")
    }

    @Test
    fun `at most five redirects`() {
        for (i in 0 until 6) transport.redirect("https://example.org/hop$i", "https://example.org/hop${i + 1}")
        transport.page("https://example.org/hop6", HtmlFixtures.noMeta)
        refused("https://example.org/hop0", permanent = true, fragment = "redirects")
        transport.requests.clear()
        assertEquals("example.org", fetcher().fetch("https://example.org/hop1").content.domain)
        assertEquals(6, transport.requests.size)
    }

    @Test
    fun `oversized HTML is read only up to the cap`() {
        val huge = ("<html><head><title>Big</title>" + "<meta name=filler content=x>".repeat(100_000)).encodeToByteArray()
        assertTrue(huge.size > 2 * 1024 * 1024)
        transport.page("https://example.org/huge", huge)
        val p = fetcher().fetch("https://example.org/huge")
        assertEquals("Big", p.content.title)
        assertTrue("read ${transport.lastBytesRead}", transport.lastBytesRead <= 512 * 1024 + 16 * 1024)
    }

    @Test
    fun `oversized, undecodable and pixel-bomb images leave a preview without a thumbnail`() {
        fun pageWith(img: String) = "<head><title>T</title><meta property=og:image content=$img></head>".encodeToByteArray()
        transport.page("https://example.org/p1", pageWith("https://img.example.org/big.jpg"))
            .image("https://img.example.org/big.jpg", ByteArray(6 * 1024 * 1024))
        transport.page("https://example.org/p2", pageWith("https://img.example.org/lying.jpg"))
            .image("https://img.example.org/lying.jpg", "JPEG".encodeToByteArray(), declaredLength = 50L * 1024 * 1024)
        transport.page("https://example.org/p3", pageWith("https://img.example.org/bad.jpg"))
            .image("https://img.example.org/bad.jpg", "BAD-bytes".encodeToByteArray())
        transport.page("https://example.org/p4", pageWith("https://img.example.org/bomb.png"))
            .image("https://img.example.org/bomb.png", "HUGE-png".encodeToByteArray())
        transport.page("https://example.org/p5", pageWith("https://img.example.org/html"))
            .image("https://img.example.org/html", "<html>".encodeToByteArray(), "text/html")
        for (i in 1..5) {
            val p = fetcher().fetch("https://example.org/p$i")
            assertEquals("T", p.content.title)
            assertNull("p$i", p.content.image)
            assertNull(p.thumbnail)
        }
    }

    @Test
    fun `hostile metadata is cleaned and bounded`() {
        val html = "<head><title>${"T".repeat(1000)}</title><meta name=description content=\"a\u0000b‮ c\n\n d\"></head>"
        transport.page("https://example.org/h", html.encodeToByteArray())
        val c = fetcher().fetch("https://example.org/h").content
        assertEquals(PreviewContent.MAX_TITLE, c.title!!.length)
        assertEquals("ab c d", c.description)
    }

    @Test
    fun `the address policy covers the special ranges`() {
        fun allowed(a: String) = PublicAddressPolicy.isAllowed(InetAddress.getByName(a))
        for (bad in listOf("127.0.0.1", "127.255.0.9", "10.1.2.3", "172.31.255.255", "192.168.0.1", "169.254.169.254", "100.64.0.1", "100.127.255.255", "0.0.0.0", "224.0.0.251", "255.255.255.255", "::", "::1", "fe80::1", "fc00::1", "fd12:3456::1", "ff02::fb", "::ffff:10.0.0.1", "64:ff9b::a00:1", "2002:a00:1::1", "2001:db8::1")) {
            assertFalse(bad, allowed(bad))
        }
        for (good in listOf("93.184.215.14", "172.32.0.1", "100.128.0.1", "1.1.1.1", "2a00:1450:4001:82a::200e", "64:ff9b::808:808")) {
            assertTrue(good, allowed(good))
        }
        // An IPv4-mapped address kept as IPv6 (Java usually converts these to IPv4) is still checked.
        val mapped = Inet6Address.getByAddress(null, ByteArray(16).also { it[10] = -1; it[11] = -1; it[12] = 127; it[15] = 1 }, null)
        assertFalse(PublicAddressPolicy.isAllowed(mapped))
    }

    @Test
    fun `URL syntax rules`() {
        fun bad(url: String) = try {
            UrlPolicy.check(URI(url)); false
        } catch (e: FetchException) {
            e.permanent
        }
        assertTrue(bad("http://example.org/"))
        assertTrue(bad("https:///nohost"))
        assertTrue(bad("https://a:b@example.org/"))
        assertTrue(bad("https://example.org:444/"))
        assertFalse(bad("https://example.org:443/"))
        assertFalse(bad("HTTPS://example.org/"))
    }
}
