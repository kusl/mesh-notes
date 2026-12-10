package com.github.kusl.meshnotes.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.github.kusl.meshnotes.AppContainer
import com.github.kusl.meshnotes.R
import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.core.RecordType
import com.github.kusl.meshnotes.core.Uuid7
import com.github.kusl.meshnotes.share.ImportState
import com.github.kusl.meshnotes.ui.components.LocalThumbnailLoader
import com.github.kusl.meshnotes.ui.components.ThumbnailLoader
import com.github.kusl.meshnotes.ui.compose.NewNoteRoute
import com.github.kusl.meshnotes.ui.detail.NoteDetailRoute
import com.github.kusl.meshnotes.ui.feed.FeedRoute
import com.github.kusl.meshnotes.ui.mesh.MeshRoute
import com.github.kusl.meshnotes.ui.settings.SettingsRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.withContext

/** The four main destinations; a note's detail opens over whichever one is showing. */
enum class Tab(val label: String, @DrawableRes val icon: Int) {
    FEED("Notes", R.drawable.ic_notes),
    NEW("New", R.drawable.ic_edit_note),
    MESH("Mesh", R.drawable.ic_hub),
    SETTINGS("Settings", R.drawable.ic_settings),
}

/** A note's key as a string, so it survives rotation and process death in a saveable. */
private fun RecordKey.save(): String = "${author.hex}/$uuid"

private fun restoreKey(text: String): RecordKey? = runCatching {
    val (author, uuid) = text.split('/')
    RecordKey(RecordType.NOTE, AuthorKey.parse(author), Uuid7.parse(uuid))
}.getOrNull()

/**
 * Navigation: a bottom bar under 600 dp wide, a side rail from 600 dp (tablets, foldables,
 * landscape). Back closes a note, then returns to the feed. All of it survives rotation.
 */
@Composable
fun AppRoot(container: AppContainer) {
    // Preview thumbnails come from the private, hash-checked cache; nothing is fetched to show them.
    val thumbnails = remember(container) {
        ThumbnailLoader { sha256 ->
            container.blobs.get(sha256)?.let { bytes ->
                withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }
            }
        }
    }
    CompositionLocalProvider(LocalThumbnailLoader provides thumbnails) { AppContent(container) }
}

@Composable
private fun AppContent(container: AppContainer) {
    var tabName by rememberSaveable { mutableStateOf(Tab.FEED.name) }
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var openBackup by rememberSaveable { mutableStateOf(false) }
    val tab = Tab.valueOf(tabName)
    val importState by container.sharing.importState.collectAsStateWithLifecycle()
    val settings by container.settings.state.collectAsStateWithLifecycle()

    BackHandler(enabled = detail != null || tab != Tab.FEED) {
        if (detail != null) detail = null else tabName = Tab.FEED.name
    }
    val select: (Tab) -> Unit = {
        detail = null
        tabName = it.name
    }
    // Text shared from another app: open the composer, which takes the text out of the inbox.
    LaunchedEffect(container.shareInbox) {
        container.shareInbox.pending.filterNotNull().collect {
            detail = null
            tabName = Tab.NEW.name
        }
    }

    val content: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier) {
            val key = detail?.let(::restoreKey)
            AnimatedContent(
                targetState = key to tab,
                transitionSpec = {
                    if (settings.reduceMotion) fadeIn(initialAlpha = 1f) togetherWith fadeOut(targetAlpha = 1f) else fadeIn() togetherWith fadeOut()
                },
                label = "screen",
            ) { (k, t) ->
                if (k != null) {
                    NoteDetailRoute(container, k, onBack = { detail = null })
                } else {
                    when (t) {
                        Tab.FEED -> FeedRoute(
                            container,
                            onOpen = { detail = it.save() },
                            onCompose = { select(Tab.NEW) },
                            onBackup = {
                                openBackup = true
                                select(Tab.SETTINGS)
                            },
                        )
                        Tab.NEW -> NewNoteRoute(container)
                        Tab.MESH -> MeshRoute(container)
                        Tab.SETTINGS -> SettingsRoute(container, openBackup, onBackupOpened = { openBackup = false })
                    }
                }
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Read here, in BoxWithConstraints' own scope: inside Row and Scaffold below, Compose's
        // scope marker hides maxWidth, so it can't be reached there without an explicit receiver.
        val rail = maxWidth >= 600.dp
        if (rail) {
            Row(Modifier.fillMaxSize()) {
                NavigationRail(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start))) {
                    for (t in Tab.entries) {
                        NavigationRailItem(
                            selected = t == tab && detail == null,
                            onClick = { select(t) },
                            icon = { Icon(painterResource(t.icon), contentDescription = null) },
                            label = { Text(t.label) },
                        )
                    }
                }
                content(Modifier.weight(1f).fillMaxHeight().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.End)))
            }
        } else {
            Scaffold(
                bottomBar = {
                    NavigationBar {
                        for (t in Tab.entries) {
                            NavigationBarItem(
                                selected = t == tab && detail == null,
                                onClick = { select(t) },
                                icon = { Icon(painterResource(t.icon), contentDescription = null) },
                                label = { Text(t.label) },
                            )
                        }
                    }
                },
            ) { padding ->
                content(
                    Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top)),
                )
            }
        }
    }

    ImportDialog(importState, onDismiss = {
        val done = importState is ImportState.Done
        container.sharing.dismissImport()
        if (done) select(Tab.FEED)
    })
}

@Composable
fun ImportDialog(state: ImportState, onDismiss: () -> Unit) {
    when (state) {
        ImportState.Idle -> Unit
        is ImportState.Working -> AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = { Text("Importing…") },
            text = { LinearProgressIndicator(Modifier.padding(top = 8.dp)) },
        )
        is ImportState.Done -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Import finished") },
            text = {
                val r = state.result
                Text(
                    "From ${state.source}: ${r.added} new ${if (r.added == 1) "record" else "records"}, ${r.duplicates} already here" +
                        if (r.rejected > 0) ", ${r.rejected} rejected because their signatures didn't check out." else ".",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
        )
        is ImportState.Failed -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Can't import that") },
            text = { Text(state.message) },
            confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
        )
    }
}
