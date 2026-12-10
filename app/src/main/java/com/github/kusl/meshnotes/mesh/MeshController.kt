package com.github.kusl.meshnotes.mesh

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.data.BlobStore
import com.github.kusl.meshnotes.data.IngestResult
import com.github.kusl.meshnotes.data.NoteStore
import com.github.kusl.meshnotes.data.RecordIngest
import com.github.kusl.meshnotes.data.Settings
import java.net.InetAddress
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class PeerState(
    val name: String,
    val address: String,
    val port: Int,
    val lastSeenMs: Long,
    val lastSyncMs: Long? = null,
    val received: Int = 0,
    val sent: Int = 0,
    val syncing: Boolean = false,
    val lastError: String? = null,
)

data class MeshState(
    val running: Boolean = false,
    val port: Int? = null,
    val nodeName: String = "",
    val peers: List<PeerState> = emptyList(),
    val received: Int = 0,
    val sent: Int = 0,
    val rejected: Int = 0,
    val syncs: Int = 0,
    /** Why sharing is on but not running, such as a missing permission. */
    val blockedReason: String? = null,
    val lastError: String? = null,
)

sealed interface MeshEvent {
    data class PeerDiscovered(val name: String) : MeshEvent
    data class Synced(val received: Int, val sent: Int) : MeshEvent
    data class Failed(val message: String) : MeshEvent
}

/**
 * Runs the mesh while it should run: sharing switched on, the warning accepted, the local
 * network permission granted (Android 17+), and either the app on screen or the foreground
 * relay service up. Then it serves, advertises, discovers and syncs with every peer it finds,
 * again every [RESYNC_MS] and shortly after this phone writes something.
 */
class MeshController(
    private val context: Context,
    private val store: NoteStore,
    ingest: RecordIngest,
    blobs: BlobStore,
    private val settings: StateFlow<Settings>,
    private val fingerprint: () -> String,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = Logger("Mesh")
    private val visible = MutableStateFlow(false)
    private val serviceRunning = MutableStateFlow(false)
    private val permissionTick = MutableStateFlow(0)
    private val _state = MutableStateFlow(MeshState())
    private val _events = MutableSharedFlow<MeshEvent>(extraBufferCapacity = 16)
    private val peers = HashMap<String, DiscoveredPeer>()
    private val syncLock = Mutex()
    private val suffix = Integer.toHexString(SecureRandom().nextInt(0x10000)).padStart(4, '0')
    private val client = SyncClient(store, ingest, blobs) { settings.value }
    private val server = MeshServer(store, ingest, blobs, { settings.value }, { _state.value.nodeName }, scope) { peer, result -> received(peer, result) }
    private val nsd = NsdDiscovery(context, ::found, ::lost) { message -> fail(message) }
    private var session: Job? = null

    val state: StateFlow<MeshState> = _state.asStateFlow()
    val events: SharedFlow<MeshEvent> = _events.asSharedFlow()

    fun setVisible(isVisible: Boolean) {
        visible.value = isVisible
        if (isVisible) permissionTick.value++ // A permission may have been granted in system settings.
    }

    fun setServiceRunning(running: Boolean) {
        serviceRunning.value = running
    }

    /** Call after a permission request comes back. */
    fun permissionsChanged() {
        permissionTick.value++
    }

    fun hasLocalNetworkPermission(): Boolean =
        Build.VERSION.SDK_INT < 37 ||
            ContextCompat.checkSelfPermission(context, LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED

    @OptIn(FlowPreview::class)
    fun start() {
        scope.launch {
            combine(settings, visible, serviceRunning, permissionTick) { s, v, service, _ ->
                val wanted = s.sharingEnabled && s.sharingConsent && (v || service)
                when {
                    !wanted -> Want.Off
                    !hasLocalNetworkPermission() -> Want.Blocked("Allow \"Nearby devices / local network\" access to share")
                    else -> Want.On
                }
            }.distinctUntilChanged().collect { want ->
                when (want) {
                    Want.On -> startSession()
                    Want.Off -> stopSession(null)
                    is Want.Blocked -> stopSession(want.reason)
                }
            }
        }
        // Shortly after this phone stores something new, offer it to everyone.
        scope.launch {
            store.changes.drop(1).debounce(PUSH_DEBOUNCE_MS).collect { if (_state.value.running) syncAll("new records") }
        }
    }

    /** Sync now with every known peer (the Mesh screen's refresh). */
    fun syncNow() {
        if (_state.value.running) scope.launch { syncAll("manual") }
    }

    private sealed interface Want {
        data object On : Want
        data object Off : Want
        data class Blocked(val reason: String) : Want
    }

    private fun startSession() {
        if (session?.isActive == true) return
        val name = "MeshNotes-${fingerprint().replace("-", "").take(8)}-$suffix"
        session = scope.launch {
            try {
                val port = server.start()
                _state.update { it.copy(running = true, port = port, nodeName = name, blockedReason = null, lastError = null) }
                nsd.start(name, port)
                log.i { "Mesh on as $name, port $port" }
                while (true) {
                    delay(RESYNC_MS)
                    syncAll("periodic")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.e(e) { "The mesh couldn't start" }
                fail("The mesh couldn't start: ${e.message}")
                server.stop()
                nsd.stop()
                _state.update { it.copy(running = false, port = null) }
            }
        }
    }

    private fun stopSession(reason: String?) {
        val wasRunning = session?.isActive == true
        session?.cancel()
        session = null
        nsd.stop()
        server.stop()
        synchronized(peers) { peers.clear() }
        _state.update { it.copy(running = false, port = null, peers = emptyList(), blockedReason = reason) }
        if (wasRunning) log.i { "Mesh off${reason?.let { ": $it" } ?: ""}" }
    }

    private fun found(peer: DiscoveredPeer) {
        val isNew = synchronized(peers) { peers.put(peer.name, peer) == null }
        _state.update { s ->
            val others = s.peers.filter { it.name != peer.name }
            val previous = s.peers.firstOrNull { it.name == peer.name }
            val updated = (previous ?: PeerState(peer.name, display(peer.address), peer.port, clock()))
                .copy(address = display(peer.address), port = peer.port, lastSeenMs = clock())
            s.copy(peers = (others + updated).sortedBy { it.name })
        }
        if (isNew) {
            log.i { "Peer ${peer.name} at ${peer.address.hostAddress}:${peer.port}" }
            _events.tryEmit(MeshEvent.PeerDiscovered(peer.name))
        }
        scope.launch { syncOne(peer) }
    }

    private fun lost(name: String) {
        synchronized(peers) { peers.remove(name) }
        _state.update { s -> s.copy(peers = s.peers.filter { it.name != name }) }
    }

    private suspend fun syncAll(why: String) {
        val all = synchronized(peers) { peers.values.toList() }
        if (all.isEmpty()) return
        log.d { "Syncing with ${all.size} peers ($why)" }
        for (peer in all) syncOne(peer)
    }

    private suspend fun syncOne(peer: DiscoveredPeer) {
        syncLock.withLock {
            setPeer(peer.name) { it.copy(syncing = true) }
            try {
                val result = client.sync(peer.address, peer.port)
                val got = result.received.added
                setPeer(peer.name) {
                    it.copy(syncing = false, lastSyncMs = clock(), received = it.received + got, sent = it.sent + result.sent, lastError = null)
                }
                _state.update { it.copy(received = it.received + got, sent = it.sent + result.sent, rejected = it.rejected + result.received.rejected, syncs = it.syncs + 1) }
                if (got > 0 || result.sent > 0) _events.tryEmit(MeshEvent.Synced(got, result.sent))
            } catch (e: CancellationException) {
                setPeer(peer.name) { it.copy(syncing = false) }
                throw e
            } catch (e: Exception) {
                log.w(e) { "Sync with ${peer.name} failed" }
                setPeer(peer.name) { it.copy(syncing = false, lastError = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    private fun received(peer: String, result: IngestResult) {
        _state.update { it.copy(received = it.received + result.added, rejected = it.rejected + result.rejected) }
        if (result.added > 0) {
            log.i { "$peer pushed ${result.added} new records" }
            _events.tryEmit(MeshEvent.Synced(result.added, 0))
        }
    }

    private fun setPeer(name: String, change: (PeerState) -> PeerState) {
        _state.update { s -> s.copy(peers = s.peers.map { if (it.name == name) change(it) else it }) }
    }

    private fun fail(message: String) {
        _state.update { it.copy(lastError = message) }
        _events.tryEmit(MeshEvent.Failed(message))
    }

    companion object {
        /** Android 17's runtime permission for local network access (NEARBY_DEVICES group). */
        const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
        const val RESYNC_MS = 30_000L
        const val PUSH_DEBOUNCE_MS = 2_000L

        /** An address for display, without the scope suffix of IPv6 link-local addresses. */
        fun display(address: InetAddress): String = address.hostAddress?.substringBefore('%') ?: "?"
    }
}
