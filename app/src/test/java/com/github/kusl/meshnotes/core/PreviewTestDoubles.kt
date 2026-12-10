package com.github.kusl.meshnotes.core

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Saved HTML pages from src/test/resources/fixtures. */
object HtmlFixtures {
    fun bytes(name: String): ByteArray =
        (HtmlFixtures::class.java.getResourceAsStream("/fixtures/$name") ?: error("Missing fixture $name")).use { it.readBytes() }

    val youtube: ByteArray get() = bytes("youtube-watch.html")
    val github: ByteArray get() = bytes("github-repo.html")
    val noMeta: ByteArray get() = bytes("no-meta.html")
}

/** DNS from a table; IP literals resolve to themselves; anything else is unknown (offline). */
class FakeDns(private val table: Map<String, List<String>> = emptyMap()) : DnsResolver {
    val lookups = ArrayList<String>()

    override fun resolve(host: String): List<InetAddress> {
        lookups += host
        val names = table[host.lowercase()]
        if (names != null) return names.map { InetAddress.getByName(it) }
        if (host.all { it.isDigit() || it == '.' } || ':' in host) return listOf(InetAddress.getByName(host))
        throw UnknownHostException(host)
    }

    companion object {
        /** Public documentation-free addresses for the hosts the tests use. */
        val PUBLIC = FakeDns(
            mapOf(
                "www.youtube.com" to listOf("142.250.74.110", "2a00:1450:4001:82a::200e"),
                "youtube.com" to listOf("142.250.74.110"),
                "youtu.be" to listOf("142.250.74.111"),
                "i.ytimg.com" to listOf("142.250.74.118"),
                "github.com" to listOf("140.82.121.4"),
                "opengraph.githubassets.com" to listOf("185.199.108.133"),
                "example.org" to listOf("93.184.215.14"),
                "img.example.org" to listOf("93.184.215.15"),
                "rebind.example.org" to listOf("93.184.215.16", "10.0.0.7"),
                "metadata.example.org" to listOf("169.254.169.254"),
            ),
        )
    }
}

/**
 * Canned HTTP answers by exact URL, streamed through the same [BodyReader] the real transport
 * uses, so download limits are exercised. Never touches the network.
 */
class TestHttpTransport : HttpTransport {
    class Canned(val status: Int, val headers: Map<String, String>, val body: ByteArray, val error: Exception? = null)

    private val routes = HashMap<String, Canned>()
    val requests = ArrayList<String>()

    /** Bytes the last response actually handed to the reader. */
    var lastBytesRead = 0L
        private set

    fun page(url: String, body: ByteArray, type: String = "text/html; charset=utf-8") = apply { routes[url] = Canned(200, mapOf("Content-Type" to type), body) }
    fun image(url: String, body: ByteArray, type: String = "image/jpeg", declaredLength: Long? = null) = apply {
        routes[url] = Canned(200, buildMap { put("Content-Type", type); declaredLength?.let { put("Content-Length", it.toString()) } }, body)
    }
    fun redirect(from: String, to: String, status: Int = 301) = apply { routes[from] = Canned(status, mapOf("Location" to to), ByteArray(0)) }
    fun status(url: String, status: Int) = apply { routes[url] = Canned(status, mapOf("Content-Type" to "text/html"), "<html>error</html>".encodeToByteArray()) }
    fun timeout(url: String) = apply { routes[url] = Canned(0, emptyMap(), ByteArray(0), SocketTimeoutException("Read timed out")) }

    override fun get(request: HttpGet): HttpResult {
        val url = request.url.toString()
        requests += url
        val canned = routes[url] ?: return HttpResult(404, mapOf("Content-Type" to "text/html"), ByteArray(0))
        canned.error?.let { throw it }
        val counting = object : ByteArrayInputStream(canned.body) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) lastBytesRead += it }
            override fun read(): Int = super.read().also { if (it >= 0) lastBytesRead++ }
        }
        lastBytesRead = 0
        val length = canned.headers.entries.firstOrNull { it.key.equals("Content-Length", true) }?.value?.toLongOrNull()
        return HttpResult(canned.status, canned.headers, BodyReader.read(counting, request, length))
    }
}

/**
 * Deterministic stand-in for Android graphics: "transcodes" to a small fake WebP derived from the
 * source, refuses sources starting with "BAD", and reports pixel bombs the way the real one does.
 */
class FakeTranscoder : ImageTranscoder {
    var calls = 0

    override fun transcode(source: ByteArray): Thumbnail {
        calls++
        val text = source.copyOf(minOf(source.size, 16)).decodeToString()
        if (text.startsWith("BAD")) throw ImageException("Not a decodable image")
        if (text.startsWith("HUGE")) throw ImageException("Image is 20000 x 20000, over the limit")
        return Thumbnail(webpFor(source), 400, 225)
    }

    override fun isDecodable(bytes: ByteArray): Boolean = bytes.size >= 4 && bytes.copyOf(4).decodeToString() == "RIFF"

    companion object {
        fun webpFor(source: ByteArray): ByteArray = "RIFF".encodeToByteArray() + Hashes.sha256(source) + "WEBPVP8 ".encodeToByteArray()
    }
}
