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
import com.github.kusl.meshnotes.data.IngestResult
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.data.RecordIngest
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
 * Files are written to the private cache and handed over through the FileProvider.
 */
class Sharing(context: Context, private val ingest: RecordIngest, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val log = Logger("Sharing")
    private val _import = MutableStateFlow<ImportState>(ImportState.Idle)

    val importState: StateFlow<ImportState> = _import.asStateFlow()

    /** A share-sheet intent carrying [records] as a `.meshnotes` file. */
    suspend fun shareIntent(records: List<SignedRecord>, title: String): Intent = withContext(Dispatchers.IO) {
        val dir = File(app.cacheDir, "shared").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, fileName())
        file.writeBytes(RecordBundle.encode(records))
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
        writeBytes(uri, RecordBundle.encode(records))
        log.i { "Saved ${records.size} records to a file" }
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

    fun importText(text: String, source: String) = runImport(source) { RecordBundle.fromText(text) }

    fun importUri(uri: Uri, source: String) = runImport(source) {
        val bytes = app.contentResolver.openInputStream(uri)?.use { it.readLimited(RecordBundle.MAX_BYTES + 1) }
            ?: throw IOException("That file can't be opened")
        if (bytes.size > RecordBundle.MAX_BYTES) throw BundleException("The file is too large to be a Mesh Notes bundle.")
        RecordBundle.decodeAny(bytes)
    }

    fun dismissImport() {
        if (_import.value !is ImportState.Working) _import.value = ImportState.Idle
    }

    private fun runImport(source: String, read: suspend () -> List<SignedRecord>) {
        _import.value = ImportState.Working(source)
        scope.launch(Dispatchers.IO) {
            _import.value = try {
                val records = read()
                ImportState.Done(source, ingest.ingest(records, Origin.IMPORTED))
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
