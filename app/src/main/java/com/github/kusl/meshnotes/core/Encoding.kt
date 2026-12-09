package com.github.kusl.meshnotes.core

import java.security.MessageDigest
import java.util.Base64

object Hex {
    private const val DIGITS = "0123456789abcdef"

    fun encode(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = DIGITS[v ushr 4]
            out[i * 2 + 1] = DIGITS[v and 0xF]
        }
        return String(out)
    }

    fun decode(text: String): ByteArray {
        require(text.length % 2 == 0) { "Odd number of hex digits" }
        return ByteArray(text.length / 2) { i ->
            val hi = Character.digit(text[i * 2], 16)
            val lo = Character.digit(text[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Not hex: $text" }
            ((hi shl 4) or lo).toByte()
        }
    }
}

object Base64Url {
    fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** Accepts both alphabets, padding and whitespace: chat apps wrap lines and some tools use '+' and '/'. */
    fun decode(text: String): ByteArray {
        val body = text.filterNot { it.isWhitespace() || it == '=' }.replace('+', '-').replace('/', '_')
        return Base64.getUrlDecoder().decode(body)
    }
}

object Hashes {
    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
