package com.laserdroid.core.streaming

import com.laserdroid.controllers.api.CncController
import com.laserdroid.controllers.api.CommandResult
import com.laserdroid.controllers.api.LineStream
import com.laserdroid.core.gcode.GCodeLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Character-counting streaming (specification 7): lines are sent
 * while the sum of the unacknowledged line lengths (newline included)
 * fits in the controller receive buffer. Acknowledgements arrive in
 * sending order and free their bytes.
 *
 * - The feeding stops at the first error, alarm, timeout, reset or
 *   disconnection. Lines already in the controller buffer may still
 *   run: the caller stops the machine (the job manager resets it).
 * - The error is reported against the oldest unacknowledged line,
 *   which is the line GRBL answered.
 * - [StreamingProgress.currentOriginalLine] is the last line sent,
 *   as with [SendResponseStreamingEngine].
 *
 * Requires [CncController.openLineStream].
 */
class CharacterCountingStreamingEngine(
    private val controller: CncController,
    private val ackInactivityTimeoutMillis: Long =
        SendResponseStreamingEngine.DEFAULT_ACK_TIMEOUT_MILLIS
) : StreamingEngine {

    private class InFlightLine(
        val lineNumber: Long,
        val command: String,
        val bytes: Int
    )

    private val _state =
        MutableStateFlow<StreamingState>(StreamingState.Idle)

    override val state: StateFlow<StreamingState>
        get() = _state

    private val _progress =
        MutableStateFlow(StreamingProgress.initial(0))

    override val progress: StateFlow<StreamingProgress>
        get() = _progress

    private var totalCommands = 0
    private var commandsSent = 0
    private var commandsAcknowledged = 0
    private var currentLine: Long? = null
    private var bytesInFlight = 0
    private val inFlight = ArrayDeque<InFlightLine>()

    /** Highest number of unacknowledged bytes during the last run. */
    var peakBytesInFlight: Int = 0
        private set

    override suspend fun execute(
        lines: Sequence<GCodeLine>,
        totalCommands: Int
    ): StreamingState {

        this.totalCommands = totalCommands
        commandsSent = 0
        commandsAcknowledged = 0
        currentLine = null
        bytesInFlight = 0
        peakBytesInFlight = 0
        inFlight.clear()

        _state.value = StreamingState.Running
        _progress.value = StreamingProgress.initial(totalCommands)

        val stream = controller.openLineStream()
            ?: throw IllegalStateException(
                "Controller does not support character counting"
            )

        try {
            for (line in lines) {
                if (!line.isExecutable) {
                    continue
                }
                val command = line.command ?: continue
                val bytes = command.encodeToByteArray().size + 1

                /*
                 * Wait for room. A line longer than the buffer is
                 * sent alone once everything is acknowledged.
                 */
                while (
                    inFlight.isNotEmpty() &&
                    bytesInFlight + bytes > stream.bufferSizeBytes
                ) {
                    awaitAnswer(stream)?.let { return it }
                }

                try {
                    stream.send(command)
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: IllegalStateException) {
                    return fail(
                        line.originalLineNumber,
                        command,
                        StreamingFailure.Disconnected
                    )
                }

                inFlight.addLast(
                    InFlightLine(line.originalLineNumber, command, bytes)
                )
                bytesInFlight += bytes
                peakBytesInFlight = maxOf(peakBytesInFlight, bytesInFlight)
                commandsSent++
                currentLine = line.originalLineNumber
                publishProgress()
            }

            while (inFlight.isNotEmpty()) {
                awaitAnswer(stream)?.let { return it }
            }

        } catch (exception: CancellationException) {
            _state.value = StreamingState.Cancelled(
                lineNumber = currentLine,
                commandsSent = commandsSent,
                commandsAcknowledged = commandsAcknowledged
            )
            throw exception
        } finally {
            stream.close()
        }

        return StreamingState.Completed(
            commandsSent = commandsSent
        ).also {
            _state.value = it
        }
    }

    /*
     * Waits for the answer of the oldest line in flight.
     * Returns the failure state, or null when it was acknowledged.
     */
    private suspend fun awaitAnswer(
        stream: LineStream
    ): StreamingState? {

        val head = inFlight.first()

        val reason = when (
            val result = stream.nextResult(ackInactivityTimeoutMillis)
        ) {
            CommandResult.Acknowledged -> {
                inFlight.removeFirst()
                bytesInFlight -= head.bytes
                commandsAcknowledged++
                publishProgress()
                return null
            }
            is CommandResult.Rejected -> StreamingFailure.Rejected(result.code)
            is CommandResult.Alarm -> StreamingFailure.Alarm(result.code)
            CommandResult.Timeout -> StreamingFailure.Timeout
            CommandResult.Reset -> StreamingFailure.Reset
            CommandResult.Disconnected -> StreamingFailure.Disconnected
        }

        return fail(head.lineNumber, head.command, reason)
    }

    private fun publishProgress() {
        _progress.value = StreamingProgress(
            totalCommands = totalCommands,
            commandsSent = commandsSent,
            commandsAcknowledged = commandsAcknowledged,
            currentOriginalLine = currentLine
        )
    }

    private fun fail(
        lineNumber: Long,
        command: String,
        reason: StreamingFailure
    ): StreamingState {
        return StreamingState.Failed(
            lineNumber = lineNumber,
            command = command,
            reason = reason
        ).also {
            _state.value = it
        }
    }
}

/**
 * Creates the engine for [mode]. Falls back to send/response when the
 * controller does not support character counting.
 */
fun createStreamingEngine(
    mode: StreamingMode,
    controller: CncController,
    ackInactivityTimeoutMillis: Long
): StreamingEngine =
    if (
        mode == StreamingMode.CHARACTER_COUNTING &&
        controller.capabilities.supportsCharacterCounting
    ) {
        CharacterCountingStreamingEngine(controller, ackInactivityTimeoutMillis)
    } else {
        SendResponseStreamingEngine(controller, ackInactivityTimeoutMillis)
    }
