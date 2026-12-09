package com.github.kusl.meshnotes.identity

import com.github.kusl.meshnotes.core.AuthorKey
import com.github.kusl.meshnotes.core.Ed25519Identity
import com.github.kusl.meshnotes.core.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface IdentityState {
    data object Loading : IdentityState
    data class Ready(val publicKey: AuthorKey) : IdentityState
    /** The key file exists but can't be unwrapped. Notes can't be written until the user restores or replaces it. */
    data class Failed(val message: String) : IdentityState
}

class IdentityException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The author's Ed25519 identity: created on first launch, stored wrapped by [protector] in
 * `files/identity/identity.key`, and never replaced silently. If the stored key can't be read,
 * the state is [IdentityState.Failed] and writing notes is refused until the user restores a
 * backup or explicitly starts a new identity.
 */
class IdentityManager(dir: File, private val protector: KeyProtector) {
    private val log = Logger("Identity")
    private val file = File(dir, "identity.key")
    private val mutex = Mutex()
    private val _state = MutableStateFlow<IdentityState>(IdentityState.Loading)

    @Volatile
    private var identity: Ed25519Identity? = null

    val state: StateFlow<IdentityState> = _state.asStateFlow()

    /** Loads the identity, or creates one if there has never been one. */
    suspend fun load() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                _state.value = try {
                    val loaded = if (file.exists()) read() else create()
                    identity = loaded
                    IdentityState.Ready(loaded.publicKey)
                } catch (e: Exception) {
                    log.e(e) { "The identity key couldn't be loaded" }
                    IdentityState.Failed(e.message ?: "The identity key couldn't be loaded")
                }
            }
        }
    }

    /** The identity to sign with, or an exception explaining why there is none. */
    suspend fun require(): Ed25519Identity {
        identity?.let { return it }
        val settled = _state.first { it !is IdentityState.Loading }
        identity?.let { return it }
        throw IdentityException((settled as? IdentityState.Failed)?.message ?: "There is no identity key")
    }

    /** Replaces the identity with a restored one. */
    suspend fun replace(restored: Ed25519Identity) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                write(restored)
                identity = restored
                _state.value = IdentityState.Ready(restored.publicKey)
                log.i { "Identity replaced by ${restored.publicKey.fingerprint}" }
            }
        }
    }

    /** Starts over with a brand new identity; only offered when the old one can't be read. */
    suspend fun startNew() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                if (file.exists()) {
                    val kept = File(file.parentFile, "identity.unreadable.${System.currentTimeMillis()}")
                    if (file.renameTo(kept)) log.w { "Kept the unreadable key file as ${kept.name}" }
                }
                val fresh = create()
                identity = fresh
                _state.value = IdentityState.Ready(fresh.publicKey)
            }
        }
    }

    private fun read(): Ed25519Identity {
        val bytes = file.readBytes()
        if (bytes.size < MAGIC.size || !bytes.copyOf(MAGIC.size).contentEquals(MAGIC)) throw IdentityException("The identity file is damaged")
        val seed = protector.unwrap(bytes.copyOfRange(MAGIC.size, bytes.size))
        return try {
            Ed25519Identity.fromSeed(seed).also { log.i { "Loaded identity ${it.publicKey.fingerprint}" } }
        } finally {
            seed.fill(0)
        }
    }

    private fun create(): Ed25519Identity {
        val fresh = Ed25519Identity.generate()
        write(fresh)
        log.i { "Created identity ${fresh.publicKey.fingerprint}" }
        return fresh
    }

    /** Written to a temporary file, synced, then renamed over the old one. */
    private fun write(id: Ed25519Identity) {
        file.parentFile?.mkdirs()
        val seed = id.exportSeed()
        val wrapped = try {
            protector.wrap(seed)
        } finally {
            seed.fill(0)
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(tmp).use {
            it.write(MAGIC + wrapped)
            it.fd.sync()
        }
        if (!tmp.renameTo(file)) throw IOException("Couldn't save the identity key")
    }

    private companion object {
        val MAGIC = "MNK1".encodeToByteArray()
    }
}
