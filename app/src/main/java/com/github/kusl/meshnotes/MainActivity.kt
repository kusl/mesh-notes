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

    /** A `.meshnotes` bundle or `meshnotes:v1:` text shared to the app, or a bundle file opened with it. */
    private fun handleIncoming(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                when {
                    uri != null -> container.sharing.importUri(uri, "a shared file")
                    text != null && RecordBundle.looksLikeText(text) -> container.sharing.importText(text, "shared text")
                    text != null -> log.i { "Ignored shared text that isn't a Mesh Notes bundle" }
                }
            }
            Intent.ACTION_VIEW -> intent.data?.let {
                log.i { "Opened a file to import" }
                container.sharing.importUri(it, "an opened file")
            }
        }
    }
}
