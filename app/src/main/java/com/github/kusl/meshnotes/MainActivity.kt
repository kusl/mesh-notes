package com.github.kusl.meshnotes

import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.IntentCompat
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.RecordBundle
import com.github.kusl.meshnotes.core.SharedText
import com.github.kusl.meshnotes.ui.AppRoot
import com.github.kusl.meshnotes.ui.theme.MeshNotesTheme

class MainActivity : ComponentActivity() {
    private val log = Logger("MainActivity")
    private val container: AppContainer get() = (application as MeshNotesApp).container

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // The volume keys set the media volume, which the app's sounds follow.
        volumeControlStream = AudioManager.STREAM_MUSIC
        setContent {
            MeshNotesTheme { AppRoot(container) }
        }
        if (savedInstanceState == null) handleIncoming(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    override fun onStart() {
        super.onStart()
        container.setVisible(true)
    }

    override fun onStop() {
        container.setVisible(false)
        super.onStop()
    }

    /**
     * A `.meshnotes` bundle or `meshnotes:v1:` text shared to the app, or a bundle file opened with it,
     * is imported. Any other shared text, such as a link from a browser or video app, starts a new note.
     */
    private fun handleIncoming(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                // getCharSequenceExtra, not getStringExtra: some apps share a Spanned, which getStringExtra turns into null.
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: clipText(intent)
                val subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()
                val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                when {
                    text != null && RecordBundle.looksLikeText(text) -> container.sharing.importText(text, "shared text")
                    uri != null && !isPlainText(intent) -> container.sharing.importUri(uri, "a shared file")
                    else -> {
                        val draft = SharedText.draft(subject, text)
                        if (draft != null) {
                            log.i { "Shared text (${draft.length} characters) opens in a new note" }
                            container.shareInbox.offer(draft)
                        } else if (uri != null) {
                            container.sharing.importUri(uri, "a shared file")
                        } else {
                            log.w { "A share arrived with nothing in it (type ${intent.type})" }
                        }
                    }
                }
            }
            Intent.ACTION_VIEW -> intent.data?.let {
                log.i { "Opened a file to import" }
                container.sharing.importUri(it, "an opened file")
            }
        }
    }

    private fun isPlainText(intent: Intent) = intent.type?.startsWith("text/") == true

    private fun clipText(intent: Intent): String? = try {
        intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
    } catch (e: RuntimeException) {
        log.w(e) { "Reading the shared clip failed" }
        null
    }
}
