package com.github.kusl.meshnotes.bridge

import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.BridgeChannel
import com.github.kusl.meshnotes.core.BridgeClient
import com.github.kusl.meshnotes.core.BridgeException
import com.github.kusl.meshnotes.core.BridgeInfo
import com.github.kusl.meshnotes.core.BridgeItem
import com.github.kusl.meshnotes.core.BridgeProblem
import com.github.kusl.meshnotes.core.BridgeProtocol
import com.github.kusl.meshnotes.core.Cbor
import com.github.kusl.meshnotes.core.CborException
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.PreviewImage
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.data.BlobStore
import com.github.kusl.meshnotes.data.BridgeLedger
import com.github.kusl.meshnotes.data.IngestResult
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.RecordIngest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

data class BridgeOutcome(
    val received: IngestResult = IngestResult.NONE,
    val sent: Int = 0,
    val imagesReceived: Int = 0,
    val imagesSent: Int = 0,
    val complete: Boolean = true,
)

class BridgeSync(
    private val store: NoteStore,
    private val ledger: BridgeLedger,
    private val ingest: RecordIngest,
    private val blobs: BlobStore,
    private val syncImages: () -> Boolean,
    private val me: () -> AuthorKey?,
    private val freeBytes: () -> Long,
    private val limits: Limits = Limits(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Limits(
        val pageRecords: Int = 100,
        val pagesPerSync: Int = 200,
        val batchRecords: Int = 200,
        val batchBytes: Long = 2L * 1024 * 1024,
        val pushesPerSync: Int = 5_000,
        val imagesPerSync: Int = 200,
        val imageBatch: Int = 16,
        val minFreeBytes: Long = 64L * 1024 * 1024,
    )

    private class Pulled(val epoch: String, val result: IngestResult, val complete: Boolean)

    private class Outgoing(val key: RecordKey, val data: ByteArray) {
        val id: String = BridgeProtocol.idOf(data)
    }

    private class Miss(val count: Int, val retryAtMs: Long)

    private val log = Logger("BridgeSync")
    private val misses = HashMap<String, Miss>()
    private var imagesNotBeforeMs = 0L

    suspend fun run(client: BridgeClient, info: BridgeInfo): BridgeOutcome {
        val channel = info.channel(BridgeProtocol.RECORDS)
            ?: throw BridgeException(BridgeProblem.CHANNEL_CLOSED, "${client.base} has no open ${BridgeProtocol.APP}/${BridgeProtocol.RECORDS} channel")
        var received = IngestResult.NONE
        var sent = 0
        var complete = false
        for (round in 1..MAX_ROUNDS) {
            val pulled = pull(client, info, channel, skipIfCurrent = round == 1)
            received += pulled.result
            if (!pulled.complete) break
            val keys = ledger.unsent(me(), limits.pushesPerSync)
            val stored = push(client, info, channel, pulled.epoch, keys)
            sent += stored.count
            if (stored.sameEpoch) {
                complete = keys.size < limits.pushesPerSync
                break
            }
            log.i { "The channel started over during the sync; pulling again" }
        }
        val (imagesIn, imagesOut) = syncThumbnails(client, info)
        log.i {
            "Synced with ${client.base}: received ${received.added}, already here ${received.duplicates}, rejected ${received.rejected}, " +
                "sent $sent, thumbnails in $imagesIn, out $imagesOut${if (complete) "" else ", more to do"}"
        }
        return BridgeOutcome(received, sent, imagesIn, imagesOut, complete)
    }

    private suspend fun pull(client: BridgeClient, info: BridgeInfo, channel: BridgeChannel, skipIfCurrent: Boolean): Pulled {
        val name = BridgeProtocol.RECORDS
        if (ledger.mark(name)?.let { clock() - it.startedAtMs !in -START_OVER_MS..START_OVER_MS } == true) {
            log.i { "Reading the channel from the start again, as every month" }
            ledger.rewind(name, clock())
        }
        val mark = ledger.mark(name)
        var epoch = mark?.epoch
        var cursor = mark?.cursor.orEmpty()
        if (skipIfCurrent && epoch == channel.epoch && cursor == channel.cursor) return Pulled(channel.epoch, IngestResult.NONE, complete = true)
        var limit = limits.pageRecords.coerceIn(1, info.limits.maxPullRecords.coerceAtLeast(1))
        var result = IngestResult.NONE
        var pages = 0
        while (true) {
            if (freeBytes() < limits.minFreeBytes) throw BridgeException(BridgeProblem.STORAGE_LOW, "Only ${freeBytes()} bytes are free; not pulling")
            val page = try {
                ask { client.pull(name, cursor, limit) }
            } catch (e: BridgeException) {
                if (e.problem != BridgeProblem.TOO_LARGE || limit == 1) throw e
                limit = maxOf(1, limit / 4)
                log.w { "${e.message}; asking for $limit records at a time" }
                continue
            }
            if (page.reset || page.epoch != epoch) {
                log.i { "New channel life ${page.epoch} (before: ${epoch ?: "none"}, reset ${page.reset}); every record counts as unsent" }
                ledger.begin(name, page.epoch, clock())
                epoch = page.epoch
            }
            val parsed = page.records.mapNotNull { item -> parse(item)?.let { it to item } }
            val unreadable = page.records.size - parsed.size
            if (unreadable > 0) log.w { "Skipped $unreadable unreadable records of ${page.records.size}" }
            result += ingest.ingest(parsed.map { it.first }, Origin.BRIDGE) + IngestResult(0, 0, unreadable)
            ledger.pageStored(page.epoch, page.cursor, parsed.filter { (record, item) -> envelopeId(record) == item.id }.map { it.first })
            pages++
            if (!page.more) return Pulled(page.epoch, result, complete = true)
            if (page.cursor == cursor) throw BridgeException(BridgeProblem.NOT_A_BRIDGE, "${client.base} says there is more but its cursor doesn't move")
            cursor = page.cursor
            if (pages >= limits.pagesPerSync) return Pulled(page.epoch, result, complete = false)
        }
    }

    private fun parse(item: BridgeItem): SignedRecord? {
        val data = BridgeProtocol.intactData(item) ?: return null
        return try {
            SignedRecord.fromCbor(Cbor.decode(data))
        } catch (_: CborException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun envelopeId(record: SignedRecord) = BridgeProtocol.idOf(Cbor.encode(record.toCbor()))

    private class Stored(val count: Int, val sameEpoch: Boolean)

    private suspend fun push(client: BridgeClient, info: BridgeInfo, channel: BridgeChannel, epoch: String, keys: List<RecordKey>): Stored {
        val maxRecords = limits.batchRecords.coerceIn(1, info.limits.maxPushRecords.coerceAtLeast(1))
        val maxBytes = limits.batchBytes.coerceIn(1, (info.limits.maxRequestBytes / 2).coerceAtLeast(1))
        val batch = ArrayList<Outgoing>()
        var bytes = 0L
        var count = 0
        for (key in keys) {
            val record = store.records(listOf(key)).firstOrNull() ?: continue
            val outgoing = Outgoing(key, Cbor.encode(record.toCbor()))
            if (outgoing.data.size > channel.maxRecordBytes) {
                log.w { "Record ${key.uuid} is ${outgoing.data.size} bytes, more than the bridge takes; it stays on this phone and nearby ones" }
                ledger.recordsSent(listOf(key))
                continue
            }
            if (batch.size == maxRecords || (batch.isNotEmpty() && bytes + outgoing.data.size > maxBytes)) {
                count += send(client, epoch, batch) ?: return Stored(count, sameEpoch = false)
                batch.clear()
                bytes = 0
            }
            batch += outgoing
            bytes += outgoing.data.size
        }
        if (batch.isNotEmpty()) count += send(client, epoch, batch) ?: return Stored(count, sameEpoch = false)
        return Stored(count, sameEpoch = true)
    }

    private suspend fun send(client: BridgeClient, epoch: String, batch: List<Outgoing>): Int? {
        val answer = try {
            ask { client.push(BridgeProtocol.RECORDS, batch.map { it.data }) }
        } catch (e: BridgeException) {
            if (e.problem != BridgeProblem.TOO_LARGE) throw e
            if (batch.size == 1) {
                log.w { "Record ${batch.single().key.uuid} is too large for the bridge; it stays on this phone and nearby ones" }
                ledger.recordsSent(batch.map { it.key })
                return 0
            }
            val half = batch.size / 2
            log.w { "${batch.size} records are too large together; sending them in halves" }
            val first = send(client, epoch, batch.take(half)) ?: return null
            return first + (send(client, epoch, batch.drop(half)) ?: return null)
        }
        if (answer.epoch != epoch) return null
        val acknowledged = answer.results.mapTo(HashSet()) { it.id }
        val done = batch.filter { it.id in acknowledged }
        ledger.recordsSent(done.map { it.key })
        if (done.size < batch.size) throw BridgeException(BridgeProblem.NOT_A_BRIDGE, "${client.base} acknowledged ${done.size} of ${batch.size} records")
        val byStatus = answer.results.groupingBy { it.status }.eachCount()
        log.i { "Sent ${batch.size} records: $byStatus" }
        return byStatus["stored"] ?: 0
    }

    private suspend fun syncThumbnails(client: BridgeClient, info: BridgeInfo): Pair<Int, Int> {
        val channel = info.channel(BridgeProtocol.PREVIEWS)
        if (!syncImages() || channel == null || clock() < imagesNotBeforeMs) return 0 to 0
        var received = 0
        var sent = 0
        try {
            if (ledger.mark(BridgeProtocol.PREVIEWS)?.epoch != channel.epoch) ledger.begin(BridgeProtocol.PREVIEWS, channel.epoch, clock())
            pullThumbnails(client) { received++ }
            pushThumbnails(client, info, channel) { sent += it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            log.w(e) { "Thumbnails didn't sync; the records did" }
            imagesNotBeforeMs = clock() + maxOf(IMAGES_PAUSE_MS, (e as? BridgeException)?.retryAfterMs ?: 0)
        }
        return received to sent
    }

    private suspend fun pullThumbnails(client: BridgeClient, onStored: () -> Unit) {
        val now = clock()
        val wanted = store.wantedBlobHashes(MAX_WANTED).filter { hash -> misses[hash]?.let { it.retryAtMs <= now } ?: true }
        for (hash in wanted.take(limits.imagesPerSync)) {
            if (freeBytes() < limits.minFreeBytes) return
            val bytes = try {
                ask { client.record(BridgeProtocol.PREVIEWS, hash, PreviewImage.MAX_BYTES) }
            } catch (e: BridgeException) {
                if (e.problem != BridgeProblem.TOO_LARGE) throw e
                null
            }
            if (bytes == null || blobs.put(hash, bytes) == BlobStore.PutResult.REJECTED) {
                val count = (misses[hash]?.count ?: 0) + 1
                misses[hash] = Miss(count, now + MISS_WAITS_MS[minOf(count, MISS_WAITS_MS.size) - 1])
                log.d { "The bridge has no usable thumbnail ${hash.take(12)} yet" }
            } else {
                misses.remove(hash)
                ledger.imagesSent(listOf(hash))
                onStored()
            }
        }
    }

    private suspend fun pushThumbnails(client: BridgeClient, info: BridgeInfo, channel: BridgeChannel, onSent: (Int) -> Unit) {
        val maxRecords = limits.imageBatch.coerceIn(1, info.limits.maxPushRecords.coerceAtLeast(1))
        val maxBytes = limits.batchBytes.coerceIn(1, (info.limits.maxRequestBytes / 2).coerceAtLeast(1))
        val batch = LinkedHashMap<String, ByteArray>()

        suspend fun flush(): Boolean {
            if (batch.isEmpty()) return true
            val answer = ask { client.push(BridgeProtocol.PREVIEWS, batch.values.toList()) }
            if (answer.epoch != channel.epoch) return false
            val acknowledged = answer.results.mapTo(HashSet()) { it.id }
            ledger.imagesSent(batch.keys.filter { it in acknowledged })
            onSent(answer.results.count { it.status == "stored" })
            batch.clear()
            return true
        }

        for (hash in ledger.unsentImages(limits.imagesPerSync)) {
            if (ask { client.has(BridgeProtocol.PREVIEWS, hash) }) {
                ledger.imagesSent(listOf(hash))
                continue
            }
            val bytes = blobs.get(hash) ?: continue
            if (bytes.size > channel.maxRecordBytes) {
                ledger.imagesSent(listOf(hash))
                continue
            }
            if (batch.size == maxRecords || (batch.isNotEmpty() && batch.values.sumOf { it.size.toLong() } + bytes.size > maxBytes)) {
                if (!flush()) return
            }
            batch[hash] = bytes
        }
        flush()
    }

    private suspend fun <T> ask(request: () -> T): T {
        repeat(SHORT_PAUSES) {
            try {
                return runInterruptible(Dispatchers.IO, request)
            } catch (e: BridgeException) {
                val pause = e.retryAfterMs
                if (e.problem != BridgeProblem.BUSY || pause == null || pause > MAX_SHORT_PAUSE_MS) throw e
                log.i { "${e.message}; waiting $pause ms" }
                delay(pause)
            }
        }
        return runInterruptible(Dispatchers.IO, request)
    }

    private companion object {
        const val MAX_ROUNDS = 3
        const val START_OVER_MS = 30L * 24 * 60 * 60_000
        const val SHORT_PAUSES = 3
        const val MAX_SHORT_PAUSE_MS = 5_000L
        const val MAX_WANTED = 10_000
        const val IMAGES_PAUSE_MS = 5 * 60_000L
        val MISS_WAITS_MS = longArrayOf(60_000, 10 * 60_000, 60 * 60_000, 6 * 60 * 60_000)
    }
}
