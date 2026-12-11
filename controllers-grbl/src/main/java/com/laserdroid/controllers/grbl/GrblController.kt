@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.laserdroid.controllers.grbl

import com.laserdroid.communication.api.ConnectionState
import com.laserdroid.communication.api.SerialTransport
import com.laserdroid.controllers.api.CncController
import com.laserdroid.controllers.api.CommandResult
import com.laserdroid.controllers.api.ControllerCapabilities
import com.laserdroid.controllers.api.ControllerEvent
import com.laserdroid.controllers.api.JogRequest
import com.laserdroid.controllers.api.LineStream
import com.laserdroid.controllers.api.OverrideCommand
import com.laserdroid.controllers.api.OverrideValues
import com.laserdroid.controllers.api.MachinePosition
import com.laserdroid.controllers.api.MachineState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlin.time.Duration.Companion.milliseconds

/**
 * GRBL 1.1 driver over a [SerialTransport].
 *
 * - Line commands are sent one at a time (send/response): a command
 *   waits for its `ok` / `error:N` / `ALARM:N` before the next one.
 * - Realtime commands (`?`, `!`, `~`, Ctrl-X, jog cancel) bypass the
 *   line protocol and are written immediately.
 * - Status reports update [machineState], [machinePosition] and
 *   [workCoordinateOffset].
 * - A startup banner means GRBL restarted: the pending command is
 *   completed with [CommandResult.Reset].
 * - [openLineStream] gives the line protocol to a character-counting
 *   streamer: answers are then routed to the stream, in order.
 *
 * Call [close] when the controller is discarded.
 */
class GrblController(
    private val transport: SerialTransport,
    /**
     * Streamed lines: GRBL reporting Idle for this long (plus the
     * G4 dwells in flight: GRBL is Idle during a dwell) while
     * answers are still awaited means those "ok" were lost: an
     * Idle GRBL has executed every complete line it received
     * (measured: head at the last sent line). The lines in flight
     * are then counted as acknowledged and the stream goes on
     * ([lostAcknowledgements] counts them). Without this, lost
     * "ok" accumulate until the character counting believes the
     * GRBL buffer full and the job stalls.
     */
    private val stalledIdleMillis: Long = DEFAULT_STALLED_IDLE_MILLIS
) : CncController {

    companion object {

        /**
         * Default acknowledgement timeout for interactive commands
         * (settings, jog, diagnostics).
         */
        const val DEFAULT_COMMAND_TIMEOUT_MILLIS = 2_000L

        private const val RESPONSE_POLL_MILLIS = 50L

        const val DEFAULT_STALLED_IDLE_MILLIS = 1_500L

        private const val TRAFFIC_ENTRIES = 48

        private val DWELL = Regex("""(?<![A-Z0-9.])G0*4(?![0-9.])""")
        private val DWELL_SECONDS = Regex("""P\s*([0-9]*\.?[0-9]+)""")

        /** Duration of a "G4 Pseconds" line in ms, 0 for any other line. */
        internal fun dwellMillis(command: String): Long {
            val upper = command.uppercase()
            if (!DWELL.containsMatchIn(upper)) return 0L
            val seconds = DWELL_SECONDS.find(upper)?.groupValues?.get(1)?.toDoubleOrNull() ?: return 0L
            return (seconds * 1_000.0).toLong().coerceAtLeast(0L)
        }
    }

    /*
     * Monotonic timestamp of the last data received from GRBL.
     * Used by the inactivity timeout of executeCommand().
     */
    @Volatile
    private var lastReceiveMillis = 0L

    /*
     * Last streamed lines and GRBL answers, for the log of a job
     * error (lost "ok" diagnosis). Guarded by itself.
     */
    private val traffic = ArrayDeque<String>()

    private fun trace(entry: String) {
        val stamp = nowMillis() % 100_000L
        synchronized(traffic) {
            traffic.addLast("$stamp $entry")
            while (traffic.size > TRAFFIC_ENTRIES) traffic.removeFirst()
        }
    }

    @Volatile
    private var lastStatusLine: String? = null

    /**
     * Last lines sent ("> ") and answers received ("< "), oldest
     * first, with ms stamps; status reports left out except the last.
     */
    fun recentTraffic(): List<String> =
        synchronized(traffic) { traffic.toList() } + "last status ${lastStatusLine ?: "-"}"

    /** Called (stream coroutine) at each resynchronization with the number of lost "ok". */
    @Volatile
    var onLostAcknowledgements: ((Int) -> Unit)? = null

    /** Streamed lines acknowledged by resynchronization (lost "ok"), since creation. */
    @Volatile
    var lostAcknowledgements = 0
        private set

    /* Since when status reports say Idle without interruption; 0: not Idle. */
    @Volatile
    private var idleSinceMillis = 0L

    private fun nowMillis(): Long = System.nanoTime() / 1_000_000L

    private val _workCoordinateOffset =
        MutableStateFlow(MachinePosition.ZERO)

    override val workCoordinateOffset: StateFlow<MachinePosition>
        get() = _workCoordinateOffset

    private val commandMutex = Mutex()

    private val _overrides =
        MutableStateFlow(OverrideValues.DEFAULT)

    override val overrides: StateFlow<OverrideValues>
        get() = _overrides

    /*
     * Character-counting stream owning the line protocol, and number
     * of answers still expected for lines of a closed stream (they
     * must not acknowledge the next command). Guarded by streamLock.
     */
    private val streamLock = Any()

    private var activeStream: GrblLineStream? = null

    private var orphanAnswers = 0

    @Volatile
    private var pendingCommand:
            CompletableDeferred<CommandResult>? = null
    private val parser = GrblParser()

    private val lineBuffer = GrblLineBuffer()

    private val scope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _machineState =
        MutableStateFlow<MachineState>(MachineState.Disconnected)

    override val machineState: StateFlow<MachineState>
        get() = _machineState

    private val _machinePosition =
        MutableStateFlow(MachinePosition.ZERO)

    override val machinePosition: StateFlow<MachinePosition>
        get() = _machinePosition

    private val _events =
        MutableSharedFlow<ControllerEvent>(
            extraBufferCapacity = 32
        )

    override val events: Flow<ControllerEvent>
        get() = _events

    override val capabilities =
        ControllerCapabilities(
            supportsJog = true,
            supportsHoming = true,
            supportsRealtimeCommands = true,
            supportsOverrides = true,
            supportsPositionReporting = true,
            supportsSettings = true,
            supportsCharacterCounting = true
        )

    init {
        observeIncomingData()
        observeConnectionState()
    }

    private fun observeConnectionState() {

        scope.launch(
            start = CoroutineStart.UNDISPATCHED
        ) {

            transport.connectionState.collect { state ->

                when (state) {

                    ConnectionState.Disconnected -> {

                        /*
                         * Publish the state before releasing the
                         * pending command, so that callers observe
                         * a consistent machine state.
                         */
                        _machineState.value =
                            MachineState.Disconnected

                        pendingCommand?.complete(
                            CommandResult.Disconnected
                        )

                        notifyStream(CommandResult.Disconnected)
                    }

                    ConnectionState.Connecting -> {

                        _machineState.value =
                            MachineState.Connecting
                    }

                    ConnectionState.Connected -> {
                        // GRBL status will determine
                        // the actual machine state.
                    }

                    is ConnectionState.Error -> {

                        _machineState.value =
                            MachineState.Error(
                                state.cause.message
                                    ?: "Transport error"
                            )

                        pendingCommand?.complete(
                            CommandResult.Disconnected
                        )

                        notifyStream(CommandResult.Disconnected)
                    }
                }
            }
        }
    }

    override suspend fun connect() {

        lineBuffer.clear()

        synchronized(streamLock) { orphanAnswers = 0 }

        _overrides.value = OverrideValues.DEFAULT

        _machineState.value =
            MachineState.Connecting

        transport.connect()

        val connectionState =
            transport.connectionState.value

        if (
            connectionState !=
            ConnectionState.Connected
        ) {
            val message =
                (connectionState as? ConnectionState.Error)
                    ?.cause
                    ?.message
                    ?: "Serial transport is not connected"

            throw IllegalStateException(message)
        }

        _events.emit(
            ControllerEvent.Connected
        )

        /*
         * Synchronize LaserDroid with the actual
         * machine state immediately after opening
         * the serial connection.
         *
         * Do not assume that an open serial port
         * means that GRBL is IDLE.
         */
        requestStatus()
    }

    override suspend fun disconnect() {

        pendingCommand?.complete(
            CommandResult.Disconnected
        )

        notifyStream(CommandResult.Disconnected)

        pendingCommand = null

        transport.disconnect()

        lineBuffer.clear()

        _machineState.value =
            MachineState.Disconnected

        _events.emit(
            ControllerEvent.Disconnected
        )
    }

    override suspend fun executeCommand(
        command: String
    ): CommandResult =
        executeCommand(
            command = command,
            inactivityTimeoutMillis =
                DEFAULT_COMMAND_TIMEOUT_MILLIS
        )

    override suspend fun executeCommand(
        command: String,
        inactivityTimeoutMillis: Long
    ): CommandResult = commandMutex.withLock {

        val response =
            CompletableDeferred<CommandResult>()

        pendingCommand = response

        try {
            transport.write(
                "$command\n".encodeToByteArray()
            )

            awaitResponse(
                response = response,
                sentAtMillis = nowMillis(),
                inactivityTimeoutMillis = inactivityTimeoutMillis
            )
        } catch (
            exception: CancellationException
        ) {
            /*
             * CancellationException is an IllegalStateException:
             * it must be rethrown, not reported as Disconnected.
             */
            throw exception
        } catch (
            exception: IllegalStateException
        ) {
            CommandResult.Disconnected
        } finally {
            if (pendingCommand === response) {
                pendingCommand = null
            }
        }
    }

    /*
     * Waits for ok/error/ALARM. The timeout is restarted by any
     * incoming data, so a long move that keeps GRBL busy (planner
     * full) does not fail as long as status reports keep arriving.
     */
    private suspend fun awaitResponse(
        response: CompletableDeferred<CommandResult>,
        sentAtMillis: Long,
        inactivityTimeoutMillis: Long
    ): CommandResult {

        while (true) {

            val result =
                withTimeoutOrNull(RESPONSE_POLL_MILLIS.milliseconds) {
                    response.await()
                }

            if (result != null) {
                return result
            }

            val lastActivity =
                maxOf(sentAtMillis, lastReceiveMillis)

            if (
                nowMillis() - lastActivity >=
                inactivityTimeoutMillis
            ) {
                return CommandResult.Timeout
            }
        }
    }

    override suspend fun requestStatus() {
        transport.write(
            GrblCommands.STATUS.encodeToByteArray()
        )
    }

    override suspend fun pause() {
        transport.write(
            GrblCommands.PAUSE.encodeToByteArray()
        )
    }

    override suspend fun resume() {
        transport.write(
            GrblCommands.RESUME.encodeToByteArray()
        )
    }

    override suspend fun stop() {
        transport.write(
            byteArrayOf(GrblCommands.SOFT_RESET)
        )
    }

    private fun observeIncomingData() {

        scope.launch(
            start = CoroutineStart.UNDISPATCHED
        ) {

            transport.incomingData.collect { data ->

                lastReceiveMillis = nowMillis()

                val completedLines =
                    lineBuffer.append(data)

                completedLines.forEach { line ->
                    // Status reports (5+/s) would flush the useful lines.
                    if (line.startsWith("<")) lastStatusLine = line else trace("< $line")
                    handleResponse(
                        parser.parse(line)
                    )
                }
            }
        }
    }

    private suspend fun handleResponse(
        response: GrblResponse
    ) {

        when (response) {

            GrblResponse.Ok -> {
                routeAnswer(CommandResult.Acknowledged)
            }

            is GrblResponse.Status -> {
                handleStatus(response)
            }

            is GrblResponse.Error -> {

                /*
                 * error:N only rejects the line: GRBL keeps its
                 * state (Idle, Run...). The machine state is not
                 * changed, otherwise the machine would look
                 * disconnected until the next status report.
                 */
                routeAnswer(
                    CommandResult.Rejected(
                        code = response.code
                    )
                )

                _events.emit(
                    ControllerEvent.ErrorReceived(
                        code = response.code,
                        message = GrblMessages.describeError(response.code)
                    )
                )
            }

            is GrblResponse.Alarm -> {

                pendingCommand?.complete(
                    CommandResult.Alarm(
                        code = response.code
                    )
                )

                notifyStream(
                    CommandResult.Alarm(
                        code = response.code
                    )
                )

                _machineState.value =
                    MachineState.Alarm

                _events.emit(
                    ControllerEvent.AlarmReceived(
                        code = response.code,
                        message = GrblMessages.describeAlarm(response.code)
                    )
                )
            }

            is GrblResponse.Message -> {

                _events.emit(
                    ControllerEvent.MessageReceived(
                        response.content
                    )
                )
            }

            is GrblResponse.Unknown -> {

                if (isStartupBanner(response.raw)) {
                    handleControllerReset(response.raw)
                    return
                }

                _events.emit(
                    ControllerEvent.MessageReceived(
                        response.raw
                    )
                )
            }
            is GrblResponse.Setting -> {

                _events.emit(
                    ControllerEvent.SettingReceived(
                        number = response.number,
                        value = response.value
                    )
                )
            }
        }
    }

    /*
     * "Grbl 1.1h ['$' for help]" is printed at every startup
     * (power-on, USB DTR reset, Ctrl-X).
     */
    private fun isStartupBanner(line: String): Boolean {
        return line.startsWith("Grbl ") && line.contains("help")
    }

    /*
     * GRBL flushed its serial and planner buffers: a command
     * waiting for "ok" will never be acknowledged.
     */
    private suspend fun handleControllerReset(banner: String) {

        pendingCommand?.complete(
            CommandResult.Reset
        )

        /* GRBL flushed its buffers: no answer is pending any more. */
        synchronized(streamLock) {
            orphanAnswers = 0
            activeStream?.discardOutstanding()
        }

        notifyStream(CommandResult.Reset)

        _overrides.value = OverrideValues.DEFAULT

        _events.emit(
            ControllerEvent.ResetDetected(banner)
        )

        try {
            requestStatus()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            // Link lost: reported by the connection state.
        }
    }

    private fun handleStatus(
        status: GrblResponse.Status
    ) {

        /*
         * A report processed after the link was lost must not
         * hide the Disconnected / Error state.
         */
        if (
            transport.connectionState.value !=
            ConnectionState.Connected
        ) {
            return
        }

        /*
         * Compare-and-set: if the connection collector publishes
         * Disconnected concurrently, the update is retried and
         * then discarded.
         */
        _machineState.update { current ->
            if (
                transport.connectionState.value !=
                ConnectionState.Connected
            ) {
                current
            } else {
                mapMachineState(
                    status.state
                )
            }
        }

        if (mapMachineState(status.state) == MachineState.Idle) {
            if (idleSinceMillis == 0L) idleSinceMillis = nowMillis()
        } else {
            idleSinceMillis = 0L
        }

        status.overrides?.let { values ->
            val feed = values.getOrNull(0)
            val rapid = values.getOrNull(1)
            val spindle = values.getOrNull(2)
            if (feed != null && rapid != null && spindle != null) {
                _overrides.value = OverrideValues(
                    feedPercent = feed,
                    rapidPercent = rapid,
                    spindlePercent = spindle
                )
            }
        }

        if (
            status.offsetX != null &&
            status.offsetY != null
        ) {
            _workCoordinateOffset.value =
                MachinePosition(
                    x = status.offsetX,
                    y = status.offsetY,
                    z = status.offsetZ ?: 0.0
                )
        }

        if (
            status.machineX != null &&
            status.machineY != null &&
            status.machineZ != null
        ) {
            _machinePosition.value =
                MachinePosition(
                    x = status.machineX,
                    y = status.machineY,
                    z = status.machineZ
                )
        } else if (
            status.workX != null &&
            status.workY != null
        ) {
            /*
             * $10 configured for WPos reports:
             * MPos = WPos + WCO.
             */
            val offset =
                _workCoordinateOffset.value

            _machinePosition.value =
                MachinePosition(
                    x = status.workX + offset.x,
                    y = status.workY + offset.y,
                    z = (status.workZ ?: 0.0) + offset.z
                )
        }
    }

    /** Sends `$$`: every setting is published as [ControllerEvent.SettingReceived]. */
    suspend fun requestSettings(): CommandResult {

        return executeCommand(
            GrblCommands.SETTINGS
        )
    }

    /** Sends `$I`: `[VER:...]` / `[OPT:...]` are published as messages. */
    suspend fun requestBuildInfo(): CommandResult {

        return executeCommand(
            GrblCommands.BUILD_INFO
        )
    }

    private val jogCommandBuilder =
        GrblJogCommandBuilder()

    override suspend fun jog(
        request: JogRequest
    ): CommandResult {

        val currentState =
            machineState.value

        if (
            currentState != MachineState.Idle &&
            currentState != MachineState.Jog
        ) {
            return CommandResult.Rejected(
                code = null
            )
        }

        val command =
            jogCommandBuilder.build(request)

        return executeCommand(command)
    }

    override suspend fun cancelJog() {

        transport.write(
            byteArrayOf(
                GrblCommands.JOG_CANCEL
            )
        )
    }

    private fun mapMachineState(
        status: String
    ): MachineState {

        val baseState =
            status
                .substringBefore(":")
                .lowercase()

        return when (baseState) {

            "idle" ->
                MachineState.Idle

            "run" ->
                MachineState.Running

            "jog" ->
                MachineState.Jog

            "hold" ->
                MachineState.Hold

            "alarm" ->
                MachineState.Alarm

            /*
             * Safety door: motion is halted, treat as Hold.
             */
            "door" ->
                MachineState.Hold

            /*
             * Homing cycle: the machine is busy.
             */
            "home" ->
                MachineState.Running

            else ->
                _machineState.value
        }
    }

    override suspend fun jogToZero(
        feedRate: Double
    ): CommandResult {

        require(
            feedRate.isFinite() &&
                    feedRate > 0.0
        ) {
            "Feed rate must be positive and finite"
        }

        val currentState =
            machineState.value

        if (
            currentState != MachineState.Idle &&
            currentState != MachineState.Jog
        ) {

            return CommandResult.Rejected(
                code = null
            )
        }

        return executeCommand(
            GrblCommands.JOG_PREFIX +
                    "G21 G90 X0 Y0 F" +
                    GrblJogCommandBuilder.format(feedRate)
        )
    }

    override suspend fun applyOverride(
        command: OverrideCommand
    ) {
        transport.write(
            byteArrayOf(overrideByte(command))
        )
    }

    private fun overrideByte(command: OverrideCommand): Byte =
        when (command) {
            OverrideCommand.FEED_RESET -> GrblCommands.FEED_OVERRIDE_RESET
            OverrideCommand.FEED_PLUS_10 -> GrblCommands.FEED_OVERRIDE_PLUS_10
            OverrideCommand.FEED_MINUS_10 -> GrblCommands.FEED_OVERRIDE_MINUS_10
            OverrideCommand.FEED_PLUS_1 -> GrblCommands.FEED_OVERRIDE_PLUS_1
            OverrideCommand.FEED_MINUS_1 -> GrblCommands.FEED_OVERRIDE_MINUS_1
            OverrideCommand.RAPID_100 -> GrblCommands.RAPID_OVERRIDE_100
            OverrideCommand.RAPID_50 -> GrblCommands.RAPID_OVERRIDE_50
            OverrideCommand.RAPID_25 -> GrblCommands.RAPID_OVERRIDE_25
            OverrideCommand.SPINDLE_RESET -> GrblCommands.SPINDLE_OVERRIDE_RESET
            OverrideCommand.SPINDLE_PLUS_10 -> GrblCommands.SPINDLE_OVERRIDE_PLUS_10
            OverrideCommand.SPINDLE_MINUS_10 -> GrblCommands.SPINDLE_OVERRIDE_MINUS_10
            OverrideCommand.SPINDLE_PLUS_1 -> GrblCommands.SPINDLE_OVERRIDE_PLUS_1
            OverrideCommand.SPINDLE_MINUS_1 -> GrblCommands.SPINDLE_OVERRIDE_MINUS_1
        }

    override fun describeError(code: Int?): String =
        GrblMessages.describeError(code)

    override fun describeAlarm(code: Int?): String =
        GrblMessages.describeAlarm(code)

    /*
     * ------------------------------------------------------------
     * Character counting
     * ------------------------------------------------------------
     */

    override suspend fun openLineStream(): LineStream {
        commandMutex.lock()
        val stream = GrblLineStream()
        synchronized(streamLock) { activeStream = stream }
        return stream
    }

    /*
     * ok / error:N answer a line: to the open stream, discarded if it
     * belongs to a closed stream, otherwise to the pending command.
     */
    private fun routeAnswer(result: CommandResult) {
        synchronized(streamLock) {
            val stream = activeStream
            if (stream != null) {
                stream.deliverAnswer(result)
                return
            }
            if (orphanAnswers > 0) {
                orphanAnswers--
                return
            }
        }
        pendingCommand?.complete(result)
    }

    /* Alarm, reset or disconnection: ends the open stream. */
    private fun notifyStream(result: CommandResult) {
        synchronized(streamLock) { activeStream }
            ?.results
            ?.trySend(result)
    }

    private inner class GrblLineStream : LineStream {

        val results = Channel<CommandResult>(Channel.UNLIMITED)

        /* Guarded by streamLock. */
        private var sent = 0

        /* G4 dwell (ms) of each unanswered line, oldest first. Guarded by streamLock. */
        private val dwellsInFlight = ArrayDeque<Long>()
        private var answered = 0
        private var closed = false

        override val bufferSizeBytes: Int = GrblCommands.RX_BUFFER_SIZE

        /*
         * Called with streamLock held: the lines in flight were
         * flushed (reset), no answer will come for them.
         */
        fun discardOutstanding() {
            answered = sent
            dwellsInFlight.clear()
        }

        /*
         * GRBL idle with lines unanswered: their "ok" were lost.
         * Counts them as acknowledged (one result each, in order).
         */
        fun resynchronize(): Boolean {
            val missing = synchronized(streamLock) {
                val count = (sent - answered).coerceAtLeast(0)
                answered = sent
                dwellsInFlight.clear()
                count
            }
            if (missing == 0) return false
            lostAcknowledgements += missing
            trace("resync: $missing lost ok")
            runCatching { onLostAcknowledgements?.invoke(missing) }
            repeat(missing) { results.trySend(CommandResult.Acknowledged) }
            return true
        }

        /* Called with streamLock held. */
        fun deliverAnswer(result: CommandResult) {
            if (answered >= sent && result == CommandResult.Acknowledged) {
                // Late "ok" of a resynchronized line: must not free
                // room for a line GRBL has not answered yet.
                trace("late ok ignored")
                return
            }
            answered++
            dwellsInFlight.removeFirstOrNull()
            results.trySend(result)
        }

        override suspend fun send(command: String) {
            synchronized(streamLock) {
                check(!closed) { "Line stream closed" }
                sent++
                dwellsInFlight.addLast(dwellMillis(command))
            }
            trace("> $command")
            transport.write("$command\n".encodeToByteArray())
        }

        override suspend fun nextResult(
            inactivityTimeoutMillis: Long
        ): CommandResult {
            val startedAtMillis = nowMillis()
            while (true) {
                /*
                 * select, not withTimeoutOrNull { receive() }: a
                 * timeout racing with the delivery cancels receive()
                 * after it took the element, which is then LOST
                 * (prompt cancellation). That was the lost "ok":
                 * about one per 10 000 lines, more often while GRBL
                 * is slow to answer (end of row moves).
                 */
                val result = select<CommandResult?> {
                    results.onReceive { it }
                    onTimeout(RESPONSE_POLL_MILLIS) { null }
                }
                if (result != null) {
                    return result
                }
                /*
                 * The connection collector may not have run yet
                 * (StateFlow conflation): check the link directly.
                 */
                if (transport.connectionState.value != ConnectionState.Connected) {
                    return CommandResult.Disconnected
                }
                val now = nowMillis()
                val lastActivity = maxOf(startedAtMillis, lastReceiveMillis)
                if (now - lastActivity >= inactivityTimeoutMillis) {
                    return CommandResult.Timeout
                }
                /* Lost "ok": GRBL idle while a streamed line is unanswered. */
                val idleSince = idleSinceMillis
                /* GRBL reports Idle during a G4 dwell: allow the dwells in flight. */
                val dwells = synchronized(streamLock) { dwellsInFlight.sum() }
                if (idleSince != 0L && now - maxOf(idleSince, startedAtMillis) >= stalledIdleMillis + dwells) {
                    /* Nothing to resynchronize: unknown stall, fail (resumable) rather than hang. */
                    if (!resynchronize()) return CommandResult.Timeout
                }
            }
        }

        override fun close() {
            synchronized(streamLock) {
                if (closed) return
                closed = true
                if (activeStream === this) {
                    orphanAnswers += (sent - answered).coerceAtLeast(0)
                    activeStream = null
                }
            }
            commandMutex.unlock()
        }
    }

    /**
     * Stops the internal coroutines. The controller must not be
     * used afterwards; the transport is not closed.
     */
    override fun close() {
        pendingCommand?.complete(CommandResult.Disconnected)
        pendingCommand = null
        scope.cancel()
    }
}
