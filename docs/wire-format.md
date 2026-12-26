# Mesh Notes wire format, version 1

Everything another client needs to read, verify, write and relay Mesh Notes records, and to sync
with a phone over the local network or through the internet bridge. The reference implementation is `app/src/main/java/.../core/`
(pure Kotlin); the examples below are checked by its unit tests.

## 1. Deterministic CBOR

All signed bytes are [CBOR (RFC 8949)](https://www.rfc-editor.org/rfc/rfc8949) in the *core
deterministic encoding* of §4.2.1, restricted further so there is exactly one encoding of any record:

| Rule | Detail |
|---|---|
| Integers | Shortest possible head (`0x17` for 23, `0x1818` for 24, …). Unsigned and negative integers only within 64-bit signed range. |
| Lengths | Definite only. No indefinite-length strings, arrays or maps. |
| Maps | Keys are **unsigned integers**, strictly **ascending**, no duplicates. (For unsigned keys in shortest form, ascending numeric order is also bytewise order.) |
| Floats | **Always IEEE 754 binary64**: major type 7, additional info 27, 8 bytes, big-endian (`0xfb …`). Never half or single precision, even for `1.0`. NaN and infinities are not allowed. |
| Absent values | **Left out of the map.** CBOR `null` (`0xf6`) and `undefined` (`0xf7`) are never written, and a decoder refuses them. |
| Other | Text is valid UTF-8. Booleans are `0xf4`/`0xf5`. No tags, no other simple values. No bytes after the top-level item. |

A decoder that receives anything else must treat the record as invalid. Unknown *keys* in a map are
allowed (newer versions may add fields); they are covered by the signature and relayed unchanged.

## 2. Records

There are four record types so far. All are immutable: there is no edit and no delete. A
`PreviewRemoval` is the only tombstone, and it only hides a link preview card; the note itself can
never be edited or removed.

| `recordType` | Name | Identified by |
|---|---|---|
| 1 | `Note` | (`authorPublicKey`, `uuid`) |
| 2 | `WeatherAnnotation` | (`annotationAuthorPublicKey`, `annotationUuid`), pointing at (`targetAuthorPublicKey`, `targetNoteUuid`) |
| 3 | `LinkPreview` | (`authorPublicKey`, `uuid`), pointing at (`targetAuthorPublicKey`, `targetNoteUuid`); author must equal target author |
| 4 | `PreviewRemoval` | (`authorPublicKey`, `uuid`), pointing at (`targetAuthorPublicKey`, `targetNoteUuid`, `url`); author must equal target author |

Sync manifests identify every record as (`recordType`, `authorPublicKey`, `uuid`).

**Types from the future.** A record whose `recordType` (a positive integer) this version doesn't
know is still checked (canonical CBOR envelope and payload of at most 64 KiB, the shared fields 0–4,
`keyType` `"ED25519"`, and the signature over the exact payload received), then stored as is and
relayed byte for byte. A phone keeps at most 5,000 such records or 16 MiB of them. Every payload
also tolerates map keys it doesn't know.

### UUIDs

Every `uuid` is an [RFC 9562 UUID version 7](https://www.rfc-editor.org/rfc/rfc9562#name-uuid-version-7)
carried as 16 bytes, big-endian: 48 bits of Unix time in milliseconds, version `0111`, 12 bits
`rand_a`, variant `10`, 62 bits `rand_b`. A note's creation time **is** its UUID's timestamp; there is
no separate time field. Generators must be monotonic (RFC 9562 §6.2, method 1): within a millisecond,
or if the clock steps back, `rand_a` counts up from the previous value instead of going backwards.

### Fields shared by both payloads

| Key | Field | CBOR type | Value |
|---:|---|---|---|
| 0 | `schemaVersion` | uint | `1` |
| 1 | `recordType` | uint | `1` or `2`; must match the envelope |
| 2 | `keyType` | text | `"ED25519"` |
| 3 | `authorPublicKey` | bytes(32) | Ed25519 public key of the signer |
| 4 | `uuid` | bytes(16) | UUIDv7 of this record |

### `Note` payload

| Key | Field | CBOR type |
|---:|---|---|
| 0–4 | shared fields | |
| 5 | `text` | text (at most 10,000 characters when written) |
| 6 | `location` | map, *location group* |
| 7 | `sensors` | array of *sensor readings*, sorted by sensor code |
| 8 | `battery` | map, *battery group* |
| 9 | `network` | map, *network group* |
| 10 | `weather` | map, *weather group* (weather at writing time) |

Every group is always present, and every group and sensor reading starts with a **status** (key 0,
or key 1 for sensors). Values follow only when the status is `CAPTURED`.

#### Capture status codes

| Code | Status | Meaning |
|---:|---|---|
| 0 | `CAPTURED` | The values are present |
| 1 | `NOT_ASKED` | Not attempted (for example, weather without a location) |
| 2 | `PERMISSION_DENIED` | The user didn't grant the permission |
| 3 | `SERVICES_DISABLED` | Switched off on the device, such as system Location |
| 4 | `UNAVAILABLE` | The hardware isn't there |
| 5 | `DISABLED_IN_SETTINGS` | Turned off in the app, such as the Open-Meteo lookup |
| 6 | `OFFLINE` | No network |
| 7 | `TIMEOUT` | No answer in time |
| 8 | `ERROR` | Something failed |

A reader that meets a code it doesn't know treats it as `ERROR`; a missing status reads as `NOT_ASKED`.

#### Location group

| Key | Field | Type |
|---:|---|---|
| 0 | status | uint |
| 1 | latitude (degrees) | float64, required when captured |
| 2 | longitude (degrees) | float64, required when captured |
| 3 | accuracy (m) | float64 |
| 4 | altitude (m) | float64 |
| 5 | speed (m/s) | float64 |
| 6 | bearing (degrees) | float64 |
| 7 | fix time (Unix ms) | uint |
| 8 | provider | text (`"fused"`, `"gps"`, `"network"`) |

Example, captured with only an accuracy: `a4 00 00 01 fb404a428f9f44d445 02 fb402acf562174c4ce 03 fb4012000000000000`
(`{0: 0, 1: 52.520008, 2: 13.404954, 3: 4.5}`).

#### Sensor reading

| Key | Field | Type |
|---:|---|---|
| 0 | sensor code | uint |
| 1 | status | uint |
| 2 | values | array of float64, when captured |
| 3 | Android accuracy, 0–3 | uint, when captured |

| Code | Sensor | Values |
|---:|---|---|
| 1 | Accelerometer | x, y, z (m/s²) |
| 2 | Gyroscope | x, y, z (rad/s) |
| 3 | Magnetometer | x, y, z (µT) |
| 4 | Ambient light | lx |
| 5 | Rotation vector | x, y, z, w |
| 6 | Orientation (derived from the rotation vector) | azimuth, pitch, roll (degrees) |
| 7 | Barometer | hPa |
| 8 | Step counter | steps since boot |
| 9 | Ambient temperature | °C |
| 10 | Relative humidity | % |

Writers include every sensor they know, each with its status. Readers keep and display readings
with codes they don't know.

#### Battery group

`{0: status, 1: percent (uint 0–100), 2: charging (bool)}`

#### Network group

`{0: status, 1: kind}` with kind `0` offline, `1` Wi-Fi, `2` cellular, `3` Ethernet, `4` other.
"Offline" is a captured reading (status 0, kind 0), not a status.

#### Weather group

| Key | Field | Type |
|---:|---|---|
| 0 | status | uint |
| 1 | `observedAtMs`: start of the matched hour (Unix ms) | uint, required when captured |
| 2 | `fetchedAtMs`: when the lookup happened (Unix ms) | uint, required when captured |
| 3 | temperature (°C, 2 m) | float64 |
| 4 | apparent temperature (°C) | float64 |
| 5 | relative humidity (%) | float64 |
| 6 | pressure at mean sea level (hPa) | float64 |
| 7 | precipitation (mm) | float64 |
| 8 | cloud cover (%) | float64 |
| 9 | wind speed (km/h, 10 m) | float64 |
| 10 | wind direction (degrees) | float64 |
| 11 | WMO weather code | uint |
| 12 | source | text: `"open-meteo-forecast"` or `"open-meteo-archive"` |

### `WeatherAnnotation` payload

| Key | Field | CBOR type |
|---:|---|---|
| 0–4 | shared fields (`recordType` 2; `authorPublicKey` and `uuid` are the annotation's own) | |
| 5 | `targetAuthorPublicKey` | bytes(32) |
| 6 | `targetNoteUuid` | bytes(16) |
| 7 | `weather` | weather group, status must be `CAPTURED` |

The weather is for the target note's **creation hour** (from its UUID), never for the time of the
lookup. Anyone may annotate any note; readers show who did. The Mesh Notes app only annotates its own
author's notes, and prefers the note author's own annotation when it has several.

### `LinkPreview` payload

A snapshot of what an `https://` link in the note pointed at, fetched by the note's author's phone
and never refreshed. Receivers never contact the linked site.

| Key | Field | CBOR type |
|---:|---|---|
| 0–4 | shared fields (`recordType` 3) | |
| 5 | `targetAuthorPublicKey` | bytes(32), must equal field 3 |
| 6 | `targetNoteUuid` | bytes(16) |
| 7 | `url` | text, `https://`, at most 2,048 characters, exactly as it appears in the note |
| 8 | `resolvedUrl` | text, `https://`, at most 2,048 characters; omitted when equal to `url` |
| 9 | `fetchedAtMs` | uint |
| 10 | `title` | text, at most 200 characters (optional) |
| 11 | `description` | text, at most 400 characters (optional) |
| 12 | `siteName` | text, at most 80 characters (optional) |
| 13 | `imageSha256` | bytes(32): SHA-256 of the WebP thumbnail (optional) |
| 14 | `imageBytes` | uint, at most 262,144 (optional) |
| 15 | `imageWidth` | uint, 1–4,096 (optional) |
| 16 | `imageHeight` | uint, 1–4,096 (optional) |

Fields 13–16 are all present or all absent. Text is plain text (HTML entities decoded, control
characters and bidirectional overrides removed, whitespace collapsed) and bounded when signed;
readers check the bounds and clean it again. Titles come from Open Graph (`og:title`), then Twitter
cards (`twitter:title`), then `<title>`; descriptions likewise (`og:description`,
`twitter:description`, `<meta name="description">`). The domain a reader shows is always the host
of `resolvedUrl` (else `url`) without a leading `www.`, never the page's `og:url`.

### `PreviewRemoval` payload

| Key | Field | CBOR type |
|---:|---|---|
| 0–4 | shared fields (`recordType` 4) | |
| 5 | `targetAuthorPublicKey` | bytes(32), must equal field 3 |
| 6 | `targetNoteUuid` | bytes(16) |
| 7 | `url` | text, `https://`, at most 2,048 characters |

**Which card shows.** For each (`targetAuthor`, `targetNoteUuid`, `url`), consider only records by
the note's author. Ignore every `LinkPreview` whose UUID is not greater than the greatest
`PreviewRemoval` UUID for that URL; of the rest, show the one with the greatest UUIDv7 timestamp,
then the greatest `fetchedAtMs`, then the greatest UUID. Both kinds are kept and relayed forever, so
the answer is the same whatever order records arrive in, before or after their note.

### Thumbnails

A preview's picture is a WebP of about 400 px width (≤ 30 KB in practice, 256 KiB at most),
content-addressed by its SHA-256 and kept outside the record. Every receiver checks that the bytes
hash to `imageSha256` and decode as an image before storing or serving them. Phones may evict
thumbnails (least recently used, 50 MiB budget down to 40 MiB); the record stays.
## 3. Signatures

```
preimage  = "MeshNotes/v1/record" || 0x00 || payload
signature = Ed25519-Sign(author private key, preimage)      (RFC 8032, pure Ed25519, 64 bytes)
```

The 20-byte context prefix (`4d6573684e6f7465732f76312f7265636f726400`) means a Mesh Notes signature
can't be passed off as a signature over anything else. Verify with the `authorPublicKey` found
**inside** the payload, over the payload bytes exactly as received. Don't re-encode before verifying.

A record is valid when: the payload is canonical CBOR as in §1; it is a map with the shared fields;
`recordType` matches the envelope; `keyType` is `"ED25519"`; the signature is 64 bytes and verifies;
and for `LinkPreview` and `PreviewRemoval`, the author is the target note's author (checked even
before the note itself has arrived). Invalid records are dropped (and logged), never stored or relayed.

### Envelope

Records travel as `{0: recordType (uint), 1: payload (bytes), 2: signature (bytes(64))}`.

### Example

Author: the RFC 8032 test 1 key (public `d75a9801…511a`, fingerprint `21FE-31DF-A154-A261`).
UUID `0189abcd-ef01-7abc-9234-56789abcdef0`. Text `"hi"`, nothing captured. The 89-byte payload:

```
ab                                   map, 11 pairs
   00 01                             0 schemaVersion: 1
   01 01                             1 recordType: 1 (Note)
   02 67 45443235353139              2 keyType: "ED25519"
   03 5820 d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a
   04 50 0189abcdef017abc923456789abcdef0
   05 62 6869                        5 text: "hi"
   06 a1 00 02                       6 location: {0: PERMISSION_DENIED}
   07 80                             7 sensors: []
   08 a1 00 04                       8 battery: {0: UNAVAILABLE}
   09 a1 00 06                       9 network: {0: OFFLINE}
   0a a1 00 01                      10 weather: {0: NOT_ASKED}
```

SHA-256 of the payload: `d64a2861633bff06c7fc676f0eb810428d4281ddb5ab54c9be0323d51445754a`

Signature (with RFC 8032 test 1's private key):
`67b46d42eda72505e8ec6fff671ac4e70c70edfe72f6fc31cece85e572bf8301b688b743572d9ffd0e1ed11889ad66a5c42c9e82236deac22a659f316a7efa07`

## 4. Bundles: `.meshnotes` files and QR text

```
bundle = CBOR {0: "meshnotes-bundle", 1: 1, 2: [envelope, ...], 3: [[sha256 bytes(32), webp bytes], ...]}
text   = "meshnotes:v1:" + base64url(bundle)          (RFC 4648 §5, no padding)
```

Key 3 (thumbnails) is optional and only written to files; readers that don't know it ignore it.
Pairs whose bytes don't hash to their name are dropped on import, and thumbnails are only kept when
*Sync preview images* is on. QR codes never carry key 3: a note's QR code holds the note with its
annotations, previews and removals if that fits, else the note with its annotations, else the note.

Files have the extension `.meshnotes` (MIME `application/vnd.meshnotes+cbor`; shared as
`application/octet-stream`). The text form is what QR codes hold; readers accept either Base64
alphabet, padding and whitespace, and a case-insensitive prefix. A QR code (version 40, error
correction L) holds at most 2,953 bytes, so the app shows a code only when the text fits and points to
the file otherwise. Importing adds every valid record not already held; it never removes anything.

## 5. Local mesh sync

Phones advertise and discover each other with DNS-SD/mDNS as service type `_meshnotes._tcp`, with an
instance name like `MeshNotes-21FE31DF-a3c9`. Each runs an HTTP/1.1 server on the advertised port.
Requests and responses use `Content-Type: application/cbor`, `Content-Length` bodies (no chunking),
one request per connection (`Connection: close`). Bodies are at most 32 MiB.

| Request | Body | Response body |
|---|---|---|
| `GET /meshnotes/v1/hello` | – | `{0: protocol version (1), 1: instance name, 2: record count, 3: [capability, ...]}` |
| `GET /meshnotes/v1/manifest` | – | `[[recordType, authorPublicKey, uuid], ...]`: every record held |
| `POST /meshnotes/v1/records/get` | `[[recordType, authorPublicKey, uuid], ...]`, at most 2,000 | `[envelope, ...]`: those held, in the order asked |
| `POST /meshnotes/v1/records/put` | `[envelope, ...]` | `{0: added, 1: already held, 2: rejected}` |
| `POST /meshnotes/v1/blobs/has` | `[sha256, ...]`, at most 512 | `[sha256, ...]`: those held |
| `POST /meshnotes/v1/blobs/get` | `[sha256, ...]`, at most 16 | `[[sha256, webp], ...]`: those held |
| `POST /meshnotes/v1/blobs/put` | `[[sha256, webp], ...]`, at most 16 | `{0: stored, 1: already held, 2: rejected}` |

Hello key 3 is optional; version 1 readers that only read keys 0–2 are unaffected, and the protocol
version stays 1. Capabilities so far: `"blobs-v1"` (serves the blob endpoints) and `"records-any"`
(stores and relays record types it doesn't know). A peer without `"records-any"` is only sent types
1 and 2. Blob endpoints are only called on peers that advertise `"blobs-v1"`, and only while *Sync
preview images* is on. A server refuses a pushed thumbnail when that setting is off, when no stored
preview points at it, or when it doesn't hash to its name or decode.

Errors use ordinary status codes (400, 404, 413, 431, 501, 503) with a short plain-text body.

One sync, as the app does it: `hello` (check protocol 1) → `manifest` → `get` what's missing, 200
at a time, verifying each record → `put` what the peer is missing, 200 at a time → thumbnails
(`has`, then `get` what the peer holds and our previews point at, then `put` what it lacks). Records
go in type order, oldest first, so notes go before what points at them. Records of unknown types
are carried like any other.

Example manifest entry for the note above:
`81 83 01 5820 d75a…511a 50 0189abcdef017abc923456789abcdef0`.

The transport isn't encrypted or authenticated: anything on the LAN can read and offer records.
That's by design (everything is meant to be public); integrity comes from the signatures, and a
receiver never trusts a record it hasn't verified.

## 6. Key backup text

```
"meshnotes-key:v1:" + base64url(CBOR {0: 1, 1: "PBKDF2-HMAC-SHA256/AES-256-GCM", 2: iterations,
                                       3: salt (16), 4: IV (12), 5: public key (32), 6: ciphertext})
key        = PBKDF2-HMAC-SHA256(password, salt, iterations, 32 bytes)     (600,000 iterations by default)
ciphertext = AES-256-GCM(key, IV, plaintext = Ed25519 seed (32 bytes), AAD = public key)   (32 + 16 bytes)
```

On import the seed's derived public key must equal field 5.

## 7. Internet bridge

Phones that never share a network exchange records through an *opaque record bridge*: a public HTTPS
relay that stores bytes and is not specific to Mesh Notes. Its endpoints, limits and sync rules are in the
server's own guide, `/bridge/client.md` on any bridge
([source](https://github.com/kusl/myblazorplayground/blob/main/src/MyBlazorPlayground.Web/wwwroot/bridge/client.md)).
This section only says what Mesh Notes puts there.

| Channel | One record is | At most |
|---|---|---|
| `mesh-notes/records` | the canonical CBOR of one envelope (§3), of any record type | 128 KiB |
| `mesh-notes/previews` | the bytes of one WebP thumbnail | 256 KiB |

A record's bridge id is the SHA-256 of those bytes in lowercase hex. An envelope has exactly one canonical
encoding, so every phone computes the same id for it. A thumbnail's id is the `imageSha256` its preview
already carries, so it is fetched directly:
`GET /bridge/v1/mesh-notes/previews/records/{imageSha256}`.

A reader checks the id, parses the envelope, and verifies it as in §3. An envelope with extra keys is
accepted for what it signs and passed on in canonical form. Every valid record held may be offered,
including other authors' and unknown types.

Example: the envelope of the note in §3 is 162 bytes, `a3 00 01 01 5859 ab00…0001 02 5840 67b4…fa07`, with id
`8f6ff732e861f12cdbccdfa526faf5f6a84fbe13b6303b70a77e062663958123`.
