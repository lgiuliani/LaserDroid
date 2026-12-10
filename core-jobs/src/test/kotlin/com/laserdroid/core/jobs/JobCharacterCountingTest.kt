package com.laserdroid.core.jobs

import com.laserdroid.controllers.api.MachineState
import com.laserdroid.controllers.grbl.GrblController
import com.laserdroid.core.gcode.TextGCodeSource
import com.laserdroid.core.machine.MachineManager
import com.laserdroid.core.streaming.StreamingMode
import com.laserdroid.simulator.FakeSerialTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** JobManager + real GRBL driver + simulator, character counting. */
class JobCharacterCountingTest {

    private val config = JobConfig(
        statusPollMillis = 20L,
        ackInactivityTimeoutMillis = 1_000L,
        stopHoldTimeoutMillis = 200L
    )

    private fun program(lines: Int): String = buildString {
        appendLine("G0 X0 Y0")
        repeat(lines) { index -> appendLine("G1 X${index % 50} Y${index / 50} F1200") }
        appendLine("M5")
    }

    private suspend fun waitUntil(condition: () -> Boolean) {
        withTimeout(10_000) {
            while (!condition()) delay(5)
        }
    }

    private suspend fun setup(transport: FakeSerialTransport): Pair<GrblController, JobManager> {
        val controller = GrblController(transport)
        val machine = MachineManager(controller, statusPollIntervalMillis = 20L)
        machine.connect()
        waitUntil { machine.snapshot.value.machineState == MachineState.Idle }
        val jobs = JobManager(config)
        jobs.attachMachine(controller, machine)
        jobs.streamingMode = StreamingMode.CHARACTER_COUNTING
        return controller to jobs
    }

    @Test
    fun `job completes with character counting`() = runBlocking<Unit> {
        val transport = FakeSerialTransport()
        val (controller, jobs) = setup(transport)
        jobs.load(TextGCodeSource("job.nc", program(500)))

        jobs.start(laserOff = true)
        waitUntil { jobs.snapshot.value.state == JobState.COMPLETED }

        assertEquals(502, jobs.snapshot.value.commandsAcknowledged)
        assertEquals(502, transport.simulator.receivedCommands.size)
        controller.close()
    }

    @Test
    fun `grbl error gives a readable message and resets`() = runBlocking<Unit> {
        val transport = FakeSerialTransport()
        val (controller, jobs) = setup(transport)
        jobs.load(TextGCodeSource("job.nc", program(200)))
        transport.simulator.errorAtCommand = transport.simulator.receivedCommands.size + 30
        transport.simulator.errorCode = 22

        jobs.start(laserOff = true)
        waitUntil { jobs.snapshot.value.state == JobState.ERROR }

        val snapshot = jobs.snapshot.value
        assertTrue(
            snapshot.message!!.contains("error:22 Undefined feed rate"),
            snapshot.message
        )
        assertEquals(30L, snapshot.errorLine)
        assertTrue(transport.realtimeCommands.contains(0x18.toByte()))
        controller.close()
    }
}
