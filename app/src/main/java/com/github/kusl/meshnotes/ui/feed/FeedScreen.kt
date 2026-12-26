package com.github.kusl.meshnotes.ui.feed

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.kusl.meshnotes.AppContainer
import com.github.kusl.meshnotes.R
import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.OpenMeteo
import com.github.kusl.meshnotes.core.RecordKey
import com.github.kusl.meshnotes.data.AuthorSummary
import com.github.kusl.meshnotes.data.FeedItem
import com.github.kusl.meshnotes.data.FeedQuery
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.Origin
import com.github.kusl.meshnotes.identity.IdentityState
import com.github.kusl.meshnotes.ui.Format
import com.github.kusl.meshnotes.ui.components.AuthorLabel
import com.github.kusl.meshnotes.ui.components.Banner
import com.github.kusl.meshnotes.ui.components.LinkPreviewCard
import com.github.kusl.meshnotes.ui.components.LinkedText
import com.github.kusl.meshnotes.ui.components.Pill
import com.github.kusl.meshnotes.ui.components.ScreenTitle
import com.github.kusl.meshnotes.ui.components.VerifiedPill
import com.github.kusl.meshnotes.ui.theme.Palette
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Who the feed shows. */
sealed interface AuthorFilter {
    data object All : AuthorFilter
    data object Mine : AuthorFilter
    data class Selected(val authors: Set<AuthorKey>) : AuthorFilter
}

data class FeedState(
    val search: String = "",
    val filter: AuthorFilter = AuthorFilter.All,
    val items: List<FeedItem> = emptyList(),
    val loading: Boolean = true,
    val end: Boolean = false,
)

/**
 * Pages through notes newest first by UUIDv7 creation time (not arrival time), with keyset
 * paging so the thousandth page loads as fast as the first.
 */
class FeedViewModel(private val store: NoteStore, private val me: () -> AuthorKey?) : ViewModel() {
    private val log = Logger("Feed")
    private val _state = MutableStateFlow(FeedState())
    private var loadJob: Job? = null
    private var searchJob: Job? = null

    val state: StateFlow<FeedState> = _state.asStateFlow()

    init {
        reload()
        viewModelScope.launch { store.changes.drop(1).collect { reload(keep = true) } }
    }

    fun setSearch(text: String) {
        _state.update { it.copy(search = text) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(250)
            reload()
        }
    }

    fun setFilter(filter: AuthorFilter) {
        if (filter == _state.value.filter) return
        _state.update { it.copy(filter = filter, items = emptyList(), loading = true, end = false) }
        reload()
    }

    private fun query(s: FeedState): FeedQuery = FeedQuery(
        search = s.search,
        authors = when (val f = s.filter) {
            AuthorFilter.All -> null
            AuthorFilter.Mine -> setOfNotNull(me())
            is AuthorFilter.Selected -> f.authors
        },
    )

    /** Reloads from the top; with [keep], as many items as are already shown, so the list doesn't jump. */
    private fun reload(keep: Boolean = false) {
        loadJob?.cancel()
        val s = _state.value
        val limit = if (keep) s.items.size.coerceIn(NoteStore.PAGE, 500) else NoteStore.PAGE
        loadJob = viewModelScope.launch {
            val page = store.feedPage(query(s), null, limit)
            _state.update { if (it.filter == s.filter && it.search == s.search) it.copy(items = page, loading = false, end = page.size < limit) else it }
        }
    }

    fun loadMore() {
        val s = _state.value
        // A refresh still running will replace the list; paging after its old last item would leave a gap.
        if (s.loading || s.end || s.items.isEmpty() || loadJob?.isActive == true) return
        _state.update { it.copy(loading = true) }
        loadJob = viewModelScope.launch {
            val page = store.feedPage(query(s), s.items.last().cursor, NoteStore.PAGE)
            log.d { "Loaded ${page.size} more notes after ${s.items.size}" }
            _state.update {
                when {
                    it.filter != s.filter || it.search != s.search -> it
                    // The list was refreshed meanwhile: this page may not follow on from it.
                    it.items.lastOrNull()?.cursor != s.items.last().cursor -> it.copy(loading = false)
                    // Distinct keys: LazyColumn throws on a repeated key.
                    else -> it.copy(items = (it.items + page).distinctBy { item -> item.note.key }, loading = false, end = page.size < NoteStore.PAGE)
                }
            }
        }
    }
}

@Composable
fun FeedRoute(container: AppContainer, onOpen: (RecordKey) -> Unit, onCompose: () -> Unit, onBackup: () -> Unit) {
    val identity by container.identity.state.collectAsStateWithLifecycle()
    val me = (identity as? IdentityState.Ready)?.publicKey
    val vm: FeedViewModel = viewModel { FeedViewModel(container.store) { (container.identity.state.value as? IdentityState.Ready)?.publicKey } }
    val state by vm.state.collectAsStateWithLifecycle()
    val aliases by container.store.aliases.collectAsStateWithLifecycle()
    val settings by container.settings.state.collectAsStateWithLifecycle()
    val changes by container.store.changes.collectAsStateWithLifecycle()
    var authors by remember { mutableStateOf(emptyList<AuthorSummary>()) }
    LaunchedEffect(changes, aliases) { authors = container.store.authors() }
    FeedContent(
        state = state,
        me = me,
        aliases = aliases,
        authors = authors,
        showBackupReminder = !settings.keyBackedUp && me != null,
        onSearch = vm::setSearch,
        onFilter = vm::setFilter,
        onLoadMore = vm::loadMore,
        onOpen = onOpen,
        onCompose = onCompose,
        onBackup = onBackup,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FeedContent(
    state: FeedState,
    me: AuthorKey?,
    aliases: Map<AuthorKey, String>,
    authors: List<AuthorSummary>,
    showBackupReminder: Boolean,
    onSearch: (String) -> Unit,
    onFilter: (AuthorFilter) -> Unit,
    onLoadMore: () -> Unit,
    onOpen: (RecordKey) -> Unit,
    onCompose: () -> Unit,
    onBackup: () -> Unit,
    listState: LazyListState = rememberLazyListState(),
) {
    var picking by remember { mutableStateOf(false) }
    LaunchedEffect(listState, state.items) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .distinctUntilChanged()
            .collect { last -> if (last >= state.items.size - 10) onLoadMore() }
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState, horizontalAlignment = Alignment.CenterHorizontally) {
        item(key = "header") {
            Column(Modifier.widthIn(max = 760.dp).fillMaxWidth()) {
                ScreenTitle("Notes", "Signed, immutable, relayed phone to phone")
                if (showBackupReminder) {
                    Banner(
                        "Back up your identity key",
                        "Your notes are signed with a key that lives only on this phone. Without a backup, a lost phone means a lost identity.",
                        Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    ) { TextButton(onClick = onBackup) { Text("Back up now") } }
                }
                OutlinedTextField(
                    value = state.search,
                    onValueChange = onSearch,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    placeholder = { Text("Search notes") },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
                    trailingIcon = {
                        if (state.search.isNotEmpty()) {
                            IconButton(onClick = { onSearch("") }) { Icon(painterResource(R.drawable.ic_close), contentDescription = "Clear search") }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                )
                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = state.filter == AuthorFilter.All, onClick = { onFilter(AuthorFilter.All) }, label = { Text("All") })
                    FilterChip(selected = state.filter == AuthorFilter.Mine, onClick = { onFilter(AuthorFilter.Mine) }, label = { Text("Mine") })
                    val selected = state.filter as? AuthorFilter.Selected
                    FilterChip(
                        selected = selected != null,
                        onClick = { picking = true },
                        label = { Text(if (selected == null) "Authors…" else "${selected.authors.size} authors") },
                    )
                }
            }
        }
        if (!state.loading && state.items.isEmpty()) {
            item(key = "empty") { EmptyFeed(state, onCompose) }
        }
        items(state.items, key = { "${it.note.author.hex}/${it.note.id}" }) { item ->
            NoteCard(item, isMe = item.note.author == me, nickname = aliases[item.note.author], onOpen = { onOpen(item.note.key) })
        }
        if (state.loading) {
            item(key = "loading") { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
        }
    }
    if (picking) {
        AuthorPicker(
            authors = authors,
            me = me,
            initial = (state.filter as? AuthorFilter.Selected)?.authors ?: emptySet(),
            onDismiss = { picking = false },
            onApply = {
                picking = false
                onFilter(if (it.isEmpty()) AuthorFilter.All else AuthorFilter.Selected(it))
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NoteCard(item: FeedItem, isMe: Boolean, nickname: String?, onOpen: () -> Unit) {
    val note = item.note
    val body = note.body
    val weather = body.weather.takeIf { it.captured } ?: item.lateWeather?.weather
    ElevatedCard(
        Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clickable(onClick = onOpen),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AuthorLabel(note.author, nickname, isMe, Modifier.weight(1f))
                Text(Format.short(note.createdAtMs), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // Links open in the browser; a tap anywhere else on the card opens the note.
            LinkedText(note.body.text, maxLines = 8)
            for (preview in item.previews) LinkPreviewCard(preview.content)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                VerifiedPill()
                if (weather != null) {
                    Pill(OpenMeteo.summary(weather) ?: "Weather", Palette.sky, icon = R.drawable.ic_cloud)
                }
                Pill("${body.capturedCount} captured", Palette.violet, icon = R.drawable.ic_sensors)
                if (body.location.captured) Pill("Located", Palette.coral, icon = R.drawable.ic_location_on)
                when (item.origin) {
                    Origin.WRITTEN_HERE -> null
                    Origin.MESH -> "Via mesh"
                    Origin.IMPORTED -> "Imported"
                    Origin.BRIDGE -> "Via bridge"
                }?.let { Pill(it, Palette.sun, icon = R.drawable.ic_hub) }
            }
        }
    }
}

@Composable
private fun EmptyFeed(state: FeedState, onCompose: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().heightIn(min = 240.dp).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            when {
                state.search.isNotBlank() -> "No notes match \"${state.search}\"."
                state.filter == AuthorFilter.Mine -> "You haven't written a note yet."
                state.filter is AuthorFilter.Selected -> "No notes from those authors."
                else -> "No notes yet. Write one, or turn on sharing in Mesh to receive notes from other phones."
            },
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        FilledTonalButton(onClick = onCompose) { Text("Write a note") }
    }
}

@Composable
private fun AuthorPicker(
    authors: List<AuthorSummary>,
    me: AuthorKey?,
    initial: Set<AuthorKey>,
    onDismiss: () -> Unit,
    onApply: (Set<AuthorKey>) -> Unit,
) {
    var chosen by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Show notes from") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (authors.isEmpty()) Text("No authors yet.")
                for (a in authors) {
                    Row(
                        Modifier.fillMaxWidth().clickable { chosen = if (a.author in chosen) chosen - a.author else chosen + a.author }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = a.author in chosen, onCheckedChange = null)
                        AuthorLabel(a.author, a.nickname, a.author == me, Modifier.weight(1f).padding(start = 8.dp))
                        Text("${a.notes}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(chosen) }) { Text("Show") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
