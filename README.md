# Mesh Notes

Notes that remember where, when and in what conditions they were written, and travel from phone
to phone, nearby without any server and, if you turn it on, anywhere over the internet. Each note is
signed with your own Ed25519 key, can never be edited or deleted, and is passed on, byte for byte, by
every phone that meets it.

- Application ID: `com.github.kusl.meshnotes` (debug builds: `com.github.kusl.meshnotes.debug`, "Mesh Notes Debug")
- Android 8.0 (API 26) and newer; targets Android 17 (API 37)
- No Google Play Services, no Firebase, no ML Kit, no accounts, and no server unless you turn on the internet bridge
- One signed APK on GitHub Releases on every push to `main`, for [Obtainium](https://github.com/ImranR98/Obtainium)
- License: [GNU AGPL v3 or later](LICENSE) (`AGPL-3.0-or-later`)

## Read this first: Mesh Notes is not private

Mesh Notes is built to share. Every note carries:

- your **GPS location** (latitude, longitude, accuracy, altitude, speed, bearing, provider),
- the **exact time** it was written (inside its ID),
- one reading from each **sensor** the phone has (accelerometer, gyroscope, magnetometer, light,
  rotation vector and orientation, barometer, step counter, temperature, humidity),
- **battery** level and charging state, and the **network** type,
- the **weather** for that hour and place, from Open-Meteo,
- your **public key**, which is your identity.

With sharing on, your notes, and every note your phone has received, are offered openly to any
phone nearby running Mesh Notes, and through those phones to others. Strangers can keep them, pass
them on and publish them on the internet. A note can never be edited or deleted, here or anywhere it
has reached. The app asks you to accept this before sharing starts for the first time.

With the **internet bridge** on, your notes and the notes you received from others go to a public
server where anyone can read them. It is a separate switch with its own notice, and it is off until
you accept that.

The app also logs generously (to logcat and to an in-memory buffer you can view in Settings),
because it is meant to be inspectable, not discreet.

## What it does

**Write.** Type a note and press *Sign and post*. While you type, the composer already looks for a
location fix and the weather for this hour, and shows a readiness chip for each kind of reading.
Posting takes one snapshot (sensors are sampled once, then switched off), signs the note and saves
it. A celebration, a chime and a tap of haptics confirm it.

**Best effort, with one exception.** A note is saved even when a permission is denied, a sensor is
missing, Location is switched off or the phone is offline. Every reading records *why* it is
missing, as one of `CAPTURED`, `NOT_ASKED`, `PERMISSION_DENIED`, `SERVICES_DISABLED`,
`UNAVAILABLE`, `DISABLED_IN_SETTINGS`, `OFFLINE`, `TIMEOUT` or `ERROR`. The exception: if the
identity key can't be loaded or the signature can't be made, the note is **not** saved. There are
no unsigned notes.

**Late weather.** A note written offline (or whose lookup failed) is queued. When the phone is
online again, the app asks Open-Meteo for the weather of the note's **own creation hour** (the
forecast API for the last 92 days, the archive API before that), and stores it as a separate signed
*weather annotation* with both the matched hour (`observedAtMs`) and the lookup time
(`fetchedAtMs`). The note itself never changes.

**Share into Mesh Notes.** Share a link or some text from any app (a browser, a video app such
as Grayjay or NewPipe) and pick Mesh Notes: the New note screen opens with the text filled in,
under a title line when the app sends one, after anything you'd already typed. Nothing is posted
until you tap Post. Shared `.meshnotes` files and `meshnotes:v1:` text are imported instead.

**Links and previews.** Links in notes are tappable, old notes included. For `https://` links in
your own notes, the composer fetches a small preview (title, description, a little picture and the
site's real domain) while you type; tap × on any you don't want. Posting never waits for it: links
still loading, or typed offline, get their previews later. Previews are signed by you and travel
with the note; other phones show them without ever contacting the site. You can remove a preview
later (a signed removal spreads like any record) or fetch previews for an older note from its
detail screen. Turn **Link previews** or **Sync preview images** off in Settings.

**Feed.** Every note, newest first by the time it was *written* (from its UUIDv7), however late it
arrived. Search the text; filter to all authors, just you, or any set of authors. Each card shows
the verified-signature badge, a weather summary and how many readings were captured.

**Note detail.** The full text; the author's fingerprint and public key (and a nickname you can
give them, kept only on your phone); proof of the signature (the canonical CBOR payload's size and
SHA-256, and whether the Ed25519 signature verifies); every reading with its status; every late
weather annotation; and *Share*, *Save file* and *QR code*.

**Mesh.** On the same Wi-Fi or phone hotspot, phones running Mesh Notes find each other with mDNS
(`_meshnotes._tcp`, through Android's own `NsdManager`) and sync over a small HTTP/1.1 server built
into the app: they compare lists of record IDs and exchange what the other lacks. Every record is
verified on arrival; anything that doesn't verify is dropped and logged. Sharing runs while the
app is open. Turn on **Foreground relay** to keep it running in the background, with an ongoing
notification and a Stop button.

**Internet bridge.** Optional, off by default, and independent of sharing nearby. Turn on **Mesh →
Sync over the internet** and phones that never meet swap notes through a public server, whenever each
of them happens to be online. There is nothing to set up: the app finds the default server by itself.
See [Internet bridge](#internet-bridge).

**Without a network.** A note (with its annotations) can be shown as a QR code. Any scanner app can
read it and share the text back to Mesh Notes. A note too long for one code (about 2.9 KB) gets a
warning and a pointer to the file route instead: every note, or all of them, can be shared or saved
as a `.meshnotes` file, and opened or shared into Mesh Notes on another phone. Importing only ever
adds records, after checking each signature.

**Sights, sounds and feel.** A colourful Material 3 theme in light and dark, subtle animations, and
sounds synthesised by the app itself (no audio files) for posting, finding a peer, syncing and
errors. Sounds follow the phone's media volume, mute and headphones; the app never touches ringer
or Do Not Disturb settings. Settings has switches for Sound, Haptics and Reduce motion.

## Internet bridge

The bridge is a mailbox for phones that are never on the same Wi-Fi. A phone leaves its signed records
on a server and collects what others left. The server is the generic, open source bridge of
[my blazor playground](https://github.com/kusl/myblazorplayground); it stores bytes and knows nothing
about notes. Phones trust it with nothing: every signature is checked on arrival, as over Wi-Fi.

**Everything else works the same without it.** Writing, weather, previews, sharing nearby, QR codes and
files never wait for the bridge. When the server or the network is away, the Mesh screen says so in one
quiet line and the app tries again later: after 1 minute, 5 minutes, 30 minutes, then every 2 hours, or
sooner when you tap *Sync now* or the network comes back.

**When it syncs.** When the app opens, when the network returns, a few seconds after you post, every 5
minutes while the app is on screen, and every 15 minutes while the foreground relay runs. Notes still
unsent when you leave the app are handed to Android's job scheduler, which sends them once there is a
network. With sharing nearby on too, a phone carries notes both ways between the Wi-Fi around it and
the bridge.

**Finding the server.** The default server has no fixed address, so its current one is kept in the
website field of its GitHub repository. The app reads
`https://api.github.com/repos/kusl/myblazorplayground` at most once a day, once more when the known
address stops answering (at most hourly), and when you tap *Find the server again*. It needs no GitHub
account or token. A new address is used only after it has answered as a bridge, and the old one is kept
until then.

**Your own server.** *Choose a server* takes any `https://` address that runs the same bridge. GitHub is
then never asked. The certificate must be one Android trusts. For an address inside your own network,
Android 17 also wants the *Nearby devices* permission, which *Share nearby* asks for.

**What it costs.** Checking for news is one small request. A new phone downloads the channel once, a
phone reads back once what it uploaded, and once a month the channel is read again from the start.
Thumbnails follow *Sync preview images* in Settings. Downloads stop while the phone has less than 64 MB
free.

**When something is wrong**, *Settings → Recent log* has every request, answer, retry and address change
under `Bridge`, `BridgeClient`, `BridgeFinder`, `BridgeSync` and `BridgeJob`.

## Your identity key

On first launch the app makes an Ed25519 key pair with [Tink](https://github.com/tink-crypto/tink-java)
(Android's own Ed25519 needs API 33; Mesh Notes runs from API 26). The public key is who you are.
The private key is wrapped with an AES-GCM key that lives in the Android Keystore and never leaves
it, and stored in the app's private files.

Android Auto Backup is **off** (`android:allowBackup="false"`): a Keystore-wrapped key restored to a
new phone could never be unwrapped. Instead, **Settings → Your identity → Back up key** exports the
key encrypted with a password you choose (PBKDF2-HMAC-SHA256, 600,000 iterations, then AES-256-GCM)
as one line of text starting `meshnotes-key:v1:`, which you can copy, share or save as a file. The
feed reminds you until you have made a backup. **Restore from backup** brings it back on any phone.

If the stored key ever can't be read, the app says so and refuses to write notes until you restore
a backup or explicitly start a new identity. It never replaces your identity silently.

## Permissions

| Permission | Why | If denied |
|---|---|---|
| `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` | The location in each note | Notes say `PERMISSION_DENIED`; weather says `NOT_ASKED` |
| `ACTIVITY_RECOGNITION` (Android 10+) | The step counter sensor | The step counter says `PERMISSION_DENIED` |
| `ACCESS_LOCAL_NETWORK` (Android 17+, Nearby devices group) | `NsdManager` discovery and LAN sockets for the mesh | Mesh sharing can't start; the internet bridge, QR codes and files still work |
| `INTERNET` | Open-Meteo weather lookups, link previews, the local mesh and the optional internet bridge | – |
| `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | Knowing whether the phone is online, and the network type in notes | – |
| `CHANGE_WIFI_MULTICAST_STATE` | Receiving mDNS announcements; also qualifies the relay service | – |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` | The optional foreground relay | – |
| `POST_NOTIFICATIONS` (Android 13+) | The relay's ongoing notification | The relay runs without a visible notification |
| `VIBRATE` | Haptics | – |

No permission uses `neverForLocation`: notes really do carry location.

On Android 17, Mesh Notes asks for local network access when you turn sharing on. Without it,
`NsdManager` and connections to other phones on the LAN are refused by the system.

## Weather

Weather comes from [Open-Meteo](https://open-meteo.com/) (no API key; data under CC BY 4.0). A lookup
sends the note's coordinates (to 4 decimal places) and date to `api.open-meteo.com` or
`archive-api.open-meteo.com`. Turn **Open-Meteo weather** off in Settings and notes record
`DISABLED_IN_SETTINGS` instead.

## Download

Releases: <https://github.com/kusl/mesh-notes/releases>. Each has one APK, `meshnotes-<version>.apk`,
for every device, and `SHA256SUMS.txt`.

### Obtainium

1. Add an app with the source URL `https://github.com/kusl/mesh-notes`.
2. Pin the signing certificate. Every release's notes show its SHA-256 fingerprint; compare it with
   what Obtainium or Android shows before the first install. Every later release must match.

Signing certificate SHA-256: `TODO: copy from the first release's notes` <!-- e.g. AB:CD:… -->

## Build

You need JDK 21 or newer (CI uses Temurin 25; the Gradle daemon asks for 25) and the Android SDK
with platform 37.1. Gradle and AGP download everything else.

```bash
./gradlew testDebugUnitTest   # core, crypto, CBOR, store, screens
./gradlew assembleDebug       # app/build/outputs/apk/debug/
./gradlew assembleRelease     # signed with the debug key unless KEYSTORE_FILE is set
```

The stack: Gradle 9.9.4, AGP 9.5.3 with its built-in Kotlin, Kotlin 2.5.0, Compose BOM 2026.12.00,
`compileSdk` 37.1, `targetSdk` 37, `minSdk` 26. No kapt, no KSP, no AGP opt-out flags. R8 shrinks
code and resources but does not obfuscate, so stack traces stay readable. Dependencies resolve
from Google's mirror of Maven Central first, because Central rate-limits shared CI IP ranges.

The repository uses SHA-256 object names (`git init --object-format=sha256`); GitHub and
`actions/checkout@v7` support that.

### Release signing

`.github/workflows/release.yml` signs every release with these repository secrets:

| Secret | Purpose |
|---|---|
| `KEYSTORE_BASE64` | The keystore, base64-encoded (`base64 -w 0 release.jks`) |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Alias of the key inside the keystore |
| `KEY_PASSWORD` | Password of that key |

To make a keystore:

```bash
keytool -genkeypair -v -keystore release.jks -alias meshnotes -keyalg RSA -keysize 4096 -validity 36500
base64 -w 0 release.jks   # paste into the KEYSTORE_BASE64 secret
```

Keep `release.jks` and its passwords safe and private (they are in `.gitignore`). Every future
release must be signed with the same key, or phones will refuse the update.

The workflow checks the secrets with `keytool` before building, so a wrong one fails early and
clearly. It always builds a full signed **release** APK, never a debug one. To sign locally, set
`KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` before `./gradlew assembleRelease`.

### Versions

The version code is the number of whole minutes since the Unix epoch at build time; the version
name is the UTC build time, such as `2026.12.09.1430`. Local builds are version 1, "dev".

## CI

- `release.yml`: on every push to `main` (and by hand), runs the unit tests, builds the signed release
  APK, writes `SHA256SUMS.txt`, reads the signing certificate with `apksigner`, and publishes a
  GitHub release.
- `pr-check.yml`: on pull requests, runs the tests and a release build signed with the debug key.
- Dependabot proposes Gradle and GitHub Actions updates weekly.

## More

- [docs/architecture.md](docs/architecture.md): how the code is organised, the key protection and
  backup design, the database schema and the relay's lifecycle.
- [docs/wire-format.md](docs/wire-format.md): the exact signed CBOR records, the signing preimage, the
  bundle format, the mesh HTTP endpoints and what goes over the internet bridge, for anyone writing a
  compatible client.

## Credits

Icons are [Material Symbols](https://fonts.google.com/icons) (Apache License 2.0). QR codes are made
with [ZXing](https://github.com/zxing/zxing) (Apache License 2.0); Ed25519 is from
[Tink](https://github.com/tink-crypto/tink-java) (Apache License 2.0). Weather data by
[Open-Meteo.com](https://open-meteo.com/) (CC BY 4.0). Sounds are synthesised by the app's own code.

## License

Mesh Notes is free software: you can redistribute it and/or modify it under the terms of the GNU
Affero General Public License as published by the Free Software Foundation, either version 3 of the
License, or (at your option) any later version. It is distributed WITHOUT ANY WARRANTY. See
[LICENSE](LICENSE).
