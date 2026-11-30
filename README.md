# Ravensight for Android

Official Android SDK for [Ravensight](https://ravensight.io) player analytics.

Sessions, batched events, an in-memory queue, rate limit handling and a
server side kill switch, in one Kotlin library whose only dependency is
`androidx.lifecycle:lifecycle-process`.

* API base: `https://api.ravensight.io` (`/api/v1` is appended for you)
* Docs: https://ravensight.io/docs/
* Privacy: a random device id, no advertising identifier, a saved player opt-out (`Ravensight.setTrackingEnabled(context, false)`), an opt-in mode that saves and sends nothing before the player's yes (`consent = RavensightConsent.OPT_IN`), a reset (`Ravensight.resetDeviceId()`), no tracking permission prompt needed. The id is per install, and the saved opt-out stays on this device, once you merge the Auto Backup rules (see "Device id, privacy and Auto Backup"). What your store label can say: https://ravensight.io/docs/#privacy-label
* minSdk 24 (Android 7.0), Kotlin only
* Public builds: since 0.3.0, `gt_pub_` keys, inert without a key, opt-in consent, a distribution label, `rs_event_id` on every event and an 8 KB event cap (see "Public builds")

## Verification status

Tested with `./gradlew :core:test :ravensight:testDebugUnitTest :ravensight:assembleRelease`
on JDK 17.0.19 and Gradle 8.10.2: 59 plain JVM tests drive the protocol core,
and 68 Robolectric 4.14.1 tests (Android API 34 runtime) drive the Android
layer with a fake transport, a fake clock and a manual worker queue. 25 of
them cover the 0.3.0 public build rules (see "Public builds").

It has **not** yet been verified on a device or an emulator, and the real
`ProcessLifecycleOwner` foreground and background signals are not covered by
the tests (the tests call the same entry points directly). Read the code
before you ship it in a release build, and please open an issue with anything
you hit.

## Install

Add JitPack to your repositories (`settings.gradle.kts`):

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

Then add the dependency (`app/build.gradle.kts`):

```kotlin
dependencies {
    implementation("com.github.Reality-Software-Entertainment.ravensight-android:ravensight:v0.7.0")
}
```

The library declares the `INTERNET` permission for you via manifest merging.

## Quickstart

Initialize once, from your `Application`, with your publishable ingest key
(`gt_live_...`) from the Ravensight dashboard:

```kotlin
import com.realityse.ravensight.Ravensight

class MyGameApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Ravensight.initialize(this, "gt_live_your_key")
    }
}
```

That is the whole setup. Nothing touches the network until the app first
comes to the foreground. Then the SDK queues `game_started`, reads the
server kill switch, opens a session, and flushes queued events every 5
seconds, as soon as 50 are waiting, and whenever the app leaves the
foreground.

Then track from anywhere, on any thread:

```kotlin
Ravensight.track("level_completed", mapOf(
    "level" to 3,
    "deaths" to 1,
    "seconds" to 74.5,
))
```

Prefer full control? Pass a config and a listener:

```kotlin
Ravensight.initialize(
    this,
    RavensightConfig(
        ingestKey = "gt_live_your_key",
        gameVersion = "1.2.0",
    ),
    object : RavensightListener {
        override fun onSessionReady() { Log.i("Game", "analytics up") }
        override fun onStatusChanged(reason: String?) { Log.i("Game", "analytics: ${reason ?: "ok"}") }
        override fun onFeedbackSubmitted() { showThanksToast() }
    },
)
```

Player feedback, with one of the six categories in
`RavensightConfig.FEEDBACK_CATEGORIES` (`bug`, `suggestion`, `complaint`,
`praise`, `playtest`, `other`) and an optional rating from 1 to 5:

```kotlin
Ravensight.submitFeedback("More checkpoints in the cave, please", "suggestion", 4)
```

A category outside the list fails with `invalid_category`, and a rating
other than 0 (omitted) or 1 to 5 fails with `invalid_rating`, both on
`onFeedbackFailed` and without a request.

## API

Everything game code needs is on the `Ravensight` object. Every call is non
blocking, safe from any thread, and never throws.

| Call | What it does |
| --- | --- |
| `Ravensight.initialize(context, ingestKey)` | Starts the SDK. Also takes a `RavensightConfig` and a `RavensightListener`. |
| `Ravensight.track(name, data)` | Queues an event. `data` is optional. Returns false for a blank name or when tracking is off. |
| `Ravensight.trackPurchase(amount, currency, itemType, itemId, cart, transactionId, extra, eventName)` | Typed purchase event. See "Typed events". |
| `Ravensight.trackResource(flow, resource, amount, itemType, itemId, extra, eventName)` | Typed resource event, `source` or `sink`. |
| `Ravensight.trackProgression(status, p1, p2, p3, score, extra, eventName)` | Typed progression event: `start`, `complete` or `fail`. |
| `Ravensight.trackError(severity, message, stack, extra, eventName)` | Typed error event. |
| `Ravensight.samplePositions(provider)` / `stopSamplingPositions()` / `isSamplingPositions` | Sends where the player is every few seconds for Level heatmaps, once the studio turns it on. See "Sampled positions". |
| `Ravensight.flush()` | Asks for an immediate flush. After a refused key it makes exactly one more attempt. |
| `Ravensight.submitFeedback(message, category, rating)` | Posts player feedback. Outcome arrives on the listener. |
| `Ravensight.fetchSuggestions()` | EXPERIMENTAL. AI generated design suggestions for your game, via the listener. An empty list, with no request, while tracking is off. |
| `Ravensight.setTrackingEnabled(context, bool)` | The player's choice, saved across launches. Callable before `initialize`. |
| `Ravensight.isTrackingEnabled(context)` | The player's saved choice. |
| `Ravensight.resetDeviceId()` | New random id, saved; clears the queue and ends the session. Returns the new id. `resetDeviceId(context)` also works before `initialize`. |
| `Ravensight.identify(accountId)` / `resetIdentity()` / `isIdentified` | Links this device to your game's own account after sign-in, and forgets it on sign-out. See "Identify players who sign in". |
| `Ravensight.setCampaignLink(id)` | Passes the `rs_link` id of the App Link or deep link that brought the player. Returns false for anything but a link id. Callable before `initialize`. See "Campaign links". |
| `Ravensight.setEnabled(bool)` | The game's own switch, like `RavensightConfig.enabled`. Not saved. Callable before `initialize`. |
| `Ravensight.statusReason` | Why the SDK is not delivering, or null. See "Status and failures". |
| `Ravensight.sessionToken` | The current session token, or null until a session opens. |
| `Ravensight.isReady` | True while a session token is held. |
| `Ravensight.isEnabled` | True while events are accepted. |
| `Ravensight.isPlaytest` | True in a Ravensight Playtest run. |
| `Ravensight.deviceId` | The anonymous id sent to the server. Null until the first Activity is created. |
| `Ravensight.setPlaytestContext(token, runId)` | Marks the run as a playtest run, if nothing else has. |
| `Ravensight.setListener(listener)` | Replaces the listener at any time. |

Event values can be strings, numbers, booleans, nulls, nested maps or lists;
anything else is sent as its `toString()`. They are serialized with the
platform's bundled `org.json` inside `track()`, on the calling thread, so
later changes to your map do not affect the event, and data that cannot be
serialized (a map that contains itself, say) makes `track()` return false
with a warning. A NaN or infinite number is sent as `null`.

One background `HandlerThread` owns the queue and the network, and listener
callbacks are delivered on the main thread.

## Configuration

| `RavensightConfig` field | Default | Meaning |
| --- | --- | --- |
| `ingestKey` | required | Your publishable `gt_live_...` key, or a `gt_pub_...` public key. A blank key makes the SDK inert for the run with `no_key` (see "Public builds"). |
| `apiUrl` | `https://api.ravensight.io` | Only change this if you self host. Whitespace and trailing slashes are trimmed, `/api/v1` is appended when omitted, and empty means the default. |
| `gameVersion` | empty | Empty uses your app's `versionName`. |
| `maxQueueSize` | `500` | Queue cap. Oldest events are dropped first. |
| `flushIntervalMs` | `5000` | Flush timer period. `0` flushes only on demand, at 50 queued and on background. |
| `requestTimeoutMs` | `15000` | Per request connect and read timeout. |
| `trackLifecycleEvents` | on | Sends the two automatic events, `game_started` and `game_exited`. |
| `trackPauseEvents` | off | Opt-in: also sends `game_paused` and `game_resumed`. |
| `sessionTimeoutMs` | `1800000` | How long the app may stay in the background before the session ends (30 minutes). |
| `flushOnBackground` | on | Flushes every time the app leaves the foreground. |
| `verboseLogging` | off | Logs SDK activity to Logcat under the `Ravensight` tag, and warns about reserved `rs_` keys. |
| `performance` | off | Opt-in health sampling: frame rate once per second, one `health` event per session on background entry. See "Typed events". |
| `enabled` | on | False starts switched off: no request of any kind until `setEnabled(true)`. Never saved. |
| `playtestToken` | null | Ravensight Playtest run token. Normally read from the launch intent instead. |
| `playtestRunId` | null | Ravensight Playtest run id, paired with the token. |
| `optional` | off | Silences the one warning a blank `ingestKey` logs. |
| `consent` | `OPT_OUT` | `RavensightConsent.OPT_IN` saves nothing, creates no device id and sends nothing until `setTrackingEnabled(context, true)`. See "Public builds". |
| `persistQueue` | on | Keeps unsent events in a file, so they are sent on the next launch (see "How delivery works"). |
| `sendDeviceInfo` | on | Sends `Build.MODEL` and `Build.VERSION.RELEASE` on the session (see "Device id, privacy and Auto Backup"). |
| `distribution` | null | A short label for where this build was distributed, such as `"play-store"`, sent when a session opens. At most 40 characters, no control characters; anything else is ignored with one warning. |
| `captureErrors` | on | Automatic error capture: crashes, and on API 30 and later native crashes and ANRs. See "Automatic error capture". `trackError` works either way. |

## About your ingest key

The `gt_live_...` key is publishable. It is safe to ship inside a build: it
can open sessions, read the tracking kill switch and read this game's design
suggestions. It cannot read analytics, read feedback or touch your account.
Rotate it from the dashboard at any time.

## Automatic events and sessions

The SDK sends exactly two automatic events, and only while tracking is on:

* **`game_started`**, once per session, stamped at the moment the app came to
  the foreground and put first in the queue. A process started in the
  background (a push message, a broadcast, a scheduled job) sends nothing and
  opens no session until the app first comes to the foreground. A game that
  starts switched off and is enabled later in the run sends it then, once.
* **`game_exited`**, once per session, stamped with the time the app went to
  the background.

Android gives a game no reliable signal that it is about to be closed, so a
session ends by time in the background, through `ProcessLifecycleOwner`
(which already ignores a rotation or another configuration change):

* **Going to the background** flushes the queue and saves a small marker
  (the session token, its expiry and the background time) in the SDK's
  `SharedPreferences`. No event is sent.
* **Coming back within 30 minutes** (`sessionTimeoutMs`) continues the same
  session, and nothing is sent.
* **Coming back after 30 minutes or more** sends `game_exited`, stamped with
  the background time, once on the old session (if that request fails it is
  dropped, never moved to the new session), then starts a new session with a
  new `game_started`.
* **A cold launch after the player swiped the app away** finds the marker and
  sends that session's `game_exited` once, before anything else, if the
  player has not opted out and the session has not expired. The marker is
  deleted whatever the answer, and the request is not retried.

`game_paused` and `game_resumed` are not sent unless you set
`trackPauseEvents = true`.

## Levels and deaths

Property keys starting with `rs_` are reserved for Ravensight. `rs_kind` says
what an event means for the level funnel, whatever you name the event, and
must be one of `RavensightConfig.RS_KINDS`: `level_start`, `level_complete`,
`death` or `none` (the typed events and sampled positions set their own).

```kotlin
Ravensight.track("cave_entered", mapOf("level" to "cave", "rs_kind" to "level_start"))
Ravensight.track("player_fell", mapOf("level" to "cave", "rs_kind" to "death"))
Ravensight.track("cutscene_started", mapOf("rs_kind" to "none")) // not a level start
```

With `verboseLogging = true` the SDK warns once per event and key about an
`rs_kind` outside that list or an `rs_` key Ravensight does not read. It never
throws and still queues the event.

### Sampled positions

`Ravensight.samplePositions(provider)` sends where the player is every few
seconds, so Level heatmaps can show where players spend their time, not only
where they die or quit. The provider returns a `RavensightPosition` with `x`
and `y` in your game's own units and the level's name, or `null` when there
is nothing to sample (a menu, a cutscene, a loading screen). The SDK calls it
on the main thread; if your game state lives on a render thread, return a
value that thread publishes.

```kotlin
Ravensight.samplePositions {
    if (inMenu) null else RavensightPosition(player.x.toDouble(), player.y.toDouble(), levelName)
}
```

Sampling is off by default. Nothing is sent until the studio turns it on in
the game's settings and picks how often (every 2, 5, 10, 30 or 60 seconds).
The SDK reads the interval from the server when it starts and when it opens
a session, so a change reaches builds already shipped, and turning it off
stops the samples. `Ravensight.stopSamplingPositions()` stops it from the
game's side.

Each sample is one `rs_position` event with `rs_kind` `position`, and it is
one event on the event meter like any other. At 5 seconds an hour of play is
720 events. The SDK sends at most 3,600 samples a session, nothing without
consent or while tracking is off, and nothing while the app is in the
background. A provider that throws, or returns a coordinate that is not
finite or a blank level, sends nothing and logs one warning; it never breaks
the game.

## Typed events

The four helpers below only build the reserved `rs_` properties and call
`Ravensight.track`, so queueing, batching, retries, opt-out and the playtest
path are unchanged, and each returns what `track` returns. Every helper takes
an optional `extra` map, merged first so the reserved keys win, and an
optional `eventName`. They never throw on bad input: a wrong value becomes an
event the server flags with `rs_invalid`, which shows on the Implementation
health card.

Purchase. `amount` is whole minor units (499 is 4.99), as an integer or a
string of digits. `currency` is upper-cased. The default event name is
`purchase`.

```kotlin
Ravensight.trackPurchase(499, "usd", "bundle", "starter_pack", transactionId = "txn_1001")
```

Resource. `flow` is `source` or `sink`, `amount` is a number. The default
event name is `resource_source` or `resource_sink`.

```kotlin
Ravensight.trackResource("source", "gold", 25, itemType = "quest", itemId = "q12")
```

Progression. `status` is `start`, `complete` or `fail`. The default event name
is `progression_start`, `progression_complete` or `progression_fail`.

```kotlin
Ravensight.trackProgression("complete", "world1", "cave", score = 1200)
```

Error. `severity` is `debug`, `info`, `warning`, `error` or `critical`. The
message is cut to 200 characters and the stack to 2000. The default event
name is `error`.

```kotlin
Ravensight.trackError("error", "save failed", stack = Log.getStackTraceString(e))
```

Health sampling is opt-in. With `performance = true` the SDK counts frames
with a `Choreographer` callback while the app is in the foreground, keeps one
frames per second sample each second (a reservoir of at most 600), and sends
exactly one `health` event per session when the app first goes to the
background, because Android has no exit callback. It carries the median and
10th percentile fps, the used heap in MB from `Runtime`, and the milliseconds
from process start to `initialize`. Nothing is sent if no sample was taken.

```kotlin
Ravensight.initialize(this, RavensightConfig(ingestKey = "gt_live_...", performance = true))
```

## Automatic error capture

On by default, with no code. Each captured error is one ordinary `error`
event on your event meter, and spend is bounded on the device.

What is captured:

* **Crashes.** The SDK chains `Thread.setDefaultUncaughtExceptionHandler`.
  On an uncaught exception it writes the crash to app-private storage
  (`noBackupFilesDir`, never backed up) synchronously, then calls the
  handler that was there before, so your app crashes exactly as it would
  without Ravensight. The next launch sends it: `rs_source` `crash`,
  `rs_severity` `critical`, the exception's class as `rs_error_type`, its
  message and the start of its stack.
* **Native crashes and ANRs**, on Android 11 (API 30) and later. At launch
  the SDK reads `ActivityManager.getHistoricalProcessExitReasons` and
  reports each `REASON_CRASH_NATIVE` and `REASON_ANR` exit newer than the
  last one it looked at, once, as `rs_source` `crash` with `rs_error_type`
  `REASON_CRASH_NATIVE` or `REASON_ANR` and the platform's short
  description. No tombstone or trace is read. The first look on an install
  only records where to start. Below API 30 this is skipped.

When it runs: only with an ingest key, with the player's consent, with
`captureErrors` on and while your game's Error capture switch in the
dashboard is on. The switch arrives with the settings and session answers;
until then at most 5 captures wait in memory and are sent once the answer
says on, or discarded unsent if it says off. An opt-out or
`resetDeviceId` deletes every stored crash, from every process of the app.
Crash records are kept per process; a record of a process the app no longer
declares, or one older than 30 days, is deleted unsent at launch. The SDK's own worker thread and
its own requests are never captured.

Limits per session: 30 captures, 3 per error (type, message pattern and
first frame of your code), 10 with a trail, and at most 6 a minute. Over a
limit the capture is dropped on the device. On a full queue your gameplay
events keep their place and captures are dropped first.

What is never sent: before queueing, the SDK replaces emails with
`[email]`, bearer tokens, JWTs, `gt_` keys and long runs that look like
secrets with `[token]` (a run of 32 or more characters is kept only as a
code name, such as a method after `.`, or a file path that starts with `/`
or ends in a real extension, every part under 32 characters), IP addresses with `[ip]` (IPv6 short forms
too: `::1`, `fe80::1`, `::ffff:1.2.3.4`) and home directories (the
whole name, spaces included) with `~`, and drops a URL's query, fragment and any user and password, even
when the URL is joined to the word before it. The message is cut to 200
characters and the stack to 2,000. Text you pass to `trackError` is sent as
you wrote it and scrubbed by the server.

The trail. When your game's trail switch is on, the SDK keeps the last 20
lines in memory: each event your code tracks and each `Ravensight.log`
call, as `+<ms since session start> <level> <text>`, scrubbed and cut to
120 characters. A crash carries the trail with it, and it is never sent on its own.
The trail is written to disk only inside a pending crash record: already
scrubbed, in app-private `noBackupFilesDir`, only while the trail switch is
on, and deleted when the next launch picks the record up for sending or on
an opt-out. If the switch is off by the time it is sent, the trail is
left out. The SDK cannot read your
app's Logcat output, so `Ravensight.log` is the way to add context:

```kotlin
Ravensight.log("info", "entered level 3")
```

To turn capture off for a build:

```kotlin
Ravensight.initialize(this, RavensightConfig(ingestKey = "gt_live_...", captureErrors = false))
```

## Status and failures

`Ravensight.statusReason` is null while delivery is healthy, and otherwise one
of the reasons every Ravensight SDK uses. `RavensightListener.onStatusChanged`
is called whenever it changes.

| Reason | What happened | What the SDK does |
| --- | --- | --- |
| `no_key` | `initialize` was given a blank ingest key. | Inert for the run: nothing saved, no worker thread, no request, no lifecycle callback. One warning unless `optional = true`. |
| `disabled` | `enabled = false`, `setEnabled(false)`, the player's saved opt-out, or, with `consent = OPT_IN`, no yes yet. | Nothing touches the network. |
| `invalid_key` | A `401`, or a `403` other than the ones below. | Logs one warning, `Ravensight: ingest key refused (invalid_key), sending stopped for this run. Check your gt_live_ or gt_pub_ key.` On the settings check or a session open the run ends: the queue is cleared and nothing is retried, not even by `flush()`. On a batch or another endpoint, automatic sending stops and `flush()` makes one more attempt. |
| `tracking_disabled` | The kill switch is on for your game (`GET /settings` or a `403 tracking_disabled`). | Clears the queue and sends nothing more this run. `onTrackingDisabled("server")`. |
| `offline` | The network was unreachable or timed out, or a batch answered `5xx`. | Keeps events and retries after 10 seconds, doubling to 5 minutes, each wait multiplied by a random factor in [0.5, 1). |
| `rate_limited` | `429`, or `503` with `Retry-After`, from the settings check, the session or a batch. | Waits exactly `Retry-After`, then retries. |
| `session_failed` | Opening a session failed another way, or a playtest token was refused or arrived without a run id. | Retries with backoff; a playtest refusal stops the run. |
| `playtest_job_closed` | The playtest job this run belongs to has closed. | Clears the queue and sends nothing more this run. |

## Public builds

For a game whose build or source anyone can download (an open source
project, a demo on a public page, an APK shared with testers):

* **Use a public key.** Create a `gt_pub_...` key in the dashboard. It can
  open sessions and send events under the limits its policy sets (event
  names, origins, versions, sizes), and nothing else.
* **Inject it at build time, never commit it.** For example from a Gradle
  property (`ravensightKey` in `~/.gradle/gradle.properties`, or
  `-PravensightKey=...` in CI) into `BuildConfig`, so a fork or a clone
  builds without one:

  ```kotlin
  // app/build.gradle.kts
  android {
      buildFeatures { buildConfig = true }
      defaultConfig {
          buildConfigField("String", "RAVENSIGHT_KEY", "\"${providers.gradleProperty("ravensightKey").getOrElse("")}\"")
      }
  }
  ```

* **Without a key the SDK is inert.** `initialize` with a blank key saves
  nothing in `SharedPreferences`, starts no worker thread, registers no
  lifecycle callback and makes no request. `track` returns false,
  `isEnabled` is false and `statusReason` is `no_key`. It logs one warning;
  set `optional = true` to silence it. `resetDeviceId()` forgets any saved
  id and returns `""`.
* **Opt-in mode.** With `consent = RavensightConsent.OPT_IN` nothing
  happens before the player's yes: no device id is created, no settings
  check is made and no session opens. Events tracked before the yes are
  dropped, not held for later (`track` returns false).
  `setTrackingEnabled(context, true)` is the yes: it is saved synchronously
  in the SDK's `SharedPreferences` (`tracking_opt_in`, beside the opt-out),
  creates the device id and starts the SDK; events tracked right after it
  are queued while the settings check runs. `setTrackingEnabled(context,
  false)` withdraws it and keeps the device id; `resetDeviceId()` is the
  separate "forget me", and before a yes it forgets the saved id without
  making a new one. Called before `initialize`, `setTrackingEnabled` does
  not know the mode yet and saves the choice both ways. The default,
  `OPT_OUT`, behaves as 0.2.0 did.
* **Distribution.** `distribution = "itch"` (or `"play-store"`, or your
  own label, at most 40 characters) is sent when a session opens, so the
  dashboard can tell builds apart.

```kotlin
Ravensight.initialize(
    this,
    RavensightConfig(
        ingestKey = BuildConfig.RAVENSIGHT_KEY,
        optional = true,                      // a build without a key is fine
        consent = RavensightConsent.OPT_IN,   // ask first
        distribution = "public-demo",
    ),
)

// Later, from your consent screen:
Ravensight.setTrackingEnabled(context, playerSaidYes)
```

What 0.3.0 adds to every build, public or not:

* **`rs_event_id`.** Every event's data carries one, so the server can
  drop a resend it already has. It is the first 16 characters of the
  device id (a random 16 hex character value for this launch when the
  event is tracked before the first Activity, when the id is not known
  yet), the start time in hex, 8 hex characters from `SecureRandom` minted
  once per launch, and a counter, for example
  `dev_3f9c0a1b2c3d-6720f1a0-9b1e44c2-12`. It always matches
  `^[A-Za-z0-9_-]{1,64}$`, is written into the event when it is tracked,
  and a resend after a failure, or from the queue file on a later launch,
  carries the same ids. A value of your own under that key is replaced.
* **An 8 KB event cap.** An event whose data is larger than 8,192 bytes as
  JSON (an error event's message, stack and trail counted one byte a
  character, as the server counts) is dropped when tracked, never sent: `track` returns false, one
  warning is logged for the run and `onFlushFailed("event_too_large")` is
  called for each.
* **A refused key ends the run** (see `invalid_key` under "Status and
  failures").
* **Retry jitter.** A retry wait without a `Retry-After` is multiplied by a
  random factor in [0.5, 1); a `Retry-After` is still obeyed exactly.

## How delivery works

The SDK follows the Ravensight delivery contract, so an event survives a
lost connection, a crash, a kill and a build update.

* **Batching.** Up to 50 events per request, the server hard limit. A flush
  keeps sending batches until the queue drains. A request goes out on the 5
  second timer, as soon as 50 events are waiting, on `flush()` and when the
  app goes to the background, never one per `track()`.
* **Queue.** Up to `maxQueueSize` (500 by default). Past that the oldest are
  dropped so the newest are kept, except that the oldest automatic error
  capture always goes first, and a capture never pushes out a gameplay
  event (with no capture queued, an incoming capture is dropped). Gameplay
  events, your own `trackError` included, queue ahead of automatic
  captures.
* **Persisted queue.** On by default (`persistQueue`). Unsent events are
  kept in `ravensight/queue-<16 hex>.json` in the app's private files
  directory (64-bit FNV-1a of the ingest key), queue format version 2,
  written atomically within about a second of a change, right after every
  answer, and on every background; deleted when the queue is empty, the
  player opts out or the device id is reset. The next launch reads it and
  sends what is left. Events older than 89 days are dropped when it is
  read. Never used during a playtest run. Excluded from Auto Backup by the
  shipped rules. An error's trail is never written to it.
* **Original session, build and platform.** Each event carries its own
  timestamp in milliseconds, set when it was tracked, and the `origin` the
  session answer gave (an opaque signed stamp of that session, build and
  platform). An event sent under a later session carries that origin, so
  the server files it under the run it happened in. The stamp is kept only
  in the queue file, never logged or sent anywhere else.
* **Answers.** An event leaves the queue on a `2xx`, or when it is refused:
  a `400` with an `index` drops that event; `400 batch_too_large` and `413`
  halve the batch, down to one event, which is then dropped; any other `400`
  drops the request's events. A `401` (including `signature_required`,
  `signature_invalid` and `signature_expired`) opens a new session once and
  resends with the same ids; a second `401` in a row waits for the backoff.
  A `403` on a batch stops sending and keeps the events, on disk, for the
  next launch. A `415` on a compressed body resends uncompressed. A `429`,
  or `503` with `Retry-After`, waits exactly `Retry-After`; `flush()` never
  cuts it short, though it does cut an ordinary backoff short.
* **Compression.** A batch body of 1,024 bytes or more is sent gzip
  compressed (`Content-Encoding: gzip`).
* **Signed requests.** When the session answer carries `signing` (public
  `gt_pub_` keys), every batch is signed: `X-Ravensight-Timestamp` and
  `X-Ravensight-Signature: v1=<HMAC-SHA256>` over the uncompressed body,
  with the device clock corrected by the server's time. The secret is kept
  in memory only. Signing proves the request came from code holding that
  session's secret; it does not prove the build is unmodified.

## Opt-out and reset

```kotlin
// An "Analytics" switch in your settings screen: remembered across launches.
fun setAnalytics(context: Context, on: Boolean) {
    Ravensight.setTrackingEnabled(context, on)
}

// A "Forget me" button: a fresh random identity from now on.
fun forgetMe() {
    Ravensight.resetDeviceId()
}
```

`setTrackingEnabled` writes the choice synchronously, so it can run before
`initialize`; the SDK reads it at start, and a saved opt-out wins over
`enabled = true`. Turning it off clears anything queued and stops sending.

If your game asks for consent before any analytics, use the opt-in mode:
nothing is saved or sent before the player's yes, and the yes is
remembered across launches (see "Public builds"):

```kotlin
Ravensight.initialize(this, RavensightConfig(ingestKey = "gt_live_your_key", consent = RavensightConsent.OPT_IN))
// later, once the player has agreed
Ravensight.setTrackingEnabled(context, true)
```

Starting with `enabled = false` and calling `setEnabled(true)` still works,
but it is not saved, so the game has to remember the answer itself.

## Identify players who sign in

If your game has its own sign-in, tell Ravensight who signed in so one person
on two devices, or before and after sign-in, counts as one player:

```kotlin
Ravensight.identify(account.analyticsId)   // after your sign-in succeeds: a random id stored with the account
Ravensight.resetIdentity()                 // on sign-out
```

- **What is sent.** Only a hash of the id, keyed with a salt that belongs to
  your game, and the session token, once per session. The raw id and any
  email are never sent and never saved. The same account in two games gives
  two unrelated ids.
- **Pass a random, high-entropy id**, such as a random UUID
  (`UUID.randomUUID().toString()`) or a random analytics id you make once for
  each account and store with it, never a sequential database key, an email,
  a name or a platform handle. Your game's salt reaches every copy of the
  game, so anyone could hash 1, 2, 3 and onward and match a guessable id; a
  random one cannot be guessed. The hash is still a pseudonymous identifier
  for the player: declare it in your game's privacy notice and your Play data
  safety answers. `identify` returns false, logs one
  warning and does nothing for an id that is null, empty, longer than 256
  UTF-8 bytes or contains `@`. It never throws. The id is used exactly as
  given, never trimmed.
- **It lasts.** The hash is saved beside the device id (`ravensight/identity`
  in `SharedPreferences`, left out of backups by the same rules) and each
  later session is identified with no call. Calling `identify` again with
  the same account does nothing.
- **Sign-out.** `resetIdentity()` forgets the saved identity and switches to
  a fresh device id, like `resetDeviceId()`, so the next player on this
  device is not counted as the last one. Identifying a different account
  does this first on its own. `resetDeviceId()` alone keeps the identity.
- **Consent.** Without a key, or with `consent = OPT_IN` before the player's
  yes, the id is held in memory only and nothing is sent.
  `setTrackingEnabled(context, false)` forgets the identity.
- **Usage.** Each identified session is one event on your usage. Identify
  never enters the event queue and runs on its own thread, so it never
  delays your events. A playtest run never identifies.

Your store privacy form: a game that calls `identify` links Ravensight data
to the player's account, so declare the data types as linked to the player
(and a User ID).

## Campaign links

A Ravensight campaign link (`https://go.ravensight.io/...`) that points at
your own https page adds `rs_link=<link id>` to the address it redirects to.
When that page opens your app as an App Link, pass the `rs_link` value to
the SDK. The player and the session are then counted on the Campaign links
page, by link, and the players it brought open in Player insights.

```kotlin
// In the Activity your App Link opens: a cold start, and a link that
// arrives while the app is already open.
override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    Ravensight.setCampaignLink(intent?.data?.getQueryParameter("rs_link"))
}

override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    Ravensight.setCampaignLink(intent.data?.getQueryParameter("rs_link"))
}
```

From Java:

```java
Uri data = getIntent().getData();
Ravensight.setCampaignLink(data != null ? data.getQueryParameter("rs_link") : null);
```

If your app already reads the install referrer, or resolves a deferred deep
link, and finds an `rs_link` value there, pass that value the same way.

- **Once.** The id goes as `campaignLink` with the next session the SDK
  opens, so call it as soon as your link handler runs. Before `initialize`
  is fine: the id is held for this process and goes with the first session.
  A session that fails to open keeps it for the next attempt; later sessions
  do not send it unless you call again.
- **Only a link id.** `setCampaignLink` returns false and changes nothing
  for anything but 24 hex characters, null included. It never throws. A
  valid call replaces one still waiting. The server keeps it only when it
  names a link of the same game, and never refuses or slows a session
  because of it.
- **Nothing stored.** The id is held in memory only, never saved. It is one
  you created, not personal data, and nothing else from the address is read.
- **Same rules.** Without a key nothing is sent. With `consent = OPT_IN` it
  waits and goes with the first session after the player's yes. An opted
  out or stopped player sends nothing, and a playtest run never sends it.

Needs SDK 0.6.0 or later.

## Telling players

You do not need a permission prompt, but saying what the game sends is good
manners. A paragraph your game can show, in a settings screen or on its
store page:

> This game sends anonymous gameplay events (what happens in the game, never
> who you are) to Ravensight so we can improve it. You can turn this off in
> Settings at any time.

The toggle behind "turn this off" is the `setAnalytics` example above, and
the "Forget me" button is `resetDeviceId()`.

## Device id, privacy and Auto Backup

The SDK generates a random device id (`dev_` plus 32 hex characters, from 16
bytes of the platform's secure random source) when the first Activity is
created, and stores it in `SharedPreferences` under `ravensight/device_id`.
An existing id is never rewritten. With `consent = OPT_IN` it is created at
the player's first yes, not before, and without a key it is never created. No hardware identifier, advertising id,
IP based fingerprint or personal data is collected by the SDK itself. Only
the events you choose to send leave the device, plus two device fields on
the session (turn them off with `sendDeviceInfo = false`):

| Field | What | Source |
| --- | --- | --- |
| `device.model` | the model name, such as `Pixel 7`, never a serial; a Meta Quest headset (Horizon OS) is sent as `Meta Quest 3` | `Build.MODEL`, prefixed with `Meta` when `Build.MANUFACTURER` is `Oculus` or `Meta` |
| `device.osVersion` | the Android version only, such as `14` | `Build.VERSION.RELEASE` |

No GPU name is sent. Country is never sent by the SDK. Each value is
trimmed, kept to printable characters and cut to 128 characters. Neither
needs a permission. When you call `setCampaignLink`, one session also
carries that link id (see "Campaign links"); it is never saved.

Android's Auto Backup copies `SharedPreferences` to the player's cloud
backup by default, which would carry the id to a new phone or across a
reinstall. The library ships two rule files that leave the SDK's
`ravensight.xml` out. Point your app's manifest at them:

```xml
<application
    android:fullBackupContent="@xml/ravensight_backup_rules"
    android:dataExtractionRules="@xml/ravensight_data_extraction_rules"
    ... >
```

If your app already has its own rule files, add these lines to them instead:

```xml
<!-- in your fullBackupContent file -->
<exclude domain="sharedpref" path="ravensight.xml" />
<exclude domain="file" path="ravensight/" />

<!-- in your dataExtractionRules file, inside both <cloud-backup> and <device-transfer> -->
<exclude domain="sharedpref" path="ravensight.xml" />
<exclude domain="file" path="ravensight/" />
```

A game that sends gameplay events and nothing else can declare Device ID and
Product Interaction as not linked to the player and not used for tracking,
and needs no tracking permission prompt. With `setTrackingEnabled` wired to a
setting, collection is optional for the player, and `resetDeviceId` is a
deletion path for this install's identity. The row by row answers for the
App Store and Google Play forms are at https://ravensight.io/docs/#privacy-label.

## Session hand-off to a game server

`Ravensight.sessionToken` is the current session token, or null until a
session opens. A game server can pass it to Ravensight as `joinToken` to add
server events to this player's session. The SDK never computes a session id
itself.

## Playtest

When Ravensight Playtest drives an Android build, the run is identified by a
token and a run id. The SDK reads them from, first found wins:

1. `RavensightConfig(playtestToken = ..., playtestRunId = ...)` or
   `Ravensight.setPlaytestContext(token, runId)`;
2. the string extras `ravensight_playtest_token` and
   `ravensight_playtest_run_id` on the first Activity's launch intent (call
   `initialize` from `Application.onCreate` so the SDK sees that Activity):

   ```bash
   adb shell am start -n com.example.game/.MainActivity \
     -e ravensight_playtest_token T -e ravensight_playtest_run_id R
   ```

3. the environment variables `RAVENSIGHT_PLAYTEST_TOKEN` and
   `RAVENSIGHT_PLAYTEST_RUN_ID`, as a last resort.

Any app on a device can launch your Activity with extras, and a playtest run
ignores the player's opt-out, so the SDK honours the intent extras only in a
debuggable build, or when your manifest opts in. A release build you want
playtested needs this inside `<application>`:

```xml
<meta-data
    android:name="com.realityse.ravensight.ALLOW_PLAYTEST_INTENT"
    android:value="true" />
```

Without it, a release build ignores the extras, logs one warning and runs as
an ordinary player build that respects the saved opt-out. Leave it out of the
build you ship to players. The gate reads the `android:debuggable` flag, so a
build shipped with `android:debuggable="true"` is treated as a debug build
and honours the extras.

In a playtest run the device id is `pt-<runId>`, held in memory and never
saved; every request carries the `X-Ravensight-Playtest` header; the
player's saved opt-out is ignored, and `setTrackingEnabled` and
`resetDeviceId` do nothing but log one line. A token without a run id never
runs as a real player: the SDK stops with `session_failed`. A closed job
stops the run with `playtest_job_closed`. A bad token only silences that run.

## Architecture

```
core/                                 pure Kotlin JVM, no Android imports
  RavensightCore.kt                   the whole protocol as a clock injected
                                      state machine: batching, backoff, 401,
                                      403, 429, 503, 400 splitting, the queue
  RavensightEventIds.kt               rs_event_id and the shared limits
ravensight/                           the Android library (com.realityse.ravensight)
  Ravensight.kt                       public API, HandlerThread worker,
                                      process lifecycle, sessions, playtest
  RavensightConfig.kt                 config and the listener interface
  RavensightHttp.kt                   HttpURLConnection transport and org.json glue
  res/xml/                            Auto Backup rules
```

`core` is a separate JVM module with no Android or transport imports, so a
stray Android type in the protocol layer is a compile error rather than a
surprise.

## Running the tests

```bash
./gradlew :core:test                    # protocol core, plain JVM
./gradlew :ravensight:testDebugUnitTest # Android layer, Robolectric
./gradlew :ravensight:assembleRelease   # the library itself
```

You need JDK 17 and an Android SDK with platform 35 (`ANDROID_HOME`, or
`sdk.dir` in `local.properties`). The first Robolectric run downloads the
Android runtime it simulates. No device or emulator is needed. CI runs all
three on pushes to `main` and on pull requests.

## License

MIT. Copyright 2026 Reality Software Entertainment.

## Remote configuration and experiments

Held release: the platform config endpoint must be deployed first. Config is
public game data, never secrets. A successful session schedules a config fetch
on the existing background worker using your existing ingest key.

```kotlin
val listener = object : RavensightListener {
    override fun onConfigReady(source: String) {
        val speed = Ravensight.getConfig("movement_speed", 4.0)
    }
}
Ravensight.initialize(applicationContext, config, listener)
Ravensight.fetchConfig() // Explicit refresh, concurrent requests deduplicate.
```

The readiness source is `network`, `cache` or `default`, delivered on the main
thread. Typed getters use your fallback on missing/mismatched values and return
copies of maps/lists. Boolean and string values are never coerced into numbers.
Config requests use the configured HTTP timeout. Invalid or offline responses
keep the last valid document; unchanged ETags are free and fresh responses use
one ordinary event. Keep safe defaults for first launch and offline play.

A single persistent cache is scoped to endpoint, key, device, platform and build.
Playtests never persist it. Consent/identity changes invalidate late responses.
Exposure: a fetch alone is not an exposure. The first `getConfig` call in a
run (any key) marks every experiment the last fetch assigned as exposed: one
`rs_exposure` event is queued then, and every event queued after it carries
`rs_exp_<key>` = `<variant>`. Events queued before carry no tag, and an event
stored offline keeps the tag it was queued with. An experiment missing from a
later fetch is no longer tagged. A well-formed `rs_exp_` value your game sets
itself is kept; a malformed one is replaced. A run is one launch of the app;
`resetDeviceId` starts a new one. Do not log or display the device id beside
config values: anyone holding the build's key and a device id can fetch that
device's config. No config access occurs while the
SDK is inactive or before the player's consent.

## Player Reports (0.3.1)

Version 0.3.1 adds `Ravensight.submitReport`. It requires an already-open
SDK session; `no_session` is returned without opening another session or sending
a report. The source is available at tag `v0.3.1`; JitPack builds the dependency
on demand. If that version is still building, wait for the artifact before adding
it to your game.

```kotlin
// Capture only the game area after the player chooses to attach an image.
val report = RavensightReport.fromBitmap(
    message = "The platform disappears here",
    screenshot = playerApprovedBitmap,
    category = "bug",
    metadata = mapOf("level" to 3),
)
Ravensight.submitReport(report) { result ->
    if (result.receipt != null) showReportSent()
    else showReportError(result.error) // Preserve `report` for an explicit retry.
}
```

You can supply encoded JPEG, PNG or WebP bytes with
`RavensightReport(message = "...", screenshotData = bytes)`, or omit the image
for an intentional text-only report. Images are limited to 1 MB and 4 million
pixels. The Bitmap helper encodes a bounded JPEG once; failed capture or upload
never silently submits text instead. Hide private UI before capture.

Callbacks run on the main thread. The report retains its ID, captured time,
image and scalar metadata for retry. Reuse the same object within its original
session; another session returns `report_session_changed` to avoid duplicate
usage. Do not recreate it automatically on errors. Identity changes, opt-out
and session expiry stop subsequent upload/finalization steps. A report still
processing returns `report_processing` after bounded polling; explicit retry
uses the same report. Capture timestamps expire after 24 hours.

Text reports use 1 event; screenshot reports use 20,001 events under the existing
Player Reports contract. Presigned storage uploads receive no SDK credentials.
Screenshot uploads only go to Ravensight's own file host (or today's storage
host until the switch). Any other upload address is refused before anything is
sent, with `invalid_upload`. The upload never follows a redirect: a redirect
answer is a failed upload (`upload_failed`).
The API does not capture the screen or invoke AI automatically.

Validation uses Robolectric native bitmap encoding/decoding plus stub API and
storage transports. Real device capture and a live storage upload remain release
checks; they are not claimed as tested here.

## Ads and attribution

```kotlin
// An impression with revenue, in micros of the currency: 0.0015 USD.
Ravensight.trackAdRevenue("admob", "rewarded", "level_end", "1500", "USD")

// From a mediation callback's values; the mediation SDK is never linked here.
Ravensight.trackAd(RavensightAd.fromAdMob(adValue.valueMicros, adValue.currencyCode, adSourceName, "rewarded", "shop"))
Ravensight.trackAd(RavensightAd.fromAppLovinMax(ad.revenue, ad.networkName, ad.format.label, ad.placement))
Ravensight.trackAd(RavensightAd.fromIronSource(data.revenue, data.adNetwork, data.adUnit, data.placement))
Ravensight.trackAd(RavensightAd.fromTopOn(info.publisherRevenue, info.currency, info.networkName, adType, scenario))

// Clicks, rewards and failures carry no revenue.
Ravensight.trackAd(RavensightAd("admob", "rewarded", "rewarded", placement = "level_end"))

// Where the install came from, once per install.
Ravensight.setAttribution(RavensightAttribution("store_referrer", campaign = "spring"))
```

* Revenue is a digit string of micros, never a float. A mediation double is
  turned into its decimal text and converted with `BigDecimal`, rounding
  half up (`RavensightAd.microsFromDouble`, `RavensightAd.microsFromDecimalString`).
* One currency per event, as the mediation SDK reported it. Never converted.
* Revenue is sent only on `shown`. Revenue without a three letter currency,
  or on another result, is refused locally and nothing is queued.
* Mediation format labels map to `banner`, `interstitial`, `rewarded`,
  `native`, `app_open` or `other` (`RavensightAd.mapFormat`).
* `setAttribution` sends one `rs_attribution` event per install and saves a
  flag beside the device id; `resetDeviceId` forgets it. Pass
  `Ravensight.deviceId` to an attribution partner as its customer user id if
  you use one.

The server must know the `rs_ad_` and `rs_attr_` keys before a public key
accepts them: use these helpers only with a server release that has them.

## Contributing

Install the local checks once per clone: `git config core.hooksPath .githooks`. The pre-push hook then runs this repository's tests before every push, with a time limit, and refuses the push if they fail. CI runs nightly and on demand, not on pushes or pull requests, so this hook is where a change is checked first.
