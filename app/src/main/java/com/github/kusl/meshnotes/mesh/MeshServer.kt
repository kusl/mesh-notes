package com.github.kusl.meshnotes.mesh

import com.github.kusl.meshnotes.core.CborException
import com.github.kusl.meshnotes.core.HttpException
import com.github.kusl.meshnotes.core.HttpRequest
import com.github.kusl.meshnotes.core.HttpResponse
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
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/**
 * The embedded HTTP/1.1 server other phones sync with. It listens on a free port on every
 * interface while sharing runs, and answers the [SyncProtocol] requests: hello, manifest,
 * records and preview thumbnails.
 */
class MeshServer(
    private val store: NoteStore,
    private val ingest: RecordIngest,
    private val blobs: BlobStore,
    private val settings: () -> Settings,
    private val nodeName: () -> String,
    private val scope: CoroutineScope,
    private val onReceived: (peer: String, IngestResult) -> Unit,
) {
    private val log = Logger("MeshServer")
    private val slots = Semaphore(MAX_CONNECTIONS)
    private var socket: ServerSocket? = null
    private var job: Job? = null

    /** Starts listening and returns the port. */
    @Synchronized
    fun start(): Int {
        socket?.let { return it.localPort }
        val server = ServerSocket(0)
        socket = server
        job = scope.launch(Dispatchers.IO) {
            log.i { "Listening on port ${server.localPort}" }
            while (isActive) {
                val client = try {
                    server.accept()
                } catch (e: SocketException) {
                    break // closed by stop()
                }
                if (!slots.tryAcquire()) {
                    respondBusy(client)
                    continue
                }
                launch {
                    try {
                        handle(client)
                    } finally {
                        slots.release()
                    }
                }
            }
            log.i { "Stopped listening" }
        }
        return server.localPort
    }

    @Synchronized
    fun stop() {
        runCatching { socket?.close() }
        socket = null
        job?.cancel()
        job = null
    }

    private suspend fun handle(client: Socket) {
        val peer = client.inetAddress?.hostAddress ?: "?"
        try {
            client.use {
                it.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(it.getInputStream())
                val output = BufferedOutputStream(it.getOutputStream())
                val response = try {
                    route(MiniHttp.readRequest(input, SyncProtocol.MAX_BODY_BYTES), peer)
                } catch (e: HttpException) {
                    log.w { "Bad request from $peer: ${e.message}" }
                    text(e.status, e.message ?: "Bad request")
                } catch (e: CborException) {
                    log.w { "Unreadable CBOR from $peer: ${e.message}" }
                    text(400, "Unreadable CBOR: ${e.message}")
                }
                MiniHttp.writeResponse(output, response)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(e) { "Connection from $peer failed" }
        }
    }

    private suspend fun route(request: HttpRequest, peer: String): HttpResponse {
        log.d { "${request.method} ${request.path} from $peer (${request.body.size} bytes)" }
        return when (request.method to request.path) {
            "GET" to SyncProtocol.PATH_HELLO -> {
                val counts = store.counts()
                cbor(SyncProtocol.encodeHello(SyncProtocol.Hello(SyncProtocol.VERSION, nodeName(), counts.records, SyncProtocol.CAPABILITIES)))
            }
            "GET" to SyncProtocol.PATH_MANIFEST -> cbor(SyncProtocol.encodeKeys(store.keys()))
            "POST" to SyncProtocol.PATH_GET -> {
                val keys = SyncProtocol.decodeKeys(request.body)
                if (keys.size > MAX_KEYS_PER_GET) return text(413, "Ask for at most $MAX_KEYS_PER_GET records at a time")
                cbor(SyncProtocol.encodeRecords(store.records(keys)))
            }
            "POST" to SyncProtocol.PATH_PUT -> {
                val records = SyncProtocol.decodeRecords(request.body)
                val result = ingest.ingest(records, Origin.MESH)
                if (result.added > 0 || result.rejected > 0) onReceived(peer, result)
                cbor(SyncProtocol.encodePutResult(SyncProtocol.PutResult(result.added, result.duplicates, result.rejected)))
            }
            "POST" to SyncProtocol.PATH_BLOBS_HAS -> {
                val hashes = SyncProtocol.decodeHashes(request.body)
                if (hashes.size > SyncProtocol.MAX_HASHES) return text(413, "Ask about at most ${SyncProtocol.MAX_HASHES} blobs at a time")
                cbor(SyncProtocol.encodeHashes(blobs.held(hashes)))
            }
            "POST" to SyncProtocol.PATH_BLOBS_GET -> {
                val hashes = SyncProtocol.decodeHashes(request.body)
                if (hashes.size > SyncProtocol.BLOB_BATCH) return text(413, "Ask for at most ${SyncProtocol.BLOB_BATCH} blobs at a time")
                // BlobStore.get checks each file against its hash before it is served.
                cbor(SyncProtocol.encodeBlobs(hashes.distinct().mapNotNull { h -> blobs.get(h)?.let { SyncProtocol.Blob(h, it) } }))
            }
            "POST" to SyncProtocol.PATH_BLOBS_PUT -> {
                val offered = SyncProtocol.decodeBlobs(request.body)
                if (offered.size > SyncProtocol.BLOB_BATCH) return text(413, "Send at most ${SyncProtocol.BLOB_BATCH} blobs at a time")
                var stored = 0
                var held = 0
                var rejected = 0
                for (b in offered) {
                    when {
                        !settings().syncPreviewImages || !store.isImageReferenced(b.sha256) -> rejected++
                        else -> when (blobs.put(b.sha256, b.bytes)) {
                            BlobStore.PutResult.STORED -> stored++
                            BlobStore.PutResult.ALREADY_HELD -> held++
                            BlobStore.PutResult.REJECTED -> rejected++
                        }
                    }
                }
                if (rejected > 0) log.w { "$peer offered $rejected thumbnails that were refused" }
                cbor(SyncProtocol.encodePutResult(SyncProtocol.PutResult(stored, held, rejected)))
            }
            else -> text(404, "Not found")
        }
    }

    private fun respondBusy(client: Socket) {
        scope.launch(Dispatchers.IO) {
            runCatching { client.use { MiniHttp.writeResponse(it.getOutputStream(), text(503, "Busy")) } }
        }
    }

    private fun cbor(body: ByteArray) = HttpResponse(200, "OK", SyncProtocol.CONTENT_TYPE, body)

    private fun text(status: Int, message: String) = HttpResponse(status, "Error", "text/plain; charset=utf-8", message.encodeToByteArray())

    private companion object {
        const val MAX_CONNECTIONS = 8
        const val SOCKET_TIMEOUT_MS = 20_000
        const val MAX_KEYS_PER_GET = 2_000
    }
}
