package com.realityse.ravensight

import com.realityse.ravensight.core.RavensightCoreConfig

/**
 * Configuration for [Ravensight.initialize]. Only the ingest key is required.
 */
class RavensightConfig @JvmOverloads constructor(
    /**
     * Your game's PUBLISHABLE ingest key (format: gt_live_..., or a
     * gt_pub_... public key for a build anyone can download), copied from
     * the Ravensight dashboard. Safe to ship inside your APK: it can open
     * sessions, read the tracking kill switch and read this game's design
     * suggestions. It cannot read analytics, read feedback or touch your
     * account. Blank makes the SDK inert for the run: see [optional].
     */
    val ingestKey: String,
    /**
     * Base URL. Only change this if you self host. Whitespace and trailing
     * slashes are trimmed and "/api/v1" is appended when omitted, so both
     * "https://api.ravensight.io" and "https://api.ravensight.io/api/v1/"
     * work. Empty means the default.
     */
    val apiUrl: String = DEFAULT_API_URL,
    /** Reported as the client's game version. Empty uses the app's versionName. */
    val gameVersion: String = "",
    /** Offline queue cap. Oldest events are dropped first past this. */
    val maxQueueSize: Int = RavensightCoreConfig.DEFAULT_QUEUE_CAP,
    /** Flush timer period. 0 disables the timer, flushing only on demand, at 50 queued and on background. */
    val flushIntervalMs: Long = 5_000L,
    /** Per request connect and read timeout. */
    val requestTimeoutMs: Int = 15_000,
    /**
     * When true (the default) the SDK sends the two automatic events:
     * game_started when a session begins in the foreground, and game_exited,
     * stamped with the time the app went to the background, once the app
     * has stayed in the background for [sessionTimeoutMs] (sent on return,
     * or on the next cold launch if the process was killed).
     */
    val trackLifecycleEvents: Boolean = true,
    /**
     * Opt-in: also send game_paused when the app goes to the background and
     * game_resumed when it returns within [sessionTimeoutMs]. Off by default.
     */
    val trackPauseEvents: Boolean = false,
    /**
     * How long the app may stay in the background before the session ends.
     * Default 30 minutes. Shorter backgrounds keep the same session.
     */
    val sessionTimeoutMs: Long = DEFAULT_SESSION_TIMEOUT_MS,
    /** When true (the default) the SDK flushes queued events every time the app leaves the foreground. */
    val flushOnBackground: Boolean = true,
    /**
     * Keep unsent events in a file in the app's private files directory, so
     * events tracked offline or just before a crash or a kill are sent on the
     * next launch, under the session, build and platform they were tracked in
     * (queue format version 2). On by default. Written within about a second
     * of a change, atomically, and on every background; deleted when the
     * queue is empty, the player opts out or the device id is reset. Events
     * older than 89 days are dropped when it is read. False keeps the queue in
     * memory only. Never used during a playtest run.
     */
    val persistQueue: Boolean = true,
    /**
     * Send Build.MODEL and Build.VERSION.RELEASE on the session (no
     * permission, no hardware identifier). On by default.
     */
    val sendDeviceInfo: Boolean = true,
    /**
     * Logs SDK activity to Logcat under the "Ravensight" tag, and warns about
     * an rs_kind outside [RS_KINDS] or an unknown rs_ key.
     */
    val verboseLogging: Boolean = false,
    /**
     * False starts the SDK switched off: no request of any kind until
     * [Ravensight.setEnabled] turns it on. Never persisted. The player's own
     * choice is [Ravensight.setTrackingEnabled], which is saved, and a saved
     * opt-out wins over enabled = true.
     */
    val enabled: Boolean = true,
    /**
     * Ravensight Playtest run token. Normally left null: the SDK reads it
     * from the launch intent extra "ravensight_playtest_token" or the
     * RAVENSIGHT_PLAYTEST_TOKEN environment variable.
     */
    val playtestToken: String? = null,
    /** Ravensight Playtest run id, paired with [playtestToken]. */
    val playtestRunId: String? = null,
    /**
     * True silences the one warning a blank [ingestKey] logs. Without a key
     * the SDK is inert either way: nothing is saved, no worker thread is
     * started, no request is made, no lifecycle callback is registered and
     * [Ravensight.statusReason] is "no_key". For a public build whose key is
     * injected at build time and may be absent.
     */
    val optional: Boolean = false,
    /**
     * Whether the player must say yes first. [RavensightConsent.OPT_OUT]
     * (the default) collects until the player opts out.
     * [RavensightConsent.OPT_IN] creates no device id and makes no request
     * until [Ravensight.setTrackingEnabled] is called with true; events
     * tracked before that yes are dropped, not held.
     */
    val consent: RavensightConsent = RavensightConsent.OPT_OUT,
    /**
     * A short label for where this build was distributed (for example
     * "play-store" or "itch"), sent on POST /session. At most 40 characters
     * with no control characters, surrounding whitespace trimmed; anything
     * else is ignored with one warning.
     */
    val distribution: String? = null,
    /**
     * Opt-in: sample the frame rate once per second with a Choreographer
     * frame callback while the app is in the foreground, and send one
     * "health" event per session when the app first goes to the background:
     * median and 10th percentile fps, used memory in MB and boot time in
     * milliseconds. Nothing is sent if no sample was taken. Off by default.
     */
    val performance: Boolean = false,
    /**
     * Automatic error capture, on by default. With a key and the player's
     * consent the SDK records an uncaught exception (the app still crashes
     * exactly as before) and sends it on the next launch, and on Android 11
     * (API 30) and later reports native crashes and ANRs from the platform's
     * exit records. Nothing is captured while the game's Error capture
     * switch in the dashboard is off. False turns all of it off for this
     * build; [Ravensight.trackError] keeps working either way.
     */
    val captureErrors: Boolean = true,
) {
    companion object {
        /** The bare host; "/api/v1" is appended by [normalizeApiUrl]. */
        const val DEFAULT_API_URL: String = "https://api.ravensight.io"

        const val DEFAULT_SESSION_TIMEOUT_MS: Long = 1_800_000L

        /** The six feedback categories the server accepts. */
        @JvmField
        val FEEDBACK_CATEGORIES: List<String> =
            listOf("bug", "suggestion", "complaint", "praise", "playtest", "other")

        /** Values the reserved rs_kind event property accepts: the level kinds, the five typed kinds and sampled positions. */
        @JvmField
        val RS_KINDS: List<String> = listOf(
            "level_start", "level_complete", "death", "none",
            "purchase", "resource", "progression", "error", "health", "position",
        )

        /**
         * Trims whitespace, strips every trailing "/", strips a trailing
         * "/api/v1", then appends "/api/v1". Empty means the default host.
         */
        @JvmStatic
        fun normalizeApiUrl(url: String): String {
            var raw = url.trim().trimEnd('/')
            if (raw.endsWith("/api/v1")) raw = raw.removeSuffix("/api/v1").trimEnd('/')
            if (raw.isEmpty()) raw = DEFAULT_API_URL
            return "$raw/api/v1"
        }
    }
}

/** When collection may start. See [RavensightConfig.consent]. */
enum class RavensightConsent {
    /** Collect until the player opts out. The default, and the behaviour of every release before 0.3.0. */
    OPT_OUT,

    /** Collect nothing until the player opts in. The yes is saved in the SDK's SharedPreferences. */
    OPT_IN,
}

/**
 * Optional observer for SDK activity. Every method has a default empty body;
 * override only what you need. Callbacks are delivered on the main thread.
 */
interface RavensightListener {
    /** Config is ready from network, cache, or safe defaults. Main thread. */
    fun onConfigReady(source: String) {}
    /** A session token has been issued and events are flowing. */
    fun onSessionReady() {}

    /** Session creation failed. Retried automatically unless the reason stops the run. */
    fun onSessionFailed(reason: String) {}

    /**
     * Tracking was switched off: "server" when the kill switch is on for
     * your game, "player" after a saved opt-out (or a withdrawn opt-in).
     */
    fun onTrackingDisabled(source: String) {}

    /**
     * The SDK's status changed. [reason] is null when delivery is healthy,
     * otherwise one of "no_key", "disabled", "invalid_key", "tracking_disabled",
     * "offline", "rate_limited", "session_failed", "playtest_job_closed".
     * The same value is readable at any time as [Ravensight.statusReason].
     */
    fun onStatusChanged(reason: String?) {}

    /** A batch of events was accepted by the server. */
    fun onEventsFlushed(count: Int) {}

    /**
     * A batch flush attempt failed (it will be retried automatically). Also
     * "event_too_large" for an event whose data was over 8,192 bytes as
     * JSON: that event was dropped when tracked and is never sent.
     */
    fun onFlushFailed(reason: String) {}

    /** A feedback submission was accepted. */
    fun onFeedbackSubmitted() {}

    /**
     * A feedback submission failed. Local failures, with no request made:
     * "invalid_category", "invalid_rating", "empty_message", "disabled",
     * "no_session" (sent too early; a session is opened, try again).
     */
    fun onFeedbackFailed(reason: String) {}

    /**
     * EXPERIMENTAL: the result of [Ravensight.fetchSuggestions]. Suggestions
     * are AI generated design hints and may change shape over time. Always
     * delivered, as an empty list when tracking is off or the request failed.
     */
    fun onSuggestionsReceived(suggestions: List<Any?>) {}
}
