package com.github.kusl.meshnotes.mesh

import android.app.Application
import com.github.kusl.meshnotes.core.FakeTranscoder
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Fixtures.bob
import com.github.kusl.meshnotes.core.Hashes
import com.github.kusl.meshnotes.core.Hex
import com.github.kusl.meshnotes.core.PreviewContent
import com.github.kusl.meshnotes.core.PreviewImage
import com.github.kusl.meshnotes.core.RecordBundle
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.data.BlobStore
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.RecordIngest
import com.github.kusl.meshnotes.data.Settings
import com.github.kusl.meshnotes.data.futureRecord
import com.github.kusl.meshnotes.share.Sharing
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Two phones in one test: a real MeshServer on loopback and a SyncClient talking to it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MeshPreviewSyncTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gh = "https://github.com/kusl/mesh-notes"
    private val webp = "RIFF".encodeToByteArray() + ByteArray(2_000) { it.toByte() }
    private val sha = Hex.encode(Hashes.sha256(webp))

    private class Phone(val store: NoteStore, val blobs: BlobStore, var settings: Settings) {
        val ingest = RecordIngest(store)
    }

    private val phones = ArrayList<Phone>()

    private fun phone(name: String, settings: Settings = Settings()): Phone {
        app.deleteDatabase(name)
        val store = NoteStore(app, name)
        val blobs = BlobStore(store, File(app.filesDir, "$name-blobs").apply { deleteRecursively() }, FakeTranscoder()::isDecodable)
        return Phone(store, blobs, settings).also { phones += it }
    }

    private fun serve(p: Phone): Int = MeshServer(p.store, p.ingest, p.blobs, { p.settings }, { "server" }, scope) { _, _ -> }.start()

    private fun client(p: Phone) = SyncClient(p.store, p.ingest, p.blobs) { p.settings }

    private val note = Records.signNote(alice, Fixtures.id(1), Fixtures.bareBody("Read $gh"))
    private val preview = Records.signLinkPreview(
        alice, Fixtures.id(2), note.key,
        PreviewContent(url = gh, fetchedAtMs = 9, title = "GitHub - kusl/mesh-notes", image = PreviewImage(sha, webp.size.toLong(), 400, 225)),
    )
    private val removal = Records.signRemoval(alice, Fixtures.id(3), note.key, "https://example.org/old")
    private val future = futureRecord(bob, Fixtures.id(4))

    private lateinit var author: Phone

    @Before
    fun setUp() = runBlocking {
        author = phone("author.db")
        author.store.insert(listOf(note, preview, removal), Origin.WRITTEN_HERE)
        author.ingest.ingest(listOf(future), Origin.MESH)
        assertEquals(BlobStore.PutResult.STORED, author.blobs.put(sha, webp))
    }

    @After
    fun tearDown() {
        scope.cancel()
        phones.forEach { it.store.close() }
    }

    @Test
    fun `records of every type and thumbnails reach a peer that pulls`() = runBlocking {
        val port = serve(author)
        val reader = phone("reader.db")
        val result = client(reader).sync(InetAddress.getLoopbackAddress(), port)
        assertEquals(4, result.received.added)
        assertEquals(1, result.blobsReceived)
        assertEquals(author.store.keys(), reader.store.keys())
        // Byte for byte, including the type this version doesn't know.
        assertEquals(listOf(future), reader.store.records(listOf(RecordKey(77, bob.publicKey, Fixtures.id(4)))))
        assertArrayEquals(webp, reader.blobs.get(sha))
        assertEquals("GitHub - kusl/mesh-notes", reader.store.findNote(alice.publicKey, note.note.id)!!.activePreviews.single().content.title)
    }

    @Test
    fun `records and thumbnails are pushed to a peer that lacks them`() = runBlocking {
        val listener = phone("listener.db")
        val port = serve(listener)
        val result = client(author).sync(InetAddress.getLoopbackAddress(), port)
        assertEquals(4, result.sent)
        assertEquals(1, result.blobsSent)
        assertArrayEquals(webp, listener.blobs.get(sha))
        assertTrue(future in listener.store.allRecords())
    }

    @Test
    fun `with Sync preview images off, records sync but thumbnails don't, either way`() = runBlocking {
        val port = serve(author)
        val reader = phone("noimages.db", Settings(syncPreviewImages = false))
        val pulled = client(reader).sync(InetAddress.getLoopbackAddress(), port)
        assertEquals(4, pulled.received.added)
        assertEquals(0, pulled.blobsReceived)
        assertFalse(reader.blobs.has(sha))
        // Pushed to it, the thumbnail is refused by its server too.
        val other = phone("noimages2.db", Settings(syncPreviewImages = false))
        val otherPort = serve(other)
        val pushed = client(author).sync(InetAddress.getLoopbackAddress(), otherPort)
        assertEquals(0, pushed.blobsSent)
        assertFalse(other.blobs.has(sha))
    }

    @Test
    fun `bundles carry thumbnails, verified on import, and respect the setting`() = runBlocking {
        val exporter = Sharing(app, author.ingest, scope, author.store, author.blobs) { author.settings }
        val bytes = exporter.bundleBytes(author.store.allRecords())
        val contents = RecordBundle.decodeContents(bytes)
        assertEquals(listOf(sha), contents.blobs.map { it.sha256 })

        val importer = phone("import.db")
        val sharing = Sharing(app, importer.ingest, scope, importer.store, importer.blobs) { importer.settings }
        assertEquals(4, importer.ingest.ingest(contents.records, Origin.IMPORTED).added)
        assertEquals(1, sharing.storeThumbnails(contents))
        assertTrue(importer.blobs.has(sha))

        val skipper = phone("skip.db", Settings(syncPreviewImages = false))
        val skipping = Sharing(app, skipper.ingest, scope, skipper.store, skipper.blobs) { skipper.settings }
        skipper.ingest.ingest(contents.records, Origin.IMPORTED)
        assertEquals(0, skipping.storeThumbnails(contents))
        assertFalse(skipper.blobs.has(sha))
    }
}
