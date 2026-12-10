package com.github.kusl.meshnotes.share

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.github.kusl.meshnotes.core.BundleException
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.RecordBundle
import com.github.kusl.meshnotes.core.SignedRecord
import com.github.kusl.meshnotes.core.SyncProtocol
import com.github.kusl.meshnotes.data.BlobStore
import com.github.kusl.meshnotes.data.IngestResult
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.RecordIngest
import com.github.kusl.meshnotes.data.Settings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ImportState {
    data object Idle : ImportState
    data class Working(val source: String) : ImportState
    data class Done(val source: String, val result: IngestResult) : ImportState
    data class Failed(val message: String) : ImportState
}

/**
 * `.meshnotes` bundles in and out: the share sheet, files picked with the system file picker,
 * the clipboard and QR-code text. Imports only ever add records, after checking every signature.
 * Files are written to the private cache and handed over through the FileProvider. Files carry
 * the preview thumbnails their records point at (bundle key 3); text and QR codes never do.
 */
class Sharing(
    context: Context,
    private val ingest: RecordIngest,
    private val scope: CoroutineScope,
    private val store: NoteStore? = null,
    private val blobs: BlobStore? = null,
    private val settings: () -> Settings = { Settings() },
) {
    private val app = context.applicationContext
    private val log = Logger("Sharing")
    private val _import = MutableStateFlow<ImportState>(ImportState.Idle)

    val importState: StateFlow<ImportState> = _import.asStateFlow()

    /** A share-sheet intent carrying [records] as a `.meshnotes` file. */
    suspend fun shareIntent(records: List<SignedRecord>, title: String): Intent = withContext(Dispatchers.IO) {
        val dir = File(app.cacheDir, "shared").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, fileName())
        file.writeBytes(bundleBytes(records))
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.files", file)
        log.i { "Sharing ${records.size} records (${file.length()} bytes)" }
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/octet-stream")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, title)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        Intent.createChooser(send, title)
    }

    /** A share-sheet intent for plain text, such as a key backup or the log. */
    fun shareTextIntent(text: String, title: String): Intent =
        Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, title), title)

    suspend fun writeBundle(uri: Uri, records: List<SignedRecord>) {
        writeBytes(uri, bundleBytes(records))
        log.i { "Saved ${records.size} records to a file" }
    }

    /** A `.meshnotes` file: the records, plus the cached thumbnails their previews point at. */
    suspend fun bundleBytes(records: List<SignedRecord>): ByteArray {
        val thumbnails = if (store != null && blobs != null) {
            store.imageHashes(records).mapNotNull { h -> blobs.get(h)?.let { SyncProtocol.Blob(h, it) } }
        } else {
            emptyList()
        }
        return RecordBundle.encode(records, thumbnails)
    }

    suspend fun writeBytes(uri: Uri, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val out = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Can't open $uri")
        out.use { it.write(bytes) }
    }

    suspend fun readText(uri: Uri, limit: Int = 1024 * 1024): String = withContext(Dispatchers.IO) {
        val input = app.contentResolver.openInputStream(uri) ?: throw IOException("Can't open $uri")
        input.use { it.readLimited(limit) }.decodeToString()
    }

    fun fileName(prefix: String = "meshnotes"): String =
        "$prefix-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss", Locale.ROOT))}.${RecordBundle.FILE_EXTENSION}"

    fun copy(text: String, label: String) {
        try {
            app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
        } catch (e: RuntimeException) {
            log.w(e) { "Copying ${text.length} characters failed" }
        }
    }

    fun clipboardText(): String? = try {
        app.getSystemService(ClipboardManager::class.java)?.primaryClip
            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(app)?.toString()
    } catch (e: RuntimeException) {
        log.w(e) { "Reading the clipboard failed" }
        null
    }

    fun importText(text: String, source: String) = runImport(source) { RecordBundle.contentsFromText(text) }

    fun importUri(uri: Uri, source: String) = runImport(source) {
        val bytes = app.contentResolver.openInputStream(uri)?.use { it.readLimited(RecordBundle.MAX_BYTES + 1) }
            ?: throw IOException("That file can't be opened")
        if (bytes.size > RecordBundle.MAX_BYTES) throw BundleException("The file is too large to be a Mesh Notes bundle.")
        RecordBundle.decodeAnyContents(bytes)
    }

    fun dismissImport() {
        if (_import.value !is ImportState.Working) _import.value = ImportState.Idle
    }

    private fun runImport(source: String, read: suspend () -> RecordBundle.Contents) {
        _import.value = ImportState.Working(source)
        scope.launch(Dispatchers.IO) {
            _import.value = try {
                val contents = read()
                val result = ingest.ingest(contents.records, Origin.IMPORTED)
                storeThumbnails(contents)
                ImportState.Done(source, result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: BundleException) {
                log.w { "Import from $source refused: ${e.message}" }
                ImportState.Failed(e.message ?: "That isn't a Mesh Notes bundle.")
            } catch (e: Exception) {
                log.e(e) { "Import from $source failed" }
                ImportState.Failed("The import failed: ${e.message}")
            }
        }
    }

    /**
     * Thumbnails from a bundle, only when "Sync preview images" is on, only for previews now
     * stored, and only after [BlobStore] has checked each against its hash and decoded it.
     */
    suspend fun storeThumbnails(contents: RecordBundle.Contents): Int {
        if (store == null || blobs == null || contents.blobs.isEmpty()) return 0
        if (!settings().syncPreviewImages) {
            log.i { "Skipped ${contents.blobs.size} thumbnails: Sync preview images is off" }
            return 0
        }
        var stored = 0
        for (b in contents.blobs) {
            if (store.isImageReferenced(b.sha256) && blobs.put(b.sha256, b.bytes) == BlobStore.PutResult.STORED) stored++
        }
        if (contents.droppedBlobs > 0) log.w { "Dropped ${contents.droppedBlobs} thumbnails whose bytes didn't match their hash" }
        log.i { "Stored $stored of ${contents.blobs.size} thumbnails from the bundle" }
        return stored
    }

    // InputStream.readNBytes is Java 11 (Android 13); this works from Android 8.0.
    private fun InputStream.readLimited(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (out.size() < limit) {
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}
