package com.github.kusl.meshnotes.core

import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

/** A URL found in note text: [start] inclusive, [end] exclusive, as UTF-16 indices. */
data class LinkSpan(val start: Int, val end: Int, val url: String) {
    val isHttps: Boolean get() = url.regionMatches(0, "https://", 0, 8, ignoreCase = true)
}

/**
 * Finds `http://` and `https://` URLs in plain note text. Display only: the stored and signed
 * text is never changed. Trailing sentence punctuation is left out of a link, and a closing
 * bracket only belongs to the link when the link opened one (as in Wikipedia's `Foo_(bar)`).
 */
object LinkText {
    /** Most preview cards one note gets. */
    const val MAX_PREVIEWS_PER_NOTE = 10

    private val CANDIDATE = Regex("""(?i)\bhttps?://[^\s<>"\u0000-\u001F\u007F]+""")
    private const val TRAILING = ".,;:!?'\"…’”»"
    private val PAIRS = mapOf(')' to '(', ']' to '[', '}' to '{')

    fun find(text: CharSequence): List<LinkSpan> = CANDIDATE.findAll(text).mapNotNull { match ->
        val start = match.range.first
        var end = match.range.last + 1
        while (end > start) {
            val c = text[end - 1]
            val open = PAIRS[c]
            end = when {
                c in TRAILING -> end - 1
                open != null && count(text, start, end, open) < count(text, start, end, c) -> end - 1
                else -> break
            }
        }
        val url = text.substring(start, end)
        if (hasHost(url)) LinkSpan(start, end, url) else null
    }.toList()

    /** Distinct `https://` URLs that can get a preview, in order of first appearance. */
    fun previewUrls(text: CharSequence): List<String> =
        find(text).filter { it.isHttps }.map { it.url }.filter(PreviewContent::isPreviewUrl).distinct().take(MAX_PREVIEWS_PER_NOTE)

    /** The host of [url], lowercase, without a leading `www.`; null if there is none. */
    fun domain(url: String): String? = try {
        URI(url).host?.lowercase(Locale.ROOT)?.removePrefix("www.")?.takeIf { it.isNotEmpty() }
    } catch (_: URISyntaxException) {
        null
    }

    private fun hasHost(url: String): Boolean {
        val rest = url.substring(url.indexOf("://") + 3)
        val host = rest.takeWhile { it != '/' && it != '?' && it != '#' }.substringAfterLast('@')
        return host.any { it.isLetterOrDigit() }
    }

    private fun count(text: CharSequence, start: Int, end: Int, c: Char): Int {
        var n = 0
        for (i in start until end) if (text[i] == c) n++
        return n
    }
}

/**
 * Untrusted text from web pages and other people's records, made safe to show as plain text:
 * control characters and bidirectional overrides removed, whitespace collapsed, length bounded.
 */
object TextSanitizer {
    fun clean(text: String, max: Int): String {
        val out = StringBuilder(minOf(text.length, max + 1))
        var pendingSpace = false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when {
                isInvisibleControl(cp) -> Unit
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) -> pendingSpace = out.isNotEmpty()
                Character.isISOControl(cp) -> Unit
                else -> {
                    if (pendingSpace) out.append(' ')
                    pendingSpace = false
                    out.appendCodePoint(cp)
                }
            }
            if (out.length > max) break
        }
        return truncate(out.toString(), max)
    }

    fun cleanOrNull(text: String?, max: Int): String? = text?.let { clean(it, max) }?.takeIf { it.isNotEmpty() }

    /** At most [max] UTF-16 units, never splitting a surrogate pair, with an ellipsis when cut. */
    fun truncate(text: String, max: Int): String {
        if (text.length <= max) return text
        var cut = max - 1
        if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) cut--
        return text.substring(0, cut).trimEnd() + "…"
    }

    // Bidi embeddings/overrides/isolates, zero-width marks and joiners, BOM, interlinear annotations.
    private fun isInvisibleControl(cp: Int): Boolean =
        cp in 0x202A..0x202E || cp in 0x2066..0x2069 || cp == 0x200E || cp == 0x200F || cp == 0x061C ||
            cp in 0x200B..0x200D || cp == 0xFEFF || cp in 0xFFF9..0xFFFB || cp == 0x00AD
}

/** A thumbnail referenced by a signed preview: WebP bytes known by their SHA-256. */
data class PreviewImage(val sha256: String, val byteSize: Long, val width: Int, val height: Int) {
    init {
        require(sha256.length == 64 && sha256 == sha256.lowercase(Locale.ROOT)) { "An image hash is 64 lowercase hex digits" }
    }

    companion object {
        /** Largest thumbnail accepted anywhere: the encoder aims for 30 KB. */
        const val MAX_BYTES = 256 * 1024
        const val MAX_SIDE = 4_096
    }
}

/** What a link preview says, whether still a draft in the composer or signed. */
data class PreviewContent(
    val url: String,
    val resolvedUrl: String? = null,
    val fetchedAtMs: Long,
    val title: String? = null,
    val description: String? = null,
    val siteName: String? = null,
    val image: PreviewImage? = null,
) {
    /** The domain shown on the card: always from where the fetch ended up, never from the page's own claims. */
    val domain: String get() = LinkText.domain(resolvedUrl ?: url) ?: LinkText.domain(url) ?: url

    /** Bounded and cleaned, as signed. */
    fun sanitized(): PreviewContent {
        require(url.length <= MAX_URL && isPreviewUrl(url)) { "A preview's URL is https:// and at most $MAX_URL characters" }
        val resolved = resolvedUrl?.takeIf { it != url && it.length <= MAX_URL && isPreviewUrl(it) }
        require(fetchedAtMs >= 0) { "Bad fetch time" }
        return copy(
            resolvedUrl = resolved,
            title = TextSanitizer.cleanOrNull(title, MAX_TITLE),
            description = TextSanitizer.cleanOrNull(description, MAX_DESCRIPTION),
            siteName = TextSanitizer.cleanOrNull(siteName, MAX_SITE_NAME),
        )
    }

    companion object {
        const val MAX_URL = 2_048
        const val MAX_TITLE = 200
        const val MAX_DESCRIPTION = 400
        const val MAX_SITE_NAME = 80

        /** An absolute `https://` URL with a host: the only kind that ever gets a preview. */
        fun isPreviewUrl(url: String): Boolean {
            if (!url.regionMatches(0, "https://", 0, 8, ignoreCase = true)) return false
            return try {
                !URI(url).host.isNullOrEmpty()
            } catch (_: URISyntaxException) {
                false
            }
        }
    }
}

/**
 * Which preview card a note shows for each URL. Only the note author's records count. For each
 * URL, previews no newer (by UUIDv7) than the author's newest removal for that URL are hidden;
 * of the rest, the newest wins, ties broken by fetch time. Records may arrive in any order and
 * the answer is the same.
 */
object PreviewResolver {
    fun active(target: RecordKey, previews: Collection<LinkPreview>, removals: Collection<PreviewRemoval>, noteText: String? = null): List<LinkPreview> {
        val author = target.author
        val newestRemoval = removals
            .filter { it.author == author && it.target == target }
            .groupBy { it.url }
            .mapValues { (_, list) -> list.maxOf { it.id } }
        val winners = previews
            .filter { it.author == author && it.target == target }
            .filter { p -> newestRemoval[p.url]?.let { p.id > it } ?: true }
            .groupBy { it.url }
            .map { (_, list) -> list.maxWith(NEWEST) }
        val order = noteText?.let { LinkText.previewUrls(it) }.orEmpty()
        return winners.sortedWith(compareBy<LinkPreview> { order.indexOf(it.url).let { i -> if (i < 0) Int.MAX_VALUE else i } }.thenBy { it.url })
    }

    private val NEWEST = compareBy<LinkPreview> { it.id.timestampMillis }.thenBy { it.content.fetchedAtMs }.thenBy { it.id }
}
