package com.realityse.ravensight

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Sampled positions for Level heatmaps, on Robolectric with a fake transport,
 * a fake clock and a manual worker: the interval from the settings and session
 * answers, the timer, the cap, the gates and the rs_position event as sent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PositionSamplingTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private var now = 1_800_000_000_000L
    private val worker = ManualWorker { now }
    private val http = FakeTransport()

    /** positionSampling as the settings and session answers carry it; null leaves the key out. */
    private var settingsAnswer: Any? = null
    private var sessionAnswer: Any? = null
    private var sessions = 0
    /** The next batch is answered 401, so the SDK opens a new session at once. */
    private var refuseNextBatch = false

    private val here = RavensightPositionProvider { RavensightPosition(10.5, -2.0, "cave_2") }

    @Before
    fun setUp() {
        Ravensight.resetForTest()
        ShadowLog.clear()
        app.getSharedPreferences(Ravensight.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        http.override = { req ->
            when (req.path) {
                "/settings" -> HttpResult(200, JSONObject().put("trackingEnabled", true).apply { settingsAnswer?.let { put("positionSampling", it) } }.toString(), null)
                "/session" -> {
                    sessions++
                    HttpResult(201, JSONObject().put("token", "tok_$sessions").put("expiresIn", 86400).apply { sessionAnswer?.let { put("positionSampling", it) } }.toString(), null)
                }
                "/track/batch" -> if (refuseNextBatch) {
                    refuseNextBatch = false
                    HttpResult(401, "{\"error\":\"invalid_session\"}", null)
                } else {
                    null
                }
                else -> null
            }
        }
    }

    @After
    fun tearDown() {
        Ravensight.resetForTest()
    }

    private fun interval(seconds: Any?): JSONObject = JSONObject().put("intervalSeconds", seconds)

    private fun init(key: String = "gt_live_test", consent: RavensightConsent = RavensightConsent.OPT_OUT) {
        Ravensight.initialize(
            app,
            RavensightConfig(
                ingestKey = key, apiUrl = "https://api.example.test", gameVersion = "1.0.0", optional = true,
                consent = consent, captureErrors = false, trackLifecycleEvents = false, flushIntervalMs = 0,
            ),
            null,
            RavensightDeps(
                transport = http,
                clockMs = { now },
                worker = worker,
                mainPost = { it.run() },
                env = { null },
                observeProcessLifecycle = false,
                registerActivityCallbacks = false,
                random = { 0.5 },
                installCrashHandler = false,
            ),
        )
        worker.runDue()
    }

    private fun controller() = Ravensight.controllerForTest!!

    private fun foreground() {
        controller().onForegroundSignal()
        worker.runDue()
    }

    private fun background() {
        controller().onBackgroundSignal()
        worker.runDue()
    }

    /** Opens a session (and reads its answer) by sending one event. */
    private fun openSession() {
        Ravensight.track("opened")
        Ravensight.flush()
        worker.runDue()
    }

    /** One tick, as the timer runs it. */
    private fun tick() {
        worker.post(Runnable { controller().samplePositionNow() })
        worker.runDue()
    }

    private fun advance(ms: Long) {
        now += ms
        worker.runDue()
    }

    private fun flush() {
        Ravensight.flush()
        worker.runDue()
    }

    private fun samples(): List<JSONObject> = http.requests
        .filter { it.path == "/track/batch" }
        .flatMap { r ->
            val arr = JSONObject(r.body!!).getJSONArray("events")
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }
        .filter { it.getString("event") == "rs_position" }
        .map { it.getJSONObject("data") }

    private fun warnings(text: String) =
        ShadowLog.getLogsForTag(Ravensight.TAG).count { it.type == Log.WARN && it.msg.contains(text) }

    /** Sampling on from the settings answer, the provider set, the app in the foreground. */
    private fun running(seconds: Int = 5, provider: RavensightPositionProvider = here) {
        settingsAnswer = interval(seconds)
        sessionAnswer = interval(seconds)
        init()
        foreground()
        assertTrue(Ravensight.samplePositions(provider))
        worker.runDue()
    }

    // --- The answer ------------------------------------------------------------

    @Test
    fun `only the contract intervals are on`() {
        assertEquals(listOf(2, 5, 10, 30, 60), PositionSampling.INTERVAL_SECONDS)
        assertEquals(3600, PositionSampling.MAX_SAMPLES)
        fun seconds(json: String) = PositionSampling.intervalSeconds(JSONObject(json))
        for (on in listOf(2, 5, 10, 30, 60)) assertEquals(on, seconds("{\"positionSampling\":{\"intervalSeconds\":$on}}"))
        assertEquals(5, seconds("{\"positionSampling\":{\"intervalSeconds\":5.0}}"))
        for (off in listOf("0", "1", "3", "0.5", "5.5", "-5", "120", "\"5\"", "true", "null")) {
            assertEquals(off, 0, seconds("{\"positionSampling\":{\"intervalSeconds\":$off}}"))
        }
        assertEquals(0, seconds("{\"positionSampling\":\"yes\"}"))
        assertEquals(0, seconds("{\"positionSampling\":{}}"))
        assertEquals(0, seconds("{}"))
        assertEquals(0, PositionSampling.intervalSeconds(null))
    }

    @Test
    fun `position is a known rs_kind and rs_x and rs_y are known keys`() {
        assertTrue("position" in RavensightConfig.RS_KINDS)
        assertTrue("rs_x" in TypedEvents.KEYS && "rs_y" in TypedEvents.KEYS)
    }

    @Test
    fun `off by default`() {
        init()
        foreground()
        assertTrue(Ravensight.samplePositions(here))
        openSession()
        assertEquals(0, controller().positionSeconds)
        assertFalse(Ravensight.isSamplingPositions)
        tick()
        advance(120_000)
        flush()
        assertTrue(samples().isEmpty())
    }

    @Test
    fun `one second is off`() {
        settingsAnswer = interval(1)
        sessionAnswer = interval(1)
        init()
        foreground()
        Ravensight.samplePositions(here)
        openSession()
        assertFalse(Ravensight.isSamplingPositions)
        tick()
        flush()
        assertTrue(samples().isEmpty())
    }

    @Test
    fun `the session answer turns it on and a tick sends the event exactly`() {
        sessionAnswer = interval(5)
        init()
        foreground()
        Ravensight.samplePositions(here)
        worker.runDue()
        assertFalse("the settings answer had no interval", Ravensight.isSamplingPositions)
        openSession()
        assertTrue(Ravensight.isSamplingPositions)
        assertEquals(5, controller().positionTimerSeconds)
        tick()
        flush()
        val sent = samples()
        assertEquals(1, sent.size)
        val data = sent[0]
        assertTrue("every event carries an id", data.getString("rs_event_id").isNotEmpty())
        data.remove("rs_event_id")
        assertEquals(setOf("rs_kind", "rs_x", "rs_y", "level"), data.keys().asSequence().toSet())
        assertEquals("position", data.getString("rs_kind"))
        assertEquals(10.5, data.getDouble("rs_x"), 0.0)
        assertEquals(-2.0, data.getDouble("rs_y"), 0.0)
        assertEquals("cave_2", data.getString("level"))
    }

    @Test
    fun `the timer fires at the interval from the settings answer`() {
        running(seconds = 2)
        assertTrue(Ravensight.isSamplingPositions)
        advance(1_999)
        assertEquals(0, controller().positionCount)
        advance(1)
        assertEquals(1, controller().positionCount)
        advance(2_000)
        advance(2_000)
        assertEquals(3, controller().positionCount)
        flush()
        assertEquals(3, samples().size)
    }

    @Test
    fun `a new answer restarts the timer and zero or absent stops it`() {
        running(seconds = 10)
        openSession()
        assertEquals(10, controller().positionTimerSeconds)

        sessionAnswer = interval(30)
        newSession()
        assertEquals(30, controller().positionSeconds)
        assertEquals("a new interval restarts the timer", 30, controller().positionTimerSeconds)
        advance(10_000)
        assertEquals("the old 10 second timer is gone", 0, controller().positionCount)
        advance(20_000)
        assertEquals(1, controller().positionCount)

        sessionAnswer = interval(0)
        newSession()
        assertFalse("0 stops it", Ravensight.isSamplingPositions)
        flush()
        val sent = samples().size
        advance(120_000)
        tick()
        flush()
        assertEquals("nothing while off", sent, samples().size)

        sessionAnswer = interval(5)
        newSession()
        assertTrue(Ravensight.isSamplingPositions)
        sessionAnswer = null
        newSession()
        assertFalse("an answer without the field is off", Ravensight.isSamplingPositions)
    }

    /** The server drops the session, so the SDK opens a new one and reads its answer. */
    private fun newSession() {
        val before = sessions
        refuseNextBatch = true
        openSession()
        assertEquals("a new session opened", before + 1, sessions)
    }

    // --- The cap --------------------------------------------------------------------

    @Test
    fun `at most 3,600 samples a session, counted again for a new session`() {
        running()
        openSession()
        tick()
        assertEquals(1, controller().positionCount)
        controller().positionCount = PositionSampling.MAX_SAMPLES - 1
        tick()
        assertEquals("the 3,600th sample", 3600, controller().positionCount)
        tick()
        tick()
        flush()
        assertEquals("none past the cap", 2, samples().size)

        newSession()
        tick()
        flush()
        assertEquals("a new session starts a new count", 1, controller().positionCount)
        assertEquals(3, samples().size)
    }

    // --- Gates ----------------------------------------------------------------------

    @Test
    fun `nothing without consent`() {
        settingsAnswer = interval(5)
        sessionAnswer = interval(5)
        init(consent = RavensightConsent.OPT_IN)
        foreground()
        Ravensight.samplePositions(here)
        worker.runDue()
        assertFalse(Ravensight.isSamplingPositions)
        tick()
        advance(60_000)
        assertEquals(0, controller().positionCount)
        assertTrue(samples().isEmpty())

        Ravensight.setTrackingEnabled(app, true)
        worker.runDue()
        assertTrue("the player's yes starts it", Ravensight.isSamplingPositions)
        Ravensight.setTrackingEnabled(app, false)
        worker.runDue()
        assertFalse("withdrawing consent stops it", Ravensight.isSamplingPositions)
        tick()
        assertEquals(0, controller().positionCount)
    }

    @Test
    fun `nothing without a key`() {
        settingsAnswer = interval(5)
        init(key = "")
        assertFalse(Ravensight.samplePositions(here))
        assertFalse(Ravensight.isSamplingPositions)
        assertFalse("an inert SDK never starts its worker", controller().workerCreatedForTest)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `nothing before initialize`() {
        assertFalse(Ravensight.samplePositions(here))
        Ravensight.stopSamplingPositions()
        assertFalse(Ravensight.isSamplingPositions)
    }

    @Test
    fun `nothing while stopped or switched off by the server`() {
        running()
        Ravensight.setEnabled(false)
        worker.runDue()
        assertFalse(Ravensight.isSamplingPositions)
        tick()
        advance(60_000)
        assertEquals(0, controller().positionCount)
        Ravensight.setEnabled(true)
        worker.runDue()
        assertTrue(Ravensight.isSamplingPositions)

        Ravensight.resetForTest()
        http.trackingEnabled = false
        http.override = null
        init()
        foreground()
        Ravensight.samplePositions(here)
        worker.runDue()
        assertFalse(Ravensight.isSamplingPositions)
        tick()
        assertEquals(0, controller().positionCount)
    }

    @Test
    fun `nothing while the app is in the background`() {
        running()
        assertTrue(Ravensight.isSamplingPositions)
        background()
        assertFalse(Ravensight.isSamplingPositions)
        tick()
        advance(60_000)
        assertEquals(0, controller().positionCount)
        foreground()
        assertTrue(Ravensight.isSamplingPositions)
        tick()
        assertEquals(1, controller().positionCount)
    }

    // --- The provider ---------------------------------------------------------------

    @Test
    fun `a null position sends nothing and does not warn`() {
        running(provider = { null })
        tick()
        advance(60_000)
        flush()
        assertTrue(samples().isEmpty())
        assertEquals(0, warnings("samplePositions"))
    }

    @Test
    fun `a throwing provider is caught, warns once and sends nothing`() {
        var calls = 0
        running(provider = {
            calls++
            throw IllegalStateException("no player")
        })
        tick()
        tick()
        advance(5_000)
        advance(5_000)
        flush()
        assertEquals("two ticks and two timer fires", 4, calls)
        assertTrue(samples().isEmpty())
        assertEquals(1, warnings("threw"))
    }

    @Test
    fun `a bad position warns once and sends nothing`() {
        val bad = listOf(
            RavensightPosition(Double.NaN, 2.0, "a"),
            RavensightPosition(1.0, Double.POSITIVE_INFINITY, "a"),
            RavensightPosition(1.0, 2.0, ""),
            RavensightPosition(1.0, 2.0, "  "),
        )
        running()
        for (position in bad) {
            Ravensight.samplePositions { position }
            worker.runDue()
            tick()
        }
        flush()
        assertTrue(samples().isEmpty())
        assertEquals(1, warnings("must have finite x and y"))
        assertEquals(0, controller().positionCount)
    }

    // --- Stop -------------------------------------------------------------------------

    @Test
    fun `stopSamplingPositions and shutdown stop the timer`() {
        running()
        assertTrue(Ravensight.isSamplingPositions)
        Ravensight.stopSamplingPositions()
        worker.runDue()
        assertFalse(Ravensight.isSamplingPositions)
        advance(60_000)
        assertEquals(0, controller().positionCount)

        Ravensight.samplePositions(here)
        worker.runDue()
        assertTrue(Ravensight.isSamplingPositions)
        val old = controller()
        Ravensight.resetForTest()
        assertFalse(old.samplingPositions)
        advance(60_000)
        assertEquals(0, old.positionCount)
    }
}
