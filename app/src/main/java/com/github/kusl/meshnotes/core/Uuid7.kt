package com.github.kusl.meshnotes.core

/**
 * A UUID version 7 (RFC 9562). Layout, most significant bit first:
 *
 * ```
 *  48 bits  unix_ts_ms   creation time, milliseconds since 1970 (UTC)
 *   4 bits  version      0111
 *  12 bits  rand_a       random, counted up within one millisecond (monotonic)
 *   2 bits  variant      10
 *  62 bits  rand_b       random
 * ```
 *
 * IDs compare as unsigned 128-bit numbers, which for version 7 is creation order.
 */
data class Uuid7(val msb: Long, val lsb: Long) : Comparable<Uuid7> {
    init {
        require(((msb ushr 12) and 0xF) == 7L) { "Not a UUIDv7" }
        require((lsb ushr 62) == 2L) { "Not an RFC 9562 UUID: bad variant" }
    }

    val timestampMillis: Long get() = msb ushr 16
    val randA: Int get() = (msb and 0xFFF).toInt()

    override fun compareTo(other: Uuid7): Int {
        val high = java.lang.Long.compareUnsigned(msb, other.msb)
        return if (high != 0) high else java.lang.Long.compareUnsigned(lsb, other.lsb)
    }

    /** The 16 bytes, big-endian, as carried in CBOR. */
    fun toBytes(): ByteArray = ByteArray(16) { i ->
        val word = if (i < 8) msb else lsb
        (word ushr (56 - 8 * (i % 8))).toByte()
    }

    /** The canonical lowercase 8-4-4-4-12 form. */
    override fun toString(): String {
        val hex = Hex.encode(toBytes())
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    companion object {
        const val RAND_B_MASK = 0x3FFF_FFFF_FFFF_FFFFL
        private const val MAX_TIMESTAMP = (1L shl 48) - 1

        fun of(timestampMillis: Long, randA: Int, randB: Long): Uuid7 {
            require(timestampMillis in 0..MAX_TIMESTAMP) { "Timestamp out of range" }
            val msb = (timestampMillis shl 16) or (0x7L shl 12) or (randA.toLong() and 0xFFF)
            val lsb = (2L shl 62) or (randB and RAND_B_MASK)
            return Uuid7(msb, lsb)
        }

        fun fromBytes(bytes: ByteArray): Uuid7 {
            require(bytes.size == 16) { "A UUID is 16 bytes, not ${bytes.size}" }
            var msb = 0L
            var lsb = 0L
            for (i in 0 until 8) msb = (msb shl 8) or (bytes[i].toLong() and 0xFF)
            for (i in 8 until 16) lsb = (lsb shl 8) or (bytes[i].toLong() and 0xFF)
            return Uuid7(msb, lsb)
        }

        fun parse(text: String): Uuid7 {
            val hex = text.trim().replace("-", "")
            require(hex.length == 32) { "Not a UUID: $text" }
            return fromBytes(Hex.decode(hex))
        }
    }
}

/** Where random bits come from: [java.security.SecureRandom] in the app, a seeded source in tests. */
fun interface RandomBits {
    fun nextLong(): Long
}

/**
 * Makes UUIDv7s that never go backwards, even if the wall clock steps back (RFC 9562 §6.2,
 * method 1): the timestamp never drops below the last one, and within one millisecond `rand_a`
 * counts up from a random start that leaves headroom. If `rand_a` overflows, time moves on 1 ms.
 */
class Uuid7Generator(private val random: RandomBits, private val clock: () -> Long) {
    private var lastMs = -1L
    private var lastRandA = 0

    @Synchronized
    fun next(): Uuid7 {
        var ms = clock().coerceAtLeast(0)
        var randA = (random.nextLong() and 0x7FF).toInt()
        if (ms <= lastMs) {
            ms = lastMs
            randA = lastRandA + 1
            if (randA > 0xFFF) {
                ms += 1
                randA = (random.nextLong() and 0x7FF).toInt()
            }
        }
        lastMs = ms
        lastRandA = randA
        return Uuid7.of(ms, randA, random.nextLong())
    }
}
