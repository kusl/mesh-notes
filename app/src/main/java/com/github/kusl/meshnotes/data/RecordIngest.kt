package com.github.kusl.meshnotes.data

import com.github.kusl.meshnotes.core.Ed25519Verifier
import com.github.kusl.meshnotes.core.InvalidRecordException
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SignatureVerifier
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.core.VerifiedRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class IngestResult(val added: Int, val duplicates: Int, val rejected: Int) {
    operator fun plus(other: IngestResult) = IngestResult(added + other.added, duplicates + other.duplicates, rejected + other.rejected)

    companion object {
        val NONE = IngestResult(0, 0, 0)
    }
}

/**
 * The one door into the store for records from elsewhere (the mesh, a bundle, a QR code):
 * every signature is checked first, and anything invalid is dropped and logged. That includes
 * link previews and removals not signed by the note's own author, even before the note arrives.
 * Records of unknown types that pass are kept to relay, up to their storage budget.
 */
class RecordIngest(private val store: NoteStore, private val verifier: SignatureVerifier = Ed25519Verifier) {
    private val log = Logger("Ingest")

    suspend fun ingest(records: List<SignedRecord>, origin: Origin): IngestResult {
        if (records.isEmpty()) return IngestResult.NONE
        val verified = withContext(Dispatchers.Default) {
            records.mapNotNull { record ->
                try {
                    Records.verify(record, verifier)
                } catch (e: InvalidRecordException) {
                    log.w { "Dropped an invalid ${record.knownType ?: "type ${record.typeCode}"} record from ${origin.name}: ${e.message}" }
                    null
                }
            }
        }
        val rejected = records.size - verified.size
        val stored = store.insert(verified.distinctBy(VerifiedRecord::key), origin)
        val result = IngestResult(stored.added, verified.size - stored.added - stored.overCap, rejected + stored.overCap)
        log.i { "From ${origin.name}: ${result.added} new, ${result.duplicates} already here, ${result.rejected} rejected" }
        return result
    }
}
