# Changelog

## [0.7.0] - 2026-11-29

Sampled positions for Level heatmaps. Needs a Ravensight server that
answers `positionSampling` on the settings and session answers; against an
older server nothing is sampled.

### Added

- `Ravensight.samplePositions(provider)`, `stopSamplingPositions()` and
  `isSamplingPositions`. The provider (`RavensightPositionProvider`, a Kotlin
  lambda or a Java lambda) returns a `RavensightPosition` (`x`, `y` in the
  game's units and `level`) or null when there is nothing to sample, and is
  called on the main thread. The SDK samples at the interval the game's
  settings give (`positionSampling.intervalSeconds`: 2, 5, 10, 30 or 60
  seconds; absent, 0, 1 or anything else is off) and sends each sample as
  one `rs_position` event with `rs_kind` `position`, `rs_x`, `rs_y` and
  `level`, through the normal queue. A new interval restarts the timer and
  0 stops it.
- At most 3,600 samples a session, counted again for a new session. Nothing
  without consent, without a key, while tracking is off or stopped, or while
  the app is in the background. A provider that throws, or returns a
  coordinate that is not finite or a blank level, sends nothing and logs one
  warning.
- `position` is in `RavensightConfig.RS_KINDS`, and `rs_x` and `rs_y` are
  known reserved keys, so `verboseLogging` no longer warns about them.

Error capture scrub contract version 8.

### Fixed

* A web address joined to the word before it (`1.https://...`,
  `-https://...`, `éhttps://...`) now loses its query and fragment, a query
  or fragment with `(` or `)` in it is removed whole, and a web address
  inside another address's path loses its own user name and password.
* Bearer tokens, `gt_` keys, token-shaped strings and IP addresses next to
  a letter outside ASCII (`égt_live_...`, `ſBearer ...`, an address
  followed by the Kelvin sign) are now scrubbed, upper and lower case are
  matched for plain ASCII letters only, and spaces outside ASCII (a
  no-break space, an ideographic space) are read the way the server reads
  them. The rules no longer depend on how a device's regex engine reads
  word boundaries, digits, spaces or case.
* An email address glued to the end of another (`a@b.com_c@d.com`) is now
  scrubbed too.
* IPv6 short forms are scrubbed whole: `::1`, `fe80::1` and an address that
  ends in an IPv4 address (`::ffff:1.2.3.4` and `::1.2.3.4` become one
  `[ip]`). A full eight-group address is `[ip]` with or without a digit, as
  on the server.
* Every scrub rule now runs in time linear in its input, so a long hostile
  log line can no longer stall the thread that logged it. The shared scrub
  vectors are version 8 (132 cases and 51 timing cases).

### Changed

- Screenshot uploads only go to Ravensight's own file host (or today's
  storage host until the switch), and are refused before sending
  otherwise, with `invalid_upload`. Uploads never follow a redirect; a
  redirect answer is a failed upload.

## [0.6.1] - 2026-11-28

Error capture scrub contract version 7. No API change.

### Fixed

- The scrub catches long secrets with no digit. A run of 32 or more
  characters from `A-Z a-z 0-9 + / = _ -` is kept only when it is a name
  or a path; on doubt it becomes `[token]`. A word part is lowercase,
  CamelCase or up to 6 capitals and digits, always under 32 characters,
  with its digits one run of at most 4 at its end (and a capitals part
  with a digit at most 3 characters, as in `UE5`). A name has no digit and
  no `/`, every `_` or `-` part is a word, and it reads as code: followed
  by `(` or ` (`, or right after `.` or `::`. A digit-free mixed-case,
  base64 or passphrase key now becomes `[token]`, quoted or not.
- A path is kept only with evidence: it starts with `/`, or is followed by
  a real file extension (a dot, 1 to 6 letters or digits, then the end or
  a character outside the run). Every piece is under 32 characters and
  made of words. `ab12cd/ef34gh/...`, `/v1/download/abc123def456/...` and
  `/AB12/CD34/...` now become `[token]`. A long name with no call or member
  context, a name part of 32 or more characters and a relative folder with
  no extension are scrubbed too; that is the accepted cost.
- A call counts only when no combining mark follows the `(`, a path piece
  has no doubled, leading or trailing `_` or `-`, and a Windows home is
  scrubbed after a digit too (`1C:\Users\ann` becomes `1~`). Each only
  scrubs more.
- A URL loses its user info up to the last `@` (`user:pa@ss@host`), and an
  empty home folder name (`C:\Users\/...`) still becomes `~`.
- The shared scrub vectors are version 7, and the test also checks that a
  second scrub changes nothing.

## [0.6.0] - 2026-11-21

Needs a Ravensight server that offers identify (the session answer carries
`identify.salt`). Against an older server identify does nothing.

### Added

- `Ravensight.identify(accountId)`, `Ravensight.resetIdentity()` and
  `Ravensight.isIdentified`, for games with their own sign-in. The id is
  checked on the device (not null, not empty, at most 256 UTF-8 bytes, no
  `@`, never trimmed) and refused with `false` and one warning, never an
  exception. Only an HMAC-SHA256 of the id, keyed with the game's salt from
  the session answer, is sent to `POST /api/v1/identify`, once per session,
  with the key and the session token, on its own thread. The raw id is held
  in memory until the salt is known and is never saved: the prefs key
  `identity` holds `{ salt, accountHash }`.
- A stored identity made under another salt is deleted, never sent. A
  different account runs `resetIdentity()` first. `resetIdentity()` deletes
  the identity and switches to a fresh device id as `resetDeviceId()` does;
  `resetDeviceId()` alone keeps it. Opting out deletes it.
- Answers: 200 is done for the session; 404 and `invalid_account_hash` stop
  identify for the launch, and a second `no_session` in a row stops it until
  `resetIdentity()`; every other
  answer, offline included, waits for the next session. No retry loop.
  Identify never enters the event queue or the queue file, never opens a
  session while a Retry-After or backoff holds sending, and never changes
  the delivery status.
- Called before this launch's salt is known, the id is held and hashed under
  the salt the session answer brings, even when it matches the stored
  identity; the last call before the salt wins.
- Core: `RavensightIdentity` (validation, the hash, answers) and
  `IdentifyState`, plain JVM.
- `Ravensight.setCampaignLink(id)`: pass the `rs_link` id of the App Link
  or deep link that brought the player. A link id (24 hex characters, any
  case) is sent lower case, once, as `campaignLink` on the next
  `POST /session`, and kept for the next attempt until a session opens;
  anything else, null included, returns `false` and changes nothing. Memory
  only, held before `initialize`, never sent by a playtest run, and under
  the same key and consent rules as everything else. A server that does not
  know the field ignores it. Core: `CampaignLinkState`, plain JVM.

## [0.5.0] - 2026-11-06

Implements the Ravensight delivery, ads and attribution, exposure and
device field contracts. Needs a Ravensight server that accepts origins, signatures, gzip bodies,
`rs_exposure` and the `rs_ad_*` and `rs_attr_*` keys; the hosted service at
ravensight.io runs one.

### Added

- Meta Quest: Horizon OS is Android, so the SDK runs there unchanged. A headset's
  model is sent as `Meta Quest 3` (and so on) to tell it from a phone.

- Persisted queue, on by default (`persistQueue`): queue format version 2,
  one file per ingest key, atomic, 500 events, 89 days, each group with its
  session's `origin`; events tracked under an earlier session are sent with
  that origin. Excluded from Auto Backup by the shipped rules.
- gzip of batch bodies of 1,024 bytes or more; a `415` resends plain.
- Request signing when the session answer carries `signing`: HMAC-SHA256
  over the uncompressed body, clock corrected by `serverTime`, secret in
  memory only. Passes every vector in `delivery-vectors.json`.
- `trackAd`, `trackAdRevenue`, `setAttribution`, `RavensightAd` (micros with
  `BigDecimal`, format mapping) and adapters for AdMob, AppLovin MAX,
  ironSource LevelPlay and TopOn that take callback values (no mediation
  SDK is linked).
- `sendDeviceInfo` (on): `Build.MODEL` and `Build.VERSION.RELEASE` on the
  session.

### Changed

- Event timestamps are unix milliseconds.
- Exposure tagging follows the exposure contract: no tag until the first
  `getConfig` in a run, one `rs_exposure` then, stopped experiments
  untagged, and a well-formed `rs_exp_` value from the game kept.
- Response handling follows the delivery contract: `400` with `index` drops
  that event, another non-split `400` drops the request's events, `413`
  splits, one session reopen per `401`, a batch `403` keeps the events.
- Gameplay events now queue ahead of automatic error captures, not only
  outlive them at the cap, and never inside a batch in flight. The queue
  file keeps the capture flag, so the rule holds after a restart.
- Error captures are queued with their capture time in milliseconds.
- On a full queue an incoming capture now evicts the oldest queued capture
  (it was dropped before); with no capture queued it is still dropped, and a
  capture never evicts a gameplay event.
- An error's `rs_trail` is never written to the queue file; a capture
  restored from it is sent without its trail.
- A leftover temporary queue file is deleted on load, a failed write, an
  empty queue, opt-out and id reset. The folder stays excluded from Auto
  Backup by the shipped rules.
- Backoff jitter is a factor in [0.5, 1) (was plus or minus 20 percent);
  `flush()` cuts a backoff short but never a `Retry-After` wait.
- The 8 KB event check counts an error event's message, stack and trail
  one byte a character, as the server does.
## [0.4.0] - 2026-11-06

- Automatic error capture, on by default: a chained uncaught exception handler records a crash synchronously to app-private storage and sends it on the next launch as one `error` event (`rs_source` `crash`, `rs_severity` `critical`). The app still crashes as before.
- On API 30 and later, native crashes and ANRs from `ApplicationExitInfo` are reported once each since the last look, with only the platform's short description.
- Capture runs only with a key, consent, `captureErrors` (new, default on) and the game's `errorCapture` switch; up to 5 boot captures wait for the settings or session answer. Device caps and the contract's scrub apply before queueing.
- A home folder scrubs as the whole name, spaces included, and `C:\Documents and Settings\<name>` is a home folder (scrub contract 5).
- Add `Ravensight.log(level, message)` for the in-memory error trail (sent with a crash only when the game's trail switch is on).
- Gameplay events keep their place ahead of automatic errors on a full queue. A `413` is split and dropped like a `400`.

## 0.3.1 (held)

- Add opt-in screenshot Player Reports with bounded Bitmap encoding, credential-free storage upload, stable retry identity and session/consent guards.

- Add session-start remote config, scoped persistent cache, ETags, typed fallback getters and main-thread readiness callbacks.
- Add active experiment labels to newly tracked events.
- Discard late config responses after identity or consent changes.


## [0.3.0] - 2026-10-16

For games whose builds or source anyone can download. A game that passes
only a key behaves as on 0.2.0, except for the changes listed first.

### Changed for 0.2.0 games

* A `401` or `403` on the settings check or a session open (other than
  `403 tracking_disabled` and a refused playtest token) now ends the run:
  the queue is cleared and nothing is retried, an explicit `flush()`
  included. It used to keep the queue and let `flush()` try again. A batch
  `401` still opens a fresh session first, a batch `403` of this kind still
  allows one explicit retry, and `statusReason` is still `invalid_key`.
* A blank ingest key makes the SDK inert with `statusReason` `no_key`
  (it was `invalid_key`), logs a warning instead of an error, and no longer
  starts the worker thread or registers lifecycle callbacks.
* Every event's data gains an `rs_event_id` (a value of your own under that
  key is replaced), the cold launch `game_exited` included.
* Retry waits without a `Retry-After` carry plus or minus 20 percent
  jitter. `Retry-After` is still obeyed exactly.
* An event whose data is over 8,192 bytes as JSON is dropped when tracked
  instead of being sent and refused by the server: `track` returns false,
  one warning is logged for the run and `onFlushFailed("event_too_large")`
  is called.
* `Ravensight.setTrackingEnabled` before `initialize` also writes
  `tracking_opt_in` on a yes (and removes it on a no), since the consent
  mode is not known yet.
* `RavensightCoreConfig` has a new trailing `random` parameter (the jitter
  source), and the core gains `countDropped`.

### Added

* **Inert without a key**, with `RavensightConfig.optional` to silence the
  one warning.
* **`consent = RavensightConsent.OPT_IN`**: no device id, settings check or
  session before `setTrackingEnabled(context, true)`, which saves the yes
  as `tracking_opt_in` in the SDK's `SharedPreferences`. Events tracked
  before the yes are dropped; events right after it are queued while the
  settings check runs. Saying no again keeps the device id;
  `resetDeviceId()` before a yes forgets it and returns `""`.
  `isTrackingEnabled(context)` follows the mode. `OPT_OUT` stays the
  default.
* **`distribution`**: a label of at most 40 characters sent on
  `POST /session`. An invalid one is ignored with one warning.
* **`rs_event_id`** (`RavensightEventIds` in the core): device id prefix,
  start time, a launch nonce from `SecureRandom` and a counter, matching
  `^[A-Za-z0-9_-]{1,64}$`. A resend carries the same ids.
* A "Public builds" section in the README, and 25 tests (8 core, 17
  Robolectric).

### Typed events and performance sampling (included in this release)

### Added

* Typed event helpers `Ravensight.trackPurchase`, `trackResource`,
  `trackProgression` and `trackError`, thin builders of the reserved `rs_`
  properties over `track`, each with an optional extra map and event name.
* Opt-in health sampling, `RavensightConfig.performance` (default false): a
  `Choreographer` frame callback sampled once per second, sent as one `health`
  event per session on background entry with median and 10th percentile fps,
  used memory and boot time.
* `RS_KINDS` and the verbose reserved key check now know `purchase`,
  `resource`, `progression`, `error`, `health` and every typed key;
  `rs_invalid` is still warned about because only the server writes it.
* The session request now sends `"sdk": "android/<version>"`.

## [0.2.0] - 2026-10-10

Brings the Android SDK to the same contract as every other Ravensight SDK.
Pre-1.0, so this minor version contains breaking changes.

### Breaking

* `RavensightCore.track` returns false for a blank name instead of throwing
  `IllegalArgumentException`. `Ravensight.track("")` used to crash the game
  from the worker thread; it now returns false and logs a warning.
* `game_paused` and `game_resumed` are no longer sent by default. Set
  `trackPauseEvents = true` to keep them.
* `game_started`, the settings check and the session wait for the first
  foreground, so a process started in the background (push, broadcast,
  scheduled job) sends nothing. `Ravensight.deviceId` is null until the first
  Activity is created.
* The player's opt-out is `Ravensight.setTrackingEnabled(context, enabled)`
  and is saved. `setEnabled` is the game's own switch and is not saved.
* `RavensightConfig.DEFAULT_API_URL` is the bare host
  `https://api.ravensight.io`; `/api/v1` is still appended for you.
* A `401` or a `403` stops automatic retries (see `statusReason`) instead of
  retrying forever, and a settings `401` is no longer "assuming tracking
  enabled".
* A blank ingest key no longer throws from `initialize`; the SDK starts
  stopped with `invalid_key`.
* `SessionOutcome.Refused` and `BatchOutcome.Refused` are new subclasses, so
  an exhaustive `when` over the core outcomes needs a branch for them.
* The library now depends on `androidx.lifecycle:lifecycle-process`.

### Added

* Mobile session model: after 30 minutes in the background
  (`sessionTimeoutMs`) the session ends with `game_exited` stamped at the
  background time, and the next foreground starts a new session. A marker in
  the `ravensight` prefs reports the exit of an app that was killed in the
  background on the next cold launch.
* `ProcessLifecycleOwner` drives foreground and background, so a rotation or
  another configuration change sends nothing.
* `Ravensight.setTrackingEnabled(context, enabled)` and
  `isTrackingEnabled(context)`, callable before `initialize`.
* `Ravensight.resetDeviceId()` and `resetDeviceId(context)`.
* `Ravensight.setEnabled` before `initialize` is remembered.
* `Ravensight.statusReason` and `RavensightListener.onStatusChanged` with the
  shared reasons `disabled`, `invalid_key`, `tracking_disabled`, `offline`,
  `rate_limited`, `session_failed`, `playtest_job_closed`
  (`RavensightReason` in the core).
* Playtest: `playtestToken` and `playtestRunId` config, `setPlaytestContext`,
  the launch intent extras `ravensight_playtest_token` and
  `ravensight_playtest_run_id`, and the environment variables. A playtest
  run uses `pt-<runId>`, sends `X-Ravensight-Playtest` on every request and
  saves nothing; `Ravensight.isPlaytest`. The intent extras count only in a
  debuggable build or with the manifest meta-data
  `com.realityse.ravensight.ALLOW_PLAYTEST_INTENT` set to true.
* `Ravensight.sessionToken` for a game server's `joinToken`.
* `RavensightConfig.FEEDBACK_CATEGORIES` and local `invalid_category` and
  `invalid_rating` checks with no request.
* `RavensightConfig.RS_KINDS` and a `verboseLogging` warning for an unknown
  `rs_kind` or `rs_` key.
* `res/xml/ravensight_backup_rules.xml` and
  `ravensight_data_extraction_rules.xml` keep the SDK's prefs out of Auto
  Backup so the device id is per install.
* `Ravensight.VERSION` and a `User-Agent: ravensight-android/0.2.0` header.
* A Robolectric test suite for the Android layer
  (`./gradlew :ravensight:testDebugUnitTest`), run in CI.

### Fixed

* An opt-out or `setEnabled(false)` right after start no longer lets the
  settings check, the session and `game_started` go out first: each protocol
  step is its own worker message and re-checks the switch.
* A session `403 tracking_disabled` is the kill switch, cleared queue and
  `onTrackingDisabled("server")`, instead of a retry loop.
* `Retry-After` is honoured on `503` as well as `429`.
* A feedback `401` renews the session.
* A NaN or infinite number in event data is sent as `null` instead of failing
  every batch behind it.
* No exception inside the SDK can reach the worker looper.
* Suggestions and feedback make no request while tracking is off.
* After 30 minutes in the background, `game_exited` is one request on the old
  session, sent after that session's leftovers; if it fails it is dropped,
  never sent on the new session.
* `game_started` goes first in the queue, ahead of events tracked before the
  first foreground.
* A settings `429`, or `503` with `Retry-After`, waits and checks again
  (`rate_limited`).
* `maxQueueSize` and `maxBatchSize` below 1 are treated as 1.
* Event data is serialized inside `track()` on the caller's thread; data that
  cannot be serialized makes `track()` return false instead of blocking the
  queue.

## [0.1.0]

First public beta.

* Sessions against `POST /api/v1/session` with the publishable ingest key.
* Batched event delivery to `POST /api/v1/track/batch`, 50 events per batch.
* In memory offline queue capped at 500 events, oldest dropped first.
* Server kill switch read from `GET /api/v1/settings` at boot.
* Re authentication on `401` with the batch left queued.
* `Retry-After` support on `429`, exponential backoff from 10s to 5 minutes.
* Oversize batch splitting on `400`, halving down to a single event.
* Player feedback via `POST /api/v1/feedback`.
* Experimental suggestions fetch from `GET /api/v1/agent/suggestions`.
* 5 second flush timer plus a flush whenever the app leaves the foreground.
* Pure JVM protocol core with a JUnit suite, no emulator needed.
