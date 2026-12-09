package com.github.kusl.meshnotes.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BundleTest {

    private val note = Fixtures.note()
    private val annotation = Records.signAnnotation(Fixtures.bob, Fixtures.id(90, 3), note.key, Fixtures.weather())

    @Test
    fun `bundles carry records byte for byte`() {
        val records = listOf(note.record, annotation.record)
        val back = RecordBundle.decode(RecordBundle.encode(records))
        assertEquals(records, back)
        back.forEach { Records.verify(it, Ed25519Verifier) }
        assertEquals(records, RecordBundle.fromText(RecordBundle.toText(records)))
        assertEquals(records, RecordBundle.decodeAny(RecordBundle.encode(records)))
        assertEquals(records, RecordBundle.decodeAny(RecordBundle.toText(records).encodeToByteArray()))
    }

    @Test
    fun `text survives wrapping and the standard Base64 alphabet`() {
        val text = RecordBundle.toText(listOf(note.record))
        val body = text.removePrefix(RecordBundle.TEXT_PREFIX)
        val standard = java.util.Base64.getEncoder().encodeToString(Base64Url.decode(body))
        val wrapped = "\n MESHNOTES:V1:" + standard.chunked(50).joinToString("\n") + "\n"
        assertEquals(listOf(note.record), RecordBundle.fromText(wrapped))
    }

    @Test
    fun `other files are refused in plain words`() {
        expect("isn't a Mesh Notes bundle") { RecordBundle.decode(Cbor.encode(CborText("hello"))) }
        expect("isn't a Mesh Notes bundle") { RecordBundle.decode("PK\u0003\u0004".encodeToByteArray()) }
        expect("newer version") {
            RecordBundle.decode(Cbor.encode(cborMap { text(0, RecordBundle.MAGIC); uint(1, 2); put(2, CborArray(emptyList())) }))
        }
        expect("characters that don't belong") { RecordBundle.fromText("meshnotes:v1:!!!") }
        expect("isn't a Mesh Notes bundle") { RecordBundle.fromText("hello") }
    }

    @Test
    fun `a short note fits in one QR code and a long one does not`() {
        val text = QrPayload.textFor(listOf(note.record))
        assertNotNull(text)
        assertTrue(text!!.length <= QrPayload.MAX_BYTES)
        assertEquals(listOf(note.record), RecordBundle.fromText(text))

        val long = Fixtures.note(second = 7, body = Fixtures.fullBody("x".repeat(3_000)))
        assertNull(QrPayload.textFor(listOf(long.record)))
    }

    @Test
    fun `the QR threshold is exactly 2953 ASCII characters`() {
        assertTrue(QrPayload.fits("a".repeat(2_953)))
        assertFalse(QrPayload.fits("a".repeat(2_954)))
        assertFalse(QrPayload.fits("ü"))
        // Find the longest text that still fits, and check one more character tips it over.
        var n = 0
        while (QrPayload.textFor(listOf(Fixtures.note(second = 8, body = Fixtures.bareBody("y".repeat(n + 1))).record)) != null) n++
        val fits = RecordBundle.toText(listOf(Fixtures.note(second = 8, body = Fixtures.bareBody("y".repeat(n))).record))
        assertTrue(fits.length in (QrPayload.MAX_BYTES - 4)..QrPayload.MAX_BYTES)
    }

    private fun expect(fragment: String, block: () -> Unit) {
        try {
            block()
            fail("Expected a BundleException mentioning \"$fragment\"")
        } catch (e: BundleException) {
            assertTrue(e.message, e.message!!.contains(fragment))
        }
    }
}
