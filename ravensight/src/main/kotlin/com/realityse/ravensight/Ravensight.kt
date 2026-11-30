package com.realityse.ravensight

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.realityse.ravensight.core.AutoError
import com.realityse.ravensight.core.BatchOutcome
import com.realityse.ravensight.core.CampaignLinkState
import com.realityse.ravensight.core.ErrorCaptureState
import com.realityse.ravensight.core.ExitReasons
import com.realityse.ravensight.core.ExitRecord
import com.realityse.ravensight.core.IdentifyRelation
import com.realityse.ravensight.core.IdentifyState
import com.realityse.ravensight.core.IdentifyStep
import com.realityse.ravensight.core.RavensightAction
import com.realityse.ravensight.core.RavensightCore
import com.realityse.ravensight.core.RavensightCoreConfig
import com.realityse.ravensight.core.RavensightEvent
import com.realityse.ravensight.core.RavensightEventIds
import com.realityse.ravensight.core.RavensightIdentity
import com.realityse.ravensight.core.RavensightLimits
import com.realityse.ravensight.core.RavensightReason
import com.realityse.ravensight.core.RavensightWire
import com.realityse.ravensight.core.SessionOutcome
import com.realityse.ravensight.core.StoredIdentity
import com.realityse.ravensight.core.TrailRing
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Ravensight analytics for Android. Call [initialize] once from your
 * Application's onCreate. Nothing touches the network until the app first
 * comes to the foreground: then the SDK queues game_started, reads the
 * server kill switch, opens a session and flushes queued events every few
 * seconds, at 50 queued, on [flush] and whenever the app leaves the
 * foreground.
 *
 * Every public method is non blocking, safe to call from any thread, and
 * never throws. All queue and network work happens on a single background
 * HandlerThread.
 */
object Ravensight {

    /** This SDK's version. */
    const val VERSION: String = "0.7.0"

    internal const val TAG = "Ravensight"
    internal const val PREFS = "ravensight"
    internal const val KEY_DEVICE_ID = "device_id"
    internal const val KEY_OPT_OUT = "tracking_opt_out"
    /** The player's yes with [RavensightConsent.OPT_IN]. */
    internal const val KEY_OPT_IN = "tracking_opt_in"
    internal const val KEY_MARKER_TOKEN = "exit_marker_token"
    internal const val KEY_MARKER_EXPIRES_AT = "exit_marker_expires_at_ms"
    internal const val KEY_MARKER_BACKGROUNDED_AT = "exit_marker_backgrounded_at_ms"
    /** The newest platform exit record already looked at (ApplicationExitInfo timestamp). */
    internal const val KEY_EXIT_SEEN_AT = "error_exit_seen_at_ms"
    internal const val KEY_ATTRIBUTION_SENT = "attribution_sent"
    /** The stored identity, { salt, accountHash } as JSON. Never the account id. */
    internal const val KEY_IDENTITY = "identity"

    internal const val EXTRA_PLAYTEST_TOKEN = "ravensight_playtest_token"
    internal const val EXTRA_PLAYTEST_RUN_ID = "ravensight_playtest_run_id"
    internal const val ENV_PLAYTEST_TOKEN = "RAVENSIGHT_PLAYTEST_TOKEN"
    internal const val ENV_PLAYTEST_RUN_ID = "RAVENSIGHT_PLAYTEST_RUN_ID"

    /** Manifest meta-data that lets a release build honour the playtest intent extras. */
    const val META_ALLOW_PLAYTEST_INTENT: String = "com.realityse.ravensight.ALLOW_PLAYTEST_INTENT"

    @Volatile
    private var controller: Controller? = null

    /** [setEnabled] called before [initialize]; applied by [initialize]. */
    @Volatile
    private var pendingEnabled: Boolean? = null

    /** [setPlaytestContext] called before [initialize]; applied by [initialize]. */
    @Volatile
    private var pendingPlaytest: Pair<String, String?>? = null

    /** A link id passed to [setCampaignLink] before [initialize]; memory only, applied by [initialize]. */
    @Volatile
    private var pendingCampaignLink: String? = null

    /** True once [initialize] has been called. */
    @JvmStatic
    val isInitialized: Boolean
        get() = controller != null

    /** True while a session token is held and events are flowing. */
    @JvmStatic
    val isReady: Boolean
        get() = controller?.ready ?: false

    /**
     * True while events are accepted: initialized with a key, not disabled
     * by the game, not opted out by the player (and, with
     * [RavensightConsent.OPT_IN], opted in), not switched off by the server
     * and not stopped. False while inert.
     */
    @JvmStatic
    val isEnabled: Boolean
        get() = controller?.active ?: false

    /**
     * The anonymous device id reported to the server. Null before
     * [initialize], and null until the first Activity is created (the SDK
     * first checks whether this is a playtest run, whose id is never saved).
     * With [RavensightConsent.OPT_IN] no id is created before the player's
     * first yes, and while inert none is ever created.
     */
    @JvmStatic
    val deviceId: String?
        get() = controller?.deviceId

    /**
     * Why the SDK is not delivering, or null when it is healthy: "no_key"
     * (inert, a blank ingest key), "disabled", "invalid_key", "tracking_disabled", "offline", "rate_limited",
     * "session_failed" or "playtest_job_closed". Changes are reported through
     * [RavensightListener.onStatusChanged].
     */
    @JvmStatic
    val statusReason: String?
        get() = controller?.statusReason

    /**
     * The current session token, or null until a session opens. A game
     * server can pass it to Ravensight as `joinToken` to add server events
     * to this player's session.
     */
    @JvmStatic
    val sessionToken: String?
        get() = controller?.sessionToken

    /** True when this run is a Ravensight Playtest run (a token was supplied). */
    @JvmStatic
    val isPlaytest: Boolean
        get() = controller?.isPlaytest ?: false

    /**
     * Starts the SDK. Call once, from Application.onCreate. Events tracked
     * before the session is ready are queued. Extra calls are ignored. A
     * blank ingest key leaves the SDK inert for the run: nothing saved, no
     * worker thread, no request, no lifecycle callback, [statusReason]
     * "no_key" and one warning unless [RavensightConfig.optional] is true.
     * It never throws.
     */
    @JvmStatic
    @JvmOverloads
    fun initialize(context: Context, config: RavensightConfig, listener: RavensightListener? = null) {
        initialize(context, config, listener, RavensightDeps())
    }

    /** Convenience overload: everything at its default except the key. */
    @JvmStatic
    fun initialize(context: Context, ingestKey: String) {
        initialize(context, RavensightConfig(ingestKey = ingestKey))
    }

    internal fun initialize(
        context: Context,
        config: RavensightConfig,
        listener: RavensightListener?,
        deps: RavensightDeps,
    ) = safely("initialize") {
        synchronized(this) {
            if (controller != null) {
                Log.w(TAG, "initialize called twice, ignoring")
                return@synchronized
            }
            val c = Controller(
                context.applicationContext ?: context,
                config,
                listener,
                deps,
                pendingEnabled,
                pendingPlaytest,
            )
            controller = c
            pendingCampaignLink?.let { c.setCampaignLink(it) }
            pendingCampaignLink = null
            c.start(context)
        }
    }

    /**
     * Queues an event for delivery in the next batch. [data] values may be
     * strings, numbers, booleans, nulls, nested maps or lists. Returns false,
     * and logs a warning, for a blank name; returns false when tracking is
     * off or the SDK is not initialized. Never throws.
     */
    @JvmStatic
    @JvmOverloads
    fun track(eventName: String, data: Map<String, Any?> = emptyMap()): Boolean =
        safely("track", false) {
            val c = controller
            if (c == null) {
                Log.w(TAG, "track called before initialize, event dropped: $eventName")
                false
            } else {
                c.track(eventName, data)
            }
        }

    /**
     * Records a real-money purchase. [amount] is whole minor units (499 is
     * 4.99), as an integer or a string of digits. [currency] is a 3 letter
     * code and is upper-cased. [extra] properties are merged first, so the
     * reserved rs_ keys win. A wrong value is not rejected here: the server
     * flags the event instead. Returns what [track] returns.
     */
    @JvmStatic
    @JvmOverloads
    fun trackPurchase(
        amount: Any?,
        currency: String,
        itemType: String,
        itemId: String,
        cart: String? = null,
        transactionId: String? = null,
        extra: Map<String, Any?>? = null,
        eventName: String = "purchase",
    ): Boolean = track(eventName, TypedEvents.purchase(amount, currency, itemType, itemId, cart, transactionId, extra))

    /**
     * Records a resource moving. [flow] is "source" or "sink"; [amount] is a
     * plain number. The event name defaults to resource_source or
     * resource_sink by [flow].
     */
    @JvmStatic
    @JvmOverloads
    fun trackResource(
        flow: String,
        resource: String,
        amount: Number,
        itemType: String? = null,
        itemId: String? = null,
        extra: Map<String, Any?>? = null,
        eventName: String? = null,
    ): Boolean = track(
        eventName ?: "resource_$flow",
        TypedEvents.resource(flow, resource, amount, itemType, itemId, extra),
    )

    /**
     * Records a progression step. [status] is "start", "complete" or "fail".
     * [p1] to [p3] name the node, coarse to fine. The event name defaults to
     * progression_start, progression_complete or progression_fail.
     */
    @JvmStatic
    @JvmOverloads
    fun trackProgression(
        status: String,
        p1: String,
        p2: String? = null,
        p3: String? = null,
        score: Number? = null,
        extra: Map<String, Any?>? = null,
        eventName: String? = null,
    ): Boolean = track(
        eventName ?: "progression_$status",
        TypedEvents.progression(status, p1, p2, p3, score, extra),
    )

    /**
     * Records an error. [severity] is "debug", "info", "warning", "error" or
     * "critical". [message] is cut to 200 characters and [stack] to 2000.
     */
    @JvmStatic
    @JvmOverloads
    fun trackError(
        severity: String,
        message: String,
        stack: String? = null,
        extra: Map<String, Any?>? = null,
        eventName: String = "error",
    ): Boolean = track(eventName, TypedEvents.error(severity, message, stack, extra))

    /**
     * Adds one line to the error trail: the last 20 lines (SDK events and
     * these calls) that ride along with the next automatic error report.
     * Kept in memory only while the game's trail switch is on, scrubbed and
     * cut to 120 characters, and never sent on its own. [level] is free
     * text such as "info" or "warn". Never throws. The SDK cannot read your
     * app's own log output, so this call is the way to add context.
     */
    @JvmStatic
    fun log(level: String, message: String) = safely("log") { controller?.log(level, message) }

    /** Refresh public config, with readiness delivered to the listener. */
    @JvmStatic
    /**
     * One ad lifecycle step as an `rs_ad` event (the contract's fixed name).
     * Refused locally, returning false with nothing queued, when the ad breaks
     * the contract: no network, an unknown format or result, a revenue that
     * is not a digit string, revenue without a three letter currency, or
     * revenue on a result other than shown.
     */
    fun trackAd(ad: RavensightAd): Boolean = safely("trackAd", false) {
        val data = ad.eventData()
        if (data == null) {
            Log.w(TAG, "ad event refused locally: check network, format, result, and that revenue comes with a currency on a shown result")
            false
        } else {
            controller?.track("rs_ad", data) ?: false
        }
    }

    /** [trackAd] with result shown and revenue in micros of [currency]. */
    fun trackAdRevenue(network: String, format: String, placement: String?, revenueMicros: String, currency: String): Boolean =
        trackAd(RavensightAd(network, format, "shown", placement, revenueMicros, currency))

    /**
     * Records where this install came from, once per install: the first call
     * queues one `rs_attribution` event and saves a flag beside the device
     * id; later calls, in this run or any later one, return false.
     * [resetDeviceId] forgets the flag.
     */
    fun setAttribution(attribution: RavensightAttribution): Boolean = safely("setAttribution", false) {
        controller?.setAttribution(attribution) ?: false
    }

    fun fetchConfig() = safely("fetchConfig") { controller?.fetchConfig() }

    @JvmStatic
    fun <T> getConfig(key: String, fallback: T): T = safely("getConfig", fallback) {
        controller?.getConfig(key, fallback) ?: fallback
    }

    /**
     * Asks for an immediate flush of anything queued. After a key refused on
     * a batch this makes exactly one more attempt; a key refused by the
     * settings check or a session open has ended the run.
     */
    @JvmStatic
    fun flush() = safely("flush") { controller?.requestFlush() }

    /**
     * Submits player feedback. [category] is optional and must be one of
     * [RavensightConfig.FEEDBACK_CATEGORIES]; [rating] is 0 to omit it or an
     * integer from 1 to 5. Invalid values fail locally with no request. The
     * outcome arrives via [RavensightListener.onFeedbackSubmitted] or
     * [RavensightListener.onFeedbackFailed].
     */
    @JvmStatic
    @JvmOverloads
    fun submitFeedback(message: String, category: String? = null, rating: Int = 0) =
        safely("submitFeedback") {
            val c = controller
            if (c == null) {
                Log.w(TAG, "submitFeedback called before initialize")
            } else {
                c.submitFeedback(message, category, rating)
            }
        }

    /** Submit a stable player-approved report. Retries never open or migrate sessions. */
    @JvmStatic
    fun submitReport(report: RavensightReport, completion: (RavensightReportResult) -> Unit) {
        val c = controller
        if (c == null) Handler(Looper.getMainLooper()).post { completion(RavensightReportResult(error = "not_initialized")) }
        else c.submitReport(report, completion)
    }

    /**
     * EXPERIMENTAL: fetches AI generated design suggestions for your game.
     * Empty until the game has accumulated enough data for weekly digests,
     * and the entry shape may change; do not build critical game logic on it.
     * The result arrives via [RavensightListener.onSuggestionsReceived], as
     * an empty list (with no request) while tracking is off.
     */
    @JvmStatic
    fun fetchSuggestions() = safely("fetchSuggestions") { controller?.fetchSuggestions() }

    /**
     * The game's own switch, matching [RavensightConfig.enabled]. Not saved.
     * False stops all sending and discards anything still queued. Callable
     * before [initialize], which then starts in that state. For the player's
     * own choice use [setTrackingEnabled], which is saved.
     */
    @JvmStatic
    fun setEnabled(enabled: Boolean) = safely("setEnabled") {
        synchronized(this) {
            val c = controller
            if (c == null) pendingEnabled = enabled else c.setEnabledByGame(enabled)
        }
    }

    /**
     * The player's analytics choice, saved across launches. Writes the
     * choice synchronously, so it is safe to call before [initialize] (the
     * SDK reads it at start). Turning it off clears anything queued and stops
     * sending. A saved opt-out wins over `enabled = true`. Ignored, with one
     * log line, during a playtest run.
     *
     * With [RavensightConsent.OPT_IN], true is the player's yes: it is saved
     * (as "tracking_opt_in"), the device id is created if there is none yet
     * and the SDK starts; events tracked right after it are queued while the
     * settings check runs. False withdraws it and keeps the device id
     * ([resetDeviceId] forgets it). Called before [initialize], the consent
     * mode is not known yet, so the choice is saved both ways.
     */
    @JvmStatic
    fun setTrackingEnabled(context: Context, enabled: Boolean) = safely("setTrackingEnabled") {
        synchronized(this) {
            val c = controller
            if (c != null && c.isPlaytest) {
                Log.i(TAG, "setTrackingEnabled ignored during a playtest run")
                return@synchronized
            }
            val edit = prefs(context).edit().putBoolean(KEY_OPT_OUT, !enabled)
            // Opting out forgets the identity, even before initialize or while inert.
            if (!enabled) edit.remove(KEY_IDENTITY)
            if (c == null || c.consent == RavensightConsent.OPT_IN) {
                if (enabled) edit.putBoolean(KEY_OPT_IN, true) else edit.remove(KEY_OPT_IN)
            }
            edit.commit()
            c?.setOptedOut(!enabled)
        }
    }

    /**
     * The player's saved analytics choice: false after
     * `setTrackingEnabled(context, false)`, and, once initialized with
     * [RavensightConsent.OPT_IN], false until the player's yes.
     */
    @JvmStatic
    fun isTrackingEnabled(context: Context): Boolean =
        safely("isTrackingEnabled", true) {
            val c = controller
            if (c != null && c.consent == RavensightConsent.OPT_IN) {
                prefs(context).getBoolean(KEY_OPT_IN, false)
            } else {
                !prefs(context).getBoolean(KEY_OPT_OUT, false)
            }
        }

    /**
     * Forgets this install's analytics identity: mints and saves a new random
     * id, clears the queue, ends the session and returns the new id. Returns
     * "" before [initialize]; use the overload with a Context there. Ignored,
     * with one log line, during a playtest run. While inert, or with
     * [RavensightConsent.OPT_IN] before the player's yes, it forgets the
     * saved id without making a new one and returns "".
     */
    @JvmStatic
    fun resetDeviceId(): String = safely("resetDeviceId", "") {
        val c = controller
        if (c == null) {
            Log.w(TAG, "resetDeviceId called before initialize; pass a Context to reset it now")
            ""
        } else {
            c.resetDeviceId()
        }
    }

    /** As [resetDeviceId], and also works before [initialize]. */
    @JvmStatic
    fun resetDeviceId(context: Context): String = safely("resetDeviceId", "") {
        synchronized(this) {
            val c = controller
            if (c != null) {
                c.resetDeviceId()
            } else {
                val id = newDeviceId()
                prefs(context).edit().putString(KEY_DEVICE_ID, id).commit()
                id
            }
        }
    }

    /**
     * Links this device to the game's own account, for a game with its own
     * sign-in: call it after the player signs in. Only a salted hash of the
     * id is sent, once per session, never the id itself, and the id is never
     * saved. Pass a random, high-entropy id (a random UUID or analytics id
     * stored with the account), never a sequential database key, an email, a
     * name or a platform handle: the salt reaches every client, so a guessable
     * id can be matched. The hash is a pseudonymous identifier to declare in
     * the game's privacy notice.
     *
     * Returns false, with one warning, when the id is refused: null
     * ("not_text"), empty ("empty"), more than 256 UTF-8 bytes ("too_long")
     * or containing "@" ("looks_like_email"). A refusal sends nothing and
     * changes nothing. The id is used exactly as given, never trimmed. The
     * same account again does nothing; a different account runs
     * [resetIdentity] first. Without a key, or with
     * [RavensightConsent.OPT_IN] before the player's yes, the id is held in
     * memory only. Returns false before [initialize]. Never throws.
     */
    @JvmStatic
    fun identify(accountId: String?): Boolean = safely("identify", false) {
        val c = controller
        if (c == null) {
            val reason = RavensightIdentity.refusal(accountId)
            if (reason != null) warnIdentifyRefused(reason) else Log.w(TAG, "identify called before initialize; nothing was kept")
            false
        } else {
            c.identify(accountId)
        }
    }

    /**
     * For sign-out: forgets the stored identity (and any id held in memory)
     * and switches to a fresh device id exactly as [resetDeviceId] does, so
     * the next session is not linked to the account. Does nothing when no
     * identity is stored or held, and before [initialize]. Sends nothing.
     */
    @JvmStatic
    fun resetIdentity() = safely("resetIdentity") {
        controller?.resetIdentity()
    }

    /** True while an identity is stored, or a valid id is held in memory. */
    @JvmStatic
    val isIdentified: Boolean
        get() = safely("isIdentified", false) { controller?.isIdentified ?: false }

    /**
     * Passes the Ravensight campaign link that brought this player. A
     * campaign link adds `rs_link=<link id>` to the address it redirects to,
     * so call this with the `rs_link` value of the App Link, deep link or
     * install referrer your app already handles. The id goes once, as
     * `campaignLink`, with the next session the SDK opens for its own player
     * (best before the first one), and is dropped when that session opens;
     * a session that fails to open keeps it for the next attempt. Later
     * sessions carry none unless it is set again. Held in memory only, never
     * saved, under the same key and consent rules as everything else, and
     * never sent by a playtest run. Callable before [initialize]: the id is
     * held for this process.
     *
     * Returns true when [id] is a link id (24 hex characters, any case) and
     * now waits, replacing any earlier one. Anything else, null included,
     * returns false and leaves a waiting link as it was. Never throws.
     */
    @JvmStatic
    fun setCampaignLink(id: String?): Boolean = safely("setCampaignLink", false) {
        synchronized(this) {
            val c = controller
            if (c != null) {
                c.setCampaignLink(id)
            } else {
                val link = CampaignLinkState.valid(id)
                if (link != null) pendingCampaignLink = link
                link != null
            }
        }
    }

    internal fun warnIdentifyRefused(reason: String) {
        Log.w(TAG, "identify refused ($reason): pass an opaque account id, 1 to 256 bytes, with no @. Nothing was sent or changed.")
    }

    /**
     * Marks this run as a Ravensight Playtest run. Normally not needed: the
     * SDK reads the token and run id from [RavensightConfig], the launch
     * intent extras "ravensight_playtest_token" and
     * "ravensight_playtest_run_id", or the environment. Call before the
     * first Activity starts. The first source found wins.
     */
    @JvmStatic
    fun setPlaytestContext(token: String, runId: String?) = safely("setPlaytestContext") {
        synchronized(this) {
            val c = controller
            if (c == null) pendingPlaytest = token to runId else c.setPlaytestContext(token, runId, "setPlaytestContext")
        }
    }

    /**
     * Samples where the player is for Level heatmaps, at the interval the
     * game's settings give (`positionSampling.intervalSeconds` on the settings
     * and session answers: 2, 5, 10, 30 or 60 seconds; absent or anything else
     * is off, so nothing is sent until the studio turns it on).
     *
     * [provider] is called on the main thread at each tick and returns where
     * the player is, or null when there is nothing to sample. Each sample is
     * one `rs_position` event with `rs_kind` `position`, `rs_x`, `rs_y` and
     * `level`, queued like [track], so consent, the queue and batching apply.
     * At most 3,600 samples a session; none without consent, while tracking is
     * off or stopped, or while the app is in the background. A provider that
     * throws, or returns a coordinate that is not finite or a blank level,
     * sends nothing and logs one warning. Calling it again replaces the
     * provider. Returns false before [initialize] and while inert (no key).
     */
    @JvmStatic
    fun samplePositions(provider: RavensightPositionProvider): Boolean = safely("samplePositions", false) {
        controller?.samplePositions(provider) ?: false
    }

    /** Stops sampling positions. Safe to call at any time. */
    @JvmStatic
    fun stopSamplingPositions() = safely("stopSamplingPositions") { controller?.stopSamplingPositions() }

    /** True while the sampling timer runs. False before [initialize]. */
    @JvmStatic
    val isSamplingPositions: Boolean
        get() = controller?.samplingPositions ?: false

    /** Replaces the listener passed to [initialize]. Null clears it. */
    @JvmStatic
    fun setListener(listener: RavensightListener?) = safely("setListener") {
        controller?.listener = listener
    }

    // -----------------------------------------------------------------------

    /** Test hook: drops the controller and anything pending, as if the process restarted. */
    internal fun resetForTest() {
        synchronized(this) {
            controller?.shutdownForTest()
            controller = null
            pendingEnabled = null
            pendingPlaytest = null
            pendingCampaignLink = null
        }
    }

    internal val controllerForTest: Controller?
        get() = controller

    internal fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val random = SecureRandom()

    /** "dev_" plus 32 hex characters from 16 bytes of the platform CSPRNG. */
    internal fun newDeviceId(): String = "dev_" + randomHex(16)

    /** [byteCount] bytes from SecureRandom as lowercase hex. */
    internal fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        synchronized(random) { random.nextBytes(bytes) }
        return RavensightEventIds.hex(bytes)
    }

    private inline fun <T> safely(what: String, fallback: T, block: () -> T): T = try {
        block()
    } catch (t: Throwable) {
        Log.e(TAG, "$what failed inside the SDK, ignored", t)
        fallback
    }

    private inline fun safely(what: String, block: () -> Unit) = safely(what, Unit, block)

    // -----------------------------------------------------------------------

    internal class Controller(
        private val app: Context,
        private val config: RavensightConfig,
        @Volatile var listener: RavensightListener?,
        private val deps: RavensightDeps,
        pendingEnabled: Boolean?,
        pendingPlaytest: Pair<String, String?>?,
    ) : Application.ActivityLifecycleCallbacks {

        /** A blank key: inert for the run, no thread, no file, no request. */
        private val inert = config.ingestKey.isBlank()
        internal val consent: RavensightConsent = config.consent

        private val apiUrl = RavensightConfig.normalizeApiUrl(config.apiUrl)
        private val transport: RavensightTransport = deps.transport ?: RavensightHttp(config.requestTimeoutMs)
        /** Created on first use, so an inert SDK never starts a HandlerThread. */
        private val workerLazy = lazy { deps.worker ?: HandlerWorker() }
        private val worker: RavensightWorker by workerLazy
        private val mainPost: (Runnable) -> Unit = deps.mainPost ?: run {
            val main = Handler(Looper.getMainLooper())
            val post: (Runnable) -> Unit = { main.post(it) }
            post
        }
        private val clock = deps.clockMs
        private val prefs = prefs(app)
        private val gameVersion = config.gameVersion.ifEmpty { appVersionName() }

        /** Owned by the worker thread after construction; never touched from any other thread. */
        private val core = RavensightCore(
            RavensightCoreConfig(maxQueueSize = config.maxQueueSize, random = deps.random),
        ) { clock() }

        @Volatile private var remoteConfig: RemoteConfig? = null
        @Volatile private var remoteScope: String? = null
        private val configPending = AtomicBoolean(false)
        private val configGeneration = java.util.concurrent.atomic.AtomicLong(0)

        private val distribution = RavensightLimits.validDistribution(config.distribution)

        /** The persisted queue, null when persistQueue is off or the run is inert. */
        private val queueStore: RavensightQueueStore? =
            if (config.persistQueue && !inert) RavensightQueueStore.forKey(app.filesDir, config.ingestKey) else null
        private var queueLoaded = false
        private var persistedRevision = 0L
        private var persistScheduled = false
        private val persistRunnable = Runnable { runSafely("persist") { persistScheduled = false; persistQueue() } }

        /** Experiments exposed this run (a typed config read while assigned). */
        private val exposed = ConcurrentHashMap<String, String>()

        /** The device fields sent on the session (config.sendDeviceInfo). */
        private val deviceFields: Map<String, String> = if (config.sendDeviceInfo) deps.deviceFields() else emptyMap()

        /** rs_event_id: a launch nonce from SecureRandom, the start time and a counter. */
        private val eventIds = RavensightEventIds(randomHex(4), clock() / 1000L)

        /** The id prefix used until the device id is known (before the first Activity). */
        private val launchPrefix: String by lazy { randomHex(8) }
        private val warnedTooLarge = AtomicBoolean(false)

        // Mirrors read from any thread.
        @Volatile var deviceId: String? = null
        @Volatile var ready = false
        @Volatile var active = false
        @Volatile var statusReason: String? = null
        @Volatile var sessionToken: String? = null
        @Volatile var isPlaytest = false

        // Set from any thread, read on the worker.
        @Volatile private var enabledByGame: Boolean = pendingEnabled ?: config.enabled
        @Volatile private var optedOut: Boolean = !savedChoice()

        /** Mirror: the server and the run still allow sending (no kill switch, no stop). */
        @Volatile private var serverAllows = true

        // Worker thread only.
        private var playtestChosen = false
        private var playtestToken: String? = null
        private var foregrounded = false
        private var inForeground = false
        private var backgroundedAtMs: Long? = null
        private var startedQueued = false
        private var exitedQueued = false
        private var tickScheduled = false
        private var lastPublishedReason: String? = null
        private val loggedOnce = HashSet<String>()

        // Main thread only.
        @Volatile private var firstActivitySeen = false
        private var startedActivities = 0
        private var processLifecycleObserved = false

        private val warnedReservedKeys = ConcurrentHashMap.newKeySet<String>()

        // Opt-in health sampling (config.performance).
        internal val frameSampler = FrameSampler()
        private var frames: ChoreographerFrames? = null
        @Volatile private var healthSent = false
        @Volatile private var uiForeground = false
        private val bootMs: Long? = try {
            deps.bootMs()
        } catch (t: Throwable) {
            null
        }

        // Automatic error capture. errorState is the worker's; the mirrors
        // below are read by the crash handler on the crashing thread.
        private val errorState = ErrorCaptureState { clock() }
        private val trail = TrailRing()
        private val crashStore: CrashStore by lazy { CrashStore(app) }
        @Volatile private var crashArmed = false
        @Volatile private var trailOn = false
        @Volatile private var sessionStartMs: Long = clock()
        private val crashSink: (Thread, Throwable) -> Unit = { thread, error -> recordCrash(thread, error) }

        // Identify. The state is thread safe; its storage is these prefs.
        private val identity = IdentifyState(if (inert) null else loadIdentity()) { saveIdentity(it) }
        private val identifyExecutor = lazy {
            java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "ravensight-identify").apply { isDaemon = true } }
        }
        /** Identify requests run here, off the event worker, so they never delay a batch. */
        private val identifyRunner: (Runnable) -> Unit = deps.identifyRunner ?: { identifyExecutor.value.execute(it) }

        /** The campaign link waiting for the next session (setCampaignLink). Thread safe, memory only. */
        private val campaignLink = CampaignLinkState()

        private val pumpRunnable = Runnable { runSafely("pump") { pump() } }
        private val tickRunnable = Runnable {
            runSafely("flush timer") {
                if (tickScheduled) {
                    worker.postDelayed(tickRunnableRef, config.flushIntervalMs)
                    pump()
                }
            }
        }
        private val tickRunnableRef: Runnable get() = tickRunnable

        // Sampled positions. The provider is set from any thread and read on
        // the worker; the rest is the worker's.
        @Volatile private var positionProvider: RavensightPositionProvider? = null
        /** Mirror: the sampling timer is running. */
        @Volatile var samplingPositions = false
        /** The interval from the last settings or session answer, 0 when off. */
        internal var positionSeconds = 0
        /** The interval the running timer was scheduled with, 0 when none runs. */
        internal var positionTimerSeconds = 0
        /** Samples sent in the session [positionGeneration]. */
        internal var positionCount = 0
        private var positionGeneration = -1L
        private val positionRunnable = Runnable { runSafely("position timer") { positionTimerFired() } }

        init {
            if (inert) {
                if (!config.optional) {
                    Log.w(TAG, "Ravensight: no ingest key (no_key), the SDK is inert for this run: nothing is saved or sent. Set optional = true to silence this line.")
                }
                core.stopForRun(RavensightReason.NO_KEY)
            } else {
                val token = config.playtestToken?.takeIf { it.isNotBlank() }
                when {
                    token != null -> choosePlaytest(token, config.playtestRunId, "config")
                    pendingPlaytest != null -> choosePlaytest(pendingPlaytest.first, pendingPlaytest.second, "setPlaytestContext")
                }
                if (!config.distribution.isNullOrBlank() && distribution == null) {
                    Log.w(TAG, "distribution ignored: it must be at most ${RavensightLimits.MAX_DISTRIBUTION_LENGTH} characters with no control characters")
                }
            }
            core.setEnabled(effectiveEnabled())
            publish()
        }

        /** The player's saved choice in this consent mode: true when tracking may run. */
        private fun savedChoice(): Boolean = when (consent) {
            RavensightConsent.OPT_OUT -> !prefs.getBoolean(KEY_OPT_OUT, false)
            RavensightConsent.OPT_IN -> prefs.getBoolean(KEY_OPT_IN, false)
        }

        fun start(context: Context) {
            // Inert: no lifecycle callback, no observer, no worker message.
            if (inert) return
            if (deps.registerActivityCallbacks) (app as? Application)?.registerActivityLifecycleCallbacks(this)
            // initialize from an Activity: its intent may carry the playtest extras.
            (context as? Activity)?.let { readPlaytestExtras(it) }
            if (deps.observeProcessLifecycle) onMain { observeProcessLifecycle() }
            if (config.performance && (deps.frameCallbacks || deps.frameScheduler != null)) {
                frames = ChoreographerFrames(frameSampler, deps.frameScheduler ?: ChoreographerScheduler)
            }
        }

        private fun effectiveEnabled(): Boolean = enabledByGame && (isPlaytest || !optedOut)

        // --- Calls from game code, any thread -------------------------------

        fun track(eventName: String, data: Map<String, Any?>): Boolean {
            if (eventName.isBlank()) {
                Log.w(TAG, "track called with a blank event name, event dropped")
                return false
            }
            if (!active) return false
            val at = clock()
            // Serialize here, on the caller's thread, into plain JSON values:
            // later mutation of the caller's map cannot race the worker, and a
            // value that cannot be serialized fails this call instead of
            // blocking every batch behind it.
            val plain: Map<String, Any?> = if (data.isEmpty()) {
                emptyMap()
            } else {
                try {
                    @Suppress("UNCHECKED_CAST")
                    RavensightJson.toPlain(RavensightJson.toJsonObject(HashMap(data))) as Map<String, Any?>
                } catch (t: Throwable) {
                    Log.w(TAG, "event $eventName dropped: its data could not be serialized ($t)")
                    return false
                }
            }
            checkReservedKeys(eventName, plain)
            // Every event carries an rs_event_id, stamped now so a resend of
            // the same batch carries the same id. A value of the caller's
            // under that key is replaced.
            val snapshot = stamp(plain)
            if (countedBytes(snapshot) > RavensightLimits.MAX_EVENT_BYTES) {
                if (warnedTooLarge.compareAndSet(false, true)) {
                    Log.w(TAG, "dropped event \"$eventName\": its data is larger than ${RavensightLimits.MAX_EVENT_BYTES} bytes as JSON (later drops are counted, not logged)")
                }
                post("event_too_large") { core.countDropped(1) }
                emit { it.onFlushFailed("event_too_large") }
                return false
            }
            if (trailOn) trail.add(clock() - sessionStartMs, "track", eventName)
            post("track") {
                core.track(eventName, snapshot, timestampMs = at)
                schedulePersist()
                if (core.queueSize >= RavensightCoreConfig.MAX_BATCH_SIZE) pump()
            }
            return true
        }

        /** Once per install; see [Ravensight.setAttribution]. */
        fun setAttribution(attribution: RavensightAttribution): Boolean {
            val data = attribution.eventData()
            if (data == null) {
                Log.w(TAG, "attribution refused locally: source must be 1 to 64 characters and fields within their limits")
                return false
            }
            if (prefs.getBoolean(KEY_ATTRIBUTION_SENT, false)) return false
            if (!track("rs_attribution", data)) return false
            prefs.edit().putBoolean(KEY_ATTRIBUTION_SENT, true).commit()
            return true
        }

        fun requestFlush() {
            post("flush") {
                core.flushNow()
                pump()
            }
        }

        fun setEnabledByGame(enabled: Boolean) {
            configGeneration.incrementAndGet()
            enabledByGame = enabled
            applyFrameSampling()
            active = serverAllows && effectiveEnabled()
            post("setEnabled") { applyEnabled() }
        }

        fun setOptedOut(value: Boolean) {
            configGeneration.incrementAndGet()
            // Opting out (or withdrawing consent) forgets the identity.
            if (value) forgetIdentity()
            optedOut = value
            applyFrameSampling()
            active = serverAllows && effectiveEnabled()
            post("setTrackingEnabled") {
                // With opt-in, the first yes is the first moment an id may exist.
                if (!value && foregrounded) resolveDeviceId()
                if (value) forgetCaptures()
                applyEnabled()
                if (value) emit { it.onTrackingDisabled("player") }
            }
        }

        fun resetDeviceId(): String {
            configGeneration.incrementAndGet()
            if (isPlaytest) {
                Log.i(TAG, "resetDeviceId ignored during a playtest run")
                return deviceId ?: ""
            }
            if (inert || (consent == RavensightConsent.OPT_IN && optedOut)) {
                // Not opted in (or inert): forget any saved id, make none.
                prefs.edit().remove(KEY_DEVICE_ID).remove(KEY_ATTRIBUTION_SENT).commit()
                deviceId = null
                exposed.clear()
                post("resetDeviceId") {
                    core.clearQueue()
                    core.invalidateSession()
                    deleteMarker()
                    forgetCaptures()
                    persistQueue()
                }
                return ""
            }
            val id = newDeviceId()
            prefs.edit().putString(KEY_DEVICE_ID, id).remove(KEY_ATTRIBUTION_SENT).commit()
            deviceId = id
            exposed.clear()
            post("resetDeviceId") {
                core.clearQueue()
                core.invalidateSession()
                deleteMarker()
                forgetCaptures()
                persistQueue()
            }
            return id
        }

        // --- Identify, any thread ---------------------------------------------------

        val isIdentified: Boolean get() = identity.hasIdentity
        internal val identityHeldForTest: Boolean get() = identity.isHeld

        fun identify(accountId: String?): Boolean {
            val reason = RavensightIdentity.refusal(accountId)
            if (reason != null || accountId == null) {
                warnIdentifyRefused(reason ?: "not_text")
                return false
            }
            // A playtest run never stores or sends an identity.
            if (isPlaytest) return true
            when (identity.relation(accountId)) {
                IdentifyRelation.SAME -> return true
                IdentifyRelation.OTHER -> resetIdentity()
                IdentifyRelation.HOLD, IdentifyRelation.NEW -> Unit
            }
            if (!identity.accept(accountId, canStoreIdentity())) {
                verbose("identify is not offered by this server; nothing is kept this launch")
                return true
            }
            post("identify") { identifyIfDue(wantSession = true) }
            return true
        }

        fun resetIdentity() {
            if (!forgetIdentity()) return
            resetDeviceId()
        }

        // --- Campaign link, any thread -------------------------------------------------

        /** True when [id] is a link id and now waits for the next session. */
        fun setCampaignLink(id: String?): Boolean = campaignLink.set(id)

        internal val campaignLinkPendingForTest: String? get() = campaignLink.pendingLink

        /** Drops the identity, and any saved one even while inert. Whether there was one. */
        private fun forgetIdentity(): Boolean {
            val had = identity.forget() or prefs.contains(KEY_IDENTITY)
            prefs.edit().remove(KEY_IDENTITY).commit()
            return had
        }

        private fun canStoreIdentity(): Boolean = !inert && !isPlaytest && !optedOut

        private fun loadIdentity(): StoredIdentity? = try {
            prefs.getString(KEY_IDENTITY, null)?.let { JSONObject(it) }?.let { json ->
                val salt = json.optString("salt")
                val hash = json.optString("accountHash")
                if (salt.isEmpty() || hash.isEmpty()) null else StoredIdentity(salt, hash)
            }
        } catch (t: Throwable) {
            null
        }

        private fun saveIdentity(value: StoredIdentity?) {
            if (inert) return
            val edit = prefs.edit()
            if (value == null) {
                edit.remove(KEY_IDENTITY)
            } else {
                edit.putString(KEY_IDENTITY, JSONObject().put("salt", value.salt).put("accountHash", value.accountHash).toString())
            }
            edit.commit()
        }

        /**
         * Sends the identity once for the current session, or asks for a
         * session when [wantSession]. Never touches the event queue. Worker only.
         */
        private fun identifyIfDue(wantSession: Boolean, freshToken: String? = null) {
            if (inert || isPlaytest || !foregrounded || !core.isActive || !effectiveEnabled()) return
            // The token a session answer just returned is used as is, whatever the device clock says.
            val token = freshToken ?: core.sessionToken?.takeIf { core.isSessionValid() }
            when (val step = identity.next(token, canStoreIdentity())) {
                is IdentifyStep.Send -> {
                    val url = "$apiUrl/identify"
                    val requestHeaders = headers("X-API-Key" to config.ingestKey, "X-Session-Token" to step.token)
                    val body = JSONObject().put("accountHash", step.accountHash).toString()
                    identifyRunner(Runnable {
                        val result = try {
                            transport.request("POST", url, requestHeaders, body)
                        } catch (t: Throwable) {
                            HttpResult(0, "", null)
                        }
                        post("identify answer") { identifyAnswered(step.generation, result) }
                    })
                }
                // Never during a Retry-After, a backoff or a refused key: the
                // next ordinary session carries the identify instead.
                IdentifyStep.NeedSession -> if (wantSession && core.mayOpenSessionNow()) {
                    core.requestSession()
                    pump()
                }
                IdentifyStep.None -> Unit
            }
        }

        private fun identifyAnswered(generation: Long, result: HttpResult) {
            val error = result.errorCode("http_${result.status}")
            when (identity.onAnswer(generation, result.status, error)) {
                null -> verbose("ignored an identify answer that no longer applies")
                RavensightIdentity.Outcome.DONE -> verbose("identified this session")
                RavensightIdentity.Outcome.NEXT_SESSION -> verbose("identify not accepted ($error), will try again next session")
                RavensightIdentity.Outcome.STOP_FOR_LAUNCH ->
                    if (error == "invalid_account_hash") {
                        logOnce("identify_invalid", Log.WARN, "identify was refused as invalid_account_hash; not sent again this launch")
                    } else {
                        verbose("identify is not offered by this server ($error); not sent again this launch")
                    }
            }
        }

        fun setPlaytestContext(token: String, runId: String?, source: String) {
            post("setPlaytestContext") { choosePlaytest(token, runId, source) }
        }

        fun submitFeedback(message: String, category: String?, rating: Int) {
            post("submitFeedback") { sendFeedback(message, category, rating) }
        }

        fun submitReport(report: RavensightReport, completion: (RavensightReportResult) -> Unit) {
            val generation = configGeneration.get()
            val done: (RavensightReportResult) -> Unit = { result -> mainPost(Runnable { completion(result) }) }
            if (inert || !active) { done(RavensightReportResult(error = "disabled")); return }
            post("submitReport") {
                try {
                    val refusal = report.refusal(clock() / 1000)
                    if (refusal != null) { done(RavensightReportResult(error = refusal)); return@post }
                    val token = core.sessionToken?.takeIf { core.isSessionValid() }
                    if (token == null) { done(RavensightReportResult(error = "no_session")); return@post }
                    val binding = "$apiUrl|${config.ingestKey}|$token"
                    val refusalBinding = report.begin(binding)
                    if (refusalBinding != null) { done(RavensightReportResult(error = refusalBinding)); return@post }
                    ReportSubmission(report, apiUrl, headers("X-Session-Token" to token), transport,
                        deps.reportUpload ?: ReportHttpUpload(config.requestTimeoutMs),
                        allowed = { active && core.isActive && generation == configGeneration.get() && core.sessionToken == token && core.isSessionValid() },
                        delay = { worker.postDelayed(it, 500) }, completion = done).start()
                } catch (_: Exception) { report.finish(); done(RavensightReportResult(error = "invalid_report")) }
            }
        }

        fun fetchSuggestions() {
            post("fetchSuggestions") { requestSuggestions() }
        }

        // --- Sampled positions ----------------------------------------------------

        fun samplePositions(provider: RavensightPositionProvider): Boolean {
            if (inert) return false
            positionProvider = provider
            post("samplePositions") {}
            return true
        }

        fun stopSamplingPositions() {
            if (inert) return
            positionProvider = null
            post("stopSamplingPositions") {}
        }

        /** Worker: reads `positionSampling` from a settings or session answer. Every answer decides. */
        private fun readPositionSampling(json: JSONObject?) {
            positionSeconds = PositionSampling.intervalSeconds(json)
        }

        /** Worker: true while samples may be taken (the cap aside). */
        private fun positionWanted(): Boolean =
            positionProvider != null && positionSeconds > 0 && foregrounded && inForeground &&
                core.isActive && effectiveEnabled()

        /**
         * Worker, from [publish]: starts, restarts or stops the sampling timer to
         * match the provider, the interval from the last answer and the state. A
         * new interval restarts it.
         */
        private fun syncPositionTimer() {
            if (inert) return
            val want = positionWanted()
            if (positionTimerSeconds != 0 && (!want || positionTimerSeconds != positionSeconds)) {
                worker.remove(positionRunnable)
                positionTimerSeconds = 0
            }
            if (want && positionTimerSeconds == 0) {
                positionTimerSeconds = positionSeconds
                worker.postDelayed(positionRunnable, positionSeconds * 1000L)
            }
            samplingPositions = positionTimerSeconds != 0
        }

        private fun positionTimerFired() {
            if (positionTimerSeconds == 0) return
            worker.postDelayed(positionRunnable, positionTimerSeconds * 1000L)
            samplePositionNow()
        }

        /** Worker: true when a sample may be taken now and the session's cap has room. */
        private fun positionAllowed(): Boolean {
            if (!positionWanted()) return false
            val generation = core.stats.sessions
            if (positionGeneration != generation) {
                positionGeneration = generation
                positionCount = 0
            }
            return positionCount < PositionSampling.MAX_SAMPLES
        }

        /**
         * Worker: one tick. Asks the game where the player is on the main thread
         * and queues one sample back on the worker. Nothing the provider throws
         * reaches the game.
         */
        internal fun samplePositionNow() {
            if (!positionAllowed()) return
            val provider = positionProvider ?: return
            mainPost(Runnable {
                val position = try {
                    provider.position()
                } catch (t: Throwable) {
                    post("position") {
                        logOnce("position_threw", Log.WARN, "samplePositions: the position provider threw; no sample sent (further throws are not logged): $t")
                    }
                    return@Runnable
                }
                post("position") { queuePosition(position) }
            })
        }

        private fun queuePosition(position: RavensightPosition?) {
            if (position == null) return
            if (!position.isValid) {
                logOnce("position_shape", Log.WARN, "samplePositions: the position must have finite x and y and a level name, or be null; no sample sent (further bad positions are not logged)")
                return
            }
            if (!positionAllowed()) return
            if (core.track("rs_position", stamp(position.eventData()), timestampMs = clock())) {
                positionCount++
                schedulePersist()
                if (core.queueSize >= RavensightCoreConfig.MAX_BATCH_SIZE) pump()
            }
        }

        // --- Lifecycle signals, main thread -----------------------------------

        private fun observeProcessLifecycle() {
            try {
                ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) = onForegroundSignal()
                    override fun onStop(owner: LifecycleOwner) = onBackgroundSignal()
                })
                processLifecycleObserved = true
            } catch (t: Throwable) {
                Log.w(TAG, "process lifecycle unavailable, falling back to activity callbacks", t)
            }
        }

        /** True when the process lifecycle is driving foreground and background. */
        private fun processLifecycleWorks(): Boolean = processLifecycleObserved && try {
            ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)
        } catch (t: Throwable) {
            false
        }

        /**
         * Frames are sampled only while the app is in the foreground and
         * tracking is on, so a disabled client never holds a callback. The
         * single send per session is sendHealth's job, not this gate's.
         */
        private fun applyFrameSampling() {
            if (!config.performance) return
            onMain {
                runSafely("frame sampling") {
                    if (uiForeground && effectiveEnabled()) frames?.start() else frames?.stop()
                }
            }
        }

        internal fun onForegroundSignal() {
            val now = clock()
            uiForeground = true
            applyFrameSampling()
            post("foreground") { foreground(now) }
        }

        internal fun onBackgroundSignal() {
            val now = clock()
            uiForeground = false
            applyFrameSampling()
            post("background") { background(now) }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            readPlaytestExtras(activity)
        }

        override fun onActivityStarted(activity: Activity) {
            // Fallback only: the process lifecycle already debounces rotation.
            if (processLifecycleWorks()) return
            startedActivities++
            if (startedActivities == 1) onForegroundSignal()
        }

        override fun onActivityStopped(activity: Activity) {
            if (processLifecycleWorks()) return
            if (startedActivities == 0) return
            startedActivities--
            // A configuration change (rotation, dark mode, a resize) stops
            // the old Activity before the new one starts; that is not a
            // background. The new Activity's start then signals a foreground
            // that was never left, which changes nothing.
            if (startedActivities == 0 && !activity.isChangingConfigurations) onBackgroundSignal()
        }

        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}

        private fun readPlaytestExtras(activity: Activity) {
            if (firstActivitySeen) return
            firstActivitySeen = true
            var (token, runId) = try {
                val intent = activity.intent
                intent?.getStringExtra(EXTRA_PLAYTEST_TOKEN) to intent?.getStringExtra(EXTRA_PLAYTEST_RUN_ID)
            } catch (t: Throwable) {
                null to null
            }
            // Any app on the device can launch an exported Activity with
            // extras, and a playtest run ignores the player's opt-out. So the
            // extras count only in a debuggable build, or when the studio
            // opted in through the manifest meta-data.
            if (!token.isNullOrBlank() && !playtestIntentAllowed()) {
                Log.w(TAG, "playtest intent extras ignored: the app is not debuggable and the manifest has no $META_ALLOW_PLAYTEST_INTENT meta-data set to true")
                token = null
                runId = null
            }
            post("playtest extras") {
                if (!token.isNullOrBlank()) choosePlaytest(token, runId, "intent")
                resolveDeviceId()
            }
        }

        private fun playtestIntentAllowed(): Boolean {
            val info = app.applicationInfo
            if (info != null && info.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) return true
            val meta = try {
                app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA).metaData
            } catch (t: Throwable) {
                null
            } ?: info?.metaData
            return meta?.getBoolean(META_ALLOW_PLAYTEST_INTENT, false) == true
        }

        // --- Lifecycle, worker thread -------------------------------------------

        private fun foreground(now: Long) {
            inForeground = true
            if (!foregrounded) {
                firstForeground(now)
                return
            }
            deleteMarker()
            val backgroundedAt = backgroundedAtMs
            backgroundedAtMs = null
            if (backgroundedAt != null && now - backgroundedAt >= config.sessionTimeoutMs) {
                endSessionAfterBackground(backgroundedAt)
                queueGameStarted(now)
            } else if (backgroundedAt != null && config.trackPauseEvents) {
                core.track("game_resumed", stamp(emptyMap()), timestampMs = now)
            }
            if (core.isActive) scheduleTick()
            pump()
        }

        private fun firstForeground(now: Long) {
            core.setEnabled(effectiveEnabled())
            if (!playtestChosen) {
                val token = deps.env(ENV_PLAYTEST_TOKEN)
                if (!token.isNullOrBlank()) choosePlaytest(token, deps.env(ENV_PLAYTEST_RUN_ID), "environment")
            }
            resolveDeviceId()
            reportExitFromLastLaunch(now)
            collectEarlierCrashes(now)
            foregrounded = true
            queueGameStarted(now)
            loadQueue(now)
            if (core.isActive) scheduleTick()
            pump()
            identifyIfDue(wantSession = true)
        }

        private fun background(now: Long) {
            inForeground = false
            if (!foregrounded) return
            backgroundedAtMs = now
            if (config.trackPauseEvents) core.track("game_paused", stamp(emptyMap()), timestampMs = now)
            writeMarker(now)
            sendHealth(now)
            if (config.flushOnBackground) pump()
            persistQueue()
        }

        /**
         * One health event per session, on background entry (Android has no
         * exit callback). Nothing is sent when no sample was taken.
         */
        private fun sendHealth(now: Long) {
            if (!config.performance || healthSent || !effectiveEnabled()) return
            val summary = frameSampler.summary() ?: return
            val data = TypedEvents.health(summary, deps.memoryMb(), bootMs)
            if (core.track("health", stamp(data), timestampMs = now)) healthSent = true
        }

        /** The app stayed in the background past the timeout: close the old session. */
        private fun endSessionAfterBackground(backgroundedAt: Long) {
            if (config.trackLifecycleEvents && !exitedQueued && core.isActive && core.isSessionValid()) {
                exitedQueued = true
                // The old session's own leftovers first, then its exit.
                drainBatchesNow()
                val token = core.sessionToken
                if (token != null && core.isActive && !core.keyRefused && effectiveEnabled() && core.retryInMs == 0L) {
                    val result = postGameExited(token, backgroundedAt)
                    if (result.status != 202) verbose("game_exited for the old session answered HTTP ${result.status}, dropped")
                    if (result.status == 403) {
                        val reason = RavensightReason.forRefusal(403, result.errorCode("")) ?: RavensightReason.INVALID_KEY
                        core.onRefused(reason)
                        handleRefusal(reason)
                    }
                }
            }
            core.invalidateSession()
            startedQueued = false
            exitedQueued = false
            healthSent = false
            frameSampler.clear()
            errorState.newSession()
            trail.clear()
            sessionStartMs = clock()
        }

        private fun queueGameStarted(now: Long) {
            if (!config.trackLifecycleEvents || startedQueued || !foregrounded || !core.isActive) return
            startedQueued = true
            // First in the queue, so nothing tracked before the foreground
            // (a push handler, say) lands ahead of the session's start.
            core.track("game_started", stamp(emptyMap()), timestampMs = now, atHead = true)
        }

        private fun applyEnabled() {
            core.setEnabled(effectiveEnabled())
            if (!effectiveEnabled() && optedOut && !isPlaytest) {
                // The player said no: nothing tracked before may be sent later.
                queueStore?.delete()
                persistedRevision = core.revision
            } else {
                persistQueue()
            }
            if (core.isActive) {
                if (foregrounded) {
                    queueGameStarted(clock())
                    scheduleTick()
                    pump()
                    identifyIfDue(wantSession = true)
                }
            } else {
                stopTick()
            }
        }

        private fun choosePlaytest(token: String, runId: String?, source: String) {
            if (playtestChosen || token.isBlank()) return
            playtestChosen = true
            isPlaytest = true
            playtestToken = token.trim()
            if (runId.isNullOrBlank()) {
                logOnce("playtest_no_run", Log.ERROR, "playtest token without a run id ($source); not running as a real player, sending stopped for this run")
                core.stopForRun(RavensightReason.SESSION_FAILED)
                return
            }
            deviceId = "pt-${runId.trim()}"
            core.invalidateSession()
            core.setEnabled(effectiveEnabled())
            verbose("playtest run ${runId.trim()} from $source")
        }

        /**
         * Loads the saved id, or makes and saves one. Never while inert, and
         * with [RavensightConsent.OPT_IN] none is made before the player's
         * yes (an id an earlier yes saved is still read).
         */
        private fun resolveDeviceId() {
            if (deviceId != null || isPlaytest || inert) return
            val saved = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotEmpty() }
            if (saved == null && consent == RavensightConsent.OPT_IN && optedOut) return
            deviceId = saved ?: newDeviceId().also { prefs.edit().putString(KEY_DEVICE_ID, it).commit() }
        }

        /**
         * A copy of [data] carrying the next rs_event_id and the tags of the
         * experiments exposed this run. A well-formed rs_exp_ value of the
         * game's is kept; a malformed one is removed (and the SDK's own used).
         */
        private fun stamp(data: Map<String, Any?>): Map<String, Any?> {
            val prefix = deviceId?.let { RavensightEventIds.prefixFor(it) } ?: launchPrefix
            val copy = LinkedHashMap(data)
            copy.keys.filter { it.startsWith("rs_exp_") }.forEach { key ->
                val value = copy[key] as? String
                if (!EXPERIMENT_KEY.matches(key.removePrefix("rs_exp_")) || value == null || !VARIANT.matches(value)) copy.remove(key)
            }
            if (cachedConfig() != null) {
                for ((key, variant) in exposed) if (!copy.containsKey("rs_exp_$key")) copy["rs_exp_$key"] = variant
            }
            copy[RavensightLimits.EVENT_ID_KEY] = eventIds.next(prefix)
            return copy
        }

        /**
         * A typed config read: every assigned experiment not yet exposed this
         * run becomes exposed, and one rs_exposure event carrying their tags
         * is queued.
         */
        private fun expose() {
            val experiments = cachedConfig()?.experiments ?: return
            var fresh = false
            for ((key, variant) in experiments) if (exposed.putIfAbsent(key, variant) == null) fresh = true
            if (fresh) track("rs_exposure", emptyMap())
        }

        /** A fetch replaced the assignments: stopped experiments are no longer tagged. */
        private fun pruneExposed(experiments: Map<String, String>) {
            for (key in exposed.keys.toList()) {
                val variant = experiments[key]
                if (variant == null) exposed.remove(key) else exposed[key] = variant
            }
        }

        // --- The exit marker ----------------------------------------------------

        private fun writeMarker(backgroundedAt: Long) {
            if (isPlaytest || !config.trackLifecycleEvents || !core.isActive || !core.isSessionValid()) return
            val token = core.sessionToken ?: return
            prefs.edit()
                .putString(KEY_MARKER_TOKEN, token)
                .putLong(KEY_MARKER_EXPIRES_AT, core.sessionExpiresAtMs)
                .putLong(KEY_MARKER_BACKGROUNDED_AT, backgroundedAt)
                .commit()
        }

        private fun deleteMarker() {
            if (!prefs.contains(KEY_MARKER_TOKEN)) return
            prefs.edit()
                .remove(KEY_MARKER_TOKEN)
                .remove(KEY_MARKER_EXPIRES_AT)
                .remove(KEY_MARKER_BACKGROUNDED_AT)
                .commit()
        }

        /**
         * A marker left by the last launch means the app was killed in the
         * background: report that session's exit, once, before anything else.
         */
        private fun reportExitFromLastLaunch(now: Long) {
            val token = prefs.getString(KEY_MARKER_TOKEN, null)
            val expiresAt = prefs.getLong(KEY_MARKER_EXPIRES_AT, 0L)
            val backgroundedAt = prefs.getLong(KEY_MARKER_BACKGROUNDED_AT, 0L)
            if (token == null) return
            deleteMarker()
            if (token.isEmpty() || isPlaytest || !core.isActive || core.keyRefused || now >= expiresAt || backgroundedAt <= 0L) return
            val result = postGameExited(token, backgroundedAt)
            verbose("last launch's game_exited answered HTTP ${result.status}")
        }

        /**
         * One POST of game_exited on [token], outside the queue, so it can
         * never move to another session. One attempt; the caller drops it
         * whatever the answer.
         */
        private fun postGameExited(token: String, backgroundedAt: Long): HttpResult {
            val event = JSONObject()
                .put("event", "game_exited")
                .put("data", RavensightJson.toJsonValue(stamp(emptyMap())))
                .put("timestamp", backgroundedAt / 1000L)
            val body = JSONObject().put("events", JSONArray().put(event))
            return transport.request("POST", "$apiUrl/track/batch", headers("X-Session-Token" to token), body.toString())
        }

        // --- The driver loop, worker thread only ---------------------------------

        /**
         * One protocol step per worker message, so a setEnabled or opt-out
         * posted meanwhile runs before the next request.
         */
        private fun pump() {
            worker.remove(pumpRunnable)
            if (!foregrounded) return
            // An opt-out set from another thread wins before the next request,
            // even if its own worker message has not run yet.
            if (!effectiveEnabled()) core.setEnabled(false)
            when (val action = core.nextAction()) {
                is RavensightAction.Idle -> return
                is RavensightAction.WaitUntil -> {
                    val delay = (action.atMs - clock()).coerceAtLeast(1L)
                    worker.postDelayed(pumpRunnable, delay)
                    return
                }
                is RavensightAction.CheckSettings -> checkSettings()
                is RavensightAction.OpenSession -> openSession()
                is RavensightAction.SendBatch -> sendBatch(action.events)
            }
            worker.post(pumpRunnable)
        }

        /** Sends batches on the current session right now, without opening a new one. */
        private fun drainBatchesNow() {
            repeat(MAX_DRAIN_STEPS) {
                if (!effectiveEnabled()) {
                    core.setEnabled(false)
                    return
                }
                val action = core.nextAction() as? RavensightAction.SendBatch ?: return
                sendBatch(action.events)
            }
        }

        private fun headers(vararg pairs: Pair<String, String>): Map<String, String> {
            val map = HashMap<String, String>()
            for ((k, v) in pairs) map[k] = v
            playtestToken?.let { map["X-Ravensight-Playtest"] = it }
            return map
        }

        private fun checkSettings() {
            val result = transport.request("GET", "$apiUrl/settings", headers("X-API-Key" to config.ingestKey), null)
            val value = result.json?.takeIf { it.has("trackingEnabled") }?.optBoolean("trackingEnabled")
            val errorCode = result.errorCode("")
            val refusal = RavensightReason.forRefusal(result.status, errorCode)
            core.onSettingsResult(result.status, value, errorCode, result.retryAfterSec)
            if (result.status == 200 && core.trackingEnabled) {
                readErrorCapture(result.json)
                readPositionSampling(result.json)
            }
            when {
                refusal != null -> handleRefusal(refusal)
                !core.trackingEnabled -> handleRefusal(RavensightReason.TRACKING_DISABLED)
                core.reason == RavensightReason.RATE_LIMITED && result.status != 200 ->
                    verbose("settings check rate limited (HTTP ${result.status}), waiting")
                result.status != 200 ->
                    verbose("settings check failed (HTTP ${result.status}), assuming tracking enabled")
            }
        }

        private fun currentConfigScope(): String {
            val text = JSONArray(listOf(apiUrl, config.ingestKey, deviceId, "android", gameVersion, isPlaytest)).toString()
            return java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }

        @Synchronized private fun cachedConfig(): RemoteConfig? {
            if (!active || !effectiveEnabled() || deviceId == null) return null
            val scope = currentConfigScope()
            if (remoteScope != scope) {
                remoteScope = scope
                remoteConfig = if (!isPlaytest && prefs.getString("config_scope", null) == scope) prefs.getString("config_document", null)?.let(RemoteConfig::parse) else null
            }
            return remoteConfig
        }

        fun <T> getConfig(key: String, fallback: T): T {
            val document = cachedConfig() ?: return fallback
            expose()
            return document.get(key, fallback)
        }

        fun fetchConfig() {
            if (!active || !effectiveEnabled() || deviceId == null || !configPending.compareAndSet(false, true)) return
            val generation = configGeneration.get()
            post("fetchConfig") {
                try {
                    if (!active || !effectiveEnabled() || generation != configGeneration.get()) return@post
                    val scope = currentConfigScope()
                    val cached = cachedConfig()
                    val requestHeaders = headers("X-API-Key" to config.ingestKey).toMutableMap()
                    cached?.etag?.let { requestHeaders["If-None-Match"] = it }
                    fun encode(value: String) = java.net.URLEncoder.encode(value, "UTF-8")
                    val result = transport.request("GET", "$apiUrl/ingest/config?deviceId=${encode(deviceId!!)}&platform=android&gameVersion=${encode(gameVersion)}", requestHeaders, null)
                    if (!active || !effectiveEnabled() || generation != configGeneration.get() || scope != currentConfigScope()) return@post
                    val fresh = if (result.status == 200) RemoteConfig.parse(result.body) else null
                    if (fresh != null) {
                        pruneExposed(fresh.experiments)
                        synchronized(this) {
                            remoteConfig = fresh; remoteScope = scope
                            if (!isPlaytest) prefs.edit().putString("config_scope", scope).putString("config_document", fresh.raw).apply()
                        }
                    }
                    emit { it.onConfigReady(if (fresh != null) "network" else if (cached != null) "cache" else "default") }
                } finally { configPending.set(false) }
            }
        }

        private fun openSession() {
            if (deviceId == null) resolveDeviceId()
            val id = deviceId ?: run {
                // Only a stopped playtest run has no id, and it never gets here.
                core.onSessionResult(0, null)
                return
            }
            val body = JSONObject()
                .put("deviceId", id)
                .put("gameVersion", gameVersion)
                .put("platform", "android")
                .put("sdk", "android/$VERSION")
            distribution?.let { body.put("distribution", it) }
            if (deviceFields.isNotEmpty()) body.put("device", JSONObject(deviceFields as Map<*, *>))
            // The player's own sessions only, never a playtest run's.
            val link = campaignLink.forSession(playtest = playtestToken != null)
            link?.let { body.put("campaignLink", it) }
            val result = transport.request("POST", "$apiUrl/session", headers("X-API-Key" to config.ingestKey), body.toString())
            val json = result.json
            val signing = json?.optJSONObject("signing")?.takeIf { it.optString("algorithm") == "HMAC-SHA256" }
            @Suppress("UNCHECKED_CAST")
            val outcome = core.onSessionResult(
                status = result.status,
                token = json?.optString("token")?.takeIf { it.isNotEmpty() },
                expiresAtSec = json?.optLong("expiresAt")?.takeIf { it > 0 },
                expiresInSec = json?.optLong("expiresIn")?.takeIf { it > 0 },
                retryAfterSec = result.retryAfterSec,
                errorCode = json?.optString("error")?.takeIf { it.isNotEmpty() },
                origin = json?.optJSONObject("origin")?.let { RavensightJson.toPlain(it) as Map<String, Any?> },
                signingSecret = signing?.optString("secret")?.takeIf { it.isNotEmpty() },
                serverTimeSec = signing?.optLong("serverTime")?.takeIf { it > 0 },
            )
            // Dropped only once a session opened (201 with a token).
            campaignLink.onSessionAnswer(link, opened = outcome is SessionOutcome.Ready)
            when (outcome) {
                is SessionOutcome.Ready -> {
                    verbose("session ready")
                    readErrorCapture(json)
                    readPositionSampling(json)
                    if (!isPlaytest) {
                        identity.onSessionAnswer(json?.optJSONObject("identify")?.optString("salt")?.takeIf { it.isNotEmpty() })
                        identifyIfDue(wantSession = false, freshToken = core.sessionToken)
                    }
                    if (!inForeground) backgroundedAtMs?.let { writeMarker(it) }
                    if (foregrounded && core.isActive) scheduleTick()
                    emit { it.onSessionReady() }
                    fetchConfig()
                }
                is SessionOutcome.RateLimited -> {
                    verbose("session creation rate limited (${outcome.reason})")
                    emit { it.onSessionFailed(outcome.reason) }
                }
                is SessionOutcome.Failed -> {
                    verbose("session creation failed (${outcome.reason}), will retry")
                    emit { it.onSessionFailed(outcome.reason) }
                }
                is SessionOutcome.Refused -> {
                    handleRefusal(outcome.reason)
                    emit { it.onSessionFailed(outcome.reason) }
                }
            }
        }

        private fun sendBatch(events: List<RavensightEvent>) {
            val token = core.sessionToken ?: return
            val current = core.sessionOrigin?.get("session") as? String
            val payload = JSONObject().put(
                "events",
                RavensightJson.toJsonValue(
                    events.map {
                        val item = linkedMapOf<String, Any?>("event" to it.name, "data" to it.data, "timestamp" to it.timestampMs)
                        // Tracked under an earlier session: that session's origin, verbatim.
                        if (it.origin != null && it.originSession != current) item["origin"] = it.origin
                        item
                    },
                ),
            )
            val body = payload.toString()
            val requestHeaders = headers("X-Session-Token" to token).toMutableMap()
            core.signingSecret?.let { secret ->
                // Over the exact bytes sent, before compression.
                val timestamp = (clock() + core.clockOffsetMs) / 1000L
                requestHeaders["X-Ravensight-Timestamp"] = timestamp.toString()
                requestHeaders["X-Ravensight-Signature"] = RavensightWire.signatureHeader(secret, timestamp, body)
            }
            val compressed = !core.gzipRefused && body.toByteArray(Charsets.UTF_8).size >= RavensightWire.GZIP_THRESHOLD
            // The transport compresses a body marked gzip.
            if (compressed) requestHeaders["Content-Encoding"] = "gzip"
            val result = transport.request("POST", "$apiUrl/track/batch", requestHeaders, body)
            val errorCode = result.json?.optString("error")?.takeIf { it.isNotEmpty() }
            val index = result.json?.takeIf { it.has("index") }?.optInt("index", -1)?.takeIf { it >= 0 }
            val outcome = core.onBatchResult(result.status, result.retryAfterSec, errorCode, index, compressed)
            // The removal is on disk before anything else happens.
            persistQueue()
            when (outcome) {
                is BatchOutcome.Flushed -> {
                    verbose("flushed ${outcome.count} events")
                    emit { it.onEventsFlushed(outcome.count) }
                }
                is BatchOutcome.SessionExpired -> verbose("session invalid or expired, refreshing")
                is BatchOutcome.RateLimited -> {
                    verbose("track/batch rate limited (${outcome.reason})")
                    emit { it.onFlushFailed(outcome.reason) }
                }
                is BatchOutcome.BatchSplit ->
                    verbose("batch rejected, splitting to ${outcome.newLimit}")
                is BatchOutcome.EventRejected ->
                    logOnce("event_rejected", Log.WARN, "dropped ${outcome.count} event(s) the server rejected with HTTP ${result.status} (counted as dropped)")
                is BatchOutcome.PlainBodyRequired ->
                    verbose("compressed body refused (HTTP 415), sending uncompressed")
                is BatchOutcome.Failed -> {
                    verbose("batch flush failed (${outcome.reason}), will retry")
                    emit { it.onFlushFailed(outcome.reason) }
                }
                is BatchOutcome.Refused -> {
                    handleRefusal(outcome.reason)
                    emit { it.onFlushFailed(outcome.reason) }
                }
            }
        }

        /** A 401 or 403 that stops automatic sending: log once, tell the game. */
        private fun handleRefusal(reason: String) {
            when (reason) {
                RavensightReason.INVALID_KEY -> {
                    stopTick()
                    logOnce(reason, Log.WARN, "Ravensight: ingest key refused (invalid_key), sending stopped for this run. Check your gt_live_ or gt_pub_ key.")
                }
                RavensightReason.TRACKING_DISABLED -> {
                    stopTick()
                    if (loggedOnce.add(reason)) {
                        Log.i(TAG, "tracking disabled by the server for this game, sending stopped for this run")
                        emit { it.onTrackingDisabled("server") }
                    }
                }
                RavensightReason.PLAYTEST_JOB_CLOSED -> {
                    stopTick()
                    logOnce(reason, Log.ERROR, "playtest job closed (playtest_job_closed), sending stopped for this run")
                }
                else -> {
                    stopTick()
                    logOnce(reason, Log.ERROR, "playtest token refused (invalid_playtest_token), sending stopped for this run")
                }
            }
        }

        // --- Feedback and suggestions, worker thread only -------------------------

        private fun sendFeedback(message: String, category: String?, rating: Int) {
            if (!category.isNullOrEmpty() && category !in RavensightConfig.FEEDBACK_CATEGORIES) {
                Log.w(TAG, "feedback category must be one of ${RavensightConfig.FEEDBACK_CATEGORIES.joinToString(", ")}")
                emit { it.onFeedbackFailed("invalid_category") }
                return
            }
            if (rating != 0 && rating !in 1..5) {
                Log.w(TAG, "feedback rating must be 0 (omitted) or an integer from 1 to 5")
                emit { it.onFeedbackFailed("invalid_rating") }
                return
            }
            if (!core.isActive || core.keyRefused) {
                verbose("tracking is off, feedback not sent")
                emit { it.onFeedbackFailed("disabled") }
                return
            }
            if (message.isBlank()) {
                Log.w(TAG, "feedback message is empty")
                emit { it.onFeedbackFailed("empty_message") }
                return
            }
            val token = core.sessionToken?.takeIf { core.isSessionValid() }
            if (token == null) {
                verbose("no valid session yet, cannot submit feedback")
                emit { it.onFeedbackFailed("no_session") }
                core.requestSession()
                pump()
                return
            }

            val payload = JSONObject().put("message", message)
            if (!category.isNullOrEmpty()) payload.put("category", category)
            if (rating > 0) payload.put("rating", rating)

            val result = transport.request("POST", "$apiUrl/feedback", headers("X-Session-Token" to token), payload.toString())
            val errorCode = result.errorCode("http_${result.status}")
            when (result.status) {
                201 -> emit { it.onFeedbackSubmitted() }
                401 -> {
                    // The session expired or was revoked: open a new one for next time.
                    core.invalidateSession()
                    core.requestSession()
                    emit { it.onFeedbackFailed(errorCode) }
                    pump()
                }
                403 -> {
                    val reason = RavensightReason.forRefusal(403, errorCode) ?: RavensightReason.INVALID_KEY
                    core.onRefused(reason)
                    handleRefusal(reason)
                    emit { it.onFeedbackFailed(errorCode) }
                }
                else -> {
                    verbose("feedback submission failed (HTTP ${result.status})")
                    emit { it.onFeedbackFailed(errorCode) }
                }
            }
        }

        private fun requestSuggestions() {
            if (!foregrounded || !core.isActive || core.keyRefused) {
                emit { it.onSuggestionsReceived(emptyList()) }
                return
            }
            val result = transport.request("GET", "$apiUrl/agent/suggestions", headers("X-API-Key" to config.ingestKey), null)
            val suggestions: List<Any?> = if (result.status == 200) {
                val array = result.json?.optJSONArray("suggestions")
                @Suppress("UNCHECKED_CAST")
                if (array != null) RavensightJson.toPlain(array) as List<Any?> else emptyList()
            } else {
                RavensightReason.forRefusal(result.status, result.errorCode(""))?.let {
                    core.onRefused(it)
                    handleRefusal(it)
                }
                verbose("fetchSuggestions failed (HTTP ${result.status})")
                emptyList()
            }
            emit { it.onSuggestionsReceived(suggestions) }
        }

        // --- Automatic error capture ---------------------------------------------

        /**
         * Key, consent, this build's [RavensightConfig.captureErrors], an
         * active SDK, and the game's switch not known to be off. Before the
         * switch is known captures are held (see [ErrorCaptureState]).
         */
        private fun captureWanted(): Boolean =
            !inert && config.captureErrors && effectiveEnabled() && serverAllows &&
                !(errorState.answered && !errorState.enabled)

        /** Installs the crash hook the first time capture is wanted; arms or disarms it after. */
        private fun syncErrorCapture() {
            val want = captureWanted()
            if (want && deps.installCrashHandler) {
                CrashHandler.install()
                CrashHandler.sink = crashSink
            }
            crashArmed = want
            trailOn = want && errorState.answered && errorState.trail
            if (!want) errorState.discardHeld()
            if (!trailOn) trail.clear()
        }

        /**
         * The crashing thread: write the crash to app-private storage,
         * synchronously, for the next launch. The SDK's own worker thread is
         * never captured. The handler then calls the previous one.
         */
        private fun recordCrash(thread: Thread, error: Throwable) {
            if (!crashArmed) return
            if (workerLazy.isInitialized() && (worker as? HandlerWorker)?.thread === thread) return
            val text = if (trailOn) trail.text() else null
            crashStore.write(AutoError.crash(error, clock(), text))
        }

        /**
         * The first foreground of a launch: crashes the last process wrote,
         * then, on API 30 and later, native crashes and ANRs the platform
         * recorded since the last look. Without capture they are deleted
         * unsent and the exit baseline is forgotten.
         */
        private fun collectEarlierCrashes(now: Long) {
            if (inert) return
            val stored = crashStore.takeAll()
            if (!captureWanted()) {
                prefs.edit().remove(KEY_EXIT_SEEN_AT).apply()
                return
            }
            stored.forEach(::offerCapture)
            if (Build.VERSION.SDK_INT < 30) return
            val records: List<ExitRecord> = try {
                deps.exitReasons(app)
            } catch (_: Throwable) {
                emptyList()
            }
            val lastSeen = if (prefs.contains(KEY_EXIT_SEEN_AT)) prefs.getLong(KEY_EXIT_SEEN_AT, 0L) else null
            val selection = ExitReasons.select(records, lastSeen, now)
            prefs.edit().putLong(KEY_EXIT_SEEN_AT, selection.lastSeenMs).apply()
            selection.toReport.forEach(::offerCapture)
        }

        private fun offerCapture(error: AutoError) {
            if (!captureWanted()) return
            errorState.offer(error)?.let { queueCapture(error, it) }
        }

        private fun queueCapture(error: AutoError, data: Map<String, Any?>) {
            core.track("error", stamp(data), timestampMs = error.atMs, auto = true)
        }

        /** Reads `errorCapture: { enabled, trail }` from a settings or session answer. */
        private fun readErrorCapture(json: JSONObject?) {
            val answer = json?.optJSONObject("errorCapture")
            val enabled = answer?.let { it.opt("enabled") != false }
            val trailSwitch = answer?.let { it.opt("trail") == true }
            val released = errorState.onAnswer(enabled, trailSwitch, answer != null)
            syncErrorCapture()
            if (captureWanted()) released.forEach { (error, data) -> queueCapture(error, data) }
        }

        /** Opt-out or a new identity: nothing captured earlier may be sent. */
        private fun forgetCaptures() {
            crashStore.clear()
            prefs.edit().remove(KEY_EXIT_SEEN_AT).apply()
            errorState.discardHeld()
            trail.clear()
        }

        fun log(level: String, message: String) {
            if (trailOn) trail.add(clock() - sessionStartMs, level, message)
        }

        // --- Helpers ------------------------------------------------------------

        private fun scheduleTick() {
            if (tickScheduled || config.flushIntervalMs <= 0) return
            tickScheduled = true
            worker.postDelayed(tickRunnable, config.flushIntervalMs)
        }

        private fun stopTick() {
            tickScheduled = false
            worker.remove(tickRunnable)
        }

        /** Runs [body] on the worker; nothing it throws can reach the looper. */
        private fun post(what: String, body: () -> Unit) {
            if (inert) return
            worker.post(Runnable { runSafely(what, body) })
        }

        private fun runSafely(what: String, body: () -> Unit) {
            try {
                body()
            } catch (t: Throwable) {
                Log.e(TAG, "$what failed inside the SDK, ignored", t)
            }
            try {
                publish()
            } catch (t: Throwable) {
                Log.e(TAG, "status update failed inside the SDK, ignored", t)
            }
        }

        /** Copies worker state to the mirrors other threads read, and reports a status change. */
        private fun publish() {
            serverAllows = core.trackingEnabled && core.stopReason == null
            active = serverAllows && effectiveEnabled()
            syncErrorCapture()
            syncPositionTimer()
            ready = core.isSessionValid()
            sessionToken = core.sessionToken
            val reason = core.reason
            statusReason = reason
            if (reason != lastPublishedReason) {
                lastPublishedReason = reason
                emit { it.onStatusChanged(reason) }
            }
        }

        private fun emit(call: (RavensightListener) -> Unit) {
            val target = listener ?: return
            mainPost(Runnable { call(target) })
        }

        private fun onMain(body: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) body() else mainPost(Runnable(body))
        }

        private fun logOnce(key: String, priority: Int, message: String) {
            if (loggedOnce.add(key)) Log.println(priority, TAG, message)
        }

        private fun verbose(message: String) {
            if (config.verboseLogging) Log.i(TAG, message)
        }

        /** Debug only: warns once per event and key about a reserved rs_ key Ravensight does not expect. */
        private fun checkReservedKeys(eventName: String, data: Map<String, Any?>) {
            if (!config.verboseLogging) return
            for ((key, value) in data) {
                if (!key.startsWith("rs_")) continue
                val message = when (key) {
                    "rs_kind" -> if (value is String && value in RavensightConfig.RS_KINDS) {
                        null
                    } else {
                        "rs_kind \"$value\" on $eventName is not one of ${RavensightConfig.RS_KINDS.joinToString(", ")}"
                    }
                    "rs_event_id" -> "rs_event_id on $eventName is set by the SDK; your value is replaced"
                    "rs_invalid" -> "rs_invalid on $eventName is written by the server and is ignored from the SDK"
                    in TypedEvents.KEYS -> null
                    else -> "$key on $eventName uses the reserved rs_ prefix and is not read by Ravensight"
                }
                if (message != null && warnedReservedKeys.add("$eventName/$key")) Log.w(TAG, message)
            }
        }

        private fun appVersionName(): String = try {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "1.0.0"
        } catch (e: Exception) {
            "1.0.0"
        }

        // --- The persisted queue, worker thread only ------------------------------

        /** Reads the queue file once, when the first foreground may send. */
        private fun loadQueue(now: Long) {
            if (queueLoaded) return
            queueLoaded = true
            val store = queueStore ?: return
            if (isPlaytest || !core.isActive) return
            val loaded = store.load(now, config.maxQueueSize)
            core.countDropped(loaded.dropped)
            core.restore(loaded.events)
            if (loaded.events.isNotEmpty()) verbose("restored ${loaded.events.size} event(s) from the queue file")
            if (loaded.dropped > 0) persistQueue() else persistedRevision = core.revision
        }

        /** Writes the queue file within about a second of a change. */
        private fun schedulePersist() {
            if (queueStore == null || persistScheduled || core.revision == persistedRevision) return
            persistScheduled = true
            worker.postDelayed(persistRunnable, PERSIST_DELAY_MS)
        }

        /** Writes the queue file now when the queue changed. Never in a playtest run. */
        private fun persistQueue() {
            val store = queueStore ?: return
            if (isPlaytest || !queueLoaded || core.revision == persistedRevision) return
            persistedRevision = core.revision
            if (!store.save(core.snapshot())) {
                logOnce("queue_write", Log.WARN, "could not write the queue file; events stay in memory")
            }
        }

        /** The size the server's 8 KB ceiling counts (an error event's text one byte a character). */
        private fun countedBytes(data: Map<String, Any?>): Int = Ravensight.countedBytes(data)

        internal fun shutdownForTest() {
            positionProvider = null
            if (workerLazy.isInitialized()) worker.remove(positionRunnable)
            positionTimerSeconds = 0
            samplingPositions = false
            if (CrashHandler.sink === crashSink) CrashHandler.sink = null
            uiForeground = false
            applyFrameSampling()
            (app as? Application)?.unregisterActivityLifecycleCallbacks(this)
            if (workerLazy.isInitialized()) (worker as? HandlerWorker)?.quit()
            if (identifyExecutor.isInitialized()) identifyExecutor.value.shutdownNow()
        }

        internal fun queueSizeForTest(): Int = core.queueSize
        internal fun droppedForTest(): Long = core.stats.dropped

        /** Test hook: whether the worker (a HandlerThread in production) was ever created. */
        internal val workerCreatedForTest: Boolean
            get() = workerLazy.isInitialized()
    }

    private const val MAX_DRAIN_STEPS = 20

    /** How long a queue change may wait before the queue file is written. */
    internal const val PERSIST_DELAY_MS = 1000L

    internal val EXPERIMENT_KEY = Regex("^[a-z][a-z0-9_]{0,63}$")
    internal val VARIANT = Regex("^[a-z][a-z0-9_-]{0,39}$")

    /** A typed error event's text caps, in UTF-16 units. */
    private val TYPED_TEXT_CAPS = listOf("rs_message" to 200, "rs_stack" to 2000, "rs_trail" to 1500)

    /** An event's data as JSON, slashes unescaped as the server writes it. */
    internal fun jsonText(value: Any?): String = RavensightJson.toJsonValue(value).toString().replace("\\/", "/")

    /**
     * The size the server's 8 KB ceiling counts for one event's data: its
     * UTF-8 JSON bytes, except that an error event's rs_message (200),
     * rs_stack (2,000) and rs_trail (1,500) within their caps count one byte
     * a UTF-16 unit (docs/errors/CONTRACT.md defines the fields).
     */
    internal fun countedBytes(data: Map<String, Any?>): Int {
        var size = jsonText(data).toByteArray(Charsets.UTF_8).size
        if (data["rs_kind"] != "error") return size
        for ((key, cap) in TYPED_TEXT_CAPS) {
            val value = data[key] as? String ?: continue
            if (value.length > cap) continue
            size -= org.json.JSONObject.quote(value).replace("\\/", "/").toByteArray(Charsets.UTF_8).size - value.length
        }
        return size
    }

    /**
     * The model as sent. Meta Quest headsets run Horizon OS, which is Android:
     * Build.MANUFACTURER is "Oculus" (or "Meta") and Build.MODEL is the bare
     * name ("Quest 3"), so it is sent as "Meta Quest 3" to tell a headset from
     * a phone. Every other device sends Build.MODEL unchanged.
     */
    internal fun deviceModel(manufacturer: String?, model: String?): String {
        val name = model.orEmpty().trim()
        val maker = manufacturer.orEmpty().trim().lowercase()
        if ((maker == "oculus" || maker == "meta") && name.isNotEmpty() && !name.startsWith("Meta", ignoreCase = true)) {
            return "Meta $name"
        }
        return name
    }

    /** True on a Meta Quest headset (Horizon OS). */
    internal fun isQuest(manufacturer: String?, model: String?): Boolean {
        val maker = manufacturer.orEmpty().trim().lowercase()
        return (maker == "oculus" || maker == "meta") && model.orEmpty().contains("Quest", ignoreCase = true)
    }

    /** Build.MODEL and Build.VERSION.RELEASE: printable, trimmed, at most 128 characters. */
    internal fun defaultDeviceFields(): Map<String, String> {
        fun clean(value: String?): String =
            value.orEmpty().filter { it >= ' ' && it != '\u007f' }.trim().take(128)
        val fields = linkedMapOf<String, String>()
        clean(deviceModel(android.os.Build.MANUFACTURER, android.os.Build.MODEL)).takeIf { it.isNotEmpty() }?.let { fields["model"] = it }
        clean(android.os.Build.VERSION.RELEASE).takeIf { it.isNotEmpty() }?.let { fields["osVersion"] = it }
        return fields
    }
}

/** Where the SDK's worker messages run. A HandlerThread in production, a manual queue in tests. */
internal interface RavensightWorker {
    fun post(r: Runnable)
    fun postDelayed(r: Runnable, delayMs: Long)
    fun remove(r: Runnable)
}

internal class HandlerWorker : RavensightWorker {
    val thread = HandlerThread("Ravensight").apply { start() }
    private val handler = Handler(thread.looper)
    override fun post(r: Runnable) {
        handler.post(r)
    }
    override fun postDelayed(r: Runnable, delayMs: Long) {
        handler.postDelayed(r, delayMs)
    }
    override fun remove(r: Runnable) {
        handler.removeCallbacks(r)
    }
    fun quit() {
        thread.quitSafely()
    }
}

/** Seams for the unit tests. Production uses the defaults. */
internal class RavensightDeps(
    val reportUpload: ReportUpload? = null,
    val transport: RavensightTransport? = null,
    val clockMs: () -> Long = { System.currentTimeMillis() },
    val worker: RavensightWorker? = null,
    val mainPost: ((Runnable) -> Unit)? = null,
    val env: (String) -> String? = { System.getenv(it) },
    val observeProcessLifecycle: Boolean = true,
    val registerActivityCallbacks: Boolean = true,
    /** 0 <= x < 1 for the backoff jitter. */
    val random: () -> Double = { kotlin.random.Random.nextDouble() },
    /** Drive the Choreographer for health sampling. Tests feed frames by hand instead. */
    val frameCallbacks: Boolean = true,
    /** Replaces the Choreographer, so tests can see start and stop and fire frames. */
    val frameScheduler: FrameScheduler? = null,
    /** Used heap in MB, from Runtime. */
    val memoryMb: () -> Double? = {
        val rt = Runtime.getRuntime()
        (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
    },
    /** Milliseconds from process start to the SDK's start. */
    val bootMs: () -> Long? = { SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() },
    /** How earlier processes ended (ApplicationExitInfo, API 30 and later). */
    val exitReasons: (Context) -> List<ExitRecord> = { SystemExitReasons.read(it) },
    /** Set the process-wide uncaught exception handler. Tests that drive the hook by hand turn it off. */
    val installCrashHandler: Boolean = true,
    /** The device fields sent on the session. */
    val deviceFields: () -> Map<String, String> = { Ravensight.defaultDeviceFields() },
    /** Runs identify requests; a single background thread by default. */
    val identifyRunner: ((Runnable) -> Unit)? = null,
)

/** Where frame callbacks are scheduled. The Choreographer in production. */
internal interface FrameScheduler {
    fun post(callback: Choreographer.FrameCallback)
    fun remove(callback: Choreographer.FrameCallback)
}

internal object ChoreographerScheduler : FrameScheduler {
    override fun post(callback: Choreographer.FrameCallback) = Choreographer.getInstance().postFrameCallback(callback)
    override fun remove(callback: Choreographer.FrameCallback) = Choreographer.getInstance().removeFrameCallback(callback)
}

/** A frame callback that feeds a [FrameSampler]. Main thread only. */
internal class ChoreographerFrames(
    private val sampler: FrameSampler,
    private val scheduler: FrameScheduler,
) : Choreographer.FrameCallback {
    private var running = false

    fun start() {
        if (running) return
        running = true
        sampler.resetWindow()
        scheduler.post(this)
    }

    fun stop() {
        if (!running) return
        running = false
        scheduler.remove(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        sampler.onFrame(frameTimeNanos)
        scheduler.post(this)
    }
}
