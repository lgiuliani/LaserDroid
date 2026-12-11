package com.laserdroid.core.streaming

import com.laserdroid.communication.api.ConnectionState
import com.laserdroid.controllers.api.CommandResult
import com.laserdroid.controllers.grbl.GrblController
import com.laserdroid.core.gcode.GCodeLine
import com.laserdroid.core.gcode.GCodeNormalizer
import com.laserdroid.simulator.FakeSerialTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CharacterCountingStreamingEngineTest {

    private fun program(count: Int): List<GCodeLine> {
        val normalizer = GCodeNormalizer()
        return (1..count).map { index ->
            normalizer.normalize(
                lineNumber = index.toLong(),
                content = "G1 X$index.123 Y$index.456 S500"
            )
        }
    }

    @Test
    fun `1000 lines are streamed end to end`() = runBlocking {
        val transport = FakeSerialTransport()
        val controller = GrblController(transport)
        controller.connect()
        val engine = CharacterCountingStreamingEngine(controller)

        val result = withTimeout(30_000) {
            engine.execute(program(1_000).asSequence(), 1_000)
        }

        assertIs<StreamingState.Completed>(result)
        assertEquals(1_000, result.commandsSent)
        assertEquals(1_000, engine.progress.value.commandsAcknowledged)
        assertEquals(1_000, transport.simulator.receivedCommands.size)
        controller.close()
    }

    @Test
    fun `receive buffer is filled but never overflows`() = runBlocking {
        val transport = FakeSerialTransport()
        val controller = GrblController(transport)
        controller.connect()
        transport.holdAnswers = true
        val engine = CharacterCountingStreamingEngine(controller)

        val run = async {
            engine.execute(program(300).asSequence(), 300)
        }

        withTimeout(30_000) {
            while (!run.isCompleted) {
                delay(2)
                transport.releaseAnswers(1)
            }
        }

        assertIs<StreamingState.Completed>(run.await())
        assertTrue(
            transport.maxPendingRxBytes <= 127,
            "Overflow: ${transport.maxPendingRxBytes} bytes"
        )
        // Several lines were pipelined (each line is ~30 bytes).
        assertTrue(engine.peakBytesInFlight >= 90, "Peak ${engine.peakBytesInFlight}")
        assertEquals(300, transport.simulator.receivedCommands.size)
        controller.close()
    }

    @Test
    fun `error is reported on the line that caused it and feeding stops`() = runBlocking {
        val transport = FakeSerialTransport()
        transport.simulator.errorAtCommand = 40
        transport.simulator.errorCode = 22
        val controller = GrblController(transport)
        controller.connect()
        val engine = CharacterCountingStreamingEngine(controller)

        val result = withTimeout(10_000) {
            engine.execute(program(200).asSequence(), 200)
        }

        assertIs<StreamingState.Failed>(result)
        assertEquals(40L, result.lineNumber)
        assertEquals(StreamingFailure.Rejected(22), result.reason)
        assertEquals(39, engine.progress.value.commandsAcknowledged)
        assertTrue(transport.simulator.receivedCommands.size < 200)
        controller.close()
    }

    @Test
    fun `answers of a closed stream do not acknowledge the next command`() = runBlocking {
        val transport = FakeSerialTransport()
        transport.simulator.errorAtCommand = 3
        val controller = GrblController(transport)
        controller.connect()
        transport.holdAnswers = true
        val engine = CharacterCountingStreamingEngine(controller)

        val run = async { engine.execute(program(50).asSequence(), 50) }
        withTimeout(10_000) {
            while (!run.isCompleted) {
                delay(2)
                transport.releaseAnswers(1)
            }
        }
        assertIs<StreamingState.Failed>(run.await())

        // Lines still in the GRBL buffer answer after the stream ended.
        val orphans = transport.heldAnswerCount
        assertTrue(orphans > 0)
        transport.holdAnswers = false
        transport.simulator.errorAtCommand = null

        val next = async { controller.executeCommand("G0 X0", 1_000) }
        delay(50)
        assertTrue(!next.isCompleted, "Acknowledged by an orphan answer")
        transport.releaseAnswers()
        assertEquals(CommandResult.Acknowledged, withTimeout(2_000) { next.await() })
        controller.close()
    }

    @Test
    fun `silent controller gives a timeout`() = runBlocking {
        val transport = FakeSerialTransport()
        transport.respondToStatusQueries = false
        val controller = GrblController(transport)
        controller.connect()
        transport.holdAnswers = true
        val engine = CharacterCountingStreamingEngine(
            controller,
            ackInactivityTimeoutMillis = 200
        )

        val result = withTimeout(5_000) {
            engine.execute(program(20).asSequence(), 20)
        }

        assertIs<StreamingState.Failed>(result)
        assertEquals(StreamingFailure.Timeout, result.reason)
        assertEquals(1L, result.lineNumber)
        controller.close()
    }

    @Test
    fun `lost ok while GRBL reports Idle is resynchronized`() = runBlocking {
        val transport = FakeSerialTransport()
        transport.timeoutAtCommand = 5
        val controller = GrblController(transport, stalledIdleMillis = 300)
        controller.connect()
        // Default 30 s inactivity timeout: only the Idle detection can end it.
        val engine = CharacterCountingStreamingEngine(controller)

        val run = async { engine.execute(program(200).asSequence(), 200) }
        val reports = launch {
            while (true) {
                transport.emitIncomingText("<Idle|MPos:0.000,0.000,0.000|FS:0,0>\r\n")
                delay(50)
            }
        }
        val result = withTimeout(5_000) { run.await() }
        reports.cancel()

        assertIs<StreamingState.Completed>(result)
        assertEquals(200, result.commandsSent)
        assertEquals(200, transport.simulator.receivedCommands.size)
        assertEquals(1, controller.lostAcknowledgements)
        controller.close()
    }

    @Test
    fun `disconnection ends the stream`() = runBlocking {
        val transport = FakeSerialTransport()
        val controller = GrblController(transport)
        controller.connect()
        transport.holdAnswers = true
        val engine = CharacterCountingStreamingEngine(controller)

        val run = async { engine.execute(program(100).asSequence(), 100) }
        delay(100)
        transport.disconnect()
        val result = withTimeout(5_000) { run.await() }

        assertIs<StreamingState.Failed>(result)
        assertEquals(StreamingFailure.Disconnected, result.reason)
        assertEquals(ConnectionState.Disconnected, transport.connectionState.value)
        controller.close()
    }

    @Test
    fun `factory falls back to send response`() {
        val controller = GrblController(FakeSerialTransport())
        assertIs<CharacterCountingStreamingEngine>(
            createStreamingEngine(StreamingMode.CHARACTER_COUNTING, controller, 1_000)
        )
        assertIs<SendResponseStreamingEngine>(
            createStreamingEngine(StreamingMode.SEND_RESPONSE, controller, 1_000)
        )
        controller.close()
    }
}

class CharacterCountingResetTest {

    @Test
    fun `lines flushed by a reset are not counted as orphan answers`() = runBlocking {
        val transport = FakeSerialTransport()
        val controller = GrblController(transport)
        controller.connect()
        // The '?' sent after the banner must not loop back synchronously.
        transport.respondToStatusQueries = false
        transport.holdAnswers = true
        val engine = CharacterCountingStreamingEngine(controller)
        val lines = (1..50).map {
            GCodeNormalizer().normalize(it.toLong(), "G1 X$it.123 Y$it.456 S500")
        }

        val run = async { engine.execute(lines.asSequence(), 50) }
        delay(100)
        transport.emitIncomingText("Grbl 1.1h ['\$' for help]\r\n")
        val result = withTimeout(5_000) { run.await() }
        assertIs<StreamingState.Failed>(result)
        assertEquals(StreamingFailure.Reset, result.reason)

        // GRBL flushed its buffer: the held answers never come.
        transport.holdAnswers = false
        val ack = withTimeout(3_000) { controller.executeCommand("G0 X0", 1_000) }
        assertEquals(CommandResult.Acknowledged, ack)
        controller.close()
    }
}
