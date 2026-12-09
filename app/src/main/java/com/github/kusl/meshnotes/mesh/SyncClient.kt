package com.github.kusl.meshnotes.mesh

import com.github.kusl.meshnotes.core.HttpException
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.MiniHttp
import com.github.kusl.meshnotes.core.SyncProtocol
import com.github.kusl.meshnotes.data.IngestResult
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.RecordIngest
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

data class SyncResult(val received: IngestResult, val sent: Int)

/**
 * One sync with one peer: compare manifests, fetch what we lack (verifying every record), then
 * offer what they lack. Third-party records are relayed exactly as received.
 */
class SyncClient(private val store: NoteStore, private val ingest: RecordIngest) {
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
        for (batch in SyncProtocol.missing(theirSet, ours).chunked(SyncProtocol.BATCH)) {
            val result = SyncProtocol.decodePutResult(
                call(address, port, "POST", SyncProtocol.PATH_PUT, SyncProtocol.encodeRecords(store.records(batch))),
            )
            sent += result.added
        }
        log.i { "Synced with ${hello.nodeName} (${address.hostAddress}): received ${received.added}, sent $sent, rejected ${received.rejected}" }
        SyncResult(received, sent)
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
