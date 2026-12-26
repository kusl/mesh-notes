package com.github.kusl.meshnotes.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.github.kusl.meshnotes.core.Ed25519Identity
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Fixtures.bob
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SignedRecord
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BridgeLedgerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var store: NoteStore
    private lateinit var ledger: BridgeLedger

    @Before
    fun setUp() {
        app.deleteDatabase(NoteStore.NAME)
        store = NoteStore(app)
        ledger = BridgeLedger(store)
    }

    @After
    fun tearDown() {
        store.close()
    }

    private fun note(author: Ed25519Identity, second: Long) = Records.signNote(author, Fixtures.id(second), Fixtures.bareBody("note $second"))

    @Test
    fun `my own records go first, then the oldest, of every type`() = runBlocking<Unit> {
        val theirs = note(bob, 1)
        val mine = note(alice, 5)
        val annotation = Records.signAnnotation(bob, Fixtures.id(3), mine.key, Fixtures.weather())
        store.insert(listOf(theirs, mine, annotation), Origin.MESH)
        RecordIngest(store).ingest(listOf(futureRecord(bob, Fixtures.id(2))), Origin.MESH)
        val unsent = ledger.unsent(alice.publicKey, 10)
        assertEquals(listOf(1 to 5L, 1 to 1L, 77 to 2L, 2 to 3L), unsent.map { it.typeCode to (it.uuid.timestampMillis - Fixtures.T0) / 1_000 })
        assertEquals(4L, ledger.unsentCount())
        assertEquals(2, ledger.unsent(null, 2).size)
        ledger.recordsSent(unsent.take(3))
        assertEquals(listOf(annotation.key), ledger.unsent(null, 10))
        ledger.recordsSent(unsent)
        assertEquals(0L, ledger.unsentCount())
    }

    @Test
    fun `only the exact bytes held here count as known to the bridge`() = runBlocking<Unit> {
        val held = note(alice, 1)
        val missing = note(bob, 2)
        store.insert(listOf(held), Origin.WRITTEN_HERE)
        ledger.begin("records", "e1", 7)
        val forged = SignedRecord(held.record.typeCode, held.record.payload, ByteArray(64))
        ledger.pageStored("e1", "e1.5", listOf(forged, missing.record))
        assertEquals(BridgeMark("e1", "e1.5", 7), ledger.mark("records"))
        assertEquals(1L, ledger.unsentCount())
        ledger.pageStored("e1", "e1.6", listOf(held.record))
        assertEquals(0L, ledger.unsentCount())
        ledger.pageStored("other", "other.9", emptyList())
        assertEquals("e1.6", ledger.mark("records")!!.cursor)
    }

    @Test
    fun `a new epoch forgets what was sent on that channel only, and a rewind forgets nothing`() = runBlocking<Unit> {
        val n = note(alice, 1)
        store.insert(listOf(n), Origin.WRITTEN_HERE)
        store.markBlobCached("aa".repeat(32), 10, 1)
        ledger.begin("records", "e1", 1)
        ledger.begin("previews", "p1", 1)
        ledger.recordsSent(listOf(n.key))
        ledger.imagesSent(listOf("aa".repeat(32)))
        ledger.pageStored("e1", "e1.1", emptyList())
        ledger.rewind("records", 9)
        assertEquals(BridgeMark("e1", "", 9), ledger.mark("records"))
        assertEquals(0L, ledger.unsentCount())
        ledger.begin("records", "e2", 10)
        assertEquals(1L, ledger.unsentCount())
        assertEquals(emptyList<String>(), ledger.unsentImages(10))
        ledger.begin("previews", "p2", 10)
        assertEquals(listOf("aa".repeat(32)), ledger.unsentImages(10))
    }

    @Test
    fun `values are kept, replaced and removed`() = runBlocking<Unit> {
        assertNull(ledger.get(BridgeLedger.ADDRESS))
        ledger.put(BridgeLedger.ADDRESS to "https://a.example", BridgeLedger.ETAG to "\"x\"")
        ledger.put(BridgeLedger.ADDRESS to "https://b.example", BridgeLedger.ETAG to null)
        assertEquals("https://b.example", ledger.get(BridgeLedger.ADDRESS))
        assertNull(ledger.get(BridgeLedger.ETAG))
    }

    @Test
    fun `a version 2 database upgrades with every row and everything unsent`() = runBlocking<Unit> {
        val n = note(alice, 1)
        store.insert(listOf(n), Origin.WRITTEN_HERE)
        RecordIngest(store).ingest(listOf(futureRecord(bob, Fixtures.id(2))), Origin.MESH)
        store.setAlias(bob.publicKey, "Bob")
        store.close()
        val v2 = object : SQLiteOpenHelper(app, NoteStore.NAME, null, NoteStore.VERSION) {
            override fun onCreate(db: SQLiteDatabase) = Unit
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        v2.writableDatabase.apply {
            for (table in listOf("bridge_channels", "bridge_sent", "bridge_sent_images", "bridge_state")) execSQL("DROP TABLE $table")
            version = 2
        }
        v2.close()
        store = NoteStore(app)
        ledger = BridgeLedger(store)
        store.start()
        assertEquals(3, store.readableDatabase.version)
        assertEquals(n.record, store.findNote(alice.publicKey, n.note.id)!!.record)
        assertEquals("Bob", store.aliases.value[bob.publicKey])
        assertEquals(1L, store.counts().unknown)
        assertEquals(2L, ledger.unsentCount())
        assertNull(ledger.mark("records"))
    }
}
