package com.github.kusl.meshnotes.mesh

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.github.kusl.meshnotes.core.Logger
import com.github.kusl.meshnotes.core.SyncProtocol
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/** A Mesh Notes phone found on the local network. */
data class DiscoveredPeer(val name: String, val address: InetAddress, val port: Int)

/**
 * Advertises this phone as `_meshnotes._tcp` with mDNS (NsdManager, no Play Services) and finds
 * the others. Holds a Wi-Fi multicast lock while running, which many phones need for mDNS.
 */
class NsdDiscovery(
    private val context: Context,
    private val onFound: (DiscoveredPeer) -> Unit,
    private val onLost: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val log = Logger("Nsd")
    private val nsd: NsdManager? = context.getSystemService(NsdManager::class.java)
    private var multicast: WifiManager.MulticastLock? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null

    @Volatile
    var registeredName: String? = null
        private set

    // NsdManager.resolveService handles one request at a time before Android 14.
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val resolving = AtomicBoolean(false)

    @Synchronized
    fun start(name: String, port: Int) {
        val manager = nsd ?: return onError("Network service discovery isn't available on this phone")
        if (registration != null) return
        multicast = context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createMulticastLock("meshnotes")?.apply {
                setReferenceCounted(false)
                runCatching { acquire() }.onFailure { log.w(it) { "No multicast lock" } }
            }
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = SyncProtocol.SERVICE_TYPE
            setPort(port)
        }
        val reg = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                registeredName = info.serviceName
                log.i { "Advertising as ${info.serviceName} on port $port" }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                log.w { "Advertising failed: $errorCode" }
                onError("Couldn't advertise on the local network (error $errorCode)")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                log.d { "No longer advertising" }
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                log.w { "Unregistering failed: $errorCode" }
            }
        }
        val disc = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                log.i { "Looking for peers" }
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceName == registeredName || info.serviceName == name) return
                log.d { "Found ${info.serviceName}" }
                resolve(info)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                log.d { "Lost ${info.serviceName}" }
                onLost(info.serviceName)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                log.d { "Stopped looking for peers" }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                log.w { "Discovery failed to start: $errorCode" }
                onError("Couldn't look for peers (error $errorCode)")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                log.w { "Discovery failed to stop: $errorCode" }
            }
        }
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg)
            registration = reg
            manager.discoverServices(SyncProtocol.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, disc)
            discovery = disc
        } catch (e: RuntimeException) {
            // SecurityException without the local network permission, IllegalArgumentException on misuse.
            log.e(e) { "Starting NSD failed" }
            onError("Local network discovery failed: ${e.message}")
            stop()
        }
    }

    @Synchronized
    fun stop() {
        val manager = nsd ?: return
        discovery?.let { runCatching { manager.stopServiceDiscovery(it) } }
        registration?.let { runCatching { manager.unregisterService(it) } }
        discovery = null
        registration = null
        registeredName = null
        resolveQueue.clear()
        runCatching { multicast?.release() }
        multicast = null
    }

    private fun resolve(info: NsdServiceInfo) {
        val manager = nsd ?: return
        if (Build.VERSION.SDK_INT >= 34) {
            resolveWithCallback(manager, info)
        } else {
            resolveQueue.add(info)
            resolveNext(manager)
        }
    }

    @RequiresApi(34)
    private fun resolveWithCallback(manager: NsdManager, info: NsdServiceInfo) {
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                log.w { "Resolving ${info.serviceName} failed: $errorCode" }
            }

            override fun onServiceUpdated(updated: NsdServiceInfo) {
                val address = updated.hostAddresses.firstOrNull { it is Inet4Address } ?: updated.hostAddresses.firstOrNull()
                if (address != null && updated.port > 0) {
                    onFound(DiscoveredPeer(updated.serviceName, address, updated.port))
                    runCatching { manager.unregisterServiceInfoCallback(this) }
                }
            }

            override fun onServiceLost() {
                onLost(info.serviceName)
            }

            override fun onServiceInfoCallbackUnregistered() {}
        }
        try {
            manager.registerServiceInfoCallback(info, ContextCompat.getMainExecutor(context), callback)
        } catch (e: RuntimeException) {
            log.w(e) { "Couldn't resolve ${info.serviceName}" }
        }
    }

    @Suppress("DEPRECATION") // resolveService is the only way before Android 14.
    private fun resolveNext(manager: NsdManager) {
        if (!resolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            resolving.set(false)
            return
        }
        manager.resolveService(
            next,
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    log.w { "Resolving ${info.serviceName} failed: $errorCode" }
                    resolving.set(false)
                    resolveNext(manager)
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    val address = info.host
                    if (address != null && info.port > 0) onFound(DiscoveredPeer(info.serviceName, address, info.port))
                    resolving.set(false)
                    resolveNext(manager)
                }
            },
        )
    }
}
