package com.github.kusl.meshnotes.mesh

import com.github.kusl.meshnotes.core.HttpException
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.MiniHttp
import com.github.kusl.meshnotes.core.SyncProtocol
import com.github.kusl.meshnotes.data.BlobStore
import com.github.kusl.meshnotes.data.IngestResult
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.RecordIngest
import com.github.kusl.meshnotes.data.Settings
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

data class SyncResult(val received: IngestResult, val sent: Int, val blobsReceived: Int = 0, val blobsSent: Int = 0)

/**
 * One sync with one peer: compare manifests, fetch what we lack (verifying every record), then
 * offer what they lack. Third-party records, including types this version doesn't know, are
 * relayed exactly as received; a peer that doesn't advertise `records-any` is only offered the
 * original two types. Then, if both sides want them, preview thumbnails missing on either side.
 */
class SyncClient(
    private val store: NoteStore,
    private val ingest: RecordIngest,
    private val blobs: BlobStore,
    private val settings: () -> Settings,
) {
    private val log = Logger("SyncClient")

    suspend fun sync(address: InetAddress, port: Int): SyncResult = withContext(Dispatchers.IO) {
        val hello = SyncProtocol.decodeHello(call(address, port, "GET", SyncProtocol.PATH_HELLO, null))
        if (hello.protocol != SyncProtocol.VERSION) throw IOException("Peer speaks protocol ${hello.protocol}, not ${SyncProtocol.VERSION}")
        val theirs = SyncProtocol.decodeKeys(call(address, port, "GET", SyncProtocol.PATH_MANIFEST, null))
        val ours = store.keys()

        var received = IngestResult.NONE
        for (batch in SyncProtocol.missing(ours, theirs).chunked(SyncProtocol.BATCH)) {
            val records = SyncProtocol.decodeRecords(call(address, port, "POST", SyncProtocol.PATH_GET, SyncProtocol.encodeKeys(batch)))
            received += ingest.ingest(records, Origin.MESH)
        }

        var sent = 0
        val theirSet = theirs.toHashSet()
        val toSend = SyncProtocol.sendable(SyncProtocol.missing(theirSet, store.keys()), hello.capabilities)
        for (batch in toSend.chunked(SyncProtocol.BATCH)) {
            val result = SyncProtocol.decodePutResult(
                call(address, port, "POST", SyncProtocol.PATH_PUT, SyncProtocol.encodeRecords(store.records(batch))),
            )
            sent += result.added
        }

        var blobsIn = 0
        var blobsOut = 0
        if (settings().syncPreviewImages && SyncProtocol.CAP_BLOBS in hello.capabilities) {
            try {
                blobsIn = pullBlobs(address, port)
                blobsOut = pushBlobs(address, port)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Thumbnails are a nicety: the records already synced either way.
                log.w(e) { "Thumbnail sync with ${hello.nodeName} failed" }
            }
        }
        log.i {
            "Synced with ${hello.nodeName} (${address.hostAddress}): received ${received.added}, sent $sent, rejected ${received.rejected}, " +
                "thumbnails in $blobsIn, out $blobsOut"
        }
        SyncResult(received, sent, blobsIn, blobsOut)
    }

    /** Thumbnails our previews point at that we've never had, from a peer that holds them. */
    private suspend fun pullBlobs(address: InetAddress, port: Int): Int {
        val wanted = store.wantedBlobHashes()
        if (wanted.isEmpty()) return 0
        var stored = 0
        for (ask in wanted.chunked(SyncProtocol.MAX_HASHES)) {
            val theyHave = SyncProtocol.decodeHashes(call(address, port, "POST", SyncProtocol.PATH_BLOBS_HAS, SyncProtocol.encodeHashes(ask))).toSet()
            for (batch in ask.filter { it in theyHave }.chunked(SyncProtocol.BLOB_BATCH)) {
                val got = SyncProtocol.decodeBlobs(call(address, port, "POST", SyncProtocol.PATH_BLOBS_GET, SyncProtocol.encodeHashes(batch)))
                for (blob in got) {
                    // Only what was asked for, and only if the bytes really hash to the name.
                    if (blob.sha256 in batch && blobs.put(blob.sha256, blob.bytes) == BlobStore.PutResult.STORED) stored++
                }
            }
        }
        return stored
    }

    /** Our cached thumbnails the peer lacks. The peer decides whether it wants each one. */
    private suspend fun pushBlobs(address: InetAddress, port: Int): Int {
        val ours = store.cachedBlobHashes()
        if (ours.isEmpty()) return 0
        var accepted = 0
        for (ask in ours.chunked(SyncProtocol.MAX_HASHES)) {
            val theyHave = SyncProtocol.decodeHashes(call(address, port, "POST", SyncProtocol.PATH_BLOBS_HAS, SyncProtocol.encodeHashes(ask))).toSet()
            for (batch in ask.filter { it !in theyHave }.chunked(SyncProtocol.BLOB_BATCH)) {
                val payload = batch.mapNotNull { h -> blobs.get(h)?.let { SyncProtocol.Blob(h, it) } }
                if (payload.isEmpty()) continue
                accepted += SyncProtocol.decodePutResult(call(address, port, "POST", SyncProtocol.PATH_BLOBS_PUT, SyncProtocol.encodeBlobs(payload))).added
            }
        }
        return accepted
    }

    private suspend fun call(address: InetAddress, port: Int, method: String, path: String, body: ByteArray?): ByteArray = runInterruptible {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            val host = if (address is Inet6Address) "[${address.hostAddress}]:$port" else "${address.hostAddress}:$port"
            MiniHttp.writeRequest(BufferedOutputStream(socket.getOutputStream()), method, host, path, body, SyncProtocol.CONTENT_TYPE)
            val response = MiniHttp.readResponse(BufferedInputStream(socket.getInputStream()), SyncProtocol.MAX_BODY_BYTES)
            if (response.status != 200) throw HttpException(response.status, "$method $path: HTTP ${response.status} ${response.body.decodeToString().take(200)}")
            response.body
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 4_000
        const val READ_TIMEOUT_MS = 20_000
    }
}
