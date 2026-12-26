package com.github.kusl.meshnotes.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.github.kusl.meshnotes.core.Cbor
import com.github.kusl.meshnotes.core.CborBytes
import com.github.kusl.meshnotes.core.CborMap
import com.github.kusl.meshnotes.core.Ed25519Identity
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Fixtures.bob
import com.github.kusl.meshnotes.core.PreviewContent
import com.github.kusl.meshnotes.core.PreviewImage
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.RecordType
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.core.Uuid7
import com.github.kusl.meshnotes.core.cborMap
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A record of a type from some future version, validly signed. */
fun futureRecord(signer: Ed25519Identity, id: Uuid7, type: Int = 77, padding: Int = 0): SignedRecord {
    val payload = Cbor.encode(
        cborMap {
            uint(0, 1); uint(1, type.toLong()); text(2, "ED25519"); bytes(3, signer.publicKey.bytes()); bytes(4, id.toBytes())
            text(5, "from the future"); bytes(6, ByteArray(padding))
        },
    )
    return SignedRecord(type, payload, signer.sign(Records.signingPreimage(payload)))
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LinkPreviewStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var store: NoteStore
    private lateinit var ingest: RecordIngest

    private val gh = "https://github.com/kusl/mesh-notes"
    private val yt = "https://www.youtube.com/watch?v=IKiKCSvWaEw"
    private val note = Records.signNote(alice, Fixtures.id(1), Fixtures.bareBody("Both: $gh and $yt"))

    private fun preview(second: Long, url: String = gh, title: String = "Title $second", image: PreviewImage? = null) =
        Records.signLinkPreview(alice, Fixtures.id(second, 2), note.key, PreviewContent(url = url, fetchedAtMs = Fixtures.T0 + second, title = title, image = image))

    private fun removal(second: Long, url: String = gh) = Records.signRemoval(alice, Fixtures.id(second, 3), note.key, url)

    @Before
    fun setUp() {
        app.deleteDatabase(NoteStore.NAME)
        store = NoteStore(app)
        ingest = RecordIngest(store)
        runBlocking { store.start() }
    }

    @After
    fun tearDown() {
        store.close()
    }

    @Test
    fun `a version 1 database upgrades in place and keeps every row`() = runBlocking {
        store.close()
        app.deleteDatabase(NoteStore.NAME)
        // The schema exactly as version 1 created it, with one of everything in it.
        val v1 = object : SQLiteOpenHelper(app, NoteStore.NAME, null, 1) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL("CREATE TABLE notes (author BLOB NOT NULL, uuid_hi INTEGER NOT NULL, uuid_lo INTEGER NOT NULL, created_at_ms INTEGER NOT NULL, text TEXT NOT NULL, payload BLOB NOT NULL, signature BLOB NOT NULL, received_at_ms INTEGER NOT NULL, origin INTEGER NOT NULL, captured_count INTEGER NOT NULL, location_status INTEGER NOT NULL, weather_status INTEGER NOT NULL, PRIMARY KEY (author, uuid_hi, uuid_lo))")
                db.execSQL("CREATE INDEX notes_feed ON notes (created_at_ms DESC, uuid_hi DESC, uuid_lo DESC, author DESC)")
                db.execSQL("CREATE INDEX notes_by_author ON notes (author, created_at_ms DESC, uuid_hi DESC, uuid_lo DESC)")
                db.execSQL("CREATE TABLE note_sensors (author BLOB NOT NULL, uuid_hi INTEGER NOT NULL, uuid_lo INTEGER NOT NULL, sensor INTEGER NOT NULL, status INTEGER NOT NULL, value_count INTEGER NOT NULL, vals BLOB NOT NULL, PRIMARY KEY (author, uuid_hi, uuid_lo, sensor))")
                db.execSQL("CREATE TABLE weather_annotations (author BLOB NOT NULL, uuid_hi INTEGER NOT NULL, uuid_lo INTEGER NOT NULL, target_author BLOB NOT NULL, target_hi INTEGER NOT NULL, target_lo INTEGER NOT NULL, observed_at_ms INTEGER NOT NULL, fetched_at_ms INTEGER NOT NULL, payload BLOB NOT NULL, signature BLOB NOT NULL, received_at_ms INTEGER NOT NULL, origin INTEGER NOT NULL, PRIMARY KEY (author, uuid_hi, uuid_lo))")
                db.execSQL("CREATE INDEX annotations_by_target ON weather_annotations (target_author, target_hi, target_lo)")
                db.execSQL("CREATE TABLE weather_queue (author BLOB NOT NULL, uuid_hi INTEGER NOT NULL, uuid_lo INTEGER NOT NULL, latitude REAL NOT NULL, longitude REAL NOT NULL, created_at_ms INTEGER NOT NULL, attempts INTEGER NOT NULL, next_attempt_at_ms INTEGER NOT NULL, last_error TEXT NOT NULL, PRIMARY KEY (author, uuid_hi, uuid_lo))")
                db.execSQL("CREATE TABLE author_aliases (author BLOB PRIMARY KEY NOT NULL, nickname TEXT NOT NULL)")
            }

            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        val n = note
        val a = Records.signAnnotation(bob, Fixtures.id(2), n.key, Fixtures.weather())
        v1.writableDatabase.apply {
            execSQL(
                "INSERT INTO notes VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf(alice.publicKey.bytes(), n.note.id.msb, n.note.id.lsb, n.note.createdAtMs, n.note.body.text, n.record.payload, n.record.signature, 5L, 1, 0, 2, 1),
            )
            execSQL(
                "INSERT INTO weather_annotations VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf(bob.publicKey.bytes(), a.annotation.id.msb, a.annotation.id.lsb, alice.publicKey.bytes(), n.note.id.msb, n.note.id.lsb, Fixtures.T0, Fixtures.T0 + 5_000, a.record.payload, a.record.signature, 6L, 1),
            )
            execSQL("INSERT INTO weather_queue VALUES (?, ?, ?, 52.5, 13.4, ?, 2, 99, 'offline')", arrayOf(alice.publicKey.bytes(), n.note.id.msb, n.note.id.lsb, n.note.createdAtMs))
            execSQL("INSERT INTO author_aliases VALUES (?, 'Bobby')", arrayOf(bob.publicKey.bytes()))
        }
        v1.close()

        val upgraded = NoteStore(app)
        upgraded.start()
        assertEquals(NoteStore.VERSION, upgraded.readableDatabase.version)
        val stored = upgraded.findNote(alice.publicKey, n.note.id)!!
        assertEquals(n.record, stored.record)
        assertEquals(listOf(a.key), stored.annotations.map { it.key })
        assertEquals(2, upgraded.dueWeather(nowMs = 100).single().attempts)
        assertEquals("Bobby", upgraded.aliases.value[bob.publicKey])
        assertEquals(setOf(n.key, a.key), upgraded.keys())
        // And the new tables work.
        upgraded.insert(listOf(preview(3)), Origin.MESH)
        upgraded.enqueuePreview(n.key, yt, nowMs = 0)
        assertEquals(1, upgraded.findNote(alice.publicKey, n.note.id)!!.activePreviews.size)
        assertEquals(1L, upgraded.counts().pendingPreviews)
        // The existing note renders with links without any change to what was stored.
        assertArrayEquals(n.record.payload, upgraded.records(listOf(n.key)).single().payload)
        upgraded.close()
    }

    @Test
    fun `previews arriving before their note attach when it arrives`() = runBlocking {
        val p = preview(5)
        assertEquals(IngestResult(1, 0, 0), ingest.ingest(listOf(p.record), Origin.MESH))
        assertTrue(store.feedPage(FeedQuery(), null).isEmpty())
        ingest.ingest(listOf(note.record), Origin.MESH)
        val item = store.feedPage(FeedQuery(), null).single()
        assertEquals(listOf(p.preview), item.previews)
        assertEquals(listOf(p.preview), store.findNote(alice.publicKey, note.note.id)!!.activePreviews)
    }

    @Test
    fun `a removal suppresses older previews whatever order they arrive in`() = runBlocking {
        val old = preview(10)
        val ytP = preview(11, yt)
        val remove = removal(12)
        ingest.ingest(listOf(remove.record), Origin.MESH)
        ingest.ingest(listOf(old.record, ytP.record), Origin.MESH)
        ingest.ingest(listOf(note.record), Origin.MESH)
        assertEquals(listOf(ytP.preview), store.findNote(alice.publicKey, note.note.id)!!.activePreviews)
        val again = preview(13)
        ingest.ingest(listOf(again.record), Origin.MESH)
        val active = store.feedPage(FeedQuery(), null).single().previews
        assertEquals(listOf(again.preview, ytP.preview), active)
        // Both kinds are kept, append-only, and relayed.
        assertEquals(setOf(note.key, old.key, ytP.key, remove.key, again.key), store.keys())
        assertEquals(5, store.allRecords().size)
    }

    @Test
    fun `previews and removals signed by anyone but the note's author are rejected, note present or not`() = runBlocking {
        fun forged(record: SignedRecord): SignedRecord {
            val map = Cbor.decode(record.payload) as CborMap
            val payload = Cbor.encode(CborMap(map.entries + (3L to CborBytes(bob.publicKey.bytes()))))
            return SignedRecord(record.typeCode, payload, bob.sign(Records.signingPreimage(payload)))
        }
        val r1 = ingest.ingest(listOf(forged(preview(20).record), forged(removal(21).record)), Origin.MESH)
        assertEquals(IngestResult(0, 0, 2), r1)
        ingest.ingest(listOf(note.record), Origin.MESH)
        assertEquals(IngestResult(0, 0, 1), ingest.ingest(listOf(forged(removal(22).record)), Origin.MESH))
        assertEquals(1L, store.counts().records)
    }

    @Test
    fun `duplicate delivery and tampered records`() = runBlocking {
        val p = preview(30)
        assertEquals(IngestResult(1, 1, 0), ingest.ingest(listOf(p.record, p.record), Origin.MESH))
        assertEquals(IngestResult(0, 1, 0), ingest.ingest(listOf(p.record), Origin.IMPORTED))
        val tampered = SignedRecord(p.record.typeCode, p.record.payload.copyOf().also { it[40] = (it[40] + 1).toByte() }, p.record.signature)
        assertEquals(IngestResult(0, 0, 1), ingest.ingest(listOf(tampered), Origin.MESH))
    }

    @Test
    fun `records of unknown types are kept byte for byte and relayed, within a budget`() = runBlocking {
        val future = futureRecord(bob, Fixtures.id(40))
        assertEquals(IngestResult(1, 0, 0), ingest.ingest(listOf(future), Origin.MESH))
        val key = RecordKey(77, bob.publicKey, Fixtures.id(40))
        assertTrue(key in store.keys())
        assertEquals(listOf(future), store.records(listOf(key)))
        assertTrue(future in store.allRecords())
        assertEquals(1L, store.counts().unknown)
        assertEquals(IngestResult(0, 1, 0), ingest.ingest(listOf(future), Origin.MESH))
        // A forged one is rejected like any other record.
        val bad = SignedRecord(77, future.payload, ByteArray(64))
        assertEquals(IngestResult(0, 0, 1), ingest.ingest(listOf(bad), Origin.MESH))

        store.close()
        app.deleteDatabase("capped.db")
        val capped = NoteStore(app, "capped.db", maxUnknownRecords = 3, maxUnknownBytes = 10_000)
        val capIngest = RecordIngest(capped)
        val many = (1..5).map { futureRecord(bob, Fixtures.id(50L + it)) }
        assertEquals(IngestResult(3, 0, 2), capIngest.ingest(many, Origin.MESH))
        assertEquals(3L, capped.counts().unknown)
        // Known types are never limited by the budget.
        assertEquals(IngestResult(1, 0, 0), capIngest.ingest(listOf(note.record), Origin.MESH))
        capped.close()
        app.deleteDatabase("capped.db")
        val bytesCapped = NoteStore(app, "capped.db", maxUnknownRecords = 100, maxUnknownBytes = 5_000)
        assertEquals(IngestResult(1, 0, 1), RecordIngest(bytesCapped).ingest(listOf(futureRecord(bob, Fixtures.id(60), padding = 3_000), futureRecord(bob, Fixtures.id(61), padding = 3_000)), Origin.MESH))
        bytesCapped.close()
        store = NoteStore(app)
    }

    @Test
    fun `the preview queue backs off, and the author's preview or removal ends a wait`() = runBlocking {
        store.insert(listOf(note), Origin.WRITTEN_HERE)
        store.enqueuePreview(note.key, gh, nowMs = 1_000)
        store.enqueuePreview(note.key, yt, nowMs = 1_000)
        store.enqueuePreview(note.key, gh, nowMs = 9_000) // already queued: keeps its place
        val jobs = store.duePreviews(nowMs = 1_000)
        assertEquals(setOf(gh, yt), jobs.map { it.url }.toSet())
        store.previewAttemptFailed(jobs.first { it.url == gh }, nextAttemptAtMs = 5_000, error = "timeout")
        assertEquals(listOf(yt), store.duePreviews(nowMs = 4_999).map { it.url })
        assertEquals(1, store.duePreviews(nowMs = 5_000).first { it.url == gh }.attempts)
        store.insert(listOf(preview(70)), Origin.MESH)
        store.insert(listOf(removal(71, yt)), Origin.MESH)
        assertEquals(emptySet<String>(), store.queuedPreviewUrls(note.key))
    }

    @Test
    fun `thumbnails wanted are the ones previews point at and this phone never had`() = runBlocking {
        val h1 = "aa".repeat(32)
        val h2 = "bb".repeat(32)
        store.insert(listOf(note, preview(80, image = PreviewImage(h1, 100, 400, 225)), preview(81, yt, image = PreviewImage(h2, 100, 400, 225))), Origin.MESH)
        assertEquals(setOf(h1, h2), store.wantedBlobHashes().toSet())
        assertTrue(store.isImageReferenced(h1))
        store.markBlobCached(h1, 100, nowMs = 1)
        store.markBlobCached(h2, 100, nowMs = 1)
        store.markBlobUncached(h2)
        assertEquals(emptyList<String>(), store.wantedBlobHashes()) // evicted ones aren't pulled straight back
        assertEquals(listOf(h1), store.cachedBlobHashes())
        assertEquals(listOf(h1, h2).sorted(), store.imageHashes(store.allRecords()).sorted())
        assertEquals(RecordType.LINK_PREVIEW, store.records(listOf(preview(80).key)).single().knownType)
    }
}
