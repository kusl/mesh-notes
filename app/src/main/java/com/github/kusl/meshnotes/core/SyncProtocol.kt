package com.github.kusl.meshnotes.core

/**
 * The local mesh protocol: plain HTTP/1.1 between phones on the same Wi-Fi or hotspot, every body
 * CBOR. Records travel as signed envelopes and are verified on arrival, so a relay can't alter
 * one undetected. Full description in docs/wire-format.md.
 *
 * | Method and path | Request body | Response body |
 * |---|---|---|
 * | GET  /meshnotes/v1/hello       | –                | {0: protocol, 1: node name, 2: record count} |
 * | GET  /meshnotes/v1/manifest    | –                | [[type, author, uuid], ...] every record held |
 * | POST /meshnotes/v1/records/get | [[type, author, uuid], ...] | [envelope, ...] those held |
 * | POST /meshnotes/v1/records/put | [envelope, ...]  | {0: added, 1: already held, 2: rejected} |
 */
object SyncProtocol {
    const val VERSION = 1
    const val SERVICE_TYPE = "_meshnotes._tcp"
    const val CONTENT_TYPE = "application/cbor"
    const val PATH_HELLO = "/meshnotes/v1/hello"
    const val PATH_MANIFEST = "/meshnotes/v1/manifest"
    const val PATH_GET = "/meshnotes/v1/records/get"
    const val PATH_PUT = "/meshnotes/v1/records/put"

    /** Records per get or put request. */
    const val BATCH = 200

    /** Largest body either side accepts: a manifest of about half a million records. */
    const val MAX_BODY_BYTES = 32 * 1024 * 1024

    data class Hello(val protocol: Int, val nodeName: String, val recordCount: Long)

    data class PutResult(val added: Int, val alreadyHeld: Int, val rejected: Int)

    fun encodeHello(hello: Hello): ByteArray = Cbor.encode(
        cborMap {
            uint(0, hello.protocol.toLong())
            text(1, hello.nodeName)
            uint(2, hello.recordCount)
        },
    )

    fun decodeHello(bytes: ByteArray): Hello {
        val map = Cbor.decode(bytes) as? CborMap ?: throw CborException("hello is a map")
        return Hello(map.requireUint(0).toInt(), map.text(1) ?: "", map.uint(2) ?: 0)
    }

    fun encodeKeys(keys: Collection<RecordKey>): ByteArray = Cbor.encode(
        CborArray(
            keys.map { CborArray(listOf(CborUInt(it.type.code.toLong()), CborBytes(it.author.bytes()), CborBytes(it.uuid.toBytes()))) },
        ),
    )

    /** Keys of record types this version doesn't know are skipped, so newer peers still sync. */
    fun decodeKeys(bytes: ByteArray): List<RecordKey> {
        val array = Cbor.decode(bytes) as? CborArray ?: throw CborException("A key list is an array")
        return array.items.mapNotNull { item ->
            val parts = (item as? CborArray)?.items ?: throw CborException("A key is an array")
            if (parts.size != 3) throw CborException("A key has three parts")
            val type = RecordType.fromCode((parts[0] as? CborUInt)?.value) ?: return@mapNotNull null
            val author = (parts[1] as? CborBytes)?.value ?: throw CborException("Bad author")
            val uuid = (parts[2] as? CborBytes)?.value ?: throw CborException("Bad uuid")
            try {
                RecordKey(type, AuthorKey.of(author), Uuid7.fromBytes(uuid))
            } catch (e: IllegalArgumentException) {
                throw CborException("Bad key: ${e.message}")
            }
        }
    }

    fun encodeRecords(records: List<SignedRecord>): ByteArray = Cbor.encode(CborArray(records.map { it.toCbor() }))

    /** Envelopes of unknown types are skipped; envelopes that don't parse fail the whole body. */
    fun decodeRecords(bytes: ByteArray): List<SignedRecord> {
        val array = Cbor.decode(bytes) as? CborArray ?: throw CborException("A record list is an array")
        return array.items.mapNotNull { item ->
            val map = item as? CborMap ?: throw CborException("A record is a map")
            if (RecordType.fromCode(map.uint(0)) == null) null else SignedRecord.fromCbor(map)
        }
    }

    fun encodePutResult(result: PutResult): ByteArray = Cbor.encode(
        cborMap {
            uint(0, result.added.toLong())
            uint(1, result.alreadyHeld.toLong())
            uint(2, result.rejected.toLong())
        },
    )

    fun decodePutResult(bytes: ByteArray): PutResult {
        val map = Cbor.decode(bytes) as? CborMap ?: throw CborException("A put result is a map")
        return PutResult((map.uint(0) ?: 0).toInt(), (map.uint(1) ?: 0).toInt(), (map.uint(2) ?: 0).toInt())
    }

    /** What [theirs] has that [ours] doesn't, oldest first so notes arrive before their annotations. */
    fun missing(ours: Set<RecordKey>, theirs: Collection<RecordKey>): List<RecordKey> =
        theirs.filter { it !in ours }.distinct().sortedWith(compareBy<RecordKey> { it.type.code }.thenBy { it.uuid })
}
