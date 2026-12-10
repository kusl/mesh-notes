package com.github.kusl.meshnotes.data

import android.app.Application
import com.github.kusl.meshnotes.core.FakeTranscoder
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Hashes
import com.github.kusl.meshnotes.core.Hex
import com.github.kusl.meshnotes.core.PreviewContent
import com.github.kusl.meshnotes.core.PreviewImage
import com.github.kusl.meshnotes.core.Records
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class BlobStoreTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var store: NoteStore
    private lateinit var dir: File
    private var now = 1_000L

    @Before
    fun setUp() {
        app.deleteDatabase(NoteStore.NAME)
        store = NoteStore(app)
        dir = File(app.filesDir, "blobs-test").apply { deleteRecursively() }
    }

    @After
    fun tearDown() {
        store.close()
        dir.deleteRecursively()
    }

    private fun blobs(max: Long = BlobStore.MAX_CACHE_BYTES, target: Long = BlobStore.TARGET_CACHE_BYTES) =
        BlobStore(store, dir, FakeTranscoder()::isDecodable, max, target) { now }

    private fun webp(n: Int, size: Int = 1_000): ByteArray = ("RIFF" + n).encodeToByteArray() + ByteArray(size)

    private fun hash(b: ByteArray) = Hex.encode(Hashes.sha256(b))

    @Test
    fun `thumbnails are stored by their hash and checked on the way in and out`() = runBlocking {
        val b = blobs()
        val bytes = webp(1)
        assertEquals(BlobStore.PutResult.STORED, b.put(hash(bytes), bytes))
        assertEquals(BlobStore.PutResult.ALREADY_HELD, b.put(hash(bytes), bytes))
        assertTrue(File(dir, "${hash(bytes)}.webp").isFile)
        assertArrayEquals(bytes, b.get(hash(bytes)))
        // Bytes that don't match the name, don't decode, or are absurdly large are refused.
        assertEquals(BlobStore.PutResult.REJECTED, b.put(hash(bytes), webp(2)))
        val notImage = "<html>".encodeToByteArray()
        assertEquals(BlobStore.PutResult.REJECTED, b.put(hash(notImage), notImage))
        val huge = webp(3, PreviewImage.MAX_BYTES)
        assertEquals(BlobStore.PutResult.REJECTED, b.put(hash(huge), huge))
        assertEquals(BlobStore.PutResult.REJECTED, b.put("../../etc/passwd", bytes))
        // A file damaged on disk is never served.
        File(dir, "${hash(bytes)}.webp").writeBytes(webp(9))
        assertNull(b.get(hash(bytes)))
        assertFalse(b.has(hash(bytes)))
    }

    @Test
    fun `over budget, least recently used thumbnails go and preview records stay`() = runBlocking {
        val b = blobs(max = 4_500, target = 3_100)
        val gh = "https://github.com/kusl/mesh-notes"
        val note = Records.signNote(alice, Fixtures.id(1), Fixtures.bareBody("See $gh"))
        val items = (1..5).map { webp(it) }
        val preview = Records.signLinkPreview(
            alice, Fixtures.id(2), note.key,
            PreviewContent(url = gh, fetchedAtMs = 5, title = "GitHub - kusl/mesh-notes", description = "Offline-first notes", image = PreviewImage(hash(items[0]), items[0].size.toLong(), 400, 225)),
        )
        store.insert(listOf(note, preview), Origin.WRITTEN_HERE)
        for ((i, bytes) in items.withIndex()) {
            now = 1_000L + i
            b.put(hash(bytes), bytes)
            if (i == 1) {
                // Reading the first thumbnail makes it recently used.
                now = 2_000
                b.get(hash(items[0]))
            }
        }
        // Five ~1 KB files went over 4.5 KB on the last put; the least recently used went until <= 3.1 KB.
        assertTrue(store.cachedBlobBytes() <= 3_100)
        assertTrue(b.has(hash(items[0])))
        assertFalse(b.has(hash(items[1])))
        assertFalse(b.has(hash(items[2])))
        assertTrue(b.has(hash(items[3])))
        assertTrue(b.has(hash(items[4])))
        assertFalse(File(dir, "${hash(items[1])}.webp").exists())
        assertEquals(false, store.blobRow(hash(items[1]))!!.cached)
        // Evicting the previewed thumbnail itself leaves the preview's text untouched.
        val tight = blobs(max = 1, target = 0)
        tight.evict()
        assertFalse(b.has(hash(items[0])))
        val active = store.findNote(alice.publicKey, note.note.id)!!.activePreviews.single()
        assertEquals("GitHub - kusl/mesh-notes", active.content.title)
        assertEquals("Offline-first notes", active.content.description)
        assertEquals("github.com", active.content.domain)
        assertEquals(gh, active.url)
        assertEquals(hash(items[0]), active.content.image!!.sha256)
    }
}
