package com.github.kusl.meshnotes.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.SortedMap
import java.util.TreeMap

/** Bytes that are not canonical Mesh Notes CBOR, or a value of the wrong type. */
class CborException(message: String) : Exception(message)

/**
 * The subset of CBOR (RFC 8949) that Mesh Notes signs: unsigned and negative integers, byte and
 * text strings, arrays, maps keyed by unsigned integers, booleans and 64-bit floats. No null, no
 * tags, no indefinite lengths, no half or single floats.
 */
sealed interface CborItem

data class CborUInt(val value: Long) : CborItem {
    init {
        require(value >= 0) { "Unsigned integers are non-negative" }
    }
}

data class CborNInt(val value: Long) : CborItem {
    init {
        require(value < 0) { "Negative integers are negative" }
    }
}

class CborBytes(val value: ByteArray) : CborItem {
    override fun equals(other: Any?): Boolean = other is CborBytes && other.value.contentEquals(value)
    override fun hashCode(): Int = value.contentHashCode()
    override fun toString(): String = "h'${Hex.encode(value)}'"
}

data class CborText(val value: String) : CborItem

data class CborArray(val items: List<CborItem>) : CborItem

data class CborBool(val value: Boolean) : CborItem

/** Always encoded as an IEEE 754 binary64 (major type 7, additional info 27): 9 bytes. */
data class CborDouble(val value: Double) : CborItem {
    init {
        require(value.isFinite()) { "NaN and infinities are not allowed" }
    }
}

/** A map with unsigned-integer keys, kept in ascending key order (which is also canonical byte order). */
class CborMap(entries: Map<Long, CborItem>) : CborItem {
    val entries: SortedMap<Long, CborItem> = TreeMap(entries)

    init {
        require(this.entries.keys.all { it >= 0 }) { "Map keys are unsigned integers" }
    }

    operator fun contains(key: Int): Boolean = entries.containsKey(key.toLong())

    fun uint(key: Int): Long? = when (val v = entries[key.toLong()]) {
        null -> null
        is CborUInt -> v.value
        else -> throw CborException("Field $key should be an unsigned integer")
    }

    fun int(key: Int): Long? = when (val v = entries[key.toLong()]) {
        null -> null
        is CborUInt -> v.value
        is CborNInt -> v.value
        else -> throw CborException("Field $key should be an integer")
    }

    fun double(key: Int): Double? = when (val v = entries[key.toLong()]) {
        null -> null
        is CborDouble -> v.value
        else -> throw CborException("Field $key should be a float64")
    }

    fun text(key: Int): String? = when (val v = entries[key.toLong()]) {
        null -> null
        is CborText -> v.value
        else -> throw CborException("Field $key should be text")
    }

    fun bytes(key: Int): ByteArray? = when (val v = entries[key.toLong()]) {
        null -> null
        is CborBytes -> v.value
        else -> throw CborException("Field $key should be a byte string")
    }

    fun bool(key: Int): Boolean? = when (val v = entries[key.toLong()]) {
        null -> null
        is CborBool -> v.value
        else -> throw CborException("Field $key should be a boolean")
    }

    fun map(key: Int): CborMap? = when (val v = entries[key.toLong()]) {
        null -> null
        is CborMap -> v
        else -> throw CborException("Field $key should be a map")
    }

    fun array(key: Int): List<CborItem>? = when (val v = entries[key.toLong()]) {
        null -> null
        is CborArray -> v.items
        else -> throw CborException("Field $key should be an array")
    }

    fun requireUint(key: Int): Long = uint(key) ?: throw CborException("Field $key is missing")
    fun requireText(key: Int): String = text(key) ?: throw CborException("Field $key is missing")
    fun requireBytes(key: Int): ByteArray = bytes(key) ?: throw CborException("Field $key is missing")
    fun requireMap(key: Int): CborMap = map(key) ?: throw CborException("Field $key is missing")

    override fun equals(other: Any?): Boolean = other is CborMap && other.entries == entries
    override fun hashCode(): Int = entries.hashCode()
    override fun toString(): String = entries.toString()
}

/** Builds a [CborMap]; a null value leaves its key out entirely (never CBOR null). */
class CborMapBuilder {
    private val entries = TreeMap<Long, CborItem>()

    fun put(key: Int, value: CborItem?) {
        if (value == null) return
        require(key >= 0) { "Map keys are unsigned integers" }
        require(entries.put(key.toLong(), value) == null) { "Duplicate key $key" }
    }

    fun uint(key: Int, value: Long?) = put(key, value?.let { CborUInt(it) })
    fun int(key: Int, value: Long?) = put(key, value?.let { if (it >= 0) CborUInt(it) else CborNInt(it) })
    fun double(key: Int, value: Double?) = put(key, value?.let { CborDouble(it) })
    fun text(key: Int, value: String?) = put(key, value?.let { CborText(it) })
    fun bytes(key: Int, value: ByteArray?) = put(key, value?.let { CborBytes(it) })
    fun bool(key: Int, value: Boolean?) = put(key, value?.let { CborBool(it) })

    fun build(): CborMap = CborMap(entries)
}

inline fun cborMap(block: CborMapBuilder.() -> Unit): CborMap = CborMapBuilder().apply(block).build()

/**
 * Deterministic encoding (RFC 8949 §4.2.1) and a strict decoder that accepts only bytes this
 * encoder would produce, so every device signs and verifies exactly the same bytes.
 */
object Cbor {
    private const val MAX_DEPTH = 16

    fun encode(item: CborItem): ByteArray = ByteArrayOutputStream().also { write(it, item) }.toByteArray()

    private fun write(out: ByteArrayOutputStream, item: CborItem) {
        when (item) {
            is CborUInt -> head(out, 0, item.value)
            is CborNInt -> head(out, 1, -1 - item.value)
            is CborBytes -> {
                head(out, 2, item.value.size.toLong())
                out.write(item.value)
            }
            is CborText -> {
                val utf8 = item.value.encodeToByteArray()
                head(out, 3, utf8.size.toLong())
                out.write(utf8)
            }
            is CborArray -> {
                head(out, 4, item.items.size.toLong())
                item.items.forEach { write(out, it) }
            }
            is CborMap -> {
                head(out, 5, item.entries.size.toLong())
                for ((k, v) in item.entries) {
                    head(out, 0, k)
                    write(out, v)
                }
            }
            is CborBool -> out.write(if (item.value) 0xF5 else 0xF4)
            is CborDouble -> {
                out.write(0xFB)
                val bits = java.lang.Double.doubleToRawLongBits(item.value)
                for (shift in 56 downTo 0 step 8) out.write(((bits ushr shift) and 0xFF).toInt())
            }
        }
    }

    /** The shortest head for [value] (treated as unsigned). */
    private fun head(out: ByteArrayOutputStream, major: Int, value: Long) {
        val m = major shl 5
        when {
            value in 0..23 -> out.write(m or value.toInt())
            value in 24..0xFF -> {
                out.write(m or 24)
                out.write(value.toInt())
            }
            value in 0x100..0xFFFF -> {
                out.write(m or 25)
                for (shift in 8 downTo 0 step 8) out.write(((value ushr shift) and 0xFF).toInt())
            }
            value in 0x1_0000..0xFFFF_FFFFL -> {
                out.write(m or 26)
                for (shift in 24 downTo 0 step 8) out.write(((value ushr shift) and 0xFF).toInt())
            }
            else -> {
                out.write(m or 27)
                for (shift in 56 downTo 0 step 8) out.write(((value ushr shift) and 0xFF).toInt())
            }
        }
    }

    fun decode(bytes: ByteArray): CborItem {
        val reader = Reader(bytes)
        val item = reader.item(0)
        if (reader.position != bytes.size) throw CborException("Trailing bytes after the CBOR item")
        return item
    }

    private class Reader(private val bytes: ByteArray) {
        var position = 0

        private fun byte(): Int {
            if (position >= bytes.size) throw CborException("Unexpected end of CBOR")
            return bytes[position++].toInt() and 0xFF
        }

        private fun bigEndian(n: Int): Long {
            var v = 0L
            repeat(n) { v = (v shl 8) or byte().toLong() }
            return v
        }

        private fun remaining() = bytes.size - position

        /** The argument of a head, which must be in its shortest form. */
        private fun argument(info: Int): Long = when (info) {
            in 0..23 -> info.toLong()
            24 -> bigEndian(1).also { if (it < 24) throw CborException("Non-canonical integer") }
            25 -> bigEndian(2).also { if (it <= 0xFF) throw CborException("Non-canonical integer") }
            26 -> bigEndian(4).also { if (it <= 0xFFFF) throw CborException("Non-canonical integer") }
            27 -> bigEndian(8).also {
                if (it < 0) throw CborException("Integer too large")
                if (it <= 0xFFFF_FFFFL) throw CborException("Non-canonical integer")
            }
            31 -> throw CborException("Indefinite lengths are not allowed")
            else -> throw CborException("Reserved additional information $info")
        }

        private fun length(info: Int, unit: Int = 1): Int {
            val n = argument(info)
            if (n > remaining().toLong() / unit) throw CborException("Length $n runs past the end")
            return n.toInt()
        }

        fun item(depth: Int): CborItem {
            if (depth > MAX_DEPTH) throw CborException("Nested too deeply")
            val initial = byte()
            val major = initial ushr 5
            val info = initial and 0x1F
            return when (major) {
                0 -> CborUInt(argument(info))
                1 -> CborNInt(-1 - argument(info))
                2 -> {
                    val n = length(info)
                    CborBytes(bytes.copyOfRange(position, position + n)).also { position += n }
                }
                3 -> {
                    val n = length(info)
                    val text = try {
                        Charsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes, position, n))
                            .toString()
                    } catch (_: CharacterCodingException) {
                        throw CborException("Text is not valid UTF-8")
                    }
                    position += n
                    CborText(text)
                }
                4 -> {
                    val n = length(info)
                    CborArray(List(n) { item(depth + 1) })
                }
                5 -> {
                    val n = length(info, unit = 2)
                    val entries = TreeMap<Long, CborItem>()
                    var previous = -1L
                    repeat(n) {
                        val keyHead = byte()
                        if (keyHead ushr 5 != 0) throw CborException("Map keys must be unsigned integers")
                        val key = argument(keyHead and 0x1F)
                        if (key <= previous) throw CborException("Map keys must be unique and in ascending order")
                        previous = key
                        entries[key] = item(depth + 1)
                    }
                    CborMap(entries)
                }
                6 -> throw CborException("Tags are not allowed")
                else -> when (info) {
                    20 -> CborBool(false)
                    21 -> CborBool(true)
                    27 -> {
                        val value = java.lang.Double.longBitsToDouble(bigEndian(8))
                        if (!value.isFinite()) throw CborException("NaN and infinities are not allowed")
                        CborDouble(value)
                    }
                    22 -> throw CborException("Null is not allowed; absent fields are left out")
                    25, 26 -> throw CborException("Floats must be 64-bit")
                    else -> throw CborException("Unsupported simple value $info")
                }
            }
        }
    }
}
