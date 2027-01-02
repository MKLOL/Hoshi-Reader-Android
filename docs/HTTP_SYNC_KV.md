# Hoshi Sync — existing-KV map protocol

**Status:** the book/map protocol is implemented by the Android and iOS clients. The reader
preferences extension below is implemented by Android; older clients ignore its keys. No
sync-specific backend endpoint or backend deployment is required; clients use the existing
generic `/v1/kv` API.

The fast path adds two logical opaque per-user maps to the original per-book KV layout:
`BookID -> static-content SHA256` and `BookID -> bookmark state`. The bookmark map is
physically split into one small shard per installation because generic KV PUT has no CAS;
each client only overwrites its own shard, then merges all shards by event timestamp. Book
payloads (.epub / mokuro folder) still use their existing binary keys.

The fix: the server stops knowing about books at all. It's a generic key/value blob
store. All schema is client-side.

## Goals

- **KV values round-trip unchanged.** Bookmarks, chat and other client records stay opaque.
  Book Sync additionally derives optional small cover thumbnails from recognized book archives.
  New client features need zero server changes.
- **Batched bookmark writes.** Every dirty EPUB/manga position is merged into one small
  per-install bookmark-shard PUT at most five seconds after local persistence.
- **Book payloads sync too.** Importing a book on phone A and reading it on phone B is
  one zip blob + a manifest entry; no per-file API.
- **Append-only where we can get away with it.** Chat entries are write-once at unique
  keys; merging is set-union with no logic.
- **Single user.** One bearer token, one namespace. Multi-user is out of scope for v2.

## Non-goals

- Real-time push / websockets. One cheap metadata poll every five seconds while the app is active
  is enough.
- Server-side conflict resolution. Last-write-wins per key, client decides.
- Server-side enforcement of hoshi schemas. The server only validates "is this a valid
  key, is the body within size limits, is the bearer token correct."

## API

The default base URL is `https://seiun.moe/api/book_sync`. Create or manage your account on the
[Book Sync website](https://seiun.moe/book-sync?tab=sync). Sign in under **Settings → Advanced →
Book Sync** with a username and password. An existing library token can go in the password field.
Devices that already have a token use `GET /v1/me` to fill in the username once. Sync continues
to use the same token even if the username lookup fails or the device is offline.

Hosted sign-in uses `POST /v1/login`. The client sends the username and two derived proofs.
After a password sign-in, Android saves the returned library token. When the server confirms
a token proof instead, the client checks the owner with `GET /v1/me` before saving that token.
The sync engine never receives a password or proof.

Self-hosted servers need only their usual bearer token. Choose **Use a custom server** while
signed out and enter the server address and token. Android never forwards credentials from
a custom server to the hosted sign-in or username lookup routes.

All four routes below are relative to the base URL. They support nested keys via
`path:` segments, with slashes forming part of the key.

All requests carry `Authorization: Bearer <token>`. All responses are
`application/json; charset=utf-8` except blob `GET` (which returns the stored content
type) and blob `PUT` (which is the request body's content type).

### `PUT /v1/kv/{key}`

Upsert a value at `key`. Body is opaque bytes. Server stamps a server-side
timestamp and content hash, returns them.

Headers:
- `Content-Type` — preserved and returned on subsequent `GET`. (Hoshi uses
  `application/json` for everything except `payload.zip`, which is
  `application/zip`.)
- `Content-Length` — required.

Response:
```json
{
  "key": "books/yotsubato_01/bookmark",
  "lastModified": "2026-05-15T12:34:56.789Z",
  "etag": "sha256:9af1...c0",
  "size": 246,
  "contentType": "application/json"
}
```

Small `payload.zip` uploads may still use this route. Large payloads should use the
multipart routes below so every individual request stays below Cloudflare's body cap.

### `POST /v1/kv-multipart/start`

Start an upload for a large value. The server creates an opaque upload id and stores
parts temporarily until `complete` or `cancel`.

Request:
```json
{
  "key": "books/yotsubato_01/payload.zip",
  "contentType": "application/zip"
}
```

Response:
```json
{
  "uploadId": "opaque-upload-id"
}
```

### `PUT /v1/kv-multipart/{uploadId}/{partNumber}`

Upload one raw byte part. `partNumber` is 1-based. Android currently sends parts up to
64 MiB so each request remains comfortably below Cloudflare's 100 MB limit.

### `POST /v1/kv-multipart/{uploadId}/complete`

Finish a multipart upload. The server concatenates the listed parts in order, upserts
the finished value into KV, and deletes the temporary upload rows/files.

Request:
```json
{
  "parts": [1, 2, 3]
}
```

Response:
```json
{
  "key": "books/yotsubato_01/payload.zip",
  "lastModified": "2026-05-15T12:34:56.789Z",
  "etag": "sha256:9af1...c0",
  "size": 104857601
}
```

### `DELETE /v1/kv-multipart/{uploadId}`

Cancel an unfinished multipart upload and delete all temporary parts. Android calls this
best-effort if a part or complete request fails.

### `GET /v1/kv/{key}`

Return the stored bytes. Returns the original `Content-Type`, plus `Last-Modified`
(RFC 3339 UTC) and `ETag` (sha256). **404** if the key does not exist.

Resumable servers advertise `Accept-Ranges: bytes` and support one `Range: bytes=start-`
(or start-end / suffix) with `If-Range` containing the original strong ETag. A matching
validator returns **206**, the exact stored suffix, and `Content-Range: bytes start-end/size`.
A changed, weak, or date validator returns the complete current value with **200**;
clients must truncate rather than append. A valid range beyond EOF returns **416** with
`Content-Range: bytes */size`. Unsupported/malformed or multiple ranges may fall back to
200. HEAD ignores ranges and returns full-object metadata. GET bodies must preserve the
stored representation and its hash (`Content-Encoding: identity`, `Cache-Control: no-transform`).
Android retains partial archives across interruption, checks response offset/size/ETag,
and verifies the manifest SHA before extraction; it safely accepts legacy servers' 200
responses, but saving transfer bandwidth across retries requires server range support.
Android first GETs `books/{syncId}/cover/{archiveSha256Hex}`: a small JPEG bound to
the manifest's archive `sha256` (strip `sha256:`, not `contentSha256`). The Book Sync
server creates thumbnails on archive PUT/multipart completion and backfills old archives
in upgrade 1.8.0; uploaders need no extra request. The key uses normal bearer auth.
A readable thumbnail is cached per archive version and avoids every ZIP range request.
If the key is absent, empty or unreadable, Android reads the cover from `payload.zip`
with byte ranges and no `If-Range`:
the archive tail (ZIP end records), the central directory, then the first page entry. A
server that answers 200 instead of 206 is disconnected before the body is read, and the
manga is listed without a cover.

### `DELETE /v1/kv/{key}`

Remove the key. Returns `204`. **404** is a no-op success from the client's view.

(Tombstone semantics — "deleted on phone A, phone B should also delete" — are handled
client-side by writing a `metadata` blob with `deletedAt`, see § Conventions below.
Hard `DELETE` is just for scrubbing the server.)

### `GET /v1/kv?prefix={prefix}&since={iso8601}&cursor={c}&limit={n}`

List keys with metadata, optionally filtered by a write-time floor. **Does not**
return values. The client uses this to find changes since the last poll and then
fetches what it wants.

Query params:
- `prefix` (optional) — restrict to keys starting with this string.
- `since` (optional) — return only keys with `lastModified > since` (RFC 3339 UTC).
- `cursor` (optional) — pagination cursor from a previous truncated response.
- `limit` (optional, default 500, max 2000) — page size.

Response:
```json
{
  "keys": [
    {
      "key": "books/yotsubato_01/bookmark",
      "lastModified": "2026-05-15T12:34:56.789Z",
      "etag": "sha256:9af1...c0",
      "size": 246,
      "contentType": "application/json"
    },
    { "key": "books/yotsubato_01/chat/2026-05-15T12:33:11.220Z-9c2e", "lastModified": "...", "etag": "...", "size": 612, "contentType": "application/json" }
  ],
  "truncated": false,
  "nextCursor": null
}
```

`truncated: true` + a `nextCursor` means there are more results; pass it back in the
next request. Cursor is server-defined; opaque to the client.

## Auth & errors

- Missing or wrong bearer token → `401` with `{ "error": "..." }`.
- Body exceeds the per-PUT cap → `413`. Recommended cap **200 MB** so a manga zip
  fits; document the exact value in the response.
- Key fails validation (see § Key naming) → `400`.
- Server-side persistence error → `5xx` with `{ "error": "..." }`. Client retries.

## Key naming

The server validates a strict key grammar so accidental garbage doesn't end up in the
namespace:

```
key       = segment ( "/" segment )*
segment   = 1*64 ( ALPHA / DIGIT / "_" / "-" / "." )
total length ≤ 512 bytes
```

Anything else → `400`. A segment consisting only of dots (`.`, `..`) is also rejected even
though the character class admits it. The server doesn't care what the segments **mean** — but
keeping the grammar tight makes nginx logs readable and protects against `..` shenanigans.

`prefix` matching on `GET /v1/kv` is **byte-exact and case-sensitive**: `books/a_b/` matches
`books/a_b/chat/…` and nothing else. Clients list chat keys per book with such prefixes and
sync ids contain underscores, so a SQL `LIKE`-based implementation over-matches.

> **Known production divergence (observed 2026-09-04).** The live server matched
> `prefix=__probe/a_b/` against the key `__probe/A_B/x`, i.e. prefix matching there is
> ASCII-case-insensitive (`LIKE` semantics); `_` did not act as a wildcard. Sync ids that differ
> only by letter case would therefore share chat listings until the server is fixed to the
> byte-exact rule above. The test server implements the rule as specified.

## Client-side conventions (informative; server doesn't enforce)

The Android client uses the `books/`, `sync/maps/`, and `app/` namespaces:

| Key | Content-Type | Schema | Mutability | Approx size |
|---|---|---|---|---|
| `sync/maps/books.json` | `application/json` | `{BookID: "sha256:..."}` | overwrite after book reconcile | O(number of books) |
| `sync/maps/bookmarks/{deviceId}.json` | `application/json` | `{BookID: {etag, lastModified, value}}` | that installation's five-second batches; a shard that cannot be decoded is passed over until its ETag changes, and its own writer leaves it in place too (it may hold places the device no longer has) and publishes through its position histories instead | O(books read on device) |
| `sync/maps/opens/{deviceId}.json` | `application/json` | `{syncId: lastOpenedAt}` in Apple reference seconds | Each Android installation writes its own latest opens. Recent uses the newest open or synced bookmark time across devices, including bookmarks from older clients. Opening a book on the same page preserves its bookmark. | O(books opened on device) |
| `sync/maps/positions/v1/{syncId}/{deviceId}.json` | `application/json` | `{version: 1, bookId, deviceId, events: [Event…], heads: [Event…]}`; an Event is `{id, deviceId, deviceName, originId, sequence, sessionId, action, from?, position: {chapterIndex, progress, characterCount}, occurredAt, compatibilityAt, basedOn?, seen: {originId: sequence}, missingTimestamp, bookId}` (Apple reference seconds: `occurredAt` is when the reader moved, `compatibilityAt` the stamp released clients order by, at least one wire millisecond after the session's previous stamp, which starts at the position it opened on). `events` are that device's latest 50 by `compatibilityAt`, sorted (an unsent event older than those is dropped, as every receiver would drop it); `heads` its newest event per `originId`, sent even when outside those 50 (one causal counter per install, replaced when its history is lost) | written only by `{deviceId}` (builds after 0.12.5; released builds ignore `sync/maps/` keys they do not know): readers GET a key whose ETag changed, after the same poll's bookmark maps, only for books on that device (a book installed later reads its keys then), at most 32 per pass with an open book's first; another device's key that cannot be used (undecodable, invalid, too large, or a `version` above 1) is passed over without an error until its ETag changes; the writer reads its own key back before replacing it (reinstall) and replaces one it cannot read or that a newer build wrote | ~0.5 KB per event, ~30 KB |
| `sync/maps/stats/{deviceId}/{yyyy-MM}.json` | `application/json` | `{version: 1, deviceId, month, books: {syncId: {title?, contentType?, reading: [ReadingStatistics…], mangaText: [MangaTextStatistic…]}}}` — that device's **own** entries whose `dateKey` falls in `month`, canonical (books and days sorted) so the ETag identifies the content | written only by `{deviceId}`: a plain PUT never loses another device's day; readers GET only shards whose ETag changed and accept only rows of that device and month; a `version` above 1 is skipped | ~250 B per book-day |
| `sync/maps/stats/{deviceId}/settings.json` | `application/json` | `{version: 1, streakMinimumMinutes, dayResetHour, updatedAt, timeZone?}` (epoch ms; `1` marks a choice made before settings synced; `timeZone` is the legacy shared statistics zone, preserved for older builds) | written only by `{deviceId}`; every device applies the newest `updatedAt`, the larger device id breaking a tie; the zone comes from the newest choice that names one, so a choice 0.12.2 republished without it never undoes it | ~120 B |
| `sync/maps/usage/{deviceId}/{yyyy-MM-dd}.ndjson.gz`, `…/{yyyy-MM}.ndjson.gz` | `application/gzip` | that device's usage log (gzip without a timestamp, so equal content has an equal ETag), one JSON event per line — lookups, bubbles, translations, page turns, reading spans: one key per day of the current month, then one per month once it is over (its day keys stay as backups; receivers match lines one for one with the days they already hold and file the rest by each line's `at` and recorded `utcOffset`, then `timeZone` or US Eastern if the offset is missing. Named `timeZone` and `startedTimeZone` preserve the clocks used for reading intervals.) | written only by `{deviceId}`: past days when they change, today's at most every two minutes while it changes and at once on leaving the reader, Statistics or the app; its own copy is read back and merged before it is replaced (reinstall), and re-sent if the server lost it; other devices fetch a key whose ETag changed | ~2–30 KB per day |
| `app/reader_settings/{deviceId}` | `application/json` | `{version: 1, deviceId, records: {fieldName: {value, editedAt, deviceId}}}` (`editedAt`: logical epoch milliseconds; `value`: typed JSON) | written only by the installation named in the key; merge each field by `editedAt`, then the larger originating `deviceId`; retain original clocks when mirroring | at most 64 KiB |
| `books/{syncId}/metadata` | `application/json` | `{title, contentType, shelfName?, shelfUpdatedAt?, importedAt, deletedAt?}` | overwrite | ~250 B |
| `books/{syncId}/bookmark` | `application/json` | legacy bookmark read during migration | old clients only | ~250 B |
| `books/{syncId}/chat/{ts}-{nonce}` | `application/json` | `{bubbleText, prompt, model, response, timestampSeconds, screenshotImage?}` | **write-once** | ~500 B – 2 KB text-only; screenshot entries include the cropped PNG as base64 |
| `books/{syncId}/payload.zip` | `application/zip` | zip of a Mokuro book directory | overwrite (rare; effectively immutable) | 10 MB – 200 MB |
| `books/{syncId}/payload.manifest` | `application/json` | `{sha256, sizeBytes, originalName, format: "mokuro"}` | overwrite | ~150 B |
| `books/{syncId}/epub.zip` | `application/zip` | zip of an extracted EPUB directory | overwrite (rare; effectively immutable) | 1 MB – 200 MB |
| `books/{syncId}/epub.manifest` | `application/json` | `{sha256, sizeBytes, originalName, format: "epub"}` | overwrite | ~150 B |
| `books/{syncId}/payload.parts.v1`, `books/{syncId}/epub.parts.v1` | `application/json` | the same manifest, for an archive above 900 MiB (the server's limit for one value) | published last, after every part; never beside the ordinary manifest of the same book | ~150 B |
| `book-parts/v1/{syncId}/{archive SHA-256 hex}/{n}.part` | `application/octet-stream` | bytes `n × 32 MiB` onward of that archive | written once; an interrupted upload reuses parts whose ETag and size match | 32 MiB, the last one less |
| `books/{syncId}/cover/{archive SHA-256 hex}` | `image/jpeg` | small manga cover; the only one for an archive in parts, which has no page ranges to read | written once | ~100 KB |
| `books/{syncId}/sentences` | `application/json` | validated EPUB sentence translations | download-only | 1 MB – 5 MB typical |
| `books/{syncId}/statistics` | `application/json` | `{version: 2, syncId, entries: [{title, dateKey, charactersRead, readingTime, minReadingSpeed, altMinReadingSpeed, lastReadingSpeed, maxReadingSpeed, lastStatisticModified, deviceId?, deviceName?, readingTimeByHour?, timeZone?, readingTimeByZone?}]}` (`timeZone` names a single recording zone; `readingTimeByZone` maps each recording zone to its own local hour buckets when a row spans zones; `readingTimeByHour` keeps the combined local buckets for older clients; missing zones use America/New_York) | two-way, merged per (day, device): every device keeps its own entry per day (`deviceId` is the installation id also used for bookmark shards; `deviceName` is display-only and may change), union of (day, device) entries, newest `lastStatisticModified` wins within one device, equal stamps resolved by content so every device picks the same entry; a `version` above 2 is refused in both directions; union means a day is never deleted through sync; a converged book costs no request (per-device `.http_sync_statistics.json` remembers the last exchange's local sha, remote size, stamp and ETag). Kept as the channel every released build speaks: current builds exchange it for every book they hold statistics for — installed or only kept as reading history — and read it for books they never downloaded | ~250 B per day read |
| `books/{syncId}/manga_statistics` | `application/json` | `{version: 2, syncId, entries: [{dateKey, charactersRead, lastModified, deviceId?, deviceName?}]}` | as above, manga only. Entries without `deviceId` (older clients) stay their own "unknown device" bucket through sync; only a local file that has never named a device and never been exchanged is claimed by the device it is on, once, on load. `deviceName` is the user's Android device name and is uploaded with the entries | ~80 B per day read |

- `syncId` is persisted in `metadata.json`. New imports derive it from title plus a folder
  hash only when duplicate-title folder uniquification requires one; legacy records backfill
  the same way. A remote import keeps the key's exact identity.
- `shelfName` syncs the book's bookshelf shelf/folder placement by visible shelf name.
  Missing `shelfName` means an older client wrote the metadata and the receiver should
  leave local shelf placement alone; explicit `null` means intentionally unshelved.
- `shelfUpdatedAt` is an RFC 3339 UTC per-book placement timestamp retained in local
  sync state. Receivers apply remote shelf placement only when this value is at least
  as fresh as that book's local shelf placement, so moving one book cannot make stale
  folder data for another book win.
- `{ts}` in chat keys is the entry's RFC 3339 UTC timestamp; `{nonce}` is a short
  random suffix so two chats produced at the same second on different devices don't
  collide.
- A book that's been deleted on one device writes `deletedAt: <ts>` into its `metadata`
  blob. Other devices, on the next poll, see the tombstone and remove the local copy.
  Real `DELETE` is only used when the user wants to scrub server storage.
- A deletion belongs to the account the book was deleted from and is never published to another
  one. Without a connected account nothing is staged. A staged deletion is dropped when the
  server's `importedAt` is later, and while another installed copy has the same `syncId`.
  Importing or restoring a book sets `importedAt` to that moment, which outranks earlier deletions.
  An `importedAt` more than five minutes in the future was made by a wrong clock and outranks
  none, unless the server's own dates show that it is this device's clock that is behind.
  Older builds compare the two dates only.
- A record without its files (no `META-INF/container.xml` or `mokuro.json`) is not published: no
  metadata, archive or map entry. When the server has the archive, the next pass fills the record.
- Where several installed books share a `syncId` (builds up to 1.2.5 could leave two), one of them
  is synced: the copy with the server's content, then one waiting for upload, then the first
  folder name. Engine and book map use the same rule. The other copies stay on the device.
- Clients that know the parts format: iOS, and Android from 1.2.7. Older Android builds ignore
  both keys, so they do not show such a book and drop it from `sync/maps/books.json`; the next
  pass of a newer client puts it back. They also remember the manifest's ETag as handled, so an
  updated Android build runs one full pass for each parts manifest it finds. A replacement that would move a book between the two
  formats is refused, because an older client would keep following the other manifest.
- `sync/maps/books.json` keeps a book this device has not installed while the server still has
  live metadata for it, whether or not its archive is there yet.
- Reading statistics never depend on which books a device holds. A device keeps the
  statistics of a book it has no folder for (never downloaded, deleted locally or through a
  tombstone, download pending) in `Books/.reading_history/{syncId}/`, laid out like a book
  folder's statistics plus `history.json` (`{syncId, title?, contentType?}`), and counts them
  in Today, the streak and every total. Installing the book again folds that folder back in.

## Sync algorithm (client-side, also informative)

The client persists the last map ETags and decoded map bodies. The legacy full
reconciler retains `lastSyncedAt` for compatibility, but runs only for bootstrap, a
book-map mismatch, or a changed non-map metadata ETag.

### Request budget

- Nothing changed: one incremental `GET /v1/kv?since=...`; a persisted account-scoped
  metadata index retains unchanged keys. Matching ETags end the sync, while local statistics
  are checked against their last successful exchange so a missed reader push cannot be skipped.
- Bootstrap and a daily audit perform a full metadata listing. Before paginated scans, one
  tiny opaque `sync/maps/checkpoint.json` PUT establishes a server-time boundary; writes that
  race the scan remain visible on the next poll. A repeated timestamp boundary covers coarse
  server timestamps. The index records observation, separately from successful reconciliation,
  so failed imports/merges continue to retry even when the next delta is empty.
- Full reconciliation caches small remote bodies by account and listed ETag/stamp/size.
  Only changed metadata, bookmarks and manifests are downloaded; installed translations are
  compared by their content hash rather than size alone. The first reading of a large library
  takes minutes, so the cache is also saved after every 100 bodies and a pass that did not
  finish is continued. It only ever answers for a listed version: a saved part of the library
  means more requests, never a missing book. Reading stats for existing books
  are reconciled ahead of unrelated payload imports.
- Any number of local bookmark changes: the list above plus one
  `PUT /v1/kv/sync/maps/bookmarks/{deviceId}.json` containing the device shard, and one
  `PUT …/positions/v1/{syncId}/{deviceId}.json` per book with unsent navigation (none when the
  listed ETag is already the body's SHA-256).
- Remote bookmark shard or position history changed: the list plus one GET for each changed
  shard, and for each changed history of a book on this device (at most 32 histories a pass).
  Concurrent devices never overwrite each other because their physical keys differ.
- Reader preferences changed: a bounded GET of each device settings key, including the
  writer's own key, then at most one PUT of the merged preferences under this installation's
  key. An unchanged account, settings-key listing and local record set add no GET or PUT.
- Book map changed: the small preflight returns immediately to the UI and launches the
  existing binary/metadata reconcile in the background.

### Outbound (writes)

- Page turn → after the local save, replace that BookID's durable outbox entry.
  At most five seconds later, merge every dirty book into one bookmark-shard PUT. The
  outbox removes only the exact mutation acknowledged, so a page turn during the PUT
  remains queued.
- New chat reply persisted → `PUT books/{syncId}/chat/{ts}-{nonce}` with that one
  entry. Never re-uploaded.
- Book import → upload the format-specific zip once (Mokuro `payload.*`, EPUB `epub.*`),
  then its manifest, then `PUT books/{syncId}/metadata`.
- Book shelf/folder move → next manual sync overwrites each local book metadata blob
  with the current `shelfName`/`shelfUpdatedAt`; the payload zip is not re-uploaded.
- Book delete → record a local tombstone outside the deleted book folder; the next
  manual sync overwrites `books/{syncId}/metadata` with `deletedAt` set, then clears
  the pending tombstone once the server write succeeds.
- Imports, shelf moves and deletes also push their metadata at once. At most four of these pushes
  run together, so a bulk edit does not hold up an opening book at the paced request rate. Pushes
  for one book keep the order of the edits.

### Inbound (reads)

On app resume, reader open, manual sync, and every five seconds while the app is active:

1. List all KV metadata once and compare the returned ETags with the local cache.
2. GET only a map whose ETag changed. Merge bookmark entries by event timestamp, using
   revision and content hash only as deterministic tie-breakers, and apply newer remote
   positions to the active EPUB or manga reader.
3. PUT this installation's bookmark shard once if any number of local positions need publishing.
4. If the books map or another reconcile-relevant ETag changed (excluding the independent
   reader-preference, position and statistics lanes), run the existing per-book reconcile:
   - `chat/{ts}-{nonce}` → if the local chat log doesn't have that exact key, fetch
     and append. Order in-memory by `timestampSeconds`.
   - `metadata` with `deletedAt` set → if local copy exists, delete it locally and do
     not upload replacement book state over the tombstone. An open reader defers that
     deletion without acknowledging it, then retries after close. If no local copy exists,
     treat the tombstone as handled so it does not pin the incremental cursor.
   - `metadata` with `shelfName` present → apply the book's shelf/folder placement if
     `shelfUpdatedAt` is not older than that book's local shelf placement.
   - `payload.manifest` / `epub.manifest` → resolve the format-specific key family and
     download a missing book. For an existing book, a later server SHA replaces only the
     static payload while retaining bookmark, metadata, chat, statistics, and device audio.
     A legacy Android EPUB stored in `payload.*` remains readable when its manifest declares
     `epub`.
   - `sentences` → after its EPUB exists locally, validate the sync id, EPUB spine count,
     normalized sentence addresses and hashes, then atomically install
     `sentence_translations.json`.
5. Advance `lastSyncedAt` and publish the authoritative maps after the full reconcile succeeds.

### Reader preferences exchange (Android)

`HttpSyncReaderSettings` runs through the shared fast-sync wrapper for both V2 and V3.
It runs on manual sync and alongside the foreground metadata poll, independently of book
archive transfers. Changing a synced reader preference schedules a coalesced refresh after
one second; failed or interrupted exchanges retain the local journal and retry on a later
poll or manual sync. A settings-key change never triggers a full book reconcile.

The allowlist covers Manga recognized-text/bubble/page-turn options (including generated
furigana), EPUB typography, reading aids, layout, display and controls, shared themes
and volume-button controls, and dictionary/translation Popup Card overrides. Sasayaki reader
controls, cue-following, auto-pause and highlight colors use `sasayaki.*` field names in the
same document. The selected font family syncs by name; custom font files must be imported
on each device, and a missing font uses the reader's existing fallback. Credentials, HTTP
connection details/cursors, private file paths, and Sasayaki sync/private-copy choices stay
local. Streak goals, reset time and time zone retain their existing statistics lane.

E-ink Mode stays on each device. Upgrades keep the current local value. Android ignores
legacy `eInkMode` records in the sync journal and server responses and omits them from
uploads. If Android restores preferences from another known installation, E-ink Mode
starts off on the new device.

For example:

```json
{
  "version": 1,
  "deviceId": "phone-a",
  "records": {
    "mangaShowFurigana": {"value": false, "editedAt": 1793433600000, "deviceId": "phone-a"},
    "dictionaryCard.width": {"value": null, "editedAt": 1793433600001, "deviceId": "phone-a"}
  }
}
```

- **Field merge.** Values and their revisions persist atomically in each preferences store.
  Only a real local value change creates a revision, stamped after every revision that store
  knows about. Receivers compare each field inside the current store transaction, so unrelated
  offline edits and edits made during network requests survive. A received value retains its
  original revision and never becomes a new local edit. Explicit defaults and nullable Popup
  Card resets are records too; `null` restores that device's adaptive card default.
- **First exchange.** A new untouched installation publishes no defaults. Existing nondefault
  choices are seeded once with `editedAt: 0`, below subsequent edits. The writer reads its own
  server key before any changed publication, even if a stale listing omitted it, then mirrors
  the merged records only under its own installation key. It never overwrites a peer's shard.
- **Compatibility and bounds.** Safe unknown fields retain their values and original revisions
  for newer clients. Incoming known fields must have valid types/ranges; IDs, field counts,
  and bodies are bounded (256 device shards, 256 fields, 64 KiB per body). Unreadable or invalid data is reported and blocks publication
  for that pass; an unsupported own version is never overwritten. An unsupported peer version
  is skipped and reported. No malformed record is silently replaced with local defaults.
- **Wrong clocks.** A record more than 24 hours ahead is left out; the rest of its shard still
  counts. Once the clock is right, a device stamps its own such records again as made now and
  drops another device's, and its next publication replaces its shard. The time is the device's
  clock or, when that is behind, the server's latest settings write, so true dates are not
  mistaken for future ones.
- **Account changes.** Request memoization is scoped to the configured server and token.
  In-flight responses are checked against the current connection before applying records and
  inside the preferences transaction after queued storage work, and again before publishing.
  Local preferences remain local preferences when switching accounts; a later successful
  exchange uses the newly configured account.

Regression entry points: `ReaderSettingsSyncRepositoryTest`,
`SasayakiSettingsSyncRepositoryTest`, `HttpSyncReaderSettingsTest`,
`HttpSyncReaderSettingsIntegrationTest`, `HttpSyncReaderSettingsInstrumentedTest`,
`ReaderSettingsSyncAccountGuardTest`, `ReaderSettingsEditTest`, and `PopupCardsSettingsSyncEditTest`.

### Reading statistics lane

Statistics are exchanged by their own lane, never by the full reconcile, and never wait behind
book transfers:

- **Detection, per key.** Every map poll compares each listed statistics key with what this
  device last merged: a per-book key against that book's (or history folder's) exchange state,
  a shard or settings key against `.http_sync_statistics_lane.json`. A key is acknowledged only
  after its content was merged. Statistics keys and per-book bookmark keys are not part of the
  full reconcile's acknowledged snapshot, so a statistics write never starts a full reconcile.
- **Pass.** Merge changed shards of other devices, and this device's own and its settings key
  when the server holds a version this install never merged (a reinstall or a restore): an own
  key is never overwritten before it was read. Exchange per-book keys for every book with
  statistics here and every listed per-book key (creating a history folder for a book without a
  folder, named from its days and typed from the listing — OCR statistics or an EPUB manifest —
  or else from its metadata); publish this device's changed months (skipped when the listed
  ETag is the body's SHA-256, or the ETag this device wrote for the same body); apply the newest
  settings. A key that fails is tried again when its ETag changes, or after a pause that starts
  at 30 s and doubles up to ten minutes; only a manual sync retries at once. A body from a newer
  version, or a key a stale listing still shows, is skipped quietly.
- **Timing.** Local days go into this device's shard at most every 30 s while reading, and into
  the per-book keys at most every three minutes (builds up to 0.11.21 run a full reconcile for
  each change of such a key); both go at once when the reader is left (an Android WorkManager job
  repeats that flush if the app is stopped first), on a manual sync, when Statistics opens, and
  when the app goes to the background. Remote changes are merged on the next poll; polling runs
  every five seconds while the app is visible and immediately when it becomes visible.

Per-book bookmark keys (`books/{syncId}/bookmark`) are read and written only during a bootstrap
pass (an install's first map sync, or an account that has no bookmark maps yet); every released
build since 0.11.15 exchanges positions through the maps (page turns and "Mark read" alike). A
bookmark shard whose request fails is fetched again on the next poll; another device's shard that
cannot be decoded is passed over until it changes. A fetched shard or history is acknowledged by
the listed ETag unless its body changed after the listing, so a proxy that drops or weakens the
response's `ETag` header does not make every poll fetch it again.

### Upgrade and hash-cache safety

Pre-map clients can already have every book downloaded but no
`.payload.content.sha256.cache` sidecars. Their first map sync performs the old bidirectional
reconcile once and computes a cross-platform hash of sorted static paths and bytes. Identical
existing downloads therefore remain untouched; a real mismatch is not falsely marked current.
Downloads and imports write the sidecar immediately. Later fast syncs only read it.

Direct per-book bookmark keys from released clients are imported during bootstrap and any later
edit to one triggers the legacy reconciler. Live two-way coexistence with an old app is not
supported: all devices that should exchange new page turns must run the map-capable release. This
is what keeps any number of bookmark changes to one shard PUT instead of N compatibility PUTs.

Conflicts are resolved client-side:
- Bookmark shards merge per BookID by event timestamp, with revision and content hash as
  deterministic tie-breakers. No whole-map writer can erase another device's position.
- Position histories keep each origin's head (highest `sequence`). The position shown is a head
  no other head observes (same origin and a higher `sequence`, or `seen[origin] >= sequence`);
  among concurrent heads the largest `compatibilityAt`, then `occurredAt`, then `id` wins. The
  winner is what `bookmark.json` and the bookmark shard carry, so map clients converge on it; a
  newer map or ッツ position enters as a synthetic head that observes everything known. Opening a
  book never creates an event, and a deliberate move back still gets a later `compatibilityAt`.
  A reader that shows exactly the position of a newer winner from elsewhere continues from it as
  a reopened one would: its later events observe that winner and are stamped after it.
- Chat keys never conflict (unique nonce).
- Payload conflicts are essentially "re-imported the same book on two devices at the
  same time" — even rarer; the second writer wins, both copies are effectively
  identical.

If a real conflict-resolution story is needed later, it goes in client code and
takes the form of `If-Match: "<etag>"` on PUT (server returns `412 Precondition Failed`
if the etag doesn't match). The server should plumb this through but the v2 client
doesn't have to use it.

## Server implementation sketch

The whole server is ~80 lines of Flask + SQLite. Recommended schema:

```sql
CREATE TABLE kv (
  key            TEXT PRIMARY KEY,
  body           BLOB NOT NULL,
  content_type   TEXT NOT NULL,
  last_modified  TEXT NOT NULL,    -- RFC 3339 UTC, indexed
  etag           TEXT NOT NULL,    -- sha256:<hex>
  size           INTEGER NOT NULL
);
CREATE INDEX kv_last_modified ON kv(last_modified);
```

Pseudocode for the four routes:

```python
@app.before_request
def _auth():
    if request.headers.get("Authorization") != f"Bearer {TOKEN}":
        abort(401, "invalid bearer token")

KEY_RE = re.compile(r"^([A-Za-z0-9_\-.]{1,64})(/[A-Za-z0-9_\-.]{1,64})*$")
MAX_BODY = 200 * 1024 * 1024  # 200 MB

@app.put("/v1/kv/<path:key>")
def put_kv(key):
    if not KEY_RE.fullmatch(key) or len(key) > 512:
        abort(400, "invalid key")
    body = request.get_data()
    if len(body) > MAX_BODY:
        abort(413, f"body exceeds {MAX_BODY} bytes")
    content_type = request.content_type or "application/octet-stream"
    etag = "sha256:" + hashlib.sha256(body).hexdigest()
    last_modified = datetime.utcnow().isoformat(timespec="milliseconds") + "Z"
    db.execute(
        "INSERT OR REPLACE INTO kv (key, body, content_type, last_modified, etag, size) "
        "VALUES (?, ?, ?, ?, ?, ?)",
        (key, body, content_type, last_modified, etag, len(body)),
    )
    db.commit()
    return jsonify(key=key, lastModified=last_modified, etag=etag, size=len(body), contentType=content_type)

@app.get("/v1/kv/<path:key>")
def get_kv(key):
    row = db.execute("SELECT body, content_type, last_modified, etag FROM kv WHERE key = ?", (key,)).fetchone()
    if row is None:
        abort(404)
    body, content_type, last_modified, etag = row
    return Response(body, headers={
        "Content-Type": content_type,
        "Last-Modified": last_modified,
        "ETag": etag,
    })

@app.delete("/v1/kv/<path:key>")
def delete_kv(key):
    db.execute("DELETE FROM kv WHERE key = ?", (key,))
    db.commit()
    return "", 204

@app.get("/v1/kv")
def list_kv():
    prefix = request.args.get("prefix", "")
    since = request.args.get("since")
    cursor = request.args.get("cursor")  # opaque: just the last key returned, ordered
    limit = min(int(request.args.get("limit", 500)), 2000)
    # Prefix matching is byte-exact and case-sensitive. NOT `LIKE`: SQLite's LIKE is
    # ASCII-case-insensitive and treats `_`/`%` in the pattern as wildcards, and sync ids
    # contain underscores, so `books/a_b/chat/` would also match `books/aXb/chat/...`.
    sql = "SELECT key, last_modified, etag, size, content_type FROM kv WHERE key >= ? AND key < ?"
    args = [prefix, prefix[:-1] + chr(ord(prefix[-1]) + 1) if prefix else "\uffff"]
    if since:
        sql += " AND last_modified > ?"; args.append(since)
    if cursor:
        sql += " AND key > ?"; args.append(cursor)
    sql += " ORDER BY key LIMIT ?"; args.append(limit + 1)
    rows = db.execute(sql, args).fetchall()
    truncated = len(rows) > limit
    rows = rows[:limit]
    keys = [
        dict(key=r[0], lastModified=r[1], etag=r[2], size=r[3], contentType=r[4])
        for r in rows
    ]
    next_cursor = keys[-1]["key"] if truncated and keys else None
    return jsonify(keys=keys, truncated=truncated, nextCursor=next_cursor)
```

Notes for the server implementer:

- **Persistence:** SQLite's `BLOB` column is fine up to ~1 GB total; if the user has more
  than ~50 manga (~5 GB of payloads), switch the body storage to filesystem files
  keyed by etag and keep only metadata in SQLite. Same API, different backing.
- **Streaming / multipart:** `payload.zip` can be tens to hundreds of MB. For single
  PUT and GET, don't `request.get_data()` the whole thing into RAM for the big ones.
  Multipart uploads split the body into <=64 MiB requests; complete should concatenate
  parts without materializing the entire finished blob in memory.
- **Concurrency:** SQLite's serialized mode is fine for one user; switch to WAL mode
  (`PRAGMA journal_mode=WAL`) so reads don't block writes during a big payload PUT.
- **Don't validate hoshi schemas.** If the client uploads a malformed bookmark, that
  is the client's bug, not the server's. The server is content-blind.
- **CORS:** not needed if this is Android-only. Skip the headers.
- **Mount path:** the existing v1 server uses `/api/book_sync/v1/books/...`. Suggested
  mount for v2: `/api/book_sync/v1/kv/...` so the two protocols can cohabit during
  migration. The repo CLAUDE.md should say how to register a new blueprint.

## Testing against a real server

`tools/sync-test-server/sync_test_server.py` implements this exact API (see its README). The
Android integration suites under `app/src/test/.../sync/integration/` boot it and run the
production engines and `HttpSyncKvClient` over real HTTP as part of the normal unit-test run; the
iOS repo runs its `HoshiReaderTests` bundle against the same server, seeded with the corpus the
Android client publishes. Any change to this document must keep `test_sync_test_server.py` and
both integration suites green.

## Migration

The Android client is the only client. v2 client ships, on first launch:

1. Reads the existing local `bookmark.json` / `ai_chat_log.json` files for each book.
2. For each book, writes `metadata`, `bookmark`, and one `chat/...` blob per existing
   entry to the new v2 server.
3. v1 endpoints (`/v1/books/...`) can stay up indefinitely as read-only fallback or
   can just be deleted once everything's migrated. The client doesn't talk to them
   anymore.

No data migration on the server is needed — the v2 KV table is fresh.

## Open questions for the server side

1. **Authentication:** is the bearer token good enough, or do we want per-device
   credentials? (Recommend: one global token until there's a reason for more.)
2. **Storage backend:** SQLite blob column for v2.0, switch to filesystem when total
   storage > some threshold? Or just always filesystem?
3. **Backup:** does the server take periodic snapshots of the kv table? Or is that
   the user's problem? (Recommend: nightly `sqlite3 .backup`, kept for 7 days.)
4. **TLS termination:** we already assume HTTPS in front (nginx / Caddy / Cloudflare).
   Worth documenting so the Flask process never listens on a public port directly.
5. **Per-PUT body cap:** 200 MB feels right for manga zips. Confirm or pick a number.

That's the brief — if any of this looks wrong from the server side, push back before
implementing and we'll revise the doc rather than the wire format after the fact.
