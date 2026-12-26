package com.github.kusl.meshnotes

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.StrictMode
import android.util.Log
import com.github.kusl.meshnotes.bridge.BridgeController
import com.github.kusl.meshnotes.bridge.BridgeFinder
import com.github.kusl.meshnotes.bridge.BridgeJobService
import com.github.kusl.meshnotes.bridge.BridgeSync
import com.github.kusl.meshnotes.bridge.HttpsBridgeTransport
import com.github.kusl.meshnotes.capture.SnapshotCapturer
import com.github.kusl.meshnotes.core.LogLevel
import com.github.kusl.meshnotes.core.LogSink
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.LinkPreviewFetcher
import com.github.kusl.meshnotes.core.Logs
import com.github.kusl.meshnotes.core.PublicAddressPolicy
import com.github.kusl.meshnotes.core.RandomBits
import com.github.kusl.meshnotes.core.RecentLogs
import com.github.kusl.meshnotes.core.SystemDns
import com.github.kusl.meshnotes.core.Uuid7Generator
import com.github.kusl.meshnotes.data.BlobStore
import com.github.kusl.meshnotes.data.BridgeLedger
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.RecordIngest
import com.github.kusl.meshnotes.data.SettingsRepository
import com.github.kusl.meshnotes.feedback.Feedback
import com.github.kusl.meshnotes.feedback.Haptics
import com.github.kusl.meshnotes.feedback.SoundEngine
import com.github.kusl.meshnotes.identity.AndroidKeystoreKeyProtector
import com.github.kusl.meshnotes.identity.IdentityManager
import com.github.kusl.meshnotes.identity.IdentityState
import com.github.kusl.meshnotes.identity.KeyProtector
import com.github.kusl.meshnotes.mesh.MeshController
import com.github.kusl.meshnotes.mesh.MeshEvent
import com.github.kusl.meshnotes.mesh.RelayService
import com.github.kusl.meshnotes.notes.NotePoster
import com.github.kusl.meshnotes.preview.AndroidImageTranscoder
import com.github.kusl.meshnotes.preview.LinkPreviewQueue
import com.github.kusl.meshnotes.preview.LinkPreviewService
import com.github.kusl.meshnotes.preview.UrlConnectionTransport
import com.github.kusl.meshnotes.share.ShareInbox
import com.github.kusl.meshnotes.share.Sharing
import com.github.kusl.meshnotes.weather.WeatherClient
import com.github.kusl.meshnotes.weather.WeatherQueue
import java.io.File
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/** Sends log lines to logcat as `MeshNotes.<tag>`. */
private object LogcatSink : LogSink {
    override fun write(level: LogLevel, tag: String, message: String, error: Throwable?) {
        val text = if (error == null) message else message + '\n' + Log.getStackTraceString(error)
        Log.println(level.priority, "MeshNotes.$tag", text)
    }
}

/** The app's singletons. Plain constructor wiring, no DI framework. */
class AppContainer(
    private val app: Application,
    val recentLogs: RecentLogs,
    keyProtector: KeyProtector = AndroidKeystoreKeyProtector(),
) {
    private val log = Logger("App")

    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> log.e(e) { "Uncaught error in a background task" } },
    )
    val settings = SettingsRepository(app, scope)
    val store = NoteStore(app)
    val ingest = RecordIngest(store)
    val identity = IdentityManager(File(app.filesDir, "identity"), keyProtector)
    val ids = Uuid7Generator(RandomBits(SecureRandom()::nextLong), System::currentTimeMillis)
    val capturer = SnapshotCapturer(app)
    val weatherClient = WeatherClient()
    val feedback = Feedback(SoundEngine(app, scope), Haptics(app)) { settings.state.value }
    val imageTranscoder = AndroidImageTranscoder()
    val blobs = BlobStore(store, File(app.filesDir, "preview-blobs"), imageTranscoder::isDecodable)
    val sharing = Sharing(app, ingest, scope, store, blobs) { settings.state.value }
    val shareInbox = ShareInbox()

    // Only this phone's own notes ever cause a request to a linked site; received previews never do.
    private val previewFetcher = LinkPreviewFetcher(SystemDns, PublicAddressPolicy, UrlConnectionTransport(PublicAddressPolicy), imageTranscoder)

    // Explicit types: these two refer to each other, which inference can't resolve.
    val linkPreviews: LinkPreviewService = LinkPreviewService(
        store = store,
        blobs = blobs,
        fetcher = { url -> runInterruptible(Dispatchers.IO) { previewFetcher.fetch(url) } },
        identity = { identity.require() },
        ids = ids,
        // Read when called, after previewQueue below exists.
        onQueued = { previewQueue.trigger() },
    )

    val previewQueue: LinkPreviewQueue = LinkPreviewQueue(
        store = store,
        service = linkPreviews,
        me = { (identity.state.value as? IdentityState.Ready)?.publicKey },
        enabled = { settings.state.value.linkPreviews },
        online = capturer::isOnline,
        scope = scope,
    )

    val weatherQueue = WeatherQueue(
        store = store,
        client = weatherClient,
        identity = { identity.require() },
        ids = ids,
        enabled = { settings.state.value.weatherLookup },
        online = capturer::isOnline,
        scope = scope,
    )

    val poster = NotePoster(identity, ids, capturer, weatherClient, store, { settings.state.value }, weatherQueue::trigger)

    val mesh = MeshController(
        context = app,
        store = store,
        ingest = ingest,
        blobs = blobs,
        settings = settings.state,
        fingerprint = { (identity.state.value as? IdentityState.Ready)?.publicKey?.fingerprint ?: "0000" },
        scope = scope,
    )

    private val bridgeLedger = BridgeLedger(store)
    private val bridgeFinder = BridgeFinder(bridgeLedger, guarded = HttpsBridgeTransport(PublicAddressPolicy), direct = HttpsBridgeTransport(policy = null))
    private val bridgeSync = BridgeSync(
        store = store,
        ledger = bridgeLedger,
        ingest = ingest,
        blobs = blobs,
        syncImages = { settings.state.value.syncPreviewImages },
        me = { (identity.state.value as? IdentityState.Ready)?.publicKey },
        freeBytes = { app.filesDir.usableSpace },
    )

    val bridge = BridgeController(
        ledger = bridgeLedger,
        settings = settings.state,
        changes = store.changes,
        open = bridgeFinder::open,
        sync = { server -> bridgeSync.run(server.client, server.info) },
        isOnline = capturer::isOnline,
        scheduleJob = { BridgeJobService.schedule(app) },
        scope = scope,
    )

    private val _visible = MutableStateFlow(false)

    /** Whether the app is on screen. */
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    fun setVisible(isVisible: Boolean) {
        _visible.value = isVisible
        mesh.setVisible(isVisible)
        bridge.setVisible(isVisible)
        if (isVisible) {
            weatherQueue.trigger()
            previewQueue.trigger()
        }
    }

    fun setRelayRunning(running: Boolean) {
        mesh.setServiceRunning(running)
        bridge.setRelaying(running)
    }

    init {
        scope.launch {
            store.start()
            identity.load()
        }
        weatherQueue.start()
        previewQueue.start()
        mesh.start()
        bridge.start()
        watchNetwork()

        // The relay service runs while sharing and the relay are on; it may only be started while the app is visible.
        scope.launch {
            combine(settings.state, visible) { s, v -> Pair(s.sharingEnabled && s.sharingConsent && s.foregroundRelay, v) }
                .distinctUntilChanged()
                .collect { (relay, isVisible) ->
                    if (!relay) RelayService.stop(app) else if (isVisible) RelayService.start(app)
                }
        }
        scope.launch {
            mesh.events.collect { event ->
                if (!visible.value) return@collect
                when (event) {
                    is MeshEvent.PeerDiscovered -> feedback.peerDiscovered()
                    is MeshEvent.Synced -> feedback.synced()
                    is MeshEvent.Failed -> feedback.error()
                }
            }
        }
        scope.launch { bridge.synced.collect { if (visible.value) feedback.synced() } }
    }

    /** Late weather lookups, queued link previews and the bridge wait for the network; this nudges them when it comes back. */
    private fun watchNetwork() {
        try {
            app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        log.d { "Network available" }
                        weatherQueue.trigger()
                        previewQueue.trigger()
                        bridge.networkReturned()
                    }
                },
            )
        } catch (e: RuntimeException) {
            log.w(e) { "Can't watch the network; late weather is checked every 15 minutes instead" }
        }
    }
}

class MeshNotesApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        val recent = RecentLogs(capacity = 2_000)
        Logs.minLevel = if (BuildConfig.DEBUG) LogLevel.DEBUG else LogLevel.INFO
        Logs.install(LogcatSink)
        Logs.install(recent)
        val log = Logger("App")
        log.i { "Mesh Notes ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) starting as ${BuildConfig.APPLICATION_ID}" }

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            log.e(error) { "Crash on ${thread.name}" }
            previous?.uncaughtException(thread, error)
        }

        if (BuildConfig.DEBUG) {
            // Logs disk and network access on the main thread, so a jank regression shows up in logcat.
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build())
        }
        container = AppContainer(this, recent)
    }
}
