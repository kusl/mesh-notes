package com.github.kusl.meshnotes.preview

import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.FetchException
import com.github.kusl.meshnotes.core.FetchedPreview
import com.github.kusl.meshnotes.core.LinkText
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.Signer
import com.github.kusl.meshnotes.core.Uuid7Generator
import com.github.kusl.meshnotes.core.VerifiedLinkPreview
import com.github.kusl.meshnotes.core.VerifiedRemoval
import com.github.kusl.meshnotes.data.BlobStore
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.PreviewJob
import com.github.kusl.meshnotes.data.StoredNote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A preview in the composer, before the note exists. Never signed until the note is posted. */
sealed interface DraftPreview {
    data object Loading : DraftPreview
    class Ready(val fetched: FetchedPreview) : DraftPreview
    data class Failed(val message: String, val permanent: Boolean) : DraftPreview
}

/** Every link preview action on this phone: fetching (author only), signing, storing, removing. */
class LinkPreviewService(
    private val store: NoteStore,
    private val blobs: BlobStore,
    private val fetcher: suspend (String) -> FetchedPreview,
    private val identity: suspend () -> Signer,
    private val ids: Uuid7Generator,
    private val onQueued: () -> Unit,
) {
    private val log = Logger("LinkPreviews")

    suspend fun fetch(url: String): FetchedPreview = fetcher(url)

    /** Stores the thumbnail (when there is one) and the signed preview for [url] on the author's own note. */
    suspend fun publish(target: RecordKey, fetched: FetchedPreview): VerifiedLinkPreview {
        val me = identity()
        require(me.publicKey == target.author) { "Only a note's author attaches link previews" }
        val content = fetched.thumbnail?.let { thumb ->
            if (blobs.put(thumb.sha256, thumb.webp) == BlobStore.PutResult.REJECTED) {
                log.w { "The thumbnail for ${fetched.content.domain} wasn't storable; publishing without it" }
                fetched.content.copy(image = null)
            } else {
                fetched.content
            }
        } ?: fetched.content
        val signed = Records.signLinkPreview(me, ids.next(), target, content)
        store.insert(listOf(signed), Origin.WRITTEN_HERE)
        log.i { "Link preview for ${content.domain} signed for note ${target.uuid}" }
        return signed
    }

    /**
     * Right after a note is saved: previews already fetched in the composer are signed now; the
     * rest (still loading, failed for now, offline) wait in the queue. Never blocks on the network.
     */
    suspend fun afterPost(target: RecordKey, text: String, drafts: Map<String, DraftPreview>, dismissed: Set<String>) {
        var queued = 0
        for (url in LinkText.previewUrls(text)) {
            if (url in dismissed) continue
            when (val draft = drafts[url]) {
                is DraftPreview.Ready -> try {
                    publish(target, draft.fetched)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.w(e) { "Signing a ready preview failed; queueing it instead" }
                    store.enqueuePreview(target, url)
                    queued++
                }
                is DraftPreview.Failed -> if (!draft.permanent) {
                    store.enqueuePreview(target, url)
                    queued++
                }
                DraftPreview.Loading, null -> {
                    store.enqueuePreview(target, url)
                    queued++
                }
            }
        }
        if (queued > 0) onQueued()
    }

    /** Links on [note] that could still get a preview: no active card yet. */
    fun missing(note: StoredNote): List<String> {
        val active = note.activePreviews.map { it.url }.toSet()
        return LinkText.previewUrls(note.note.body.text).filter { it !in active }
    }

    /** The detail screen's "Fetch link previews", for older notes. Returns how many were queued. */
    suspend fun requestMissing(note: StoredNote): Int {
        val urls = missing(note)
        for (url in urls) store.enqueuePreview(note.note.key, url)
        if (urls.isNotEmpty()) onQueued()
        return urls.size
    }

    /** Signs a removal: the card for [url] disappears here and, as the record spreads, everywhere. */
    suspend fun remove(target: RecordKey, url: String): VerifiedRemoval {
        val removal = Records.signRemoval(identity(), ids.next(), target, url)
        store.insert(listOf(removal), Origin.WRITTEN_HERE)
        store.removeQueuedPreview(target, url)
        log.i { "Link preview removed from note ${target.uuid}" }
        return removal
    }
}

/**
 * Previews still to fetch for this phone's own notes: links posted while offline, or whose
 * fetch was still running or failed for now. Modeled on the weather queue: it wakes when the
 * network comes back, after something is queued, and every [RECHECK_MS], and backs off per link.
 */
class LinkPreviewQueue(
    private val store: NoteStore,
    private val service: LinkPreviewService,
    private val me: () -> AuthorKey?,
    private val enabled: () -> Boolean,
    private val online: () -> Boolean,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = Logger("PreviewQueue")
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun start() {
        scope.launch {
            while (true) {
                withTimeoutOrNull(RECHECK_MS) { wake.receive() }
                try {
                    drain()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.e(e) { "Link preview pass failed" }
                }
            }
        }
        trigger()
    }

    fun trigger() {
        wake.trySend(Unit)
    }

    /** One pass over what is due. Public so tests can run it without waiting. */
    suspend fun drain() {
        if (!enabled() || !online()) return
        val jobs = store.duePreviews(clock())
        if (jobs.isEmpty()) return
        log.i { "Fetching ${jobs.size} queued link previews" }
        for (job in jobs) {
            if (!online()) return
            process(job)
        }
    }

    private suspend fun process(job: PreviewJob) {
        val note = store.findNote(job.target.author, job.target.uuid)
        val stale = when {
            job.target.author != me() -> "not this phone's note"
            note == null -> "note missing"
            job.url !in LinkText.previewUrls(note.note.body.text) -> "link no longer in the note"
            note.activePreviews.any { it.url == job.url } -> "already has a preview"
            else -> null
        }
        if (stale != null) {
            log.d { "Dropping queued preview: $stale" }
            store.removeQueuedPreview(job.target, job.url)
            return
        }
        try {
            service.publish(job.target, service.fetch(job.url))
            store.removeQueuedPreview(job.target, job.url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val attempts = job.attempts + 1
            val permanent = e is FetchException && e.permanent
            if (permanent || attempts >= MAX_ATTEMPTS) {
                log.w { "Giving up on a link preview after $attempts attempts: ${e.message}" }
                store.removeQueuedPreview(job.target, job.url)
            } else {
                val wait = BACKOFF_MS[minOf(attempts, BACKOFF_MS.size) - 1]
                log.w { "Link preview failed (attempt $attempts): ${e.message}; retrying in ${wait / 60_000} min" }
                store.previewAttemptFailed(job, clock() + wait, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private companion object {
        const val RECHECK_MS = 15 * 60 * 1000L
        const val MAX_ATTEMPTS = 8
        val BACKOFF_MS = longArrayOf(60_000, 5 * 60_000, 30 * 60_000, 2 * 3_600_000, 12 * 3_600_000)
    }
}

/** The composer's previews: links in the text, their drafts, and the ones the author dismissed. */
data class DraftsState(
    val urls: List<String> = emptyList(),
    val drafts: Map<String, DraftPreview> = emptyMap(),
    val dismissed: Set<String> = emptySet(),
)

/**
 * Watches the composer's text (debounced) and prefetches previews for new `https://` links into
 * memory. Nothing here is signed or stored, and no note ID exists yet: that all happens at post.
 */
class PreviewDrafts(
    private val scope: CoroutineScope,
    private val fetch: suspend (String) -> FetchedPreview,
    private val enabled: () -> Boolean,
    private val online: () -> Boolean,
    private val debounceMs: Long = 500,
) {
    private val _state = MutableStateFlow(DraftsState())
    private val jobs = HashMap<String, Job>()
    private var debounce: Job? = null

    val state: StateFlow<DraftsState> = _state.asStateFlow()

    fun onText(text: String) {
        debounce?.cancel()
        debounce = scope.launch {
            delay(debounceMs)
            update(text)
        }
    }

    /** Updates immediately, as when posting before the debounce has run. */
    fun update(text: String) {
        val urls = LinkText.previewUrls(text)
        _state.update { it.copy(urls = urls) }
        if (!enabled()) return
        for (url in urls) {
            val s = _state.value
            if (url in s.dismissed) continue
            val draft = s.drafts[url]
            val retry = draft is DraftPreview.Failed && !draft.permanent && online()
            if (draft != null && !retry) continue
            if (!online()) {
                setDraft(url, DraftPreview.Failed("Offline: the preview is fetched after posting", permanent = false))
                continue
            }
            setDraft(url, DraftPreview.Loading)
            jobs[url]?.cancel()
            jobs[url] = scope.launch {
                val result = try {
                    DraftPreview.Ready(fetch(url))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FetchException) {
                    DraftPreview.Failed(e.message ?: "No preview", e.permanent)
                } catch (e: Exception) {
                    DraftPreview.Failed(e.message ?: "No preview", permanent = false)
                }
                if (url !in _state.value.dismissed) setDraft(url, result)
            }
        }
    }

    fun dismiss(url: String) {
        jobs.remove(url)?.cancel()
        _state.update { it.copy(dismissed = it.dismissed + url, drafts = it.drafts - url) }
    }

    /** After posting: forget the drafts, stop fetching. */
    fun reset() {
        debounce?.cancel()
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        _state.value = DraftsState()
    }

    private fun setDraft(url: String, draft: DraftPreview) {
        _state.update { it.copy(drafts = it.drafts + (url to draft)) }
    }
}
