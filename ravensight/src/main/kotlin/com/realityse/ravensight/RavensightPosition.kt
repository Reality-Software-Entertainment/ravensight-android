package com.realityse.ravensight

/**
 * Where the player is, for sampled positions (Level heatmaps). [x] and [y]
 * are in the game's own units, the same units as the positions on its other
 * events; [level] is the level's name. A sample is sent only when x and y
 * are finite and level is not blank.
 */
data class RavensightPosition(
    val x: Double,
    val y: Double,
    val level: String,
) {
    /** True when x and y are finite and level has a character that is not white space. */
    val isValid: Boolean
        get() = x.isFinite() && y.isFinite() && level.isNotBlank()

    /** The event data of one sample, without rs_event_id. */
    internal fun eventData(): Map<String, Any?> =
        linkedMapOf("rs_kind" to "position", "rs_x" to x, "rs_y" to y, "level" to level)
}

/**
 * The game's answer to "where is the player now", for
 * [Ravensight.samplePositions]. Called on the main thread at each tick.
 * Returns null when there is nothing to sample (a menu, a cutscene, a
 * loading screen).
 */
fun interface RavensightPositionProvider {
    fun position(): RavensightPosition?
}

internal object PositionSampling {
    /** The sampling intervals, in seconds, a game's settings may give. Anything else is off. */
    val INTERVAL_SECONDS: List<Int> = listOf(2, 5, 10, 30, 60)

    /** The most position samples one session sends. */
    const val MAX_SAMPLES = 3600

    /**
     * Reads `positionSampling: { intervalSeconds }` from a settings or session
     * answer. Absent, 0, 1, a fraction, a string, a boolean or any value
     * outside [INTERVAL_SECONDS] is 0 (off).
     */
    fun intervalSeconds(answer: org.json.JSONObject?): Int {
        val value = answer?.optJSONObject("positionSampling")?.opt("intervalSeconds")
        if (value !is Number) return 0
        val number = value.toDouble()
        if (!number.isFinite() || number != Math.rint(number)) return 0
        val seconds = number.toInt()
        return if (seconds in INTERVAL_SECONDS) seconds else 0
    }
}
