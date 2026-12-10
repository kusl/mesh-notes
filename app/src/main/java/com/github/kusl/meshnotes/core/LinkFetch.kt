package com.github.kusl.meshnotes.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.util.Locale

/**
 * A preview that couldn't be fetched. [permanent] failures (a refused address, a dead link, a
 * page too big) are not retried; the rest (timeouts, no network, server errors) are.
 */
class FetchException(message: String, val permanent: Boolean, cause: Throwable? = null) : IOException(message, cause)

/** Hostname lookup, injectable so tests never touch real DNS. */
fun interface DnsResolver {
    fun resolve(host: String): List<InetAddress>
}

object SystemDns : DnsResolver {
    override fun resolve(host: String): List<InetAddress> = InetAddress.getAllByName(host).toList()
}

/** Which addresses the author's phone may contact for a preview. */
fun interface AddressPolicy {
    fun isAllowed(address: InetAddress): Boolean
}

/**
 * Public unicast only. Refuses loopback, link-local, private (RFC 1918), CGNAT, IPv6 unique
 * local, multicast, unspecified, documentation and reserved ranges, and IPv6 forms that embed an
 * IPv4 address (mapped, compatible, NAT64, 6to4) when the embedded address is refused.
 */
object PublicAddressPolicy : AddressPolicy {
    override fun isAllowed(address: InetAddress): Boolean = when (address) {
        is Inet4Address -> v4Allowed(address.address)
        is Inet6Address -> v6Allowed(address.address)
        else -> false
    }

    private fun v4Allowed(b: ByteArray): Boolean {
        val a0 = b[0].toInt() and 0xFF
        val a1 = b[1].toInt() and 0xFF
        val a2 = b[2].toInt() and 0xFF
        return when {
            a0 == 0 -> false // "this network", including 0.0.0.0
            a0 == 10 -> false
            a0 == 100 && a1 in 64..127 -> false // CGNAT 100.64.0.0/10
            a0 == 127 -> false
            a0 == 169 && a1 == 254 -> false // link-local, cloud metadata
            a0 == 172 && a1 in 16..31 -> false
            a0 == 192 && a1 == 168 -> false
            a0 == 192 && a1 == 0 && (a2 == 0 || a2 == 2) -> false // IETF protocol assignments, TEST-NET-1
            a0 == 198 && (a1 == 18 || a1 == 19) -> false // benchmarking
            a0 == 198 && a1 == 51 && a2 == 100 -> false // TEST-NET-2
            a0 == 203 && a1 == 0 && a2 == 113 -> false // TEST-NET-3
            a0 >= 224 -> false // multicast, reserved, broadcast
            else -> true
        }
    }

    private fun v6Allowed(b: ByteArray): Boolean {
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        val zeroTo = { n: Int -> (0 until n).all { b[it].toInt() == 0 } }
        return when {
            zeroTo(16) -> false // ::
            zeroTo(15) && b[15].toInt() == 1 -> false // ::1
            first == 0xFF -> false // multicast
            first == 0xFE && (second and 0xC0) == 0x80 -> false // fe80::/10 link-local
            first == 0xFE && (second and 0xC0) == 0xC0 -> false // fec0::/10 site-local
            (first and 0xFE) == 0xFC -> false // fc00::/7 unique local
            zeroTo(10) && (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF -> v4Allowed(b.copyOfRange(12, 16)) // ::ffff:a.b.c.d
            zeroTo(12) -> v4Allowed(b.copyOfRange(12, 16)) // ::a.b.c.d (deprecated compatible form)
            first == 0x00 && second == 0x64 && (b[2].toInt() and 0xFF) == 0xFF && (b[3].toInt() and 0xFF) == 0x9B -> v4Allowed(b.copyOfRange(12, 16)) // 64:ff9b::/96
            first == 0x20 && second == 0x02 -> v4Allowed(b.copyOfRange(2, 6)) // 6to4
            first == 0x20 && second == 0x01 && b[2].toInt() == 0 && b[3].toInt() == 0 -> false // Teredo
            first == 0x20 && second == 0x01 && (b[2].toInt() and 0xFF) == 0x0D && (b[3].toInt() and 0xFF) == 0xB8 -> false // documentation
            else -> true
        }
    }
}

/** The rules every URL and every redirect hop must pass before any connection is made. */
object UrlPolicy {
    fun parse(url: String): URI = try {
        URI(url)
    } catch (e: URISyntaxException) {
        throw FetchException("Not a valid URL", permanent = true, cause = e)
    }

    fun check(uri: URI) {
        if (!"https".equals(uri.scheme, ignoreCase = true)) throw FetchException("Only https:// links get previews", permanent = true)
        if (uri.host.isNullOrEmpty()) throw FetchException("The URL has no host", permanent = true)
        if (uri.rawUserInfo != null) throw FetchException("URLs with a user name or password are refused", permanent = true)
        if (uri.port != -1 && uri.port != 443) throw FetchException("Only the standard https port is allowed", permanent = true)
    }

    /** Resolves [host] and requires that every address it has is public. */
    fun resolveAllowed(host: String, dns: DnsResolver, policy: AddressPolicy): List<InetAddress> {
        val bare = host.removePrefix("[").removeSuffix("]")
        val addresses = try {
            dns.resolve(bare)
        } catch (e: UnknownHostException) {
            throw FetchException("Can't resolve $bare", permanent = false, cause = e)
        }
        if (addresses.isEmpty()) throw FetchException("$bare has no addresses", permanent = false)
        val refused = addresses.firstOrNull { !policy.isAllowed(it) }
        if (refused != null) throw FetchException("$bare resolves to a non-public address (${refused.hostAddress})", permanent = true)
        return addresses
    }
}

/** One GET, with no redirects followed. */
data class HttpGet(
    val url: URI,
    val accept: String,
    val maxBytes: Int,
    /** Stop reading once the HTML head has ended. */
    val stopAtHeadEnd: Boolean,
    /** Fail when the body is bigger than [maxBytes] rather than keeping the first [maxBytes]. */
    val rejectLarger: Boolean,
)

class HttpResult(val status: Int, headers: Map<String, String>, val body: ByteArray) {
    val headers: Map<String, String> = headers.mapKeys { it.key.lowercase(Locale.ROOT) }
    val contentType: String get() = headers["content-type"].orEmpty()
    val location: String? get() = headers["location"]
}

/** Makes the actual requests: `HttpsURLConnection` in the app, canned answers in tests. */
fun interface HttpTransport {
    fun get(request: HttpGet): HttpResult
}

/** Reads a response body within the limits of [request], whatever the transport. */
object BodyReader {
    fun read(input: InputStream, request: HttpGet, contentLength: Long?): ByteArray {
        if (request.rejectLarger && contentLength != null && contentLength > request.maxBytes) {
            throw FetchException("The response is $contentLength bytes, over ${request.maxBytes}", permanent = true)
        }
        if (request.stopAtHeadEnd) return HtmlHead.read(input, request.maxBytes).bytes
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            if (out.size() > request.maxBytes) {
                if (request.rejectLarger) throw FetchException("The response is over ${request.maxBytes} bytes", permanent = true)
                return out.toByteArray().copyOf(request.maxBytes)
            }
        }
        return out.toByteArray()
    }
}

class ImageException(message: String) : IOException(message)

/** A thumbnail ready to store: WebP bytes and their pixel size. */
class Thumbnail(val webp: ByteArray, val width: Int, val height: Int) {
    val sha256: String get() = Hex.encode(Hashes.sha256(webp))
}

/** Decoding, downscaling and WebP encoding, behind an interface so JVM tests can stand in for Android graphics. */
interface ImageTranscoder {
    /** A ~400 px wide WebP of [source], at most about 30 KB. Throws [ImageException] for anything unusable. */
    fun transcode(source: ByteArray): Thumbnail

    /** Whether [bytes] are an image this phone can decode (checked before storing a received blob). */
    fun isDecodable(bytes: ByteArray): Boolean
}

/** A fetched preview, not yet signed: the composer's draft or the queue's result. */
class FetchedPreview(val content: PreviewContent, val thumbnail: Thumbnail?)

/**
 * Fetches a preview for one `https://` URL, from the note author's phone only. Every URL and
 * every redirect hop is checked against [UrlPolicy] and every resolved address against
 * [policy] before a connection is made; HTML is read only up to the end of `<head>`; images are
 * size-capped, decoded defensively by [transcoder] and never kept in their original form.
 */
class LinkPreviewFetcher(
    private val dns: DnsResolver,
    private val policy: AddressPolicy,
    private val transport: HttpTransport,
    private val transcoder: ImageTranscoder,
    private val clock: () -> Long = System::currentTimeMillis,
    private val limits: Limits = Limits(),
) {
    data class Limits(val maxHtmlBytes: Int = 512 * 1024, val maxImageBytes: Int = 5 * 1024 * 1024, val maxRedirects: Int = 5)

    private val log = Logger("LinkFetch")

    fun fetch(url: String): FetchedPreview {
        if (!PreviewContent.isPreviewUrl(url) || url.length > PreviewContent.MAX_URL) throw FetchException("Only https:// links get previews", permanent = true)
        val (finalUri, page) = follow(UrlPolicy.parse(url), "text/html,application/xhtml+xml;q=0.9,*/*;q=0.1", limits.maxHtmlBytes, stopAtHeadEnd = true, rejectLarger = false)
        val type = page.contentType.lowercase(Locale.ROOT)
        if (type.isNotEmpty() && "html" !in type) throw FetchException("Not an HTML page ($type)", permanent = true)
        val meta = HtmlMeta.parse(String(page.body, HtmlHead.charset(page.body, page.contentType)))
        val thumbnail = image(finalUri, meta)
        val resolved = finalUri.toString().takeIf { it != url && it.length <= PreviewContent.MAX_URL && PreviewContent.isPreviewUrl(it) }
        val content = PreviewContent(
            url = url,
            resolvedUrl = resolved,
            fetchedAtMs = clock(),
            title = meta.title,
            description = meta.description,
            siteName = meta.siteName,
            image = thumbnail?.let { PreviewImage(it.sha256, it.webp.size.toLong(), it.width, it.height) },
        ).sanitized()
        log.i { "Preview for ${content.domain}: title ${content.title != null}, description ${content.description != null}, image ${thumbnail != null}" }
        return FetchedPreview(content, thumbnail)
    }

    /** The first usable https image, transcoded; null if there is none or none works. */
    private fun image(base: URI, meta: PageMeta): Thumbnail? {
        for (candidate in meta.imageCandidates.take(2)) {
            val uri = try {
                base.resolve(candidate.trim())
            } catch (e: IllegalArgumentException) {
                continue
            }
            if (!"https".equals(uri.scheme, ignoreCase = true)) continue
            try {
                val (_, response) = follow(uri, "image/webp,image/*;q=0.9", limits.maxImageBytes, stopAtHeadEnd = false, rejectLarger = true)
                val type = response.contentType.lowercase(Locale.ROOT)
                if (type.isNotEmpty() && !type.startsWith("image/")) throw ImageException("Not an image ($type)")
                return transcoder.transcode(response.body)
            } catch (e: IOException) {
                log.w { "Preview image skipped: ${e.message}" }
            }
        }
        return null
    }

    private fun follow(start: URI, accept: String, maxBytes: Int, stopAtHeadEnd: Boolean, rejectLarger: Boolean): Pair<URI, HttpResult> {
        var uri = start
        for (hop in 0..limits.maxRedirects) {
            UrlPolicy.check(uri)
            UrlPolicy.resolveAllowed(uri.host, dns, policy)
            val response = try {
                transport.get(HttpGet(uri, accept, maxBytes, stopAtHeadEnd, rejectLarger))
            } catch (e: FetchException) {
                throw e
            } catch (e: SocketTimeoutException) {
                throw FetchException("Timed out", permanent = false, cause = e)
            } catch (e: IOException) {
                throw FetchException("Network error: ${e.message}", permanent = false, cause = e)
            }
            when (response.status) {
                in 200..299 -> return uri to response
                301, 302, 303, 307, 308 -> {
                    val location = response.location?.trim() ?: throw FetchException("A redirect without a Location", permanent = true)
                    uri = try {
                        uri.resolve(location)
                    } catch (e: IllegalArgumentException) {
                        throw FetchException("A redirect to an invalid URL", permanent = true, cause = e)
                    }
                }
                408, 425, 429, in 500..599 -> throw FetchException("HTTP ${response.status}", permanent = false)
                else -> throw FetchException("HTTP ${response.status}", permanent = true)
            }
        }
        throw FetchException("More than ${limits.maxRedirects} redirects", permanent = true)
    }
}
