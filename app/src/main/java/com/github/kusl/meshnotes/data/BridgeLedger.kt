package com.github.kusl.meshnotes.data

import android.database.sqlite.SQLiteDatabase
import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.BridgeProtocol
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.core.Uuid7

data class BridgeMark(val epoch: String, val cursor: String, val startedAtMs: Long)

class BridgeLedger(private val store: NoteStore) {

    suspend fun mark(channel: String): BridgeMark? = store.read { db ->
        db.rawQuery("SELECT epoch, cursor, started_at_ms FROM bridge_channels WHERE name = ?", arrayOf(channel)).use { c ->
            if (c.moveToFirst()) BridgeMark(c.getString(0), c.getString(1), c.getLong(2)) else null
        }
    }

    suspend fun begin(channel: String, epoch: String, nowMs: Long) {
        store.write { db ->
            db.execSQL(if (channel == BridgeProtocol.PREVIEWS) "DELETE FROM bridge_sent_images" else "DELETE FROM bridge_sent")
            db.compileStatement("INSERT OR REPLACE INTO bridge_channels (name, epoch, cursor, started_at_ms) VALUES (?, ?, '', ?)").use {
                it.bindString(1, channel)
                it.bindString(2, epoch)
                it.bindLong(3, nowMs)
                it.executeInsert()
            }
        }
    }

    suspend fun rewind(channel: String, nowMs: Long) {
        store.write { db ->
            db.compileStatement("UPDATE bridge_channels SET cursor = '', started_at_ms = ? WHERE name = ?").use {
                it.bindLong(1, nowMs)
                it.bindString(2, channel)
                it.executeUpdateDelete()
            }
        }
    }

    suspend fun pageStored(epoch: String, cursor: String, records: List<SignedRecord>) {
        store.write { db ->
            for (record in records) markIfHeld(db, record)
            db.compileStatement("UPDATE bridge_channels SET cursor = ? WHERE name = ? AND epoch = ?").use {
                it.bindString(1, cursor)
                it.bindString(2, BridgeProtocol.RECORDS)
                it.bindString(3, epoch)
                it.executeUpdateDelete()
            }
        }
    }

    suspend fun recordsSent(keys: List<RecordKey>) {
        store.write { db ->
            db.compileStatement("INSERT OR IGNORE INTO bridge_sent (type_code, author, uuid_hi, uuid_lo) VALUES (?, ?, ?, ?)").use {
                for (key in keys) {
                    it.bindLong(1, key.typeCode.toLong())
                    it.bindBlob(2, key.author.bytes())
                    it.bindLong(3, key.uuid.msb)
                    it.bindLong(4, key.uuid.lsb)
                    it.executeUpdateDelete()
                }
            }
        }
    }

    suspend fun imagesSent(hashes: List<String>) {
        store.write { db ->
            db.compileStatement("INSERT OR IGNORE INTO bridge_sent_images (sha256) VALUES (?)").use {
                for (hash in hashes) {
                    it.bindString(1, hash)
                    it.executeUpdateDelete()
                }
            }
        }
    }

    suspend fun unsent(me: AuthorKey?, limit: Int): List<RecordKey> = store.read { db ->
        val mineFirst = if (me == null) "" else "r.author <> X'${me.hex}', "
        db.rawQuery("SELECT r.type_code, r.author, r.uuid_hi, r.uuid_lo $UNSENT ORDER BY ${mineFirst}r.uuid_hi, r.uuid_lo LIMIT $limit", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(runCatching { RecordKey(c.getInt(0), AuthorKey.of(c.getBlob(1)), Uuid7(c.getLong(2), c.getLong(3))) }.getOrNull() ?: continue)
                }
            }
        }
    }

    suspend fun unsentCount(): Long = store.read { db ->
        db.rawQuery("SELECT COUNT(*) $UNSENT", null).use { if (it.moveToFirst()) it.getLong(0) else 0 }
    }

    suspend fun unsentImages(limit: Int): List<String> = store.read { db ->
        db.rawQuery(
            "SELECT sha256 FROM image_blobs WHERE cached = 1 AND sha256 NOT IN (SELECT sha256 FROM bridge_sent_images) " +
                "ORDER BY last_accessed_at_ms DESC, sha256 LIMIT $limit",
            null,
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    suspend fun get(name: String): String? = store.read { db ->
        db.rawQuery("SELECT value FROM bridge_state WHERE name = ?", arrayOf(name)).use { if (it.moveToFirst()) it.getString(0) else null }
    }

    suspend fun put(vararg values: Pair<String, String?>) {
        store.write { db ->
            for ((name, value) in values) {
                if (value == null) {
                    db.compileStatement("DELETE FROM bridge_state WHERE name = ?").use {
                        it.bindString(1, name)
                        it.executeUpdateDelete()
                    }
                } else {
                    db.compileStatement("INSERT OR REPLACE INTO bridge_state (name, value) VALUES (?, ?)").use {
                        it.bindString(1, name)
                        it.bindString(2, value)
                        it.executeInsert()
                    }
                }
            }
        }
    }

    private fun markIfHeld(db: SQLiteDatabase, record: SignedRecord) {
        val key = Records.decodeUnverified(record).key
        val table = NoteStore.TABLES.firstOrNull { it.second == key.knownType }?.first
        val source = if (table != null) "$table WHERE" else "unknown_records WHERE type_code = ${key.typeCode} AND"
        db.compileStatement(
            "INSERT OR IGNORE INTO bridge_sent (type_code, author, uuid_hi, uuid_lo) SELECT ${key.typeCode}, author, uuid_hi, uuid_lo FROM $source " +
                "author = ? AND uuid_hi = ? AND uuid_lo = ? AND payload = ? AND signature = ?",
        ).use {
            it.bindBlob(1, key.author.bytes())
            it.bindLong(2, key.uuid.msb)
            it.bindLong(3, key.uuid.lsb)
            it.bindBlob(4, record.payload)
            it.bindBlob(5, record.signature)
            it.executeUpdateDelete()
        }
    }

    companion object {
        const val ADDRESS = "address"
        const val FOUND = "found"
        const val ETAG = "etag"
        const val LOOKED_AT = "looked_at_ms"
        const val LAST_SYNC = "last_sync_ms"

        private val UNSENT = run {
            val known = NoteStore.TABLES.joinToString(" UNION ALL ") { (table, type) ->
                "SELECT ${type.code} AS type_code, author, uuid_hi, uuid_lo FROM $table"
            }
            "FROM ($known UNION ALL SELECT type_code, author, uuid_hi, uuid_lo FROM unknown_records) AS r WHERE NOT EXISTS " +
                "(SELECT 1 FROM bridge_sent AS s WHERE s.type_code = r.type_code AND s.author = r.author AND s.uuid_hi = r.uuid_hi AND s.uuid_lo = r.uuid_lo)"
        }
    }
}
