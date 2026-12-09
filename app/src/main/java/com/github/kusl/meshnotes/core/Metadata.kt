package com.github.kusl.meshnotes.core

/**
 * Why a metadata group holds a value or not, so a missing reading is never ambiguous.
 * [code] is what goes on the wire and must never change for an existing status.
 */
enum class CaptureStatus(val code: Int, val label: String) {
    CAPTURED(0, "Captured"),
    NOT_ASKED(1, "Not asked"),
    PERMISSION_DENIED(2, "Permission denied"),
    SERVICES_DISABLED(3, "Turned off on the device"),
    UNAVAILABLE(4, "Not on this device"),
    DISABLED_IN_SETTINGS(5, "Off in Settings"),
    OFFLINE(6, "Offline"),
    TIMEOUT(7, "Timed out"),
    ERROR(8, "Error"),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }

        /** No status reads as [NOT_ASKED]; a code from a newer app version reads as [ERROR]. */
        fun fromCode(code: Long?): CaptureStatus = if (code == null) NOT_ASKED else byCode[code.coerceIn(-1, 255).toInt()] ?: ERROR
    }
}

/** Common to every metadata group: a status, and values only when [status] is [CaptureStatus.CAPTURED]. */
interface Reading {
    val status: CaptureStatus
    val captured: Boolean get() = status == CaptureStatus.CAPTURED
}

private fun requireFinite(vararg values: Double?) {
    for (v in values) require(v == null || v.isFinite()) { "Readings must be finite numbers" }
}

data class LocationReading(
    override val status: CaptureStatus,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracyM: Double? = null,
    val altitudeM: Double? = null,
    val speedMps: Double? = null,
    val bearingDeg: Double? = null,
    val fixTimeMs: Long? = null,
    val provider: String? = null,
) : Reading {
    init {
        requireFinite(latitude, longitude, accuracyM, altitudeM, speedMps, bearingDeg)
        if (captured) {
            require(latitude != null && latitude in -90.0..90.0) { "Latitude out of range" }
            require(longitude != null && longitude in -180.0..180.0) { "Longitude out of range" }
        } else {
            require(latitude == null && longitude == null) { "Only a captured location has coordinates" }
        }
    }

    fun toCbor(): CborMap = cborMap {
        uint(0, status.code.toLong())
        if (captured) {
            double(1, latitude)
            double(2, longitude)
            double(3, accuracyM)
            double(4, altitudeM)
            double(5, speedMps)
            double(6, bearingDeg)
            uint(7, fixTimeMs?.takeIf { it >= 0 })
            text(8, provider)
        }
    }

    companion object {
        fun missing(status: CaptureStatus) = LocationReading(status)

        fun fromCbor(map: CborMap?): LocationReading {
            map ?: return missing(CaptureStatus.NOT_ASKED)
            val status = CaptureStatus.fromCode(map.uint(0))
            if (status != CaptureStatus.CAPTURED) return missing(status)
            return LocationReading(
                status,
                latitude = map.double(1) ?: throw CborException("Location without latitude"),
                longitude = map.double(2) ?: throw CborException("Location without longitude"),
                accuracyM = map.double(3),
                altitudeM = map.double(4),
                speedMps = map.double(5),
                bearingDeg = map.double(6),
                fixTimeMs = map.uint(7),
                provider = map.text(8),
            )
        }
    }
}

/** Sensors a note can carry. [code] is the wire value; never reuse one. */
enum class SensorKind(val code: Int, val label: String, val unit: String, val axes: List<String>) {
    ACCELEROMETER(1, "Accelerometer", "m/s²", listOf("x", "y", "z")),
    GYROSCOPE(2, "Gyroscope", "rad/s", listOf("x", "y", "z")),
    MAGNETOMETER(3, "Magnetometer", "µT", listOf("x", "y", "z")),
    LIGHT(4, "Ambient light", "lx", listOf("")),
    ROTATION_VECTOR(5, "Rotation vector", "", listOf("x", "y", "z", "w")),
    ORIENTATION(6, "Orientation", "°", listOf("azimuth", "pitch", "roll")),
    PRESSURE(7, "Barometer", "hPa", listOf("")),
    STEP_COUNTER(8, "Step counter", "steps", listOf("")),
    AMBIENT_TEMPERATURE(9, "Ambient temperature", "°C", listOf("")),
    RELATIVE_HUMIDITY(10, "Relative humidity", "%", listOf("")),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): SensorKind? = byCode[code]
    }
}

/** One sensor's single sample. [code] is kept raw so sensors from newer versions still relay and display. */
data class SensorReading(
    val code: Int,
    override val status: CaptureStatus,
    val values: List<Double> = emptyList(),
    /** Android's accuracy, 0 (unreliable) to 3 (high), when reported. */
    val accuracy: Int? = null,
) : Reading {
    init {
        require(code >= 0)
        require(values.all { it.isFinite() }) { "Readings must be finite numbers" }
        require(captured || values.isEmpty()) { "Only a captured sensor has values" }
    }

    val kind: SensorKind? get() = SensorKind.fromCode(code)

    fun toCbor(): CborMap = cborMap {
        uint(0, code.toLong())
        uint(1, status.code.toLong())
        if (captured) {
            put(2, CborArray(values.map { CborDouble(it) }))
            uint(3, accuracy?.toLong()?.takeIf { it >= 0 })
        }
    }

    companion object {
        fun of(kind: SensorKind, status: CaptureStatus) = SensorReading(kind.code, status)

        fun fromCbor(map: CborMap): SensorReading {
            val status = CaptureStatus.fromCode(map.uint(1))
            val code = map.requireUint(0).toInt()
            if (status != CaptureStatus.CAPTURED) return SensorReading(code, status)
            val values = (map.array(2) ?: emptyList()).map { (it as? CborDouble)?.value ?: throw CborException("Sensor values are float64") }
            return SensorReading(code, status, values, map.uint(3)?.toInt())
        }
    }
}

data class BatteryReading(
    override val status: CaptureStatus,
    val percent: Int? = null,
    val charging: Boolean? = null,
) : Reading {
    init {
        require(captured || (percent == null && charging == null))
        require(percent == null || percent in 0..100)
    }

    fun toCbor(): CborMap = cborMap {
        uint(0, status.code.toLong())
        if (captured) {
            uint(1, percent?.toLong())
            bool(2, charging)
        }
    }

    companion object {
        fun fromCbor(map: CborMap?): BatteryReading {
            map ?: return BatteryReading(CaptureStatus.NOT_ASKED)
            val status = CaptureStatus.fromCode(map.uint(0))
            if (status != CaptureStatus.CAPTURED) return BatteryReading(status)
            return BatteryReading(status, map.uint(1)?.toInt()?.coerceIn(0, 100), map.bool(2))
        }
    }
}

enum class NetworkKind(val code: Int, val label: String) {
    OFFLINE(0, "Offline"),
    WIFI(1, "Wi-Fi"),
    CELLULAR(2, "Cellular"),
    ETHERNET(3, "Ethernet"),
    OTHER(4, "Other"),
    ;

    companion object {
        fun fromCode(code: Long?): NetworkKind = entries.firstOrNull { it.code.toLong() == code } ?: OTHER
    }
}

data class NetworkReading(override val status: CaptureStatus, val kind: NetworkKind? = null) : Reading {
    init {
        require(captured == (kind != null)) { "A captured network reading has a kind, and only then" }
    }

    fun toCbor(): CborMap = cborMap {
        uint(0, status.code.toLong())
        if (captured) uint(1, kind?.code?.toLong())
    }

    companion object {
        fun fromCbor(map: CborMap?): NetworkReading {
            map ?: return NetworkReading(CaptureStatus.NOT_ASKED)
            val status = CaptureStatus.fromCode(map.uint(0))
            if (status != CaptureStatus.CAPTURED) return NetworkReading(status)
            return NetworkReading(status, NetworkKind.fromCode(map.uint(1)))
        }
    }
}

/**
 * Hourly weather from Open-Meteo. [observedAtMs] is the start of the matched hour; [fetchedAtMs]
 * is when the lookup happened (later than the note for a late annotation).
 */
data class WeatherReading(
    override val status: CaptureStatus,
    val observedAtMs: Long? = null,
    val fetchedAtMs: Long? = null,
    val temperatureC: Double? = null,
    val apparentTemperatureC: Double? = null,
    val relativeHumidityPct: Double? = null,
    val pressureHpa: Double? = null,
    val precipitationMm: Double? = null,
    val cloudCoverPct: Double? = null,
    val windSpeedKmh: Double? = null,
    val windDirectionDeg: Double? = null,
    val weatherCode: Int? = null,
    val source: String? = null,
) : Reading {
    init {
        requireFinite(temperatureC, apparentTemperatureC, relativeHumidityPct, pressureHpa, precipitationMm, cloudCoverPct, windSpeedKmh, windDirectionDeg)
        if (captured) {
            require(observedAtMs != null && fetchedAtMs != null) { "Captured weather has observed and fetched times" }
        } else {
            require(observedAtMs == null && temperatureC == null && weatherCode == null) { "Only captured weather has values" }
        }
    }

    fun toCbor(): CborMap = cborMap {
        uint(0, status.code.toLong())
        if (captured) {
            uint(1, observedAtMs)
            uint(2, fetchedAtMs)
            double(3, temperatureC)
            double(4, apparentTemperatureC)
            double(5, relativeHumidityPct)
            double(6, pressureHpa)
            double(7, precipitationMm)
            double(8, cloudCoverPct)
            double(9, windSpeedKmh)
            double(10, windDirectionDeg)
            uint(11, weatherCode?.toLong()?.takeIf { it >= 0 })
            text(12, source)
        }
    }

    companion object {
        fun missing(status: CaptureStatus) = WeatherReading(status)

        fun fromCbor(map: CborMap?): WeatherReading {
            map ?: return missing(CaptureStatus.NOT_ASKED)
            val status = CaptureStatus.fromCode(map.uint(0))
            if (status != CaptureStatus.CAPTURED) return missing(status)
            return WeatherReading(
                status,
                observedAtMs = map.uint(1) ?: throw CborException("Weather without observedAtMs"),
                fetchedAtMs = map.uint(2) ?: throw CborException("Weather without fetchedAtMs"),
                temperatureC = map.double(3),
                apparentTemperatureC = map.double(4),
                relativeHumidityPct = map.double(5),
                pressureHpa = map.double(6),
                precipitationMm = map.double(7),
                cloudCoverPct = map.double(8),
                windSpeedKmh = map.double(9),
                windDirectionDeg = map.double(10),
                weatherCode = map.uint(11)?.toInt(),
                source = map.text(12),
            )
        }
    }
}

/** Everything a note says besides who wrote it and when: the text and one snapshot of context. */
data class NoteBody(
    val text: String,
    val location: LocationReading,
    val sensors: List<SensorReading>,
    val battery: BatteryReading,
    val network: NetworkReading,
    val weather: WeatherReading,
) {
    /** Captured groups and sensors, for the feed's "N captured" chip. */
    val capturedCount: Int
        get() = sensors.count { it.captured } + listOf(location, battery, network, weather).count { it.captured }
}
