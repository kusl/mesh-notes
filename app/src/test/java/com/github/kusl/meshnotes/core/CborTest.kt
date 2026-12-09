package com.github.kusl.meshnotes.core

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CborTest {

    private fun hex(item: CborItem) = Hex.encode(Cbor.encode(item))

    private fun rejects(hex: String, why: String) {
        try {
            Cbor.decode(Hex.decode(hex))
            fail("Expected $hex to be refused ($why)")
        } catch (_: CborException) {
        }
    }

    @Test
    fun `integers use the shortest head (RFC 8949 appendix A)`() {
        assertEquals("00", hex(CborUInt(0)))
        assertEquals("17", hex(CborUInt(23)))
        assertEquals("1818", hex(CborUInt(24)))
        assertEquals("1864", hex(CborUInt(100)))
        assertEquals("1903e8", hex(CborUInt(1000)))
        assertEquals("1a000f4240", hex(CborUInt(1_000_000)))
        assertEquals("1b000000e8d4a51000", hex(CborUInt(1_000_000_000_000)))
        assertEquals("20", hex(CborNInt(-1)))
        assertEquals("3863", hex(CborNInt(-100)))
        assertEquals("3903e7", hex(CborNInt(-1000)))
    }

    @Test
    fun `floats are always 64-bit IEEE 754`() {
        assertEquals("fb3ff199999999999a", hex(CborDouble(1.1)))
        // 1.0 would fit in a half float; Mesh Notes still writes all 8 bytes.
        assertEquals("fb3ff0000000000000", hex(CborDouble(1.0)))
        assertEquals("fb0000000000000000", hex(CborDouble(0.0)))
        assertEquals("fb8000000000000000", hex(CborDouble(-0.0)))
        assertEquals("fbc010666666666666", hex(CborDouble(-4.1)))
        assertEquals(9, Cbor.encode(CborDouble(52.520008)).size)
    }

    @Test
    fun `strings, arrays, booleans and maps`() {
        assertEquals("6161", hex(CborText("a")))
        assertEquals("62c3bc", hex(CborText("ü")))
        assertEquals("4401020304", hex(CborBytes(byteArrayOf(1, 2, 3, 4))))
        assertEquals("83010203", hex(CborArray(listOf(CborUInt(1), CborUInt(2), CborUInt(3)))))
        assertEquals("f5", hex(CborBool(true)))
        assertEquals("f4", hex(CborBool(false)))
        assertEquals("a201020304", hex(CborMap(mapOf(3L to CborUInt(4), 1L to CborUInt(2)))))
    }

    @Test
    fun `map keys come out in ascending order whatever order they went in`() {
        val a = cborMap {
            uint(24, 1)
            uint(2, 1)
            uint(300, 1)
            uint(0, 1)
        }
        assertEquals("a40001020118180119012c01", hex(a))
    }

    @Test
    fun `absent fields are left out, never written as null`() {
        val map = cborMap {
            uint(0, 7)
            double(1, null)
            text(2, null)
            bytes(3, null)
            bool(4, null)
            put(5, null)
        }
        assertEquals("a10007", hex(map))
        assertFalse(Cbor.encode(map).contains(0xF6.toByte()))
    }

    @Test
    fun `decoding accepts exactly what encoding produces`() {
        val random = Random(4)
        repeat(500) {
            val item = randomItem(random, 0)
            val bytes = Cbor.encode(item)
            val back = Cbor.decode(bytes)
            assertEquals(item, back)
            assertTrue(Cbor.encode(back).contentEquals(bytes))
        }
    }

    @Test
    fun `non-canonical input is refused`() {
        rejects("1817", "23 in two bytes")
        rejects("190017", "small value in three bytes")
        rejects("a203040102", "keys out of order")
        rejects("a201020103", "duplicate key")
        rejects("a1616101", "text key")
        rejects("fa3f800000", "single float")
        rejects("f93c00", "half float")
        rejects("f6", "null")
        rejects("f7", "undefined")
        rejects("9f01ff", "indefinite array")
        rejects("5f4101ff", "indefinite bytes")
        rejects("c11a514b67b0", "tag")
        rejects("0000", "trailing byte")
        rejects("62c328", "invalid UTF-8")
        rejects("fb7ff8000000000000", "NaN")
        rejects("fb7ff0000000000000", "infinity")
        rejects("5affffffff", "length past the end")
        rejects("", "empty")
        rejects("1bffffffffffffffff", "larger than a Long")
    }

    @Test
    fun `deep nesting is refused`() {
        rejects("81".repeat(40) + "00", "too deep")
    }

    private fun randomItem(random: Random, depth: Int): CborItem = when (if (depth > 3) random.nextInt(6) else random.nextInt(8)) {
        0 -> CborUInt(listOf(0L, 23L, 24L, 255L, 256L, 65_535L, 65_536L, 4_294_967_295L, 4_294_967_296L, Long.MAX_VALUE)[random.nextInt(10)])
        1 -> CborNInt(-1 - random.nextInt(100_000).toLong())
        2 -> CborBytes(ByteArray(random.nextInt(40)).also(random::nextBytes))
        3 -> CborText(List(random.nextInt(12)) { "aZ9 ü€ß"[random.nextInt(7)] }.joinToString(""))
        4 -> CborDouble(random.nextGaussian() * 1e6)
        5 -> CborBool(random.nextBoolean())
        6 -> CborArray(List(random.nextInt(5)) { randomItem(random, depth + 1) })
        else -> CborMap((0 until random.nextInt(6)).associate { random.nextInt(1000).toLong() to randomItem(random, depth + 1) })
    }
}
