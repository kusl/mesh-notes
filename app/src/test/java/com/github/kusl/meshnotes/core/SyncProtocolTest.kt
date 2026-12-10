package com.github.kusl.meshnotes.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SyncProtocolTest {

    private val n1 = Fixtures.note(second = 1)
    private val n2 = Fixtures.note(author = Fixtures.bob, second = 2)
    private val a1 = Records.signAnnotation(Fixtures.bob, Fixtures.id(3, 9), n1.key, Fixtures.weather())

    @Test
    fun `manifests round trip and keep types from the future`() {
        val keys = listOf(n1.key, n2.key, a1.key)
        assertEquals(keys, SyncProtocol.decodeKeys(SyncProtocol.encodeKeys(keys)))
        val future = CborArray(listOf(CborUInt(77), CborBytes(ByteArray(32)), CborBytes(n1.key.uuid.toBytes())))
        val withFuture = Cbor.encode(CborArray((Cbor.decode(SyncProtocol.encodeKeys(keys)) as CborArray).items + future))
        val decoded = SyncProtocol.decodeKeys(withFuture)
        assertEquals(keys + RecordKey(77, AuthorKey.of(ByteArray(32)), n1.key.uuid), decoded)
        assertEquals(null, decoded.last().knownType)
        // Re-encoding a manifest with an unknown type gives the same bytes back.
        assertArrayEquals(withFuture, SyncProtocol.encodeKeys(decoded))
        // Type code 0 is never a record.
        val zero = CborArray(listOf(CborUInt(0), CborBytes(ByteArray(32)), CborBytes(n1.key.uuid.toBytes())))
        assertEquals(keys, SyncProtocol.decodeKeys(Cbor.encode(CborArray((Cbor.decode(SyncProtocol.encodeKeys(keys)) as CborArray).items + zero))))
    }

    @Test
    fun `missing records are listed once, notes before annotations, oldest first`() {
        val ours = setOf(n1.key)
        val theirs = listOf(a1.key, n2.key, n1.key, n2.key)
        assertEquals(listOf(n2.key, a1.key), SyncProtocol.missing(ours, theirs))
        assertEquals(emptyList<RecordKey>(), SyncProtocol.missing(setOf(n1.key, n2.key, a1.key), theirs))
    }

    @Test
    fun `records, hello and put results round trip`() {
        val records = listOf(n1.record, a1.record)
        assertEquals(records, SyncProtocol.decodeRecords(SyncProtocol.encodeRecords(records)))
        val hello = SyncProtocol.Hello(1, "MeshNotes-3FA2", 42)
        assertEquals(hello, SyncProtocol.decodeHello(SyncProtocol.encodeHello(hello)))
        val result = SyncProtocol.PutResult(3, 4, 1)
        assertEquals(result, SyncProtocol.decodePutResult(SyncProtocol.encodePutResult(result)))
    }

    @Test
    fun `http requests and responses round trip`() {
        val body = SyncProtocol.encodeKeys(listOf(n1.key))
        val wire = ByteArrayOutputStream()
        MiniHttp.writeRequest(wire, "POST", "192.168.1.20:41234", SyncProtocol.PATH_GET, body, SyncProtocol.CONTENT_TYPE)
        val request = MiniHttp.readRequest(ByteArrayInputStream(wire.toByteArray()), 1_000)
        assertEquals("POST", request.method)
        assertEquals(SyncProtocol.PATH_GET, request.path)
        assertEquals("192.168.1.20:41234", request.headers["host"])
        assertArrayEquals(body, request.body)

        val out = ByteArrayOutputStream()
        MiniHttp.writeResponse(out, HttpResponse(200, "OK", SyncProtocol.CONTENT_TYPE, byteArrayOf(1, 2, 3)))
        val response = MiniHttp.readResponse(ByteArrayInputStream(out.toByteArray()), 1_000)
        assertEquals(200, response.status)
        assertEquals(SyncProtocol.CONTENT_TYPE, response.contentType)
        assertArrayEquals(byteArrayOf(1, 2, 3), response.body)
    }

    @Test
    fun `bad or oversized http is refused with a status`() {
        status(413) { MiniHttp.readRequest(stream("POST /x HTTP/1.1\r\nContent-Length: 5000\r\n\r\n"), 100) }
        status(400) { MiniHttp.readRequest(stream("POST /x HTTP/1.1\r\nContent-Length: 10\r\n\r\nshort"), 100) }
        status(400) { MiniHttp.readRequest(stream("nonsense\r\n\r\n"), 100) }
        status(501) { MiniHttp.readRequest(stream("POST /x HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n"), 100) }
        status(431) { MiniHttp.readRequest(stream("GET /" + "a".repeat(20_000) + " HTTP/1.1\r\n\r\n"), 100) }
        status(400) { MiniHttp.readRequest(stream(""), 100) }
        val ok = MiniHttp.readRequest(stream("GET /meshnotes/v1/hello HTTP/1.1\r\nHost: x\r\n\r\n"), 100)
        assertEquals(0, ok.body.size)
    }

    private fun stream(text: String) = ByteArrayInputStream(text.encodeToByteArray())

    private fun status(expected: Int, block: () -> Unit) {
        try {
            block()
            fail("Expected HTTP $expected")
        } catch (e: HttpException) {
            assertEquals(e.message, expected, e.status)
        }
    }

    @Test
    fun `garbage manifests fail cleanly`() {
        try {
            SyncProtocol.decodeKeys(Cbor.encode(CborArray(listOf(CborText("x")))))
            fail()
        } catch (e: CborException) {
            assertTrue(e.message!!.isNotEmpty())
        }
    }
}
