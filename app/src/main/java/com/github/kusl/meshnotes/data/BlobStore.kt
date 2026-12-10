package com.github.kusl.meshnotes.data

import com.github.kusl.meshnotes.core.Hashes
import com.github.kusl.meshnotes.core.Hex
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.PreviewImage
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Preview thumbnails as private files named by the lowercase hex SHA-256 of their bytes, with
 * size and last access tracked in the `image_blobs` table. Bytes are checked against their hash
 * (and for decodability) before they are stored and again before they are served. Past
 * [maxBytes] the least recently used files are deleted down to [targetBytes]; their preview
 * records, with title, description, domain and URL, are never touched.
 */
class BlobStore(
    private val store: NoteStore,
    private val dir: File,
    private val isDecodable: (ByteArray) -> Boolean,
    private val maxBytes: Long = MAX_CACHE_BYTES,
    private val targetBytes: Long = TARGET_CACHE_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = Logger("BlobStore")
    private val lock = Mutex()

    enum class PutResult { STORED, ALREADY_HELD, REJECTED }

    /** Stores [bytes] under [sha256] if they really hash to it and decode as an image. */
    suspend fun put(sha256: String, bytes: ByteArray): PutResult {
        if (!validHash(sha256) || bytes.isEmpty() || bytes.size > PreviewImage.MAX_BYTES) return PutResult.REJECTED
        if (Hex.encode(Hashes.sha256(bytes)) != sha256) {
            log.w { "Refused a thumbnail whose bytes don't match its hash ${sha256.take(12)}" }
            return PutResult.REJECTED
        }
        if (!isDecodable(bytes)) {
            log.w { "Refused a thumbnail that doesn't decode (${sha256.take(12)})" }
            return PutResult.REJECTED
        }
        return lock.withLock {
            val held = store.blobRow(sha256)?.cached == true && file(sha256).exists()
            if (held) {
                PutResult.ALREADY_HELD
            } else {
                withContext(Dispatchers.IO) {
                    dir.mkdirs()
                    val tmp = File(dir, "$sha256.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(file(sha256))) {
                        tmp.delete()
                        throw IOException("Couldn't store thumbnail $sha256")
                    }
                }
                store.markBlobCached(sha256, bytes.size.toLong(), clock())
                evictLocked()
                PutResult.STORED
            }
        }
    }

    /** The thumbnail's bytes, checked against the hash, or null; marks it recently used. */
    suspend fun get(sha256: String): ByteArray? {
        if (!validHash(sha256)) return null
        val bytes = withContext(Dispatchers.IO) { file(sha256).takeIf { it.isFile }?.readBytes() }
        if (bytes == null) {
            if (store.blobRow(sha256)?.cached == true) store.markBlobUncached(sha256)
            return null
        }
        if (Hex.encode(Hashes.sha256(bytes)) != sha256) {
            log.e { "Stored thumbnail ${sha256.take(12)} is damaged; dropping it" }
            lock.withLock {
                withContext(Dispatchers.IO) { file(sha256).delete() }
                store.markBlobUncached(sha256)
            }
            return null
        }
        store.touchBlob(sha256, clock())
        return bytes
    }

    suspend fun has(sha256: String): Boolean = validHash(sha256) && store.blobRow(sha256)?.cached == true && withContext(Dispatchers.IO) { file(sha256).isFile }

    /** Which of [hashes] are held here. */
    suspend fun held(hashes: Collection<String>): List<String> = hashes.distinct().filter { has(it) }

    /** Deletes least recently used thumbnails once the cache is over its budget. */
    suspend fun evict() {
        lock.withLock { evictLocked() }
    }

    private suspend fun evictLocked() {
        var total = store.cachedBlobBytes()
        if (total <= maxBytes) return
        val before = total
        var removed = 0
        for (row in store.cachedBlobsByAge()) {
            if (total <= targetBytes) break
            withContext(Dispatchers.IO) { file(row.sha256).delete() }
            store.markBlobUncached(row.sha256)
            total -= row.byteSize
            removed++
        }
        log.i { "Thumbnail cache was $before bytes; evicted $removed, now $total" }
    }

    private fun file(sha256: String) = File(dir, "$sha256.webp")

    private fun validHash(sha256: String) = sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }

    companion object {
        const val MAX_CACHE_BYTES = 50L * 1024 * 1024
        const val TARGET_CACHE_BYTES = 40L * 1024 * 1024
    }
}
