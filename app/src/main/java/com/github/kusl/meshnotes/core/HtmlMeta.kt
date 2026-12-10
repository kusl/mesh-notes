package com.github.kusl.meshnotes.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.IllegalCharsetNameException
import java.nio.charset.UnsupportedCharsetException
import java.util.Locale

/** What a page's `<head>` says about itself, entity-decoded but otherwise as written: untrusted. */
data class PageMeta(
    val title: String? = null,
    val description: String? = null,
    val siteName: String? = null,
    /** Image URLs in order of preference, possibly relative. */
    val imageCandidates: List<String> = emptyList(),
)

/**
 * Reads just enough of an HTML document: bytes up to `</head>` or `<body`, or [maxBytes],
 * whichever comes first, so a huge page costs at most [maxBytes] of download.
 */
object HtmlHead {
    private val MARKERS = listOf("</head", "<body").map { it.encodeToByteArray() }

    /** [truncated] is true when the cap stopped the read before the head ended. */
    class Read(val bytes: ByteArray, val truncated: Boolean)

    fun read(input: InputStream, maxBytes: Int): Read {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < maxBytes) {
            val n = input.read(buffer, 0, minOf(buffer.size, maxBytes - out.size()))
            if (n < 0) return Read(out.toByteArray(), false)
            val from = maxOf(0, out.size() - 6)
            out.write(buffer, 0, n)
            if (endsHead(out.toByteArray(), from)) return Read(out.toByteArray(), false)
        }
        return Read(out.toByteArray(), input.read() >= 0)
    }

    fun endsHead(bytes: ByteArray, from: Int = 0): Boolean = MARKERS.any { indexOfIgnoreCase(bytes, it, from) >= 0 }

    private fun indexOfIgnoreCase(bytes: ByteArray, marker: ByteArray, from: Int): Int {
        outer@ for (i in from..bytes.size - marker.size) {
            for (j in marker.indices) {
                val b = bytes[i + j].toInt()
                val lower = if (b in 'A'.code..'Z'.code) b + 32 else b
                if (lower != marker[j].toInt()) continue@outer
            }
            return i
        }
        return -1
    }

    /** The charset from the Content-Type header, else a `<meta charset>` near the top, else UTF-8. */
    fun charset(bytes: ByteArray, contentType: String?): Charset {
        fun named(name: String?): Charset? = name?.trim()?.trim('"', '\'')?.takeIf { it.isNotEmpty() }?.let {
            try {
                Charset.forName(it)
            } catch (_: IllegalCharsetNameException) {
                null
            } catch (_: UnsupportedCharsetException) {
                null
            }
        }
        val header = contentType?.let { Regex("(?i)charset=([^;\\s]+)").find(it)?.groupValues?.get(1) }
        named(header)?.let { return it }
        val head = String(bytes, 0, minOf(bytes.size, 2_048), Charsets.ISO_8859_1)
        val meta = Regex("(?i)<meta[^>]+charset=[\"']?([A-Za-z0-9_\\-:.]+)").find(head)?.groupValues?.get(1)
        return named(meta) ?: Charsets.UTF_8
    }
}

/**
 * A small, forgiving scanner for the `<head>` of an HTML page, in the spirit of [MiniJson]: it
 * pulls out `<title>` and `<meta>` tags and nothing else. Scripts, styles and comments are
 * skipped whole, so a `<meta>` inside a script string doesn't count. Nothing is ever rendered.
 */
object HtmlMeta {
    private val RAW_TEXT = setOf("script", "style", "noscript", "template", "textarea", "xmp", "iframe", "svg")
    private val IMAGE_KEYS = listOf("og:image", "og:image:secure_url", "og:image:url", "twitter:image", "twitter:image:src")

    fun parse(html: String): PageMeta {
        val metas = HashMap<String, String>()
        var title: String? = null
        val s = html
        var i = 0
        loop@ while (i < s.length) {
            val lt = s.indexOf('<', i)
            if (lt < 0) break
            i = lt
            when {
                s.startsWith("<!--", i) -> {
                    val end = s.indexOf("-->", i + 4)
                    i = if (end < 0) s.length else end + 3
                    continue@loop
                }
                s.startsWith("<!", i) || s.startsWith("<?", i) -> {
                    val end = s.indexOf('>', i)
                    i = if (end < 0) s.length else end + 1
                    continue@loop
                }
            }
            var j = i + 1
            val closing = j < s.length && s[j] == '/'
            if (closing) j++
            val nameStart = j
            while (j < s.length && (s[j].isLetterOrDigit() || s[j] == '-' || s[j] == ':')) j++
            if (j == nameStart) {
                i++
                continue
            }
            val name = s.substring(nameStart, j).lowercase(Locale.ROOT)
            val (attrs, after) = attributes(s, j)
            i = after
            if (closing) {
                if (name == "head") break
                continue
            }
            when (name) {
                "body" -> break@loop
                "title" -> {
                    val end = indexOfIgnoreCase(s, "</title", i)
                    if (title == null) title = HtmlEntities.decode(s.substring(i, if (end < 0) s.length else end))
                    i = if (end < 0) s.length else end
                }
                "meta" -> {
                    val key = (attrs["property"] ?: attrs["name"] ?: attrs["itemprop"])?.trim()?.lowercase(Locale.ROOT)
                    val content = attrs["content"]?.trim()
                    if (key != null && !content.isNullOrEmpty() && key !in metas) metas[key] = content
                }
                in RAW_TEXT -> {
                    val end = indexOfIgnoreCase(s, "</$name", i)
                    i = if (end < 0) s.length else end
                }
            }
        }
        fun first(vararg keys: String) = keys.firstNotNullOfOrNull { k -> metas[k]?.takeIf { it.isNotBlank() } }
        return PageMeta(
            title = first("og:title", "twitter:title") ?: title?.takeIf { it.isNotBlank() },
            description = first("og:description", "twitter:description", "description"),
            siteName = first("og:site_name"),
            imageCandidates = IMAGE_KEYS.mapNotNull { metas[it] }.distinct(),
        )
    }

    /** Attributes of a tag starting at [from] (just after its name), and where the tag ends. */
    private fun attributes(s: String, from: Int): Pair<Map<String, String>, Int> {
        val attrs = HashMap<String, String>()
        var i = from
        while (i < s.length) {
            while (i < s.length && (s[i].isWhitespace() || s[i] == '/')) i++
            if (i >= s.length) break
            if (s[i] == '>') return attrs to i + 1
            val nameStart = i
            while (i < s.length && !s[i].isWhitespace() && s[i] != '=' && s[i] != '>' && s[i] != '/') i++
            val name = s.substring(nameStart, i).lowercase(Locale.ROOT)
            while (i < s.length && s[i].isWhitespace()) i++
            var value = ""
            if (i < s.length && s[i] == '=') {
                i++
                while (i < s.length && s[i].isWhitespace()) i++
                if (i < s.length && (s[i] == '"' || s[i] == '\'')) {
                    val quote = s[i]
                    val end = s.indexOf(quote, i + 1)
                    value = s.substring(i + 1, if (end < 0) s.length else end)
                    i = if (end < 0) s.length else end + 1
                } else {
                    val start = i
                    while (i < s.length && !s[i].isWhitespace() && s[i] != '>') i++
                    value = s.substring(start, i)
                }
            }
            if (name.isNotEmpty() && name !in attrs) attrs[name] = HtmlEntities.decode(value)
        }
        return attrs to s.length
    }

    private fun indexOfIgnoreCase(s: String, needle: String, from: Int): Int {
        var i = from
        while (i <= s.length - needle.length) {
            if (s.regionMatches(i, needle, 0, needle.length, ignoreCase = true)) return i
            i++
        }
        return -1
    }
}

/** The HTML character references that show up in titles and descriptions. Unknown ones are left as written. */
object HtmlEntities {
    private val NAMED = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "ndash" to "–", "mdash" to "—", "hellip" to "…", "lsquo" to "‘", "rsquo" to "’",
        "ldquo" to "“", "rdquo" to "”", "laquo" to "«", "raquo" to "»", "copy" to "©",
        "reg" to "®", "trade" to "™", "middot" to "·", "bull" to "•", "euro" to "€",
        "pound" to "£", "yen" to "¥", "cent" to "¢", "deg" to "°", "times" to "×",
        "eacute" to "é", "egrave" to "è", "aacute" to "á", "agrave" to "à", "uuml" to "ü",
        "ouml" to "ö", "auml" to "ä", "szlig" to "ß", "ccedil" to "ç", "ntilde" to "ñ",
    )

    fun decode(text: String): String {
        if ('&' !in text) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c != '&') {
                out.append(c)
                i++
                continue
            }
            val semi = text.indexOf(';', i + 1)
            val ref = if (semi in (i + 2)..(i + 12)) text.substring(i + 1, semi) else null
            val decoded = ref?.let(::reference)
            if (decoded != null) {
                out.append(decoded)
                i = semi + 1
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun reference(ref: String): String? {
        if (ref.startsWith("#")) {
            val cp = when {
                ref.startsWith("#x") || ref.startsWith("#X") -> ref.substring(2).toIntOrNull(16)
                else -> ref.substring(1).toIntOrNull()
            } ?: return null
            // Surrogates, NUL and out-of-range code points become the replacement character.
            val safe = if (cp <= 0 || cp > 0x10FFFF || cp in 0xD800..0xDFFF) 0xFFFD else cp
            return String(Character.toChars(safe))
        }
        return NAMED[ref] ?: NAMED[ref.lowercase(Locale.ROOT)]
    }
}
