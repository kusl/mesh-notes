package com.github.kusl.meshnotes.ui.compose

import android.Manifest
import android.graphics.BitmapFactory
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.kusl.meshnotes.AppContainer
import com.github.kusl.meshnotes.R
import com.github.kusl.meshnotes.core.CaptureStatus
import com.github.kusl.meshnotes.core.LocationReading
import com.github.kusl.meshnotes.core.NetworkKind
import com.github.kusl.meshnotes.core.OpenMeteo
import com.github.kusl.meshnotes.core.Records
import com.github.kusl.meshnotes.core.SensorKind
import com.github.kusl.meshnotes.core.SharedText
import com.github.kusl.meshnotes.core.WeatherReading
import com.github.kusl.meshnotes.identity.IdentityState
import com.github.kusl.meshnotes.notes.PostResult
import com.github.kusl.meshnotes.notes.Prefetch
import com.github.kusl.meshnotes.preview.DraftPreview
import com.github.kusl.meshnotes.preview.DraftsState
import com.github.kusl.meshnotes.preview.PreviewDrafts
import com.github.kusl.meshnotes.ui.Format
import com.github.kusl.meshnotes.ui.components.LinkPreviewCard
import com.github.kusl.meshnotes.ui.components.PreviewStatusRow
import com.github.kusl.meshnotes.ui.components.ReadinessChip
import com.github.kusl.meshnotes.ui.components.ScreenTitle
import com.github.kusl.meshnotes.ui.theme.Palette
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the composer shows about the context a note will carry. */
data class Readiness(
    val locating: Boolean = false,
    val location: LocationReading? = null,
    val locationAtMs: Long = 0,
    val weatherLoading: Boolean = false,
    val weather: WeatherReading? = null,
    val weatherEnabled: Boolean = true,
    val sensorsAvailable: Int = 0,
    val batteryPercent: Int? = null,
    val network: NetworkKind? = null,
)

data class ComposeState(
    val text: String = "",
    val readiness: Readiness = Readiness(),
    val posting: Boolean = false,
    /** Goes up with every successful post, to trigger the celebration. */
    val posted: Int = 0,
    val lastPostSummary: String? = null,
    val error: String? = null,
    val identityReady: Boolean = true,
    val locationPermission: Boolean = true,
    /** Link previews prefetched while typing: unsigned, in memory, until the note is posted. */
    val previews: DraftsState = DraftsState(),
    val linkPreviewsOn: Boolean = true,
)

class ComposeViewModel(private val container: AppContainer) : ViewModel() {
    private val _state = MutableStateFlow(ComposeState())
    private var prefetchJob: Job? = null
    private val drafts = PreviewDrafts(
        scope = viewModelScope,
        fetch = container.linkPreviews::fetch,
        enabled = { container.settings.state.value.linkPreviews },
        online = container.capturer::isOnline,
    )

    val state: StateFlow<ComposeState> = _state.asStateFlow()

    init {
        refreshContext()
        viewModelScope.launch {
            container.identity.state.collect { s -> _state.update { it.copy(identityReady = s is IdentityState.Ready) } }
        }
        viewModelScope.launch { drafts.state.collect { d -> _state.update { it.copy(previews = d) } } }
        viewModelScope.launch { container.settings.state.collect { s -> _state.update { it.copy(linkPreviewsOn = s.linkPreviews) } } }
    }

    fun setText(text: String) {
        _state.update { it.copy(text = Records.clampText(text)) }
        drafts.onText(_state.value.text)
    }

    /** Text shared from another app goes after anything already typed; nothing is posted until the user taps Post. */
    fun addShared(shared: String) {
        _state.update { it.copy(text = SharedText.append(it.text, shared), lastPostSummary = null) }
        drafts.onText(_state.value.text)
    }

    /** The author doesn't want a preview for [url] on this note: it is neither fetched again nor signed. */
    fun dismissPreview(url: String) {
        drafts.dismiss(url)
    }

    /** Fetches location, then weather for this hour, while the user types; posting reuses them. */
    fun refreshContext() {
        val capturer = container.capturer
        val weatherOn = container.settings.state.value.weatherLookup
        _state.update {
            it.copy(
                locationPermission = capturer.hasLocationPermission(),
                readiness = it.readiness.copy(
                    sensorsAvailable = capturer.availableSensors().size,
                    batteryPercent = capturer.battery().percent,
                    network = capturer.network().kind,
                    weatherEnabled = weatherOn,
                    locating = true,
                ),
            )
        }
        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch {
            val location = capturer.location(PREFETCH_LOCATION_TIMEOUT_MS)
            val at = System.currentTimeMillis()
            _state.update { it.copy(readiness = it.readiness.copy(locating = false, location = location, locationAtMs = at, weather = null)) }
            if (location.captured && weatherOn && capturer.isOnline()) {
                _state.update { it.copy(readiness = it.readiness.copy(weatherLoading = true)) }
                val weather = container.weatherClient.capture(location.latitude!!, location.longitude!!, at, PREFETCH_WEATHER_TIMEOUT_MS)
                _state.update { it.copy(readiness = it.readiness.copy(weatherLoading = false, weather = weather)) }
            }
        }
    }

    fun post() {
        val s = _state.value
        if (s.posting || s.text.isBlank()) return
        _state.update { it.copy(posting = true, error = null) }
        val r = s.readiness
        val prefetch = r.location?.takeIf { it.captured }?.let { Prefetch(it, r.locationAtMs, r.weather) }
        viewModelScope.launch {
            when (val result = container.poster.post(s.text, prefetch)) {
                is PostResult.Posted -> {
                    container.feedback.posted()
                    val body = result.note.note.body
                    // The note is already signed and saved. Previews follow without ever holding it up:
                    // ready drafts are signed now, the rest wait in the queue for the network.
                    val snapshot = drafts.state.value
                    drafts.reset()
                    // The composer stays editable while signing: keep anything typed since Post was tapped.
                    val typedSince = _state.value.text.takeIf { it != s.text }
                    if (container.settings.state.value.linkPreviews) {
                        container.scope.launch {
                            container.linkPreviews.afterPost(result.note.key, body.text, snapshot.drafts, snapshot.dismissed)
                        }
                    }
                    _state.update {
                        it.copy(
                            text = typedSince ?: "",
                            posting = false,
                            posted = it.posted + 1,
                            lastPostSummary = buildString {
                                append("Signed and saved with ${body.capturedCount} readings")
                                if (result.weatherQueued) append("; weather will be added when you're back online")
                                append('.')
                            },
                        )
                    }
                    typedSince?.let(drafts::onText)
                }
                is PostResult.Failed -> {
                    container.feedback.error()
                    _state.update { it.copy(posting = false, error = result.message) }
                }
            }
        }
    }

    fun dismissError() {
        _state.update { it.copy(error = null) }
    }

    private companion object {
        const val PREFETCH_LOCATION_TIMEOUT_MS = 20_000L
        const val PREFETCH_WEATHER_TIMEOUT_MS = 8_000L
    }
}

@Composable
fun NewNoteRoute(container: AppContainer) {
    val vm: ComposeViewModel = viewModel { ComposeViewModel(container) }
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(vm) {
        container.shareInbox.pending.filterNotNull().collect {
            container.shareInbox.take()?.let(vm::addShared)
        }
    }
    val settings by container.settings.state.collectAsStateWithLifecycle()
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        container.settings.edit { s -> s.copy(askedForPermissions = true) }
        vm.refreshContext()
    }
    NewNoteContent(
        state = state,
        reduceMotion = settings.reduceMotion,
        onText = vm::setText,
        onPost = vm::post,
        onRefresh = vm::refreshContext,
        onAskPermissions = {
            permissions.launch(
                buildList {
                    add(Manifest.permission.ACCESS_FINE_LOCATION)
                    add(Manifest.permission.ACCESS_COARSE_LOCATION)
                    if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACTIVITY_RECOGNITION)
                }.toTypedArray(),
            )
        },
        onDismissError = vm::dismissError,
        onDismissPreview = vm::dismissPreview,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NewNoteContent(
    state: ComposeState,
    reduceMotion: Boolean,
    onText: (String) -> Unit,
    onPost: () -> Unit,
    onRefresh: () -> Unit,
    onAskPermissions: () -> Unit,
    onDismissError: () -> Unit,
    onDismissPreview: (String) -> Unit = {},
) {
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 760.dp).fillMaxWidth()) {
                ScreenTitle("New note", "Signed with your key, stamped with this moment")
                OutlinedTextField(
                    value = state.text,
                    onValueChange = onText,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp).padding(horizontal = 16.dp),
                    placeholder = { Text("What's happening here?") },
                    shape = RoundedCornerShape(18.dp),
                    supportingText = { Text("${state.text.length} / ${Records.MAX_TEXT_LENGTH}") },
                )
                // The post button sits right under the composer: link previews and the readiness chips
                // grow as they load and would otherwise push it below the fold.
                if (!state.identityReady) {
                    Text(
                        "Your identity key isn't available, so notes can't be signed. Restore it in Settings.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (state.posting) CircularProgressIndicator(Modifier.size(24.dp).padding(end = 8.dp))
                    Button(onClick = onPost, enabled = !state.posting && state.text.isNotBlank()) {
                        Text(if (state.posting) "Signing…" else "Sign and post")
                    }
                }
                state.lastPostSummary?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                DraftPreviews(state.previews, state.linkPreviewsOn, onDismissPreview, Modifier.padding(horizontal = 16.dp))
                Text(
                    "THIS NOTE WILL CARRY",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 6.dp),
                )
                ReadinessChips(state.readiness, Modifier.padding(horizontal = 16.dp))
                if (!state.locationPermission) {
                    OutlinedButton(onClick = onAskPermissions, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text("Allow location and step counter")
                    }
                }
                TextButton(onClick = onRefresh, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Refresh readings") }
                Text(
                    "The link previews and readings shown here are signed with your key and shared openly when sharing is on. Missing readings are recorded with the reason.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }
        }
        if (state.posted > 0) Celebration(state.posted, reduceMotion)
    }
    state.error?.let { message ->
        AlertDialog(
            onDismissRequest = onDismissError,
            title = { Text("Not posted") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = onDismissError) { Text("OK") } },
        )
    }
}

/** The composer's preview cards, one per link, each with a dismiss button. */
@Composable
private fun DraftPreviews(previews: DraftsState, enabled: Boolean, onDismiss: (String) -> Unit, modifier: Modifier = Modifier) {
    val urls = previews.urls.filter { it !in previews.dismissed }
    if (urls.isEmpty() || !enabled) return
    Column(modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (url in urls) key(url) {
            when (val draft = previews.drafts[url]) {
                is DraftPreview.Ready -> {
                    val webp = draft.fetched.thumbnail?.webp
                    val bitmap: ImageBitmap? = remember(webp) { webp?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
                    LinkPreviewCard(draft.fetched.content, thumbnail = bitmap, onRemove = { onDismiss(url) })
                }
                is DraftPreview.Failed -> PreviewStatusRow(
                    url,
                    if (draft.permanent) "No preview: ${draft.message}" else "The preview will be fetched after posting.",
                    { onDismiss(url) },
                )
                DraftPreview.Loading, null -> PreviewStatusRow(url, "Fetching a preview…", { onDismiss(url) })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReadinessChips(r: Readiness, modifier: Modifier = Modifier) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val location = r.location
        val (locState, locColor) = when {
            r.locating -> "Finding a fix…" to Palette.sky
            location == null -> "Waiting" to Palette.sky
            location.captured -> "±${location.accuracyM?.let { Format.number(it, 0) } ?: "?"} m" to Palette.teal
            else -> location.status.label to Palette.status(location.status)
        }
        ReadinessChip(R.drawable.ic_location_on, "Location", locState, locColor)

        val weather = r.weather
        val (wState, wColor) = when {
            !r.weatherEnabled -> CaptureStatus.DISABLED_IN_SETTINGS.label to Palette.status(CaptureStatus.DISABLED_IN_SETTINGS)
            r.weatherLoading -> "Looking up…" to Palette.sky
            weather != null && weather.captured -> (OpenMeteo.summary(weather) ?: "Ready") to Palette.teal
            weather != null -> weather.status.label to Palette.status(weather.status)
            location != null && !location.captured -> "Needs location" to Palette.status(CaptureStatus.NOT_ASKED)
            r.network == NetworkKind.OFFLINE -> "Offline: added later" to Palette.sky
            else -> "At posting" to Palette.sky
        }
        ReadinessChip(R.drawable.ic_cloud, "Weather", wState, wColor)
        ReadinessChip(
            R.drawable.ic_sensors,
            "Sensors",
            "${r.sensorsAvailable} of ${SensorKind.entries.size} on this phone",
            if (r.sensorsAvailable > 0) Palette.teal else Palette.status(CaptureStatus.UNAVAILABLE),
        )
        ReadinessChip(R.drawable.ic_wifi_tethering, "Network", r.network?.label ?: "Unknown", if (r.network == NetworkKind.OFFLINE) Palette.sky else Palette.teal)
        ReadinessChip(R.drawable.ic_battery, "Battery", r.batteryPercent?.let { "$it%" } ?: "Unknown", Palette.violet)
    }
}

/** A burst of colour and a "Posted!" that pops in. With reduce motion, a short fade only. */
@Composable
private fun Celebration(trigger: Int, reduceMotion: Boolean) {
    val duration = if (reduceMotion) 0.9f else 1.6f
    val time = remember(trigger) { mutableFloatStateOf(0f) }
    LaunchedEffect(trigger) {
        val start = withFrameNanos { it }
        while (time.floatValue < duration) time.floatValue = (withFrameNanos { it } - start) / 1e9f
    }
    if (time.floatValue >= duration) return
    val sparks = remember(trigger) {
        val random = Random(trigger)
        List(if (reduceMotion) 0 else 48) { Triple(random.nextFloat() * 2 * PI.toFloat(), 0.4f + random.nextFloat() * 0.6f, random.nextInt(4)) }
    }
    val colors = listOf(Palette.violet, Palette.teal, Palette.coral, Palette.sun)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val t = time.floatValue / duration
            val center = Offset(size.width / 2, size.height / 2)
            val reach = size.minDimension * 0.45f
            for ((angle, speed, c) in sparks) {
                val d = reach * speed * (1 - (1 - t) * (1 - t))
                drawCircle(colors[c].copy(alpha = 1 - t), radius = 7f * (1 - t * 0.5f), center = center + Offset(cos(angle) * d, sin(angle) * d))
            }
        }
        Text(
            "Posted!",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.graphicsLayer {
                val t = time.floatValue / duration
                val pop = if (reduceMotion) 1f else 0.6f + 0.4f * minOf(1f, t * 4)
                scaleX = pop
                scaleY = pop
                alpha = minOf(1f, t * 6) * minOf(1f, (1 - t) * 4)
            },
        )
    }
}
