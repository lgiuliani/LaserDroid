package com.laserdroid.core.streaming

import com.laserdroid.core.gcode.GCodeLine
import kotlinx.coroutines.flow.StateFlow

/**
 * Feeds G-code lines to a controller and reports the progress.
 */
interface StreamingEngine {

    val state: StateFlow<StreamingState>

    val progress: StateFlow<StreamingProgress>

    /**
     * Streams [lines] lazily; non executable lines are skipped.
     * [totalCommands] is used for the progress only.
     *
     * Cancelling the calling coroutine stops the feeding and
     * publishes [StreamingState.Cancelled]. Commands already in the
     * controller buffer are not affected: stopping the machine is
     * the caller's responsibility (feed hold / reset).
     */
    suspend fun execute(
        lines: Sequence<GCodeLine>,
        totalCommands: Int
    ): StreamingState
}

/** How lines are fed to the controller. */
enum class StreamingMode {
    /** One line, wait for ok/error, next line. Simple and robust. */
    SEND_RESPONSE,

    /**
     * Fill the controller receive buffer, counting the bytes of the
     * unacknowledged lines. Smoother motion for short segments
     * (raster engraving).
     */
    CHARACTER_COUNTING
}
