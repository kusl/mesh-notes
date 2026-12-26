# Architecture

Mesh Notes is a single-module Android app in Kotlin and Jetpack Compose, with no DI framework,
no annotation processing and no Play Services. Everything that can be pure Kotlin is, so that the
format, the cryptography and the sync rules are tested exhaustively on the JVM.

## Packages

```
com.github.kusl.meshnotes
├── MeshNotesApp.kt        Application + AppContainer: plain constructor wiring, one SupervisorJob scope
├── MainActivity.kt        edge-to-edge Compose host; media volume keys; ACTION_SEND / ACTION_VIEW imports; other shared text → ShareInbox → composer
├── core/                  pure Kotlin, no Android imports (JVM-tested)
│   ├── Uuid7.kt           RFC 9562 UUIDv7 and the monotonic generator
│   ├── Cbor.kt            deterministic encoder and strict decoder
│   ├── Metadata.kt        CaptureStatus, location/sensor/battery/network/weather readings, NoteBody
│   ├── Records.kt         Note, WeatherAnnotation, LinkPreview, PreviewRemoval, unknown types; keys, envelopes, sign and verify
│   ├── Links.kt           URL detection in note text, TextSanitizer, PreviewContent, PreviewResolver (which card shows)
│   ├── HtmlMeta.kt        streaming <head> reader, Open Graph / Twitter / <title> scanner, HTML entities
│   ├── LinkFetch.kt       UrlPolicy, PublicAddressPolicy, DnsResolver, HttpTransport, LinkPreviewFetcher, ImageTranscoder
│   ├── Crypto.kt          Ed25519 via Tink, password key backup (PBKDF2 + AES-GCM)
│   ├── RecordBundle.kt    .meshnotes bundles, QR text and its size limit
│   ├── SyncProtocol.kt    manifests, batches, endpoints
│   ├── MiniHttp.kt        the small HTTP/1.1 reader and writer the mesh uses
│   ├── Bridge.kt          the bridge's JSON models, record ids, address rules, waits, GitHub's `homepage`
│   ├── BridgeClient.kt    one method per bridge endpoint over an injectable BridgeTransport; what each failure means
│   ├── OpenMeteo.kt       request URLs for a note's own hour, response parsing (with MiniJson)
│   ├── Encoding.kt        hex, base64url, SHA-256
│   └── Logging.kt         Logger, Logs, RecentLogs ring buffer
├── data/                  NoteStore (SQLite), RecordIngest (verify, then store), BlobStore (thumbnails), BridgeLedger (what the bridge has), Settings (DataStore)
├── preview/               LinkPreviewService, LinkPreviewQueue, PreviewDrafts (composer), AndroidImageTranscoder, UrlConnectionTransport
├── identity/              KeyProtector (Android Keystore AES-GCM), IdentityManager
├── capture/               SnapshotCapturer: location, one sample per sensor, battery, network
├── weather/               WeatherClient (HttpURLConnection), WeatherQueue (late annotations)
├── notes/                 NotePoster: snapshot, sign, store, queue
├── mesh/                  MeshServer, SyncClient, NsdDiscovery, MeshController, RelayService
├── bridge/                BridgeFinder (which server), BridgeSync (pull, push, thumbnails), BridgeController (when), HttpsBridgeTransport, BridgeJobService
├── share/                 Sharing (bundles, clipboard, FileProvider, SAF), ShareInbox (shared text for the composer), QR rendering
├── feedback/              synthesised sounds (SoundPool), haptics, Feedback
└── ui/                    AppRoot (bar/rail), feed, compose (new note), detail, mesh, settings, theme
```

Every screen has a `…Route` that wires it to the `AppContainer` and a `…Content` that takes plain
state and callbacks, which the Robolectric Compose tests drive directly.

## Writing a note

```
NewNote screen ──(while typing)──▶ SnapshotCapturer.location(20 s) ─▶ WeatherClient.capture(this hour)
       │                                                    (readiness chips show both)
       ▼ Sign and post
NotePoster.post(text, prefetch)
   1. IdentityManager.require()            ── fails ─▶ "not saved", error shown and logged
   2. id = Uuid7Generator.next()            (the creation time)
   3. in parallel, each with a short timeout so posting never stalls:
        location (prefetched fix if < 5 min old, else 2.5 s), sensors (1.5 s), battery, network
   4. weather: Off in Settings / needs location / prefetched for this hour / offline / fetch (2.5 s)
   5. Records.signNote()                    ── fails ─▶ "not saved"
   6. NoteStore.insert()
   7. weather OFFLINE / TIMEOUT / ERROR and location captured ─▶ weather_queue
```

`WeatherQueue` drains the queue on start-up, whenever the default network becomes available, after
a note is queued, and every 15 minutes. Each lookup asks for the note's own hour, then signs a
`WeatherAnnotation` and stores it. Failures back off (1 min, 5 min, 30 min, 2 h, 12 h) and give up
after 12 attempts.

## Identity, KeyProtector and backups

```
            ┌──────────────── Android Keystore ────────────────┐
            │  AES-256-GCM key "meshnotes-identity-wrap"        │  never leaves the Keystore
            └──────────────────────┬────────────────────────────┘
                                   │ wrap / unwrap
files/identity/identity.key = "MNK1" ‖ ivLen ‖ iv ‖ AES-GCM(Ed25519 seed)
```

- `KeyProtector` is an interface; the app uses `AndroidKeystoreKeyProtector`, tests use a software
  one (Robolectric has no Keystore).
- Unwrapping never creates a Keystore key. If the wrapping key is gone, the state becomes
  `IdentityState.Failed`, writing is refused, and the user chooses: restore a backup or start a new
  identity (the old file is kept aside, renamed, not deleted).
- `android:allowBackup="false"`, because a Keystore-wrapped blob restored onto another phone can
  never be unwrapped. The supported way to move an identity is the password backup:
  PBKDF2-HMAC-SHA256 (600,000 iterations) → AES-256-GCM over the 32-byte seed, with the public key
  as additional data, as `meshnotes-key:v1:` text (see wire-format.md §6). Settings copies it,
  shares it or saves it through the system file picker, and marks the reminder done.
- The key file is written to a temporary file, synced, then renamed over the old one.

## Database: `notes.db`

Built-in `SQLiteOpenHelper`, write-ahead logging, one writer thread
(`Dispatchers.IO.limitedParallelism(1)`), reads on the IO pool. No Room, so nothing needs kapt or
KSP. Records are append-only; the signed payload is the source of truth and the other columns are
projections for querying. Author keys are 32-byte BLOBs; UUIDs are two signed 64-bit halves.

```sql
notes (author BLOB, uuid_hi, uuid_lo, created_at_ms, text, payload BLOB, signature BLOB,
       received_at_ms, origin, captured_count, location_status, weather_status,
       PRIMARY KEY (author, uuid_hi, uuid_lo))
  INDEX notes_feed      (created_at_ms DESC, uuid_hi DESC, uuid_lo DESC, author DESC)
  INDEX notes_by_author (author, created_at_ms DESC, uuid_hi DESC, uuid_lo DESC)

note_sensors (author, uuid_hi, uuid_lo, sensor, status, value_count, vals BLOB,   -- packed float64s
              PRIMARY KEY (author, uuid_hi, uuid_lo, sensor))

weather_annotations (author, uuid_hi, uuid_lo, target_author, target_hi, target_lo,
                     observed_at_ms, fetched_at_ms, payload, signature, received_at_ms, origin,
                     PRIMARY KEY (author, uuid_hi, uuid_lo))
  INDEX annotations_by_target (target_author, target_hi, target_lo)

weather_queue (author, uuid_hi, uuid_lo, latitude, longitude, created_at_ms,
               attempts, next_attempt_at_ms, last_error, PRIMARY KEY (author, uuid_hi, uuid_lo))

author_aliases (author BLOB PRIMARY KEY, nickname)       -- local nicknames, never shared

-- Added by version 2 (onUpgrade creates these IF NOT EXISTS and touches nothing else)
link_previews (author, uuid_hi, uuid_lo, target_author, target_hi, target_lo, url, fetched_at_ms,
               image_sha256 /* null: no picture */, payload, signature, received_at_ms, origin,
               PRIMARY KEY (author, uuid_hi, uuid_lo))
  INDEX previews_by_target (target_author, target_hi, target_lo)
preview_removals (author, uuid_hi, uuid_lo, target_author, target_hi, target_lo, url,
                  payload, signature, received_at_ms, origin, PRIMARY KEY (author, uuid_hi, uuid_lo))
link_preview_queue (author, uuid_hi, uuid_lo, url, attempts, next_attempt_at_ms, last_error,
                    PRIMARY KEY (author, uuid_hi, uuid_lo, url))
image_blobs (sha256 TEXT PRIMARY KEY, byte_size, last_accessed_at_ms, cached)
unknown_records (type_code, author, uuid_hi, uuid_lo, payload, signature, received_at_ms, origin,
                 PRIMARY KEY (type_code, author, uuid_hi, uuid_lo))

-- Added by version 3, the same way
bridge_channels (name TEXT PRIMARY KEY, epoch, cursor /* '' = from the start */, started_at_ms)
bridge_sent (type_code, author, uuid_hi, uuid_lo, PRIMARY KEY (...)) WITHOUT ROWID   -- the current epoch has it
bridge_sent_images (sha256 TEXT PRIMARY KEY) WITHOUT ROWID
bridge_state (name TEXT PRIMARY KEY, value)        -- address, found, etag, looked_at_ms, last_sync_ms
```

Every column is `NOT NULL` except `link_previews.image_sha256`: missing readings are explicit
statuses, not nulls.

- **Feed order** is the note's UUIDv7 time, newest first, with UUID then author as tie-breakers, so a
  note relayed a week late still lands where it was written. Paging is keyset paging on exactly that
  key (an expanded `<` comparison rather than a row value, for older SQLite builds), so every page
  is an index range scan.
- **Author filter**: `author IN (X'…', …)`; *Mine* is the current public key.
- **Search**: `text LIKE ? ESCAPE '\'` with `%`, `_` and `\` escaped, so they match literally.
- **Duplicates**: `INSERT OR IGNORE` on the primary key; a record seen twice is counted, not stored twice.
- An annotation may arrive before its note; it is stored anyway and shows up when the note does.
  So may a link preview or a removal; which card shows is worked out when the note is read
  (`PreviewResolver`), so arrival order never matters.

## Links and link previews

- **Links** are found when text is shown (`LinkText`, `linkify` → `LinkAnnotation.Url`), never
  stored: notes already in `notes.db` get tappable links with no migration. Trailing punctuation is
  left out unless a bracket balances.
- **Composer**: `PreviewDrafts` watches the text (500 ms debounce) and, when *Link previews* is on
  and the phone is online, fetches each new `https://` link into memory. The author can dismiss a
  card; that URL is then neither fetched nor signed. On *Sign and post* the note is signed and saved
  first; then `LinkPreviewService.afterPost` signs the previews already fetched and puts the rest in
  `link_preview_queue`. Posting never waits on the network.
- **Queue**: `LinkPreviewQueue` works like the weather queue (wakes on network, on queueing, every
  15 minutes; backs off per link; gives up on permanent failures). It only ever fetches for this
  phone's own notes. The detail screen's *Fetch link previews* queues links on older notes.
- **Fetching** (`LinkPreviewFetcher`): `https` only, standard port, no credentials; every hop of at
  most 5 redirects is checked, and every address the host resolves to must be public
  (`PublicAddressPolicy`) before connecting. `UrlConnectionTransport` (`HttpsURLConnection`, no
  automatic redirects, no proxy, no gzip) also checks the address of the socket it actually
  connected. HTML is read only to `</head>` (512 KiB at most); images at most 5 MiB, bounds-decoded
  first, refused above 8,192 px a side or 40 MP, then subsampled, scaled to ~400 px and re-encoded
  as WebP (`WEBP_LOSSY` from API 30, `WEBP` before) at falling quality until ≤ 30 KB. The original
  is never stored.
- **Thumbnails** (`BlobStore`): `files/preview-blobs/<sha256>.webp`, tracked in `image_blobs`;
  bytes are checked against the hash and for decodability before storing and before serving. Past
  50 MiB the least recently used are deleted down to 40 MiB and marked uncached; their preview
  records stay, and sync doesn't fetch evicted ones back.

Settings live in Jetpack DataStore as JSON (`files/datastore/settings.json`), decoded leniently with
a `ReplaceFileCorruptionHandler`, so a damaged file means defaults, not a crash.

## The mesh and the foreground relay

```
MeshController
  wants to run = sharing on ∧ warning accepted ∧ (app visible ∨ relay service running)
  blocked      = wants to run ∧ Android 17+ ∧ ACCESS_LOCAL_NETWORK not granted
  running:
    MeshServer.start()            ServerSocket on a free port, ≤ 8 connections, 20 s timeouts
    NsdDiscovery.start(name, port) register _meshnotes._tcp, discover, resolve, multicast lock
    on peer found ──▶ SyncClient.sync(peer)
    every 30 s     ──▶ sync with every peer
    2 s after this phone stores something new ──▶ sync with every peer
```

`RecordIngest` is the only way records from outside reach the store: it verifies every signature
first, drops and logs anything invalid, and reports added, duplicates and rejected.

**Foreground relay lifecycle.** The `connectedDevice` foreground service holds no logic of its own:
it tells `MeshController` and `BridgeController` it is running, which keeps the mesh up (and the internet
bridge syncing, if that is on) while the app is hidden, and shows an ongoing notification with live peer
and record counts and a **Stop** button.

1. `AppContainer` watches (sharing ∧ consent ∧ foreground relay) and whether the app is visible.
2. When all three settings are on **and** the app is visible, it starts the service. (Android refuses
   to start foreground services from the background, so it never tries then.)
3. If `startForeground` is refused (a background-start exception, or a security exception for the
   service type), the service logs a warning and stops; sharing continues whenever the app is open.
4. **Stop** in the notification turns the setting off and stops the service; turning sharing or the
   relay off anywhere stops it too.
5. If notifications aren't allowed, the service still runs; its notification just isn't shown.

## The internet bridge

The server's own [client guide](https://github.com/kusl/myblazorplayground/blob/main/src/MyBlazorPlayground.Web/wwwroot/bridge/client.md)
is the contract; this is how the app follows it. The bridge is generic: it stores opaque bytes under
their SHA-256 in channels, and does not speak `/meshnotes/v1`.

```
BridgeController   runs = switch on ∧ notice accepted
  wakes: turned on · app opens · network returns · 3 s after new records · every 5 min on screen,
         15 min with the relay · a tap · BridgeJobService
  BridgeFinder.open     your address, else the last that worked, else GitHub's `homepage`;
                        GET /bridge/v1 must answer as a bridge
  BridgeSync.run        pull: page ─▶ check ids ─▶ RecordIngest ─▶ marks and cursor in one transaction, until no more
                        push: records without a mark, mine first, then the oldest, ≤ 200 and ≤ 2 MiB at a time
                        thumbnails: fetch the wanted ones by hash, offer the cached ones; a failure here is only logged
```

- **One sync at a time.** One coroutine owns the loop. Switching the bridge off or choosing another
  server cancels it.
- **Nothing is lost when the app is killed.** A page's records are stored before its cursor is saved, so
  the worst case is reading a page twice. Marks are saved batch by batch.
- **A mark needs proof.** A pulled record marks the local one as sent only when the bytes stored here
  are exactly the bytes the server has. Otherwise anyone could upload a forged copy of a note and keep
  the real one from ever being sent.
- **State belongs to the epoch, not the address.** The default server's address changes often. A new
  epoch clears the marks and reads the channel from the start, which shows what the server lacks.
- **Bad data is passed over.** A record that isn't intact, doesn't parse or doesn't verify is skipped and
  the cursor moves on. A cursor that doesn't move is an error, not a loop.
- **Sizes adapt.** A page over 8 MiB is asked for again in smaller pieces; a push the server calls too
  large is halved; a single record nobody takes is marked and left to the local mesh.
- **Waits.** 1, 5, 30, then 120 minutes, plus up to a fifth. A longer `Retry-After` wins, and after one
  not even a tap goes early. `Retry-After` up to 5 seconds is waited out inside the sync. The network
  returning ends any other wait. No sound or vibration for failures.
- **Two kinds of address.** A discovered one goes through `UrlPolicy`, `PublicAddressPolicy` and
  `GuardedSslSocketFactory`, like link previews, so GitHub's field can't point the phone into a private
  network. A chosen one may be private and use any port. Both are `https` only, and a bridge's redirects
  are never followed (GitHub's are, so renaming the repository breaks nothing).
- **GitHub.** Requests are conditional (`If-None-Match`), without a token and without
  `X-GitHub-Api-Version`: a pinned version answers `410 Gone` once GitHub retires it, and installed apps
  live longer than that.
- **Leaving the app.** If records are still unsent, `BridgeJobService` asks `JobScheduler` for one run
  with a network; the system repeats it with growing gaps until everything is out.
- **Local network permission.** The bridge doesn't pass through `MeshController` and doesn't need
  `ACCESS_LOCAL_NETWORK`.

## Sound and haptics

`Synth` renders each effect to 16-bit PCM in code at first launch (cached as WAV files in
`cacheDir`); `SoundEngine` plays them through a `SoundPool` with `USAGE_GAME` /
`CONTENT_TYPE_SONIFICATION`, so they follow the media volume, mute and headphones, and the activity
sets `volumeControlStream = STREAM_MUSIC`. Haptics use composed primitives on Android 12+ when the
motor supports them, predefined effects on 10+, and timed pulses before that.

## Storage hygiene

Database, identity key, DataStore and sound cache are in `filesDir` / `cacheDir`. Shared files are
written to `cacheDir/shared/` (cleared before each share) and handed out through the FileProvider at
`${applicationId}.files`. The only writes to shared storage are files the user picks a place for in
the system file picker.

## Logging

`Logger("Tag")` with lambda messages (`log.d { … }`), so nothing is formatted below the threshold.
Sinks: logcat (`MeshNotes.<tag>`) and `RecentLogs`, an in-memory ring of 2,000 lines that Settings
copies and exports, and shows the end of. Debug builds log from DEBUG up, release builds from INFO up.
