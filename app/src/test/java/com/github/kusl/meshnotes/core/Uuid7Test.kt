package com.github.kusl.meshnotes.core

import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Uuid7Test {

    @Test
    fun `layout follows RFC 9562`() {
        val id = Uuid7.of(timestampMillis = 0x0189_ABCD_EF01L, randA = 0xABC, randB = 0x1234_5678_9ABC_DEF0L)
        assertEquals("0189abcd-ef01-7abc-9234-56789abcdef0", id.toString())
        assertEquals(0x0189_ABCD_EF01L, id.timestampMillis)
        assertEquals(0xABC, id.randA)
        assertArrayEquals(Hex.decode("0189abcdef017abc923456789abcdef0"), id.toBytes())
    }

    @Test
    fun `bytes and text round trip`() {
        val random = Random(1)
        repeat(1000) {
            val id = Uuid7.of(random.nextLong() ushr 16, random.nextInt(4096), random.nextLong())
            assertEquals(id, Uuid7.fromBytes(id.toBytes()))
            assertEquals(id, Uuid7.parse(id.toString()))
            assertEquals(id, Uuid7.parse(id.toString().uppercase()))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a version 4 UUID is refused`() {
        Uuid7.parse("550e8400-e29b-41d4-a716-446655440000")
    }

    @Test
    fun `IDs sort in time order, unsigned`() {
        assertTrue(Uuid7.of(1000, 4095, Uuid7.RAND_B_MASK) < Uuid7.of(1001, 0, 0))
        assertTrue(Uuid7.of(1001, 0, 0) < Uuid7.of(1L shl 47, 0, 0))
    }

    @Test
    fun `the generator never goes backwards, even when the clock does`() {
        var now = 5_000L
        val random = Random(3)
        val gen = Uuid7Generator({ random.nextLong() }, { now })
        val first = gen.next()
        val second = gen.next()
        assertTrue(second > first)
        assertEquals(first.timestampMillis, second.timestampMillis)
        assertEquals(first.randA + 1, second.randA)
        now = 4_000L // The wall clock stepped back.
        val third = gen.next()
        assertTrue(third > second)
        assertEquals(5_000L, third.timestampMillis)
        now = 6_000L
        assertEquals(6_000L, gen.next().timestampMillis)
    }

    @Test
    fun `rand_a overflow moves time on by a millisecond`() {
        val gen = Uuid7Generator({ 0x7FF }, { 1_000L })
        var previous = gen.next()
        repeat(5_000) {
            val next = gen.next()
            assertTrue(next > previous)
            previous = next
        }
        assertTrue(previous.timestampMillis > 1_000L)
    }

    @Test
    fun `a busy generator makes unique, ordered IDs`() {
        val random = Random(9)
        var now = 1_765_000_000_000L
        val gen = Uuid7Generator({ random.nextLong() }, { now })
        val ids = List(100_000) {
            if (it % 7 == 0) now += random.nextInt(3) - 1 // jitter, including backwards steps
            gen.next()
        }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(ids, ids.sorted())
    }
}
