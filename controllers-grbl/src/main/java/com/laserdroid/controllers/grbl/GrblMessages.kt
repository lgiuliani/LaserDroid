package com.laserdroid.controllers.grbl

/**
 * Human readable texts of the GRBL 1.1 `error:N` and `ALARM:N` codes,
 * with the action to take when it is not obvious.
 *
 * Source: GRBL 1.1 documentation (doc/csv/error_codes_en_US.csv,
 * alarm_codes_en_US.csv).
 */
object GrblMessages {

    private val errors: Map<Int, String> = mapOf(
        1 to "Expected command letter: a G-code word has no letter",
        2 to "Bad number format: missing or invalid value",
        3 to "Invalid '\$' system command",
        4 to "Negative value where a positive one is required",
        5 to "Homing is disabled (\$22=0)",
        6 to "Step pulse must be at least 3 µs (\$0)",
        7 to "EEPROM read failed: settings restored to defaults",
        8 to "'\$' command only valid when Idle",
        9 to "G-code locked during alarm or jog: unlock (\$X) or home (\$H)",
        10 to "Soft limits need homing enabled (\$22=1)",
        11 to "Line too long (max 80 characters)",
        12 to "Step rate over 30 kHz: lower \$110-\$112 or steps/mm",
        13 to "Safety door open",
        14 to "Build info or startup line too long",
        15 to "Jog target exceeds machine travel",
        16 to "Invalid jog command (\$J= needs a motion and F)",
        17 to "Laser mode needs PWM output",
        20 to "Unsupported or invalid G-code command",
        21 to "Two commands of the same modal group in one line",
        22 to "Undefined feed rate: F missing",
        23 to "Command value must be an integer",
        24 to "Two commands use axis words in one line",
        25 to "G-code word repeated in the line",
        26 to "No axis words for a motion command",
        27 to "Invalid line number (N)",
        28 to "Required value word missing",
        29 to "G59.x work coordinate systems not supported",
        30 to "G53 only allowed with G0 or G1",
        31 to "Axis words not used by any command of the line",
        32 to "G2/G3 arc needs an axis word in the selected plane",
        33 to "Invalid motion target",
        34 to "Invalid arc radius",
        35 to "G2/G3 arc needs an offset word (I/J/K) in the plane",
        36 to "Unused value words in the line",
        37 to "G43.1 offset not on the tool length axis",
        38 to "Tool number too large"
    )

    private val alarms: Map<Int, String> = mapOf(
        1 to "Hard limit triggered: position lost, home again (\$H)",
        2 to "Soft limit: target exceeds machine travel. Position kept, unlock (\$X)",
        3 to "Reset while moving: position may be lost, home again (\$H)",
        4 to "Probe fail: probe not in its expected initial state",
        5 to "Probe fail: probe did not make contact",
        6 to "Homing fail: reset during the homing cycle",
        7 to "Homing fail: safety door opened during homing",
        8 to "Homing fail: limit switch still active after pull-off (\$27)",
        9 to "Homing fail: limit switch not found (\$130-\$132)"
    )

    /** Text of `error:[code]`, or null when unknown. */
    fun errorText(code: Int?): String? = code?.let(errors::get)

    /** Text of `ALARM:[code]`, or null when unknown. */
    fun alarmText(code: Int?): String? = code?.let(alarms::get)

    /** "error:22 Undefined feed rate: F missing". */
    fun describeError(code: Int?): String =
        label("error", code, errorText(code))

    /** "ALARM:1 Hard limit triggered: ...". */
    fun describeAlarm(code: Int?): String =
        label("ALARM", code, alarmText(code))

    private fun label(prefix: String, code: Int?, text: String?): String {
        val head = "$prefix:${code ?: "?"}"
        return if (text == null) head else "$head $text"
    }
}
