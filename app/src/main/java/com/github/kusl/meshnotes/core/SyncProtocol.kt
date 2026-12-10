package com.github.kusl.meshnotes.core

/**
 * The local mesh protocol: plain HTTP/1.1 between phones on the same Wi-Fi or hotspot, every body
 * CBOR. Records travel as signed envelopes and are verified on arrival, so a relay can't alter
 * one undetected. Full description in docs/wire-format.md.
 *
 * | Method and path | Request body | Response body |
 * |---|---|---|
 * | GET  /meshnotes/v1/hello       | –                | {0: protocol, 1: node name, 2: record count, 3: [capability, ...]} |
 * | GET  /meshnotes/v1/manifest    | –                | [[type, author, uuid], ...] every record held |
 * | POST /meshnotes/v1/records/get | [[type, author, uuid], ...] | [envelope, ...] those held |
 * | POST /meshnotes/v1/records/put | [envelope, ...]  | {0: added, 1: already held, 2: rejected} |
 * | POST /meshnotes/v1/blobs/has   | [sha256, ...]    | [sha256, ...] those held |
 * | POST /meshnotes/v1/blobs/get   | [sha256, ...]    | [[sha256, webp], ...] those held |
 * | POST /meshnotes/v1/blobs/put   | [[sha256, webp], ...] | {0: stored, 1: already held, 2: rejected} |
 *
 * Hello key 3 is new and optional: version 1 peers without it read keys 0-2 only and never
 * call the blob endpoints. Record types this version doesn't know are carried, not dropped.
 */
object SyncProtocol {
    const val VERSION = 1
    const val SERVICE_TYPE = "_meshnotes._tcp"
    const val CONTENT_TYPE = "application/cbor"
    const val PATH_HELLO = "/meshnotes/v1/hello"
    const val PATH_MANIFEST = "/meshnotes/v1/manifest"
    const val PATH_GET = "/meshnotes/v1/records/get"
    const val PATH_PUT = "/meshnotes/v1/records/put"
    const val PATH_BLOBS_HAS = "/meshnotes/v1/blobs/has"
    const val PATH_BLOBS_GET = "/meshnotes/v1/blobs/get"
    const val PATH_BLOBS_PUT = "/meshnotes/v1/blobs/put"

    /** The peer serves the blob endpoints. */
    const val CAP_BLOBS = "blobs-v1"

    /** The peer stores and relays record types it doesn't know. */
    const val CAP_RECORDS_ANY = "records-any"
    val CAPABILITIES = listOf(CAP_BLOBS, CAP_RECORDS_ANY)

    /** What a peer without [CAP_RECORDS_ANY] is sent. */
    val LEGACY_TYPES = setOf(RecordType.NOTE.code, RecordType.WEATHER_ANNOTATION.code)

    /** Blobs per get or put request, and hashes per has request. */
    const val BLOB_BATCH = 16
    const val MAX_HASHES = 512

    /** Records per get or put request. */
    const val BATCH = 200

    /** Largest body either side accepts: a manifest of about half a million records. */
    const val MAX_BODY_BYTES = 32 * 1024 * 1024

    data class Hello(val protocol: Int, val nodeName: String, val recordCount: Long, val capabilities: List<String> = emptyList())

    data class PutResult(val added: Int, val alreadyHeld: Int, val rejected: Int)

    fun encodeHello(hello: Hello): ByteArray = Cbor.encode(
        cborMap {
            uint(0, hello.protocol.toLong())
            text(1, hello.nodeName)
            uint(2, hello.recordCount)
            if (hello.capabilities.isNotEmpty()) put(3, CborArray(hello.capabilities.map { CborText(it) }))
        },
    )

    fun decodeHello(bytes: ByteArray): Hello {
        val map = Cbor.decode(bytes) as? CborMap ?: throw CborException("hello is a map")
        val capabilities = (map.entries[3L] as? CborArray)?.items?.mapNotNull { (it as? CborText)?.value }.orEmpty()
        return Hello(map.requireUint(0).toInt(), map.text(1) ?: "", map.uint(2) ?: 0, capabilities)
    }

    fun encodeKeys(keys: Collection<RecordKey>): ByteArray = Cbor.encode(
        CborArray(
            keys.map { CborArray(listOf(CborUInt(it.typeCode.toLong()), CborBytes(it.author.bytes()), CborBytes(it.uuid.toBytes()))) },
        ),
    )

    /** Keys of every positive type code, known or not, so records from newer versions are relayed too. */
    fun decodeKeys(bytes: ByteArray): List<RecordKey> {
        val array = Cbor.decode(bytes) as? CborArray ?: throw CborException("A key list is an array")
        return array.items.mapNotNull { item ->
            val parts = (item as? CborArray)?.items ?: throw CborException("A key is an array")
            if (parts.size != 3) throw CborException("A key has three parts")
            val code = (parts[0] as? CborUInt)?.value ?: throw CborException("Bad record type")
            if (code < 1 || code > Int.MAX_VALUE) return@mapNotNull null
            val author = (parts[1] as? CborBytes)?.value ?: throw CborException("Bad author")
            val uuid = (parts[2] as? CborBytes)?.value ?: throw CborException("Bad uuid")
            try {
                RecordKey(code.toInt(), AuthorKey.of(author), Uuid7.fromBytes(uuid))
            } catch (e: IllegalArgumentException) {
                throw CborException("Bad key: ${e.message}")
            }
        }
    }

    fun encodeRecords(records: List<SignedRecord>): ByteArray = Cbor.encode(CborArray(records.map { it.toCbor() }))

    /** Envelopes of every type, known or not; envelopes that don't parse fail the whole body. */
    fun decodeRecords(bytes: ByteArray): List<SignedRecord> {
        val array = Cbor.decode(bytes) as? CborArray ?: throw CborException("A record list is an array")
        return array.items.map { item ->
            val map = item as? CborMap ?: throw CborException("A record is a map")
            SignedRecord.fromCbor(map)
        }
    }

    /** What may be pushed to a peer: everything if it relays any type, else only the original two. */
    fun sendable(records: List<RecordKey>, peerCapabilities: Collection<String>): List<RecordKey> =
        if (CAP_RECORDS_ANY in peerCapabilities) records else records.filter { it.typeCode in LEGACY_TYPES }

    fun encodeHashes(hashes: Collection<String>): ByteArray = Cbor.encode(CborArray(hashes.map { CborBytes(Hex.decode(it)) }))

    /** Lowercase hex SHA-256 hashes; anything that isn't 32 bytes fails the body. */
    fun decodeHashes(bytes: ByteArray): List<String> {
        val array = Cbor.decode(bytes) as? CborArray ?: throw CborException("A hash list is an array")
        return array.items.map { item ->
            val hash = (item as? CborBytes)?.value ?: throw CborException("A hash is a byte string")
            if (hash.size != 32) throw CborException("A hash is 32 bytes")
            Hex.encode(hash)
        }
    }

    /** A content-addressed blob as it travels: the claimed hash, which the receiver checks. */
    class Blob(val sha256: String, val bytes: ByteArray) {
        val hashMatches: Boolean get() = Hex.encode(Hashes.sha256(bytes)) == sha256
    }

    fun encodeBlobs(blobs: List<Blob>): ByteArray = Cbor.encode(blobArray(blobs))

    fun blobArray(blobs: List<Blob>): CborArray = CborArray(blobs.map { CborArray(listOf(CborBytes(Hex.decode(it.sha256)), CborBytes(it.bytes))) })

    /** Pairs of [sha256, bytes]; pairs over [maxBytes] are dropped, and hashes are not trusted until checked. */
    fun decodeBlobs(bytes: ByteArray, maxBytes: Int = PreviewImage.MAX_BYTES): List<Blob> =
        blobsFrom(Cbor.decode(bytes) as? CborArray ?: throw CborException("A blob list is an array"), maxBytes)

    fun blobsFrom(array: CborArray, maxBytes: Int = PreviewImage.MAX_BYTES): List<Blob> = array.items.mapNotNull { item ->
        val pair = (item as? CborArray)?.items ?: throw CborException("A blob is a pair")
        if (pair.size != 2) throw CborException("A blob is a pair")
        val hash = (pair[0] as? CborBytes)?.value ?: throw CborException("A blob hash is a byte string")
        val data = (pair[1] as? CborBytes)?.value ?: throw CborException("A blob is a byte string")
        if (hash.size != 32) throw CborException("A blob hash is 32 bytes")
        if (data.size > maxBytes || data.isEmpty()) null else Blob(Hex.encode(hash), data)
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

    /** What [theirs] has that [ours] doesn't, by type then oldest first, so notes arrive before what points at them. */
    fun missing(ours: Set<RecordKey>, theirs: Collection<RecordKey>): List<RecordKey> =
        theirs.filter { it !in ours }.distinct().sortedWith(compareBy<RecordKey> { it.typeCode }.thenBy { it.uuid })
}
