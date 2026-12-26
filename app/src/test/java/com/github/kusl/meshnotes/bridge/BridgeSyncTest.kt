package com.github.kusl.meshnotes.bridge

import android.app.Application
import com.github.kusl.meshnotes.core.BridgeClient
import com.github.kusl.meshnotes.core.BridgeException
import com.github.kusl.meshnotes.core.BridgeProblem
import com.github.kusl.meshnotes.core.BridgeProtocol
import com.github.kusl.meshnotes.core.Cbor
import com.github.kusl.meshnotes.core.CborMap
import com.github.kusl.meshnotes.core.CborUInt
import com.github.kusl.meshnotes.core.FakeTranscoder
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Fixtures.bob
import com.github.kusl.meshnotes.core.PreviewContent
import com.github.kusl.meshnotes.core.PreviewImage
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.core.VerifiedNote
import com.github.kusl.meshnotes.data.BlobStore
import com.github.kusl.meshnotes.data.BridgeLedger
import com.github.kusl.meshnotes.data.IngestResult
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.RecordIngest
import com.github.kusl.meshnotes.data.futureRecord
import java.io.File
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BridgeSyncTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val bridge = FakeBridge()
    private val phones = ArrayList<Phone>()
    private var now = Fixtures.T0

    private inner class Phone(name: String, limits: BridgeSync.Limits = BridgeSync.Limits(), var images: Boolean = true, var free: Long = Long.MAX_VALUE) {
        val store = NoteStore(app.also { it.deleteDatabase(name) }, name)
        val ledger = BridgeLedger(store)
        val ingest = RecordIngest(store)
        val blobs = BlobStore(store, File(app.filesDir, "$name-blobs").apply { deleteRecursively() }, FakeTranscoder()::isDecodable)
        val engine = BridgeSync(store, ledger, ingest, blobs, { images }, { alice.publicKey }, { free }, limits) { now }

        init {
            phones += this
        }

        suspend fun sync(address: String = "https://bridge.example"): BridgeOutcome {
            val client = BridgeClient(URI(address), bridge)
            return engine.run(client, client.info())
        }

        suspend fun failure(): BridgeException = try {
            sync()
            throw AssertionError("Expected the sync to fail")
        } catch (e: BridgeException) {
            e
        }
    }

    @After
    fun tearDown() {
        phones.forEach { it.store.close() }
    }

    private fun note(second: Long, text: String = "note $second") = Records.signNote(alice, Fixtures.id(second), Fixtures.bareBody(text))

    private fun envelope(record: SignedRecord) = Cbor.encode(record.toCbor())

    private fun offer(vararg notes: VerifiedNote) = notes.forEach { bridge.records.add(envelope(it.record)) }

    @Test
    fun `records of every type and thumbnails travel between phones that never meet`() = runBlocking<Unit> {
        val link = "https://github.com/kusl/mesh-notes"
        val webp = "RIFF".encodeToByteArray() + ByteArray(2_000) { it.toByte() }
        val sha = BridgeProtocol.idOf(webp)
        val n = note(1, "Read $link")
        val preview = Records.signLinkPreview(alice, Fixtures.id(2), n.key, PreviewContent(url = link, fetchedAtMs = 9, title = "T", image = PreviewImage(sha, webp.size.toLong(), 400, 225)))
        val removal = Records.signRemoval(alice, Fixtures.id(3), n.key, "https://example.org/old")
        val annotation = Records.signAnnotation(alice, Fixtures.id(4), n.key, Fixtures.weather())
        val future = futureRecord(bob, Fixtures.id(5))
        val writer = Phone("writer.db")
        writer.store.insert(listOf(n, preview, removal, annotation), Origin.WRITTEN_HERE)
        writer.ingest.ingest(listOf(future), Origin.MESH)
        writer.blobs.put(sha, webp)

        val out = writer.sync()
        assertEquals(5 to 1, out.sent to out.imagesSent)
        assertTrue(out.complete)

        val reader = Phone("reader.db")
        val back = reader.sync()
        assertEquals(IngestResult(5, 0, 0), back.received)
        assertEquals(0 to 1, back.sent to back.imagesReceived)
        assertEquals(writer.store.keys(), reader.store.keys())
        assertEquals(writer.store.allRecords().toSet(), reader.store.allRecords().toSet())
        assertEquals(Origin.BRIDGE, reader.store.findNote(alice.publicKey, n.note.id)!!.origin)
        assertArrayEquals(webp, reader.blobs.get(sha))
        assertEquals(1, bridge.previews.records.size)
    }

    @Test
    fun `nothing new costs one small request`() = runBlocking<Unit> {
        val phone = Phone("idle.db")
        phone.store.insert(listOf(note(1)), Origin.WRITTEN_HERE)
        phone.sync()
        phone.sync()
        bridge.requests.clear()
        assertEquals(BridgeOutcome(), phone.sync())
        assertEquals(listOf("GET /bridge/v1"), bridge.requests)
    }

    @Test
    fun `a long history arrives page by page and continues where it stopped`() = runBlocking<Unit> {
        offer(*(1L..7L).map { note(it) }.toTypedArray())
        val phone = Phone("pages.db", BridgeSync.Limits(pageRecords = 2))
        var pulls = 0
        bridge.before = { if (it.url.rawQuery != null && ++pulls == 3) FakeBridge.html(502) else null }
        assertEquals(BridgeProblem.AWAY, phone.failure().problem)
        assertEquals(4L, phone.store.counts().notes)
        assertEquals(bridge.records.cursor(4), phone.ledger.mark("records")!!.cursor)
        bridge.before = { null }
        bridge.requests.clear()
        assertEquals(3, phone.sync().received.added)
        assertEquals(2, bridge.count("GET /bridge/v1/mesh-notes/records/records?"))
        assertEquals(0, bridge.count("POST"))
    }

    @Test
    fun `being killed after storing a page but before saving the cursor loses and repeats nothing`() = runBlocking<Unit> {
        val notes = (1L..3L).map { note(it) }
        offer(*notes.toTypedArray())
        val phone = Phone("killed.db")
        phone.ingest.ingest(notes.map { it.record }, Origin.BRIDGE)
        val outcome = phone.sync()
        assertEquals(IngestResult(0, 3, 0), outcome.received)
        assertEquals(0, outcome.sent)
        assertEquals(3L, phone.store.counts().notes)
    }

    @Test
    fun `garbage and forgeries are passed over and the good records kept`() = runBlocking<Unit> {
        val good = listOf(note(1), note(2), note(3))
        val forged = SignedRecord(good[0].record.typeCode, note(9).record.payload, ByteArray(64))
        offer(good[0])
        bridge.records.add("not cbor".encodeToByteArray())
        bridge.records.add(envelope(forged))
        offer(good[1])
        bridge.records.add(envelope(note(8).record), id = "00".repeat(32))
        offer(good[2])
        val phone = Phone("garbage.db", BridgeSync.Limits(pageRecords = 2))
        assertEquals(IngestResult(3, 0, 3), phone.sync().received)
        assertEquals(good.map { it.key }.toSet(), phone.store.keys())
        bridge.requests.clear()
        phone.sync()
        assertEquals(1, bridge.requests.size)
    }

    @Test
    fun `a forged copy on the server can't keep the real note from being sent`() = runBlocking<Unit> {
        val real = note(1)
        val phone = Phone("censor.db")
        phone.store.insert(listOf(real), Origin.WRITTEN_HERE)
        bridge.records.add(envelope(SignedRecord(real.record.typeCode, real.record.payload, ByteArray(64))))
        assertEquals(1, phone.sync().sent)
        assertEquals(BridgeProtocol.idOf(envelope(real.record)), bridge.records.records.last().id)
    }

    @Test
    fun `an envelope with extra fields is accepted and passed on in its canonical form`() = runBlocking<Unit> {
        val n = note(1)
        val padded = Cbor.encode(CborMap(n.record.toCbor().entries + (9L to CborUInt(1))))
        bridge.records.add(padded)
        val phone = Phone("padded.db")
        val outcome = phone.sync()
        assertEquals(1 to 1, outcome.received.added to outcome.sent)
        assertEquals(BridgeProtocol.idOf(envelope(n.record)), bridge.records.records.last().id)
        assertEquals(0, phone.sync().sent)
    }

    @Test
    fun `after the server starts over, only what it lacks is sent again`() = runBlocking<Unit> {
        val phone = Phone("epoch.db")
        phone.store.insert(listOf(note(1), note(2), note(3)), Origin.WRITTEN_HERE)
        assertEquals(3, phone.sync().sent)
        bridge.records.restart()
        offer(note(2), note(4))
        val outcome = phone.sync()
        assertEquals(IngestResult(1, 1, 0), outcome.received)
        assertEquals(2, outcome.sent)
        assertEquals(4, bridge.records.records.size)
        assertEquals(bridge.records.epoch, phone.ledger.mark("records")!!.epoch)
    }

    @Test
    fun `a server that starts over in the middle of a push is pulled again first`() = runBlocking<Unit> {
        val phone = Phone("midpush.db", BridgeSync.Limits(batchRecords = 1))
        phone.store.insert(listOf(note(1), note(2)), Origin.WRITTEN_HERE)
        var posts = 0
        bridge.before = {
            if (it.method == "POST" && ++posts == 2) bridge.records.restart()
            null
        }
        val outcome = phone.sync()
        assertTrue(outcome.complete)
        assertEquals(setOf(note(1), note(2)).map { BridgeProtocol.idOf(envelope(it.record)) }.toSet(), bridge.records.records.map { it.id }.toSet())
        assertEquals(0L, phone.ledger.unsentCount())
    }

    @Test
    fun `a new address with the same epoch doesn't start over`() = runBlocking<Unit> {
        val phone = Phone("moved.db")
        phone.store.insert(listOf(note(1)), Origin.WRITTEN_HERE)
        phone.sync("https://old.example")
        phone.sync("https://old.example")
        bridge.requests.clear()
        phone.sync("https://new.example")
        assertEquals(1, bridge.requests.size)
    }

    @Test
    fun `batches shrink until the server takes them, and one hopeless record isn't tried forever`() = runBlocking<Unit> {
        val phone = Phone("large.db")
        val big = note(9, "x".repeat(9_000))
        phone.store.insert((1L..6L).map { note(it) } + big, Origin.WRITTEN_HERE)
        bridge.maxPushRecords = 500
        bridge.before = { if (it.method == "POST" && it.body!!.size > 2_000) FakeBridge.html(413) else null }
        assertEquals(6, phone.sync().sent)
        assertEquals(0L, phone.ledger.unsentCount())
        bridge.requests.clear()
        phone.sync()
        assertEquals(0, bridge.count("POST"))
    }

    @Test
    fun `records over the channel's limit stay home without a request`() = runBlocking<Unit> {
        bridge.records.maxRecordBytes = 1_000
        val phone = Phone("limit.db")
        phone.store.insert(listOf(note(1), note(2, "x".repeat(5_000))), Origin.WRITTEN_HERE)
        assertEquals(1, phone.sync().sent)
        assertEquals(1, bridge.count("POST"))
        assertEquals(0L, phone.ledger.unsentCount())
    }

    @Test
    fun `a page that is too large is asked for in smaller pieces`() = runBlocking<Unit> {
        offer(*(1L..5L).map { note(it) }.toTypedArray())
        bridge.before = {
            val limit = it.url.rawQuery?.substringAfter("limit=")?.substringBefore('&')?.toInt() ?: 0
            if (limit > 2) HttpOversized.answer(it.maxBytes) else null
        }
        val phone = Phone("bigpage.db", BridgeSync.Limits(pageRecords = 8))
        assertEquals(5, phone.sync().received.added)
    }

    private object HttpOversized {
        fun answer(maxBytes: Int) = com.github.kusl.meshnotes.core.HttpResult(200, emptyMap(), ByteArray(maxBytes + 1))
    }

    @Test
    fun `a short pause is waited out and a long one ends the sync with progress kept`() = runBlocking<Unit> {
        val phone = Phone("busy.db", BridgeSync.Limits(batchRecords = 1))
        phone.store.insert(listOf(note(1), note(2), note(3)), Origin.WRITTEN_HERE)
        var posts = 0
        bridge.before = {
            if (it.method != "POST") {
                null
            } else {
                when (++posts) {
                    1 -> FakeBridge.html(429, mapOf("retry-after" to "0"))
                    4 -> FakeBridge.error(429, "upload_budget", "600")
                    else -> null
                }
            }
        }
        val e = phone.failure()
        assertEquals(BridgeProblem.BUSY to 600_000L, e.problem to e.retryAfterMs)
        assertEquals(1L, phone.ledger.unsentCount())
        assertEquals(1, phone.sync().sent)
    }

    @Test
    fun `a closed channel, a web page and a stuck cursor are errors, not loops`() = runBlocking<Unit> {
        val phone = Phone("odd.db")
        phone.store.insert(listOf(note(1)), Origin.WRITTEN_HERE)
        bridge.before = { if (it.url.path == "/bridge/v1") null else FakeBridge.error(404, "unknown_channel") }
        assertEquals(BridgeProblem.CHANNEL_CLOSED, phone.failure().problem)
        bridge.before = { if (it.url.path == "/bridge/v1") null else FakeBridge.html(200) }
        assertEquals(BridgeProblem.NOT_A_BRIDGE, phone.failure().problem)
        bridge.before = {
            if (it.url.rawQuery == null) null else FakeBridge.json(200, """{"epoch":"${bridge.records.epoch}","reset":true,"records":[],"cursor":"same","more":true}""")
        }
        assertEquals(BridgeProblem.NOT_A_BRIDGE, phone.failure().problem)
        bridge.before = { null }
        assertEquals(1, phone.sync().sent)
    }

    @Test
    fun `an endless channel is taken in portions`() = runBlocking<Unit> {
        offer(*(1L..5L).map { note(it) }.toTypedArray())
        val phone = Phone("portions.db", BridgeSync.Limits(pageRecords = 1, pagesPerSync = 3))
        phone.store.insert(listOf(note(9)), Origin.WRITTEN_HERE)
        val first = phone.sync()
        assertEquals(3 to 0, first.received.added to first.sent)
        assertFalse(first.complete)
        val second = phone.sync()
        assertEquals(2 to 1, second.received.added to second.sent)
        assertTrue(second.complete)
    }

    @Test
    fun `a full phone stops pulling and says so`() = runBlocking<Unit> {
        offer(note(1))
        val phone = Phone("full.db", free = 1_000)
        assertEquals(BridgeProblem.STORAGE_LOW, phone.failure().problem)
        phone.free = Long.MAX_VALUE
        assertEquals(1, phone.sync().received.added)
    }

    @Test
    fun `once a month the channel is read again without sending anything twice`() = runBlocking<Unit> {
        val phone = Phone("monthly.db")
        phone.store.insert(listOf(note(1), note(2)), Origin.WRITTEN_HERE)
        phone.sync()
        now += 31L * 24 * 60 * 60_000
        bridge.requests.clear()
        val outcome = phone.sync()
        assertEquals(IngestResult(0, 2, 0) to 0, outcome.received to outcome.sent)
        assertEquals("GET /bridge/v1/mesh-notes/records/records?limit=100", bridge.requests[1])
        assertEquals(now, phone.ledger.mark("records")!!.startedAtMs)
    }

    @Test
    fun `thumbnails follow their switch, never fail the records and are not asked for in every sync`() = runBlocking<Unit> {
        val webp = "RIFF".encodeToByteArray() + ByteArray(500) { 7 }
        val sha = BridgeProtocol.idOf(webp)
        val n = note(1, "https://a.example")
        val preview = Records.signLinkPreview(alice, Fixtures.id(2), n.key, PreviewContent(url = "https://a.example", fetchedAtMs = 1, image = PreviewImage(sha, webp.size.toLong(), 10, 10)))
        offer(n)
        bridge.records.add(envelope(preview.record))
        val phone = Phone("images.db", images = false)
        phone.sync()
        assertEquals(0, bridge.count("GET /bridge/v1/mesh-notes/previews"))

        phone.images = true
        phone.sync()
        phone.sync()
        assertEquals(1, bridge.count("GET /bridge/v1/mesh-notes/previews"))
        assertNull(phone.blobs.get(sha))

        bridge.previews.add(webp)
        now += 60_000
        assertEquals(1, phone.sync().imagesReceived)
        assertArrayEquals(webp, phone.blobs.get(sha))
        phone.sync()
        assertEquals(0, bridge.count("HEAD") + bridge.count("POST"))

        val other = "RIFF".encodeToByteArray() + ByteArray(600) { 3 }
        phone.blobs.put(BridgeProtocol.idOf(other), other)
        phone.store.insert(listOf(note(5)), Origin.WRITTEN_HERE)
        bridge.before = { if (it.url.path.contains("/previews/")) FakeBridge.html(500) else null }
        val outcome = phone.sync()
        assertEquals(1 to 0, outcome.sent to outcome.imagesSent)
        bridge.before = { null }
        now += 5 * 60_000
        assertEquals(1, phone.sync().imagesSent)
        assertEquals(2, bridge.previews.records.size)
    }

    @Test
    fun `a thumbnail the server already has isn't uploaded`() = runBlocking<Unit> {
        val webp = "RIFF".encodeToByteArray() + ByteArray(700) { 1 }
        bridge.previews.add(webp)
        val phone = Phone("known.db")
        phone.blobs.put(BridgeProtocol.idOf(webp), webp)
        assertEquals(0, phone.sync().imagesSent)
        assertEquals(1 to 0, bridge.count("HEAD") to bridge.count("POST"))
        phone.sync()
        assertEquals(1, bridge.count("HEAD"))
    }
}
