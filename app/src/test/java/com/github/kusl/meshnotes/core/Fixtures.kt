package com.github.kusl.meshnotes.core

/** Shared test data: two identities from the RFC 8032 Ed25519 test vectors, and note bodies. */
object Fixtures {
    val aliceSeed: ByteArray = Hex.decode("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    val bobSeed: ByteArray = Hex.decode("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb")
    val alice: Ed25519Identity = Ed25519Identity.fromSeed(aliceSeed)
    val bob: Ed25519Identity = Ed25519Identity.fromSeed(bobSeed)

    const val T0 = 1_765_000_000_000L

    fun id(second: Long, n: Int = 1): Uuid7 = Uuid7.of(T0 + second * 1000, n, n * 7_919L + second)

    /** A note where nothing could be captured, each group with a different reason. */
    fun bareBody(text: String = "hi") = NoteBody(
        text = text,
        location = LocationReading.missing(CaptureStatus.PERMISSION_DENIED),
        sensors = emptyList(),
        battery = BatteryReading(CaptureStatus.UNAVAILABLE),
        network = NetworkReading(CaptureStatus.OFFLINE),
        weather = WeatherReading.missing(CaptureStatus.NOT_ASKED),
    )

    fun weather(observedAtMs: Long = T0, fetchedAtMs: Long = T0 + 5_000) = WeatherReading(
        status = CaptureStatus.CAPTURED,
        observedAtMs = observedAtMs,
        fetchedAtMs = fetchedAtMs,
        temperatureC = 12.5,
        relativeHumidityPct = 81.0,
        pressureHpa = 1013.2,
        weatherCode = 3,
        source = OpenMeteo.SOURCE_FORECAST,
    )

    fun fullBody(text: String = "Sunrise over the harbour") = NoteBody(
        text = text,
        location = LocationReading(CaptureStatus.CAPTURED, latitude = 52.520008, longitude = 13.404954, accuracyM = 4.5, fixTimeMs = T0 - 1_000, provider = "fused"),
        sensors = listOf(
            SensorReading(SensorKind.LIGHT.code, CaptureStatus.CAPTURED, listOf(320.0), 3),
            SensorReading(SensorKind.ACCELEROMETER.code, CaptureStatus.CAPTURED, listOf(0.1, 9.81, -0.2), 3),
            SensorReading.of(SensorKind.AMBIENT_TEMPERATURE, CaptureStatus.UNAVAILABLE),
            SensorReading.of(SensorKind.STEP_COUNTER, CaptureStatus.PERMISSION_DENIED),
        ),
        battery = BatteryReading(CaptureStatus.CAPTURED, percent = 76, charging = false),
        network = NetworkReading(CaptureStatus.CAPTURED, NetworkKind.WIFI),
        weather = weather(),
    )

    fun note(author: Ed25519Identity = alice, second: Long = 1, body: NoteBody = fullBody()): VerifiedNote =
        Records.signNote(author, id(second), body)
}
