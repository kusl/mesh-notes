package com.github.kusl.meshnotes.data

import android.app.Application
import com.github.kusl.meshnotes.core.CaptureStatus
import com.github.kusl.meshnotes.core.Ed25519Identity
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Fixtures.bob
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.RecordType
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.core.Uuid7
import com.github.kusl.meshnotes.core.WeatherReading
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class NoteStoreTest {
    private lateinit var store: NoteStore

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.deleteDatabase(NoteStore.NAME)
        store = NoteStore(app)
        runBlocking { store.start() }
    }

    @After
    fun tearDown() {
        store.close()
    }

    private fun note(author: Ed25519Identity, second: Long, text: String = "note $second", n: Int = 1) =
        Records.signNote(author, Fixtures.id(second, n), Fixtures.bareBody(text))

    @Test
    fun `the feed is in creation order whatever order notes arrived in`() = runBlocking {
        val notes = (1L..12L).map { note(if (it % 3 == 0L) bob else alice, it) }
        store.insert(notes.shuffled(java.util.Random(5)), Origin.MESH)
        val feed = store.feedPage(FeedQuery(), null, 100)
        assertEquals(notes.reversed().map { it.key }, feed.map { it.note.key })
    }

    @Test
    fun `keyset pages join up exactly, including ties in the same millisecond`() = runBlocking {
        // Several notes share a millisecond (different rand_a), and two authors share one UUID.
        val notes = (1L..30L).map { note(alice, it / 3, n = (it % 3).toInt() + 1) } + note(bob, 4, n = 2)
        store.insert(notes, Origin.MESH)
        val all = store.feedPage(FeedQuery(), null, 1_000)
        assertEquals(notes.size, all.size)
        val paged = ArrayList<FeedItem>()
        var cursor: FeedCursor? = null
        while (true) {
            val page = store.feedPage(FeedQuery(), cursor, 7)
            if (page.isEmpty()) break
            paged += page
            cursor = page.last().cursor
        }
        assertEquals(all.map { it.note.key }, paged.map { it.note.key })
        assertEquals(paged.map { it.note.key }.toSet().size, paged.size)
        // Newest first by UUIDv7 time, then UUID.
        assertEquals(paged.map { it.note.id }.sortedDescending(), paged.map { it.note.id })
    }

    @Test
    fun `duplicates by author and uuid are ignored`() = runBlocking {
        val a = note(alice, 1)
        assertEquals(InsertResult(1, 0), store.insert(listOf(a), Origin.WRITTEN_HERE))
        assertEquals(InsertResult(0, 1), store.insert(listOf(a), Origin.MESH))
        val sameUuidOtherAuthor = note(bob, 1)
        assertEquals(InsertResult(1, 0), store.insert(listOf(sameUuidOtherAuthor), Origin.MESH))
        assertEquals(2L, store.counts().notes)
        assertEquals(Origin.WRITTEN_HERE, store.findNote(alice.publicKey, a.note.id)!!.origin)
    }

    @Test
    fun `author filter and search`() = runBlocking {
        store.insert(listOf(note(alice, 1, "sunrise at the pier"), note(bob, 2, "rain again"), note(alice, 3, "100% humid_ish")), Origin.MESH)
        assertEquals(listOf(3L, 1L), store.feedPage(FeedQuery(authors = setOf(alice.publicKey)), null).map { (it.note.createdAtMs - Fixtures.T0) / 1000 })
        assertEquals(1, store.feedPage(FeedQuery(authors = setOf(bob.publicKey)), null).size)
        assertEquals(3, store.feedPage(FeedQuery(authors = setOf(alice.publicKey, bob.publicKey)), null).size)
        assertEquals(0, store.feedPage(FeedQuery(authors = emptySet()), null).size)
        assertEquals("sunrise at the pier", store.feedPage(FeedQuery(search = "SUNRISE"), null).single().note.body.text)
        // LIKE wildcards in the search are literal.
        assertEquals(1, store.feedPage(FeedQuery(search = "100%"), null).size)
        assertEquals(1, store.feedPage(FeedQuery(search = "d_i"), null).size)
        assertEquals(1, store.feedPage(FeedQuery(search = "%"), null).size)
        assertEquals(1, store.feedPage(FeedQuery(search = "rain", authors = setOf(bob.publicKey)), null).size)
        val authors = store.authors()
        assertEquals(listOf(alice.publicKey, bob.publicKey), authors.map { it.author })
        assertEquals(2, authors.first().notes)
    }

    @Test
    fun `late weather annotations link to their note`() = runBlocking {
        val n = note(alice, 10)
        val stranger = Records.signAnnotation(bob, Fixtures.id(20, 1), n.key, Fixtures.weather(fetchedAtMs = Fixtures.T0 + 50_000))
        val own = Records.signAnnotation(alice, Fixtures.id(30, 1), n.key, Fixtures.weather(fetchedAtMs = Fixtures.T0 + 10_000))
        // The annotation may arrive before its note.
        store.insert(listOf(stranger), Origin.MESH)
        store.insert(listOf(n, own), Origin.MESH)
        val item = store.feedPage(FeedQuery(), null).single()
        assertEquals(alice.publicKey, item.lateWeather!!.author) // The author's own lookup wins.
        val stored = store.findNote(alice.publicKey, n.note.id)!!
        assertEquals(listOf(own.key, stranger.key), stored.annotations.map { it.key }) // by fetched time
        assertEquals(setOf(n.key, own.key, stranger.key), store.keys())
        assertEquals(listOf(n.record, own.record), store.records(listOf(n.key, own.key, RecordKey(RecordType.NOTE, bob.publicKey, n.note.id))))
    }

    @Test
    fun `sensors are stored in their own table`() = runBlocking {
        val n = Fixtures.note()
        store.insert(listOf(n), Origin.WRITTEN_HERE)
        val rows = store.sensorRows(n.key)
        assertEquals(n.note.body.sensors.map { it.code }, rows.map { it.first })
        val accel = rows.first { it.first == 1 }
        assertEquals(CaptureStatus.CAPTURED.code, accel.second)
        assertEquals(listOf(0.1, 9.81, -0.2), accel.third.toList())
        assertTrue(rows.first { it.first == 9 }.third.isEmpty())
    }

    @Test
    fun `the weather queue backs off and empties`() = runBlocking {
        val n = note(alice, 1)
        store.insert(listOf(n), Origin.WRITTEN_HERE)
        store.enqueueWeather(n.key, 52.5, 13.4, n.note.createdAtMs, nowMs = 1_000)
        val job = store.dueWeather(nowMs = 1_000).single()
        assertEquals(n.key, job.target)
        store.weatherAttemptFailed(job, nextAttemptAtMs = 5_000, error = "offline")
        assertTrue(store.dueWeather(nowMs = 4_999).isEmpty())
        assertEquals(1, store.dueWeather(nowMs = 5_000).single().attempts)
        assertEquals(1L, store.counts().pendingWeather)
        // The author's own annotation, from wherever it arrives, ends the wait.
        store.insert(listOf(Records.signAnnotation(alice, Fixtures.id(9), n.key, Fixtures.weather())), Origin.MESH)
        assertEquals(0L, store.counts().pendingWeather)
    }

    @Test
    fun `nicknames are local, editable and removable`() = runBlocking {
        store.setAlias(bob.publicKey, "  Bob from the café  ")
        assertEquals("Bob from the café", store.aliases.value[bob.publicKey])
        store.setAlias(bob.publicKey, "Robert")
        assertEquals(mapOf(bob.publicKey to "Robert"), store.aliases.value)
        store.setAlias(bob.publicKey, " ")
        assertTrue(store.aliases.value.isEmpty())
    }

    @Test
    fun `missing notes and full exports`() = runBlocking {
        assertNull(store.findNote(alice.publicKey, Uuid7.of(5, 5, 5)))
        val n1 = note(alice, 1)
        val n2 = note(bob, 2)
        val a = Records.signAnnotation(bob, Fixtures.id(3), n1.key, Fixtures.weather())
        store.insert(listOf(a, n2, n1), Origin.IMPORTED)
        assertEquals(listOf(n1.record, n2.record, a.record), store.allRecords())
        assertNotNull(store.findNote(bob.publicKey, n2.note.id))
    }

    @Test
    fun `records survive a reopen`() = runBlocking {
        store.insert(listOf(note(alice, 1)), Origin.WRITTEN_HERE)
        store.setAlias(alice.publicKey, "Me")
        store.close()
        val reopened = NoteStore(RuntimeEnvironment.getApplication())
        reopened.start()
        assertEquals(1L, reopened.counts().notes)
        assertEquals("Me", reopened.aliases.value[alice.publicKey])
        reopened.close()
    }

    @Test
    fun `ingest verifies before storing`() = runBlocking {
        val ingest = RecordIngest(store)
        val good = note(alice, 1)
        val tampered = SignedRecord(RecordType.NOTE, good.record.payload, good.record.signature.copyOf().also { it[0] = (it[0] + 1).toByte() })
        val forged = note(bob, 2).record.let { SignedRecord(it.typeCode, it.payload, ByteArray(64)) }
        val result = ingest.ingest(listOf(good.record, tampered, forged, good.record), Origin.MESH)
        // The second copy of the good note counts as a duplicate.
        assertEquals(IngestResult(added = 1, duplicates = 1, rejected = 2), result)
        assertEquals(1L, store.counts().notes)
        assertEquals(IngestResult(0, 1, 0), ingest.ingest(listOf(good.record), Origin.MESH))
    }

    @Test
    fun `an annotation without captured weather can't be made`() {
        try {
            Records.signAnnotation(alice, Fixtures.id(1), note(bob, 1).key, WeatherReading.missing(CaptureStatus.OFFLINE))
            throw AssertionError("expected a refusal")
        } catch (_: IllegalArgumentException) {
        }
    }
}
