package com.github.kusl.meshnotes.data

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import com.github.kusl.meshnotes.core.Logger
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Every property has a default, so files written by older versions keep loading. Sound, haptics
 * and the Open-Meteo lookup are on until turned off; sharing nearby and the internet bridge each
 * stay off until the user accepts a warning about what is relayed.
 */
@Serializable
data class Settings(
    val sound: Boolean = true,
    val haptics: Boolean = true,
    val reduceMotion: Boolean = false,
    val weatherLookup: Boolean = true,
    val sharingEnabled: Boolean = false,
    /** The first-time warning about GPS, times and sensors being relayed to strangers was accepted. */
    val sharingConsent: Boolean = false,
    /** Keep the mesh running in a foreground service while the app is in the background. */
    val foregroundRelay: Boolean = false,
    /** Set after a key backup is exported; until then the feed shows a reminder. */
    val keyBackedUp: Boolean = false,
    val askedForPermissions: Boolean = false,
    /** This phone fetches previews for links in its own notes. Previews already here show either way. */
    val linkPreviews: Boolean = true,
    /** Download preview thumbnails from peers and keep them from imported bundles. */
    val syncPreviewImages: Boolean = true,
    val bridgeEnabled: Boolean = false,
    val bridgeConsent: Boolean = false,
    val bridgeCustomUrl: String = "",
) {
    val bridgeOn: Boolean get() = bridgeEnabled && bridgeConsent
}

/** Lenient on read so files from older and newer versions of the app keep loading. */
internal val StoreJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = false
}

private object SettingsSerializer : Serializer<Settings> {
    override val defaultValue = Settings()

    override suspend fun readFrom(input: InputStream): Settings = try {
        StoreJson.decodeFromString(Settings.serializer(), input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable settings", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("Unreadable settings", e)
    }

    override suspend fun writeTo(t: Settings, output: OutputStream) {
        output.write(StoreJson.encodeToString(Settings.serializer(), t).encodeToByteArray())
    }
}

/** Settings in `files/datastore/settings.json`, written atomically by DataStore. */
class SettingsRepository(context: Context, private val scope: CoroutineScope) {
    private val log = Logger("Settings")

    private val store: DataStore<Settings> = DataStoreFactory.create(
        serializer = SettingsSerializer,
        // A damaged file would otherwise make every read throw; start fresh instead.
        corruptionHandler = ReplaceFileCorruptionHandler {
            log.w(it) { "Settings file was damaged; using defaults" }
            Settings()
        },
        scope = CoroutineScope(scope.coroutineContext + Dispatchers.IO),
        produceFile = { context.dataStoreFile("settings.json") },
    )

    /** Starts with defaults for the moment before the file has been read. */
    val state: StateFlow<Settings> = store.data.stateIn(scope, SharingStarted.Eagerly, Settings())

    suspend fun current(): Settings = store.data.first()

    fun edit(transform: (Settings) -> Settings) {
        scope.launch {
            store.updateData { old -> transform(old).also { if (it != old) log.i { "Settings changed: $it" } } }
        }
    }
}
