package com.github.kusl.meshnotes.core

class BundleException(message: String) : Exception(message)

/**
 * A `.meshnotes` file: signed records exactly as they travel, so a bundle can be passed on by
 * anyone without breaking a signature.
 *
 * ```
 * bundle = CBOR {0: "meshnotes-bundle", 1: 1, 2: [record envelope, ...]}
 * text   = "meshnotes:v1:" + base64url(bundle)      (for QR codes, chat and the clipboard)
 * ```
 */
object RecordBundle {
    const val MAGIC = "meshnotes-bundle"
    const val VERSION = 1
    const val TEXT_PREFIX = "meshnotes:v1:"
    const val FILE_EXTENSION = "meshnotes"
    const val MIME_TYPE = "application/vnd.meshnotes+cbor"

    /** Bigger than any honest bundle; stops a hostile file from exhausting memory. */
    const val MAX_BYTES = 64 * 1024 * 1024

    fun encode(records: List<SignedRecord>): ByteArray = Cbor.encode(
        cborMap {
            text(0, MAGIC)
            uint(1, VERSION.toLong())
            put(2, CborArray(records.map { it.toCbor() }))
        },
    )

    fun decode(bytes: ByteArray): List<SignedRecord> {
        if (bytes.size > MAX_BYTES) throw BundleException("The bundle is too large.")
        val map = try {
            Cbor.decode(bytes) as? CborMap
        } catch (e: CborException) {
            throw BundleException("This isn't a Mesh Notes bundle, or it is damaged (${e.message}).")
        } ?: throw BundleException("This isn't a Mesh Notes bundle.")
        try {
            if (map.text(0) != MAGIC) throw BundleException("This isn't a Mesh Notes bundle.")
            val version = map.requireUint(1)
            if (version > VERSION) throw BundleException("This bundle was made by a newer version of Mesh Notes. Update the app, then try again.")
            return (map.array(2) ?: emptyList()).map { SignedRecord.fromCbor(it) }
        } catch (e: CborException) {
            throw BundleException("The bundle is damaged: ${e.message}")
        }
    }

    fun toText(records: List<SignedRecord>): String = TEXT_PREFIX + Base64Url.encode(encode(records))

    fun looksLikeText(text: String): Boolean = text.trimStart().startsWith(TEXT_PREFIX, ignoreCase = true)

    fun fromText(text: String): List<SignedRecord> {
        val trimmed = text.trim()
        if (!looksLikeText(trimmed)) throw BundleException("This text isn't a Mesh Notes bundle. It starts with \"$TEXT_PREFIX\".")
        val bytes = try {
            Base64Url.decode(trimmed.substring(TEXT_PREFIX.length))
        } catch (_: IllegalArgumentException) {
            throw BundleException("The text contains characters that don't belong. Copy it again, all of it.")
        }
        return decode(bytes)
    }

    /** Bytes, or text from a QR code, chat or the clipboard. */
    fun decodeAny(bytes: ByteArray): List<SignedRecord> {
        val head = bytes.copyOf(minOf(bytes.size, 64)).decodeToString()
        return if (looksLikeText(head)) fromText(bytes.decodeToString()) else decode(bytes)
    }
}

/**
 * QR codes for single notes, as `meshnotes:v1:` text so any scanner app can share the result
 * back to Mesh Notes. A version 40 code at error correction L holds at most 2,953 bytes.
 */
object QrPayload {
    const val MAX_BYTES = 2_953

    fun fits(text: String): Boolean = text.length <= MAX_BYTES && text.all { it.code < 0x80 }

    /** The QR text for [records], or null when it is too long for one code. */
    fun textFor(records: List<SignedRecord>): String? = RecordBundle.toText(records).takeIf(::fits)
}
