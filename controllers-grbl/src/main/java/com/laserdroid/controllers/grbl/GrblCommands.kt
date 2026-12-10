package com.laserdroid.controllers.grbl

/**
 * GRBL 1.1 commands (specification 6).
 *
 * Line commands end with a newline; realtime commands are single
 * bytes processed immediately by GRBL.
 */
object GrblCommands {

    const val STATUS = "?"
    const val PAUSE = "!"
    const val RESUME = "~"

    const val SETTINGS = "$$"
    const val HOMING = $$"$H"
    const val UNLOCK = $$"$X"
    const val MODAL_STATE = $$"$G"
    const val BUILD_INFO = $$"$I"

    const val SOFT_RESET: Byte = 0x18

    const val JOG_PREFIX = $$"$J="

    const val JOG_CANCEL: Byte = 0x85.toByte()

    /*
     * Realtime overrides (GRBL 1.1). Feed and spindle: 10..200 %,
     * rapid: 100 / 50 / 25 %.
     */
    const val FEED_OVERRIDE_RESET: Byte = 0x90.toByte()
    const val FEED_OVERRIDE_PLUS_10: Byte = 0x91.toByte()
    const val FEED_OVERRIDE_MINUS_10: Byte = 0x92.toByte()
    const val FEED_OVERRIDE_PLUS_1: Byte = 0x93.toByte()
    const val FEED_OVERRIDE_MINUS_1: Byte = 0x94.toByte()
    const val RAPID_OVERRIDE_100: Byte = 0x95.toByte()
    const val RAPID_OVERRIDE_50: Byte = 0x96.toByte()
    const val RAPID_OVERRIDE_25: Byte = 0x97.toByte()
    const val SPINDLE_OVERRIDE_RESET: Byte = 0x99.toByte()
    const val SPINDLE_OVERRIDE_PLUS_10: Byte = 0x9A.toByte()
    const val SPINDLE_OVERRIDE_MINUS_10: Byte = 0x9B.toByte()
    const val SPINDLE_OVERRIDE_PLUS_1: Byte = 0x9C.toByte()
    const val SPINDLE_OVERRIDE_MINUS_1: Byte = 0x9D.toByte()

    /**
     * GRBL serial receive buffer (128 bytes). Character counting
     * keeps one byte free, as LaserGRBL and UGS do.
     */
    const val RX_BUFFER_SIZE = 127
}