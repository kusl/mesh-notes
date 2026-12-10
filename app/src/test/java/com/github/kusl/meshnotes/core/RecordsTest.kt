package com.github.kusl.meshnotes.core

import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Fixtures.bob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RecordsTest {

    private fun refused(record: SignedRecord, fragment: String) {
        try {
            Records.verify(record, Ed25519Verifier)
            fail("Expected the record to be refused: $fragment")
        } catch (e: InvalidRecordException) {
            assertTrue(e.message, e.message!!.contains(fragment))
        }
    }

    @Test
    fun `a bare note has these exact canonical bytes`() {
        val id = Uuid7.of(0x0189_ABCD_EF01L, 0xABC, 0x1234_5678_9ABC_DEF0L)
        val payload = Records.notePayload(alice.publicKey, id, Fixtures.bareBody("hi"))
        val expected = "ab" + // map of 11 pairs
            "0001" + // 0 schemaVersion: 1
            "0101" + // 1 recordType: NOTE
            "02" + "67" + Hex.encode("ED25519".encodeToByteArray()) + // 2 keyType
            "03" + "5820" + alice.publicKey.hex + // 3 author
            "04" + "50" + "0189abcdef017abc923456789abcdef0" + // 4 uuid
            "05" + "62" + "6869" + // 5 text "hi"
            "06" + "a10002" + // 6 location {0: PERMISSION_DENIED}
            "07" + "80" + // 7 sensors []
            "08" + "a10004" + // 8 battery {0: UNAVAILABLE}
            "09" + "a10006" + // 9 network {0: OFFLINE}
            "0a" + "a10001" // 10 weather {0: NOT_ASKED}
        assertEquals(expected, Hex.encode(payload))
        // Ed25519 is deterministic, so this signature (from the JDK's Ed25519, documented in
        // docs/wire-format.md) must come out of Tink too.
        assertEquals(
            "67b46d42eda72505e8ec6fff671ac4e70c70edfe72f6fc31cece85e572bf8301b688b743572d9ffd0e1ed11889ad66a5c42c9e82236deac22a659f316a7efa07",
            Hex.encode(Records.signNote(alice, id, Fixtures.bareBody("hi")).record.signature),
        )
        assertEquals("d64a2861633bff06c7fc676f0eb810428d4281ddb5ab54c9be0323d51445754a", Hex.encode(Hashes.sha256(payload)))
    }

    @Test
    fun `captured values are float64 and missing ones are absent`() {
        val payload = Records.notePayload(alice.publicKey, Fixtures.id(1), Fixtures.fullBody())
        val map = Cbor.decode(payload) as CborMap
        val location = map.requireMap(6)
        assertEquals(setOf(0L, 1L, 2L, 3L, 7L, 8L), location.entries.keys)
        val latBits = java.lang.Double.doubleToRawLongBits(52.520008)
        assertTrue(Hex.encode(payload).contains("fb" + java.lang.Long.toHexString(latBits).padStart(16, '0')))
        val sensors = map.array(7)!!.map { it as CborMap }
        assertEquals(listOf(1L, 4L, 8L, 9L), sensors.map { it.requireUint(0) }) // sorted by sensor code
        assertEquals(setOf(0L, 1L), sensors.first { it.requireUint(0) == 9L }.entries.keys)
        assertFalse(map.requireMap(8).entries.isEmpty())
        // Uncaptured weather fields are simply not there.
        assertEquals(setOf(0L, 1L, 2L, 3L, 5L, 6L, 11L, 12L), map.requireMap(10).entries.keys)
    }

    @Test
    fun `sign, verify and read back`() {
        val signed = Fixtures.note()
        val verified = Records.verify(signed.record, Ed25519Verifier) as VerifiedNote
        assertEquals(signed.note, verified.note)
        assertEquals(alice.publicKey, verified.note.author)
        assertEquals(Fixtures.id(1).timestampMillis, verified.note.createdAtMs)
        assertEquals(RecordKey(RecordType.NOTE, alice.publicKey, Fixtures.id(1)), verified.key)
    }

    @Test
    fun `any change to payload or signature is caught`() {
        val record = Fixtures.note().record
        for (i in record.payload.indices step 7) {
            val payload = record.payload.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            try {
                Records.verify(SignedRecord(record.typeCode, payload, record.signature), Ed25519Verifier)
                fail("Flipped byte $i went unnoticed")
            } catch (_: InvalidRecordException) {
            }
        }
        val signature = record.signature.copyOf().also { it[10] = (it[10].toInt() xor 0x40).toByte() }
        refused(SignedRecord(record.typeCode, record.payload, signature), "Bad signature")
        refused(SignedRecord(record.typeCode, record.payload, signature.copyOf(63)), "Signature is 63 bytes")
    }

    @Test
    fun `a record signed by one key can't claim another author`() {
        val payload = Records.notePayload(bob.publicKey, Fixtures.id(2), Fixtures.bareBody())
        val forged = SignedRecord(RecordType.NOTE, payload, alice.sign(Records.signingPreimage(payload)))
        refused(forged, "Bad signature")
    }

    @Test
    fun `the envelope type must match the payload`() {
        val record = Fixtures.note().record
        refused(SignedRecord(RecordType.WEATHER_ANNOTATION, record.payload, record.signature), "envelope says")
    }

    @Test
    fun `a validly signed but non-canonical payload is refused`() {
        // The same fields with two keys swapped: valid CBOR, valid signature, but not canonical.
        val canonical = Records.notePayload(alice.publicKey, Fixtures.id(3), Fixtures.bareBody("x"))
        val hex = Hex.encode(canonical)
        val swapped = Hex.decode(hex.replaceFirst("00010101", "01010001"))
        val record = SignedRecord(RecordType.NOTE, swapped, alice.sign(Records.signingPreimage(swapped)))
        refused(record, "ascending")
    }

    @Test
    fun `fields from a newer version are tolerated and kept`() {
        val canonical = Cbor.decode(Records.notePayload(alice.publicKey, Fixtures.id(4), Fixtures.bareBody())) as CborMap
        val extended = Cbor.encode(CborMap(canonical.entries + (99L to CborText("future"))))
        val record = SignedRecord(RecordType.NOTE, extended, alice.sign(Records.signingPreimage(extended)))
        val note = (Records.verify(record, Ed25519Verifier) as VerifiedNote).note
        assertEquals("hi", note.body.text)
    }

    @Test
    fun `a signature only counts with the Mesh Notes context`() {
        val payload = Records.notePayload(alice.publicKey, Fixtures.id(5), Fixtures.bareBody())
        refused(SignedRecord(RecordType.NOTE, payload, alice.sign(payload)), "Bad signature")
    }

    @Test
    fun `weather annotations point at their note`() {
        val note = Fixtures.note(author = bob)
        val annotation = Records.signAnnotation(alice, Fixtures.id(60, 2), note.key, Fixtures.weather(fetchedAtMs = Fixtures.T0 + 86_400_000))
        val verified = Records.verify(annotation.record, Ed25519Verifier) as VerifiedAnnotation
        assertEquals(note.key, verified.annotation.target)
        assertEquals(alice.publicKey, verified.annotation.author)
        assertEquals(Fixtures.T0, verified.annotation.weather.observedAtMs)
        assertEquals(Fixtures.T0 + 86_400_000, verified.annotation.weather.fetchedAtMs)
        assertEquals(RecordType.WEATHER_ANNOTATION, verified.key.type)
        try {
            Records.signAnnotation(alice, Fixtures.id(61), note.key, WeatherReading.missing(CaptureStatus.OFFLINE))
            fail("An annotation without weather")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `records are identified by author and uuid`() {
        val a = Fixtures.note()
        val again = Fixtures.note()
        assertEquals(a.record, again.record) // Ed25519 is deterministic
        assertEquals(a.key, again.key)
        val sameIdOtherAuthor = Fixtures.note(author = bob)
        assertNotEquals(a.key, sameIdOtherAuthor.key)
        val held = linkedMapOf<RecordKey, SignedRecord>()
        for (r in listOf(a, again, sameIdOtherAuthor, Fixtures.note(second = 2))) held.putIfAbsent(r.key, r.record)
        assertEquals(3, held.size)
    }

    @Test
    fun `text is limited`() {
        try {
            Fixtures.note(body = Fixtures.bareBody("x".repeat(Records.MAX_TEXT_LENGTH + 1)))
            fail()
        } catch (_: IllegalArgumentException) {
        }
        Fixtures.note(body = Fixtures.bareBody("x".repeat(Records.MAX_TEXT_LENGTH)))
    }

    @Test
    fun `captured counts and fingerprints`() {
        assertEquals(2 + 4, Fixtures.fullBody().capturedCount)
        assertEquals(0, Fixtures.bareBody().capturedCount)
        assertTrue(alice.publicKey.fingerprint.matches(Regex("[0-9A-F]{4}(-[0-9A-F]{4}){3}")))
        assertEquals(alice.publicKey, AuthorKey.parse(alice.publicKey.hex.uppercase()))
    }
}
