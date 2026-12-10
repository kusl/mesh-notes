package com.github.kusl.meshnotes.preview

import android.app.Application
import com.github.kusl.meshnotes.core.FakeDns
import com.github.kusl.meshnotes.core.FakeTranscoder
import com.github.kusl.meshnotes.core.FetchException
import com.github.kusl.meshnotes.core.FetchedPreview
import com.github.kusl.meshnotes.core.Fixtures
import com.github.kusl.meshnotes.core.Fixtures.alice
import com.github.kusl.meshnotes.core.Fixtures.bob
import com.github.kusl.meshnotes.core.HtmlFixtures
import com.github.kusl.meshnotes.core.LinkPreviewFetcher
import com.github.kusl.meshnotes.core.PublicAddressPolicy
import com.github.kusl.meshnotes.core.RandomBits
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.TestHttpTransport
import com.github.kusl.meshnotes.core.Uuid7Generator
import com.github.kusl.meshnotes.data.BlobStore
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import java.io.File
import java.util.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class LinkPreviewFlowTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val gh = "https://github.com/kusl/mesh-notes"
    private val yt = "https://www.youtube.com/watch?v=IKiKCSvWaEw"
    private val ghImage = "https://opengraph.githubassets.com/7c4e3f0b2a1d9e8f/kusl/mesh-notes"
    private val ytImage = "https://i.ytimg.com/vi/IKiKCSvWaEw/maxresdefault.jpg"

    private lateinit var store: NoteStore
    private lateinit var blobs: BlobStore
    private val transport = TestHttpTransport()
    private val fetcher = LinkPreviewFetcher(FakeDns.PUBLIC, PublicAddressPolicy, transport, FakeTranscoder())
    private val ids = Uuid7Generator(RandomBits(Random(7)::nextLong)) { Fixtures.T0 + 60_000 }
    private var fetches = 0
    private var queued = 0
    private var online = true

    private fun service(fetch: suspend (String) -> FetchedPreview = { fetches++; fetcher.fetch(it) }) =
        LinkPreviewService(store, blobs, fetch, { alice }, ids) { queued++ }

    // drain() is called directly; the scope only matters for start(), which these tests don't use.
    private fun queue(s: LinkPreviewService) = LinkPreviewQueue(store, s, { alice.publicKey }, { true }, { online }, CoroutineScope(SupervisorJob()))

    private val note = Records.signNote(alice, Fixtures.id(1), Fixtures.bareBody("Watch $yt and read $gh."))

    @Before
    fun setUp() {
        app.deleteDatabase(NoteStore.NAME)
        store = NoteStore(app)
        blobs = BlobStore(store, File(app.filesDir, "flow-blobs").apply { deleteRecursively() }, FakeTranscoder()::isDecodable)
        transport.page(yt, HtmlFixtures.youtube).image(ytImage, "JPEG-yt".encodeToByteArray())
        transport.page(gh, HtmlFixtures.github).image(ghImage, "PNG-gh".encodeToByteArray(), "image/png")
        runBlocking { store.insert(listOf(note), Origin.WRITTEN_HERE) }
    }

    @After
    fun tearDown() {
        store.close()
    }

    @Test
    fun `posting never waits for previews, ready ones are signed and the rest are queued`() = runBlocking {
        val blocked = service { awaitCancellation() } // a fetch that would hang forever
        val ready = fetcher.fetch(gh)
        withTimeout(2_000) {
            blocked.afterPost(note.key, note.note.body.text, mapOf(gh to DraftPreview.Ready(ready), yt to DraftPreview.Loading), emptySet())
        }
        val stored = store.findNote(alice.publicKey, note.note.id)!!
        assertEquals(listOf(gh), stored.activePreviews.map { it.url })
        assertNotNull(blobs.get(stored.activePreviews.single().content.image!!.sha256))
        assertEquals(setOf(yt), store.queuedPreviewUrls(note.key))
        assertEquals(1, queued)
    }

    @Test
    fun `offline posting queues every link, dismissed links are never signed or queued`() = runBlocking {
        val s = service()
        s.afterPost(note.key, note.note.body.text, mapOf(yt to DraftPreview.Failed("Offline", permanent = false)), dismissed = setOf(gh))
        assertEquals(0, fetches)
        assertEquals(setOf(yt), store.queuedPreviewUrls(note.key))
        // Offline: the queue does nothing.
        online = false
        queue(s).drain()
        assertEquals(0, fetches)
        // Back online: the preview is fetched, signed and stored, and the queue empties.
        online = true
        queue(s).drain()
        val active = store.findNote(alice.publicKey, note.note.id)!!.activePreviews
        assertEquals(listOf(yt), active.map { it.url })
        assertEquals("youtube.com", active.single().content.domain)
        assertEquals(emptySet<String>(), store.queuedPreviewUrls(note.key))
        // A permanent failure needs no retry (yt is dismissed here: it already has its preview).
        s.afterPost(note.key, note.note.body.text, mapOf(gh to DraftPreview.Failed("HTTP 404", permanent = true)), dismissed = setOf(yt))
        assertEquals(emptySet<String>(), store.queuedPreviewUrls(note.key))
    }

    @Test
    fun `dead links are dropped from the queue, timeouts back off`() = runBlocking {
        val dead = Records.signNote(alice, Fixtures.id(2), Fixtures.bareBody("https://example.org/gone and https://example.org/slow"))
        store.insert(listOf(dead), Origin.WRITTEN_HERE)
        transport.status("https://example.org/gone", 404).timeout("https://example.org/slow")
        val s = service()
        s.requestMissing(store.findNote(alice.publicKey, dead.note.id)!!)
        queue(s).drain()
        val left = store.duePreviews(Long.MAX_VALUE)
        assertEquals(listOf("https://example.org/slow"), left.map { it.url })
        assertEquals(1, left.single().attempts)
        assertTrue(store.duePreviews(System.currentTimeMillis()).isEmpty()) // backing off
    }

    @Test
    fun `old notes get previews on request, and only their author's phone fetches`() = runBlocking {
        val s = service()
        assertEquals(2, s.requestMissing(store.findNote(alice.publicKey, note.note.id)!!))
        queue(s).drain()
        val stored = store.findNote(alice.publicKey, note.note.id)!!
        assertEquals(listOf(yt, gh), stored.activePreviews.map { it.url }) // in the note's order
        assertEquals(0, s.requestMissing(stored))
        // Someone else's note, even if queued somehow, is never fetched for.
        val theirs = Records.signNote(bob, Fixtures.id(3), Fixtures.bareBody("Mine: $gh"))
        store.insert(listOf(theirs), Origin.MESH)
        store.enqueuePreview(theirs.key, gh, nowMs = 0)
        val before = transport.requests.size
        queue(s).drain()
        assertEquals(before, transport.requests.size)
        assertTrue(store.queuedPreviewUrls(theirs.key).isEmpty())
    }

    @Test
    fun `the author removes a card with a signed removal`() = runBlocking {
        val s = service()
        s.publish(note.key, fetcher.fetch(gh))
        val removal = s.remove(note.key, gh)
        assertEquals(gh, removal.removal.url)
        assertTrue(store.findNote(alice.publicKey, note.note.id)!!.activePreviews.isEmpty())
        assertTrue(removal.key in store.keys())
        // Fetching again after a removal brings a new card back.
        s.publish(note.key, fetcher.fetch(gh))
        assertEquals(1, store.findNote(alice.publicKey, note.note.id)!!.activePreviews.size)
    }

    @Test
    fun `the composer prefetches debounced, remembers dismissals, and waits when offline`() = runBlocking {
        val drafts = PreviewDrafts(this, { fetches++; fetcher.fetch(it) }, enabled = { true }, online = { online }, debounceMs = 20)
        drafts.onText("Look: https://github.com/kus")
        drafts.onText("Look: $gh")
        delay(200)
        assertEquals(listOf(gh), drafts.state.value.urls)
        assertTrue(drafts.state.value.drafts[gh] is DraftPreview.Ready)
        assertEquals(1, fetches)
        drafts.dismiss(gh)
        drafts.update("Look: $gh and $gh")
        assertEquals(1, fetches)
        assertTrue(gh in drafts.state.value.dismissed)
        online = false
        drafts.update("Look: $gh and $yt")
        assertEquals(DraftPreview.Failed("Offline: the preview is fetched after posting", permanent = false), drafts.state.value.drafts[yt])
        online = true
        transport.status("https://example.org/gone", 404)
        drafts.update("https://example.org/gone")
        delay(100)
        assertEquals(true, (drafts.state.value.drafts["https://example.org/gone"] as DraftPreview.Failed).permanent)
        drafts.reset()
        assertTrue(drafts.state.value.drafts.isEmpty())
        // Turned off in Settings: nothing is fetched at all.
        val off = PreviewDrafts(this, { fetches++; throw FetchException("no", true) }, enabled = { false }, online = { true }, debounceMs = 1)
        off.update("Look: $gh")
        assertTrue(off.state.value.drafts.isEmpty())
        off.reset()
    }
}
