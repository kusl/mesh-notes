package com.github.kusl.meshnotes.core

import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Fixtures.bob
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Preview and removal records, author-only enforcement, ordering, and records of unknown types. */
class LinkPreviewRecordsTest {
    private val gh = "https://github.com/kusl/mesh-notes"
    private val yt = "https://www.youtube.com/watch?v=IKiKCSvWaEw"
    private val note = Fixtures.note(body = Fixtures.bareBody("Two links: $gh and $yt."))
    private val image = PreviewImage("ab".repeat(32), 12_345, 400, 225)

    private fun content(url: String = gh, fetchedAt: Long = Fixtures.T0 + 9_000, title: String? = "GitHub - kusl/mesh-notes", img: PreviewImage? = image) =
        PreviewContent(url = url, fetchedAtMs = fetchedAt, title = title, description = "Offline-first notes", siteName = "GitHub", image = img)

    private fun preview(second: Long, url: String = gh, signer: Ed25519Identity = alice, target: RecordKey = note.key, fetchedAt: Long = Fixtures.T0 + 9_000) =
        Records.signLinkPreview(signer, Fixtures.id(second, 3), target, content(url, fetchedAt))

    private fun removal(second: Long, url: String = gh) = Records.signRemoval(alice, Fixtures.id(second, 4), note.key, url)

    private fun invalid(record: SignedRecord, fragment: String) {
        try {
            Records.verify(record, Ed25519Verifier)
            fail("Expected refusal: $fragment")
        } catch (e: InvalidRecordException) {
            assertTrue(e.message, e.message!!.contains(fragment))
        }
    }

    /** Signs [map] as [signer] would, whatever it says. */
    private fun forge(type: Int, map: CborMap, signer: Ed25519Identity): SignedRecord {
        val payload = Cbor.encode(map)
        return SignedRecord(type, payload, signer.sign(Records.signingPreimage(payload)))
    }

    @Test
    fun `previews sign, verify and read back exactly`() {
        val p = preview(10)
        val v = Records.verify(p.record, Ed25519Verifier) as VerifiedLinkPreview
        assertEquals(p.preview, v.preview)
        assertEquals(RecordType.LINK_PREVIEW, v.key.knownType)
        assertEquals(note.key, v.preview.target)
        assertEquals(image, v.preview.content.image)
        val map = Cbor.decode(p.record.payload) as CborMap
        assertEquals((0L..16L).toSet() - 8L, map.entries.keys) // no resolved URL: it equals the URL
        assertEquals(3L, map.requireUint(1))
        val r = removal(11)
        val vr = Records.verify(r.record, Ed25519Verifier) as VerifiedRemoval
        assertEquals(gh, vr.removal.url)
        assertEquals((0L..7L).toSet(), (Cbor.decode(r.record.payload) as CborMap).entries.keys)
    }

    @Test
    fun `existing note and annotation bytes are unchanged`() {
        val id = Uuid7.of(0x0189_ABCD_EF01L, 0xABC, 0x1234_5678_9ABC_DEF0L)
        assertEquals("d64a2861633bff06c7fc676f0eb810428d4281ddb5ab54c9be0323d51445754a", Hex.encode(Hashes.sha256(Records.notePayload(alice.publicKey, id, Fixtures.bareBody("hi")))))
    }

    @Test
    fun `optional fields are left out and image fields go together`() {
        val bare = Records.signLinkPreview(alice, Fixtures.id(12), note.key, PreviewContent(url = yt, resolvedUrl = yt, fetchedAtMs = 5))
        assertEquals(setOf(0L, 1L, 2L, 3L, 4L, 5L, 6L, 7L, 9L), (Cbor.decode(bare.record.payload) as CborMap).entries.keys)
        val full = Cbor.decode(preview(13).record.payload) as CborMap
        val partial = CborMap(full.entries.filterKeys { it != 15L })
        invalid(forge(3, partial, alice), "all together")
    }

    @Test
    fun `only the note's author can sign previews and removals`() {
        // Bob can't even build one for Alice's note...
        try {
            Records.signLinkPreview(bob, Fixtures.id(20), note.key, content())
            fail("Bob signed a preview for Alice's note")
        } catch (_: IllegalArgumentException) {
        }
        // ...and one he forges by hand is refused on arrival, whether or not the note is here.
        val alicePreview = Cbor.decode(preview(21).record.payload) as CborMap
        val asBob = CborMap(alicePreview.entries + (3L to CborBytes(bob.publicKey.bytes())))
        invalid(forge(3, asBob, bob), "Only the note's author")
        val aliceRemoval = Cbor.decode(removal(22).record.payload) as CborMap
        invalid(forge(4, CborMap(aliceRemoval.entries + (3L to CborBytes(bob.publicKey.bytes()))), bob), "Only the note's author")
        try {
            Records.decodeUnverified(forge(4, CborMap(aliceRemoval.entries + (3L to CborBytes(bob.publicKey.bytes()))), bob))
            fail()
        } catch (_: InvalidRecordException) {
        }
    }

    @Test
    fun `tampering is caught and bounds are enforced on decode`() {
        val p = preview(30)
        val flipped = p.record.payload.copyOf().also { it[it.size - 3] = (it[it.size - 3].toInt() xor 1).toByte() }
        invalid(SignedRecord(p.record.typeCode, flipped, p.record.signature), "")
        val map = Cbor.decode(p.record.payload) as CborMap
        invalid(forge(3, CborMap(map.entries + (10L to CborText("x".repeat(201)))), alice), "title")
        invalid(forge(3, CborMap(map.entries + (7L to CborText("http://example.org/"))), alice), "https")
        invalid(forge(3, CborMap(map.entries + (7L to CborText("https://e.org/" + "a".repeat(2_040)))), alice), "longer")
        invalid(forge(3, CborMap(map.entries + (13L to CborBytes(ByteArray(31)))), alice), "32 bytes")
        // Control characters in a validly signed title are cleaned for display.
        val dirty = forge(3, CborMap(map.entries + (10L to CborText("Hi\u0000‮there"))), alice)
        assertEquals("Hithere", (Records.verify(dirty, Ed25519Verifier) as VerifiedLinkPreview).preview.content.title)
        // Unknown fields from newer versions are tolerated.
        val extended = forge(3, CborMap(map.entries + (40L to CborText("future"))), alice)
        assertEquals(gh, (Records.verify(extended, Ed25519Verifier) as VerifiedLinkPreview).preview.url)
    }

    @Test
    fun `one card per URL, newest wins, removals hide older previews in any arrival order`() {
        val oldGh = preview(40)
        val newGh = preview(42)
        val ytP = preview(41, yt)
        val removeGh = removal(43)
        val reAdded = preview(44)
        fun active(vararg records: VerifiedRecord): List<LinkPreview> {
            val previews = records.filterIsInstance<VerifiedLinkPreview>().map { it.preview }
            val removals = records.filterIsInstance<VerifiedRemoval>().map { it.removal }
            return PreviewResolver.active(note.key, previews, removals, note.note.body.text)
        }
        assertEquals(listOf(newGh.preview, ytP.preview), active(oldGh, ytP, newGh))
        assertEquals(listOf(newGh.preview, ytP.preview), active(newGh, oldGh, ytP))
        // A removal suppresses every older preview for its URL, even arriving first.
        assertEquals(listOf(ytP.preview), active(removeGh, oldGh, newGh, ytP))
        assertEquals(listOf(ytP.preview), active(oldGh, ytP, removeGh, newGh))
        // A newer preview after the removal brings a card back.
        assertEquals(listOf(reAdded.preview, ytP.preview), active(reAdded, removeGh, oldGh, ytP))
        // Same millisecond: the later fetch wins.
        val a = Records.signLinkPreview(alice, Uuid7.of(Fixtures.T0 + 50_000, 1, 1), note.key, content(fetchedAt = 100))
        val b = Records.signLinkPreview(alice, Uuid7.of(Fixtures.T0 + 50_000, 0, 9), note.key, content(fetchedAt = 200))
        assertEquals(listOf(b.preview), active(a, b))
        // Previews for other notes, or forged into the list by anyone else, never show.
        val other = Fixtures.note(second = 99)
        assertEquals(emptyList<LinkPreview>(), active(preview(45, target = other.key)))
        val forged = oldGh.preview.copy(author = bob.publicKey)
        assertEquals(emptyList<LinkPreview>(), PreviewResolver.active(note.key, listOf(forged), emptyList()))
    }

    @Test
    fun `records of unknown types are verified against the exact bytes and kept whole`() {
        val payload = Cbor.encode(
            cborMap {
                uint(0, 1); uint(1, 77); text(2, "ED25519"); bytes(3, bob.publicKey.bytes()); bytes(4, Fixtures.id(60).toBytes())
                text(5, "something new"); put(6, CborArray(listOf(CborUInt(1), CborDouble(2.5))))
            },
        )
        val record = SignedRecord(77, payload, bob.sign(Records.signingPreimage(payload)))
        val v = Records.verify(record, Ed25519Verifier) as VerifiedUnknown
        assertEquals(RecordKey(77, bob.publicKey, Fixtures.id(60)), v.key)
        assertNull(v.key.knownType)
        assertArrayEquals(payload, v.record.payload)
        // Byte for byte through manifests, record lists and bundles.
        assertEquals(listOf(record), SyncProtocol.decodeRecords(SyncProtocol.encodeRecords(listOf(record))))
        assertEquals(listOf(v.key), SyncProtocol.decodeKeys(SyncProtocol.encodeKeys(listOf(v.key))))
        assertEquals(listOf(note.record, record), RecordBundle.decode(RecordBundle.encode(listOf(note.record, record))))
        // A bad signature, a different envelope type, another key type or an oversized payload is refused.
        invalid(SignedRecord(77, payload, alice.sign(Records.signingPreimage(payload))), "Bad signature")
        invalid(SignedRecord(78, payload, record.signature), "envelope")
        val otherKey = Cbor.encode(CborMap((Cbor.decode(payload) as CborMap).entries + (2L to CborText("P256"))))
        invalid(SignedRecord(77, otherKey, bob.sign(Records.signingPreimage(otherKey))), "Unsupported key type")
        val big = Cbor.encode(CborMap((Cbor.decode(payload) as CborMap).entries + (5L to CborText("x".repeat(70_000)))))
        invalid(SignedRecord(77, big, bob.sign(Records.signingPreimage(big))), "over")
        val notCanonical = Hex.decode(Hex.encode(payload).replaceFirst("0001", "001801"))
        invalid(SignedRecord(77, notCanonical, bob.sign(Records.signingPreimage(notCanonical))), "Non-canonical")
    }

    @Test
    fun `hello capabilities are optional and invisible to version 1 readers`() {
        val hello = SyncProtocol.Hello(1, "node", 5, SyncProtocol.CAPABILITIES)
        val bytes = SyncProtocol.encodeHello(hello)
        assertEquals(hello, SyncProtocol.decodeHello(bytes))
        // What a version 1 reader does: keys 0..2 only.
        val map = Cbor.decode(bytes) as CborMap
        assertEquals(SyncProtocol.Hello(1, "node", 5), SyncProtocol.Hello(map.requireUint(0).toInt(), map.text(1) ?: "", map.uint(2) ?: 0))
        val old = SyncProtocol.encodeHello(SyncProtocol.Hello(1, "old", 2))
        assertEquals(emptyList<String>(), SyncProtocol.decodeHello(old).capabilities)
        assertEquals(1, SyncProtocol.VERSION)
        // Peers without records-any only get the original two types.
        val keys = listOf(note.key, preview(70).key, removal(71).key, RecordKey(77, bob.publicKey, Fixtures.id(72)))
        assertEquals(listOf(note.key), SyncProtocol.sendable(keys, emptyList()))
        assertEquals(keys, SyncProtocol.sendable(keys, listOf(SyncProtocol.CAP_RECORDS_ANY)))
    }

    @Test
    fun `blobs travel as hash and bytes pairs and are checked`() {
        val data = "RIFF....WEBP".encodeToByteArray()
        val good = SyncProtocol.Blob(Hex.encode(Hashes.sha256(data)), data)
        val bad = SyncProtocol.Blob("00".repeat(32), data)
        val back = SyncProtocol.decodeBlobs(SyncProtocol.encodeBlobs(listOf(good, bad)))
        assertEquals(listOf(true, false), back.map { it.hashMatches })
        assertEquals(listOf(good.sha256), SyncProtocol.decodeHashes(SyncProtocol.encodeHashes(listOf(good.sha256))))
        val tooBig = SyncProtocol.Blob("11".repeat(32), ByteArray(PreviewImage.MAX_BYTES + 1))
        assertEquals(0, SyncProtocol.decodeBlobs(SyncProtocol.encodeBlobs(listOf(tooBig))).size)
    }

    @Test
    fun `bundles carry thumbnails in key 3, drop tampered ones, and QR codes never carry them`() {
        val data = "RIFF-thumb".encodeToByteArray()
        val blob = SyncProtocol.Blob(Hex.encode(Hashes.sha256(data)), data)
        val tampered = SyncProtocol.Blob(blob.sha256, "RIFF-other".encodeToByteArray())
        val p = preview(80)
        val bytes = RecordBundle.encode(listOf(note.record, p.record), listOf(blob, tampered))
        val contents = RecordBundle.decodeContents(bytes)
        assertEquals(listOf(note.record, p.record), contents.records)
        assertEquals(listOf(blob.sha256), contents.blobs.map { it.sha256 })
        assertEquals(1, contents.droppedBlobs)
        assertEquals("meshnotes-bundle", (Cbor.decode(bytes) as CborMap).text(0))
        // No blobs: no key 3, so the bytes are what version 1 wrote.
        assertEquals(setOf(0L, 1L, 2L), (Cbor.decode(RecordBundle.encode(listOf(note.record))) as CborMap).entries.keys)
        val qr = QrPayload.textForNote(note.record, emptyList(), listOf(p.record, removal(81).record))!!
        assertEquals(3, RecordBundle.fromText(qr).size)
        assertEquals(setOf(0L, 1L, 2L), (Cbor.decode(Base64Url.decode(qr.removePrefix(RecordBundle.TEXT_PREFIX))) as CborMap).entries.keys)
    }

    @Test
    fun `the QR code falls back to fewer records before giving up`() {
        val annotation = Records.signAnnotation(bob, Fixtures.id(90, 5), note.key, Fixtures.weather())
        val bulky = (0 until 6).map { i ->
            Records.signLinkPreview(alice, Fixtures.id(91L + i), note.key, content(fetchedAt = i.toLong(), title = "T".repeat(200)).copy(description = "D".repeat(400))).record
        }
        val withAnnotation = QrPayload.textForNote(note.record, listOf(annotation.record), bulky)!!
        assertEquals(listOf(note.record, annotation.record), RecordBundle.fromText(withAnnotation))
        val huge = Fixtures.note(second = 7, body = Fixtures.fullBody("x".repeat(1_800)))
        val bigAnnotation = Records.signAnnotation(bob, Fixtures.id(98), huge.key, Fixtures.weather())
        val alone = QrPayload.textForNote(huge.record, listOf(bigAnnotation.record), emptyList())
        assertEquals(listOf(huge.record), RecordBundle.fromText(alone!!))
        val tooLong = Fixtures.note(second = 8, body = Fixtures.fullBody("x".repeat(3_000)))
        assertNull(QrPayload.textForNote(tooLong.record, emptyList(), emptyList()))
    }
}
