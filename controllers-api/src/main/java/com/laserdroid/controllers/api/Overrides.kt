package com.laserdroid.controllers.api

/**
 * Realtime overrides currently applied by the controller, in percent
 * of the programmed values (GRBL `Ov:` field).
 */
data class OverrideValues(
    /** Feed rate override, 10..200 %. */
    val feedPercent: Int = 100,
    /** Rapid (G0) override: 100, 50 or 25 %. */
    val rapidPercent: Int = 100,
    /** Spindle / laser power override, 10..200 %. */
    val spindlePercent: Int = 100
) {
    companion object {
        val DEFAULT = OverrideValues()
    }
}

/**
 * Realtime override request. Applied immediately, also while a job
 * runs: it never goes through the line buffer.
 */
enum class OverrideCommand {
    FEED_RESET,
    FEED_PLUS_10,
    FEED_MINUS_10,
    FEED_PLUS_1,
    FEED_MINUS_1,
    RAPID_100,
    RAPID_50,
    RAPID_25,
    SPINDLE_RESET,
    SPINDLE_PLUS_10,
    SPINDLE_MINUS_10,
    SPINDLE_PLUS_1,
    SPINDLE_MINUS_1
}
