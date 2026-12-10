package com.laserdroid.core.jobs

import com.laserdroid.controllers.api.MachinePosition
import com.laserdroid.controllers.api.MachineState
import com.laserdroid.controllers.grbl.GrblController
import com.laserdroid.core.gcode.GCodeBounds
import com.laserdroid.core.gcode.TextGCodeSource
import com.laserdroid.core.machine.MachineManager
import com.laserdroid.simulator.FakeSerialTransport
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MachineLimitsTest {

    private val zero = MachinePosition.ZERO
    private val square = GCodeBounds(0.0, 0.0, 50.0, 50.0)

    @Test
    fun `program inside the travel is accepted`() {
        assertNull(MachineLimits.check(square, MachinePosition(100.0, 100.0, 0.0), 400.0, 400.0, zero))
    }

    @Test
    fun `work origin near the edge is refused`() {
        val message = MachineLimits.check(
            square, MachinePosition(380.0, 10.0, 0.0), 400.0, 400.0, zero
        )
        assertNotNull(message)
        assertTrue(message.contains("X 380.0 mm..430.0 mm outside 0.0 mm..400.0 mm"), message)
    }

    @Test
    fun `negative coordinates are refused in positive space`() {
        val bounds = GCodeBounds(-20.0, 0.0, 30.0, 30.0)
        assertNotNull(MachineLimits.check(bounds, zero, 400.0, 400.0, zero))
    }

    @Test
    fun `design larger than the machine is refused`() {
        val message = MachineLimits.check(
            GCodeBounds(0.0, 0.0, 10.0, 500.0), zero, 400.0, 400.0, zero
        )
        assertTrue(message!!.contains("height 500.0 mm > Y travel 400.0 mm"), message)
    }

    @Test
    fun `negative machine space after homing`() {
        val head = MachinePosition(-200.0, -200.0, 0.0)
        val offset = MachinePosition(-300.0, -300.0, 0.0)
        assertNull(MachineLimits.check(square, offset, 400.0, 400.0, head))
        val outside = MachinePosition(-20.0, -300.0, 0.0)
        assertNotNull(MachineLimits.check(square, outside, 400.0, 400.0, head))
    }

    @Test
    fun `travel sign is chosen per axis`() {
        // X homed to the negative side, Y positive.
        val head = MachinePosition(-200.0, 100.0, 0.0)
        val offset = MachinePosition(-300.0, 50.0, 0.0)
        assertNull(MachineLimits.check(square, offset, 400.0, 400.0, head))
        val belowY = MachinePosition(-300.0, -100.0, 0.0)
        val message = MachineLimits.check(square, belowY, 400.0, 400.0, head)
        assertTrue(message!!.contains("Y -100.0 mm"), message)
    }

    @Test
    fun `unknown travel is not checked`() {
        assertNull(MachineLimits.check(GCodeBounds(0.0, 0.0, 9e3, 9e3), zero, null, 400.0, zero))
    }

    @Test
    fun `tolerance accepts rounding`() {
        assertNull(MachineLimits.check(GCodeBounds(-0.3, 0.0, 400.4, 10.0), zero, 400.0, 400.0, zero))
    }

    @Test
    fun `start is refused out of limits and accepted when disabled`() = runBlocking<Unit> {
        val transport = FakeSerialTransport()
        val controller = GrblController(transport)
        val machine = MachineManager(controller, statusPollIntervalMillis = 20L)
        machine.connect()
        withTimeout(5_000) {
            while (machine.snapshot.value.machineState != MachineState.Idle) delay(5)
        }
        transport.emitIncomingText("\$130=100.000\r\n\$131=100.000\r\n")
        withTimeout(5_000) {
            while (machine.settings.value[131] == null) delay(5)
        }
        val jobs = JobManager(JobConfig(statusPollMillis = 20L, ackInactivityTimeoutMillis = 1_000L))
        jobs.attachMachine(controller, machine)
        jobs.load(TextGCodeSource("big.nc", "G0 X0 Y0\nG1 X150 Y10 F1000\nM5\n"))

        val refused = jobs.start(laserOff = true)
        assertIs<JobStartResult.Rejected>(refused)
        assertTrue(MachineLimits.isRefusal(refused.reason), refused.reason)
        assertEquals(0, transport.simulator.receivedCommands.count { it.startsWith("G1") })

        jobs.checkMachineLimits = false
        assertIs<JobStartResult.Started>(jobs.start(laserOff = true))
        withTimeout(10_000) {
            while (jobs.snapshot.value.state != JobState.COMPLETED) delay(5)
        }
        controller.close()
    }

    @Test
    fun `program changing offsets is refused`() = runBlocking<Unit> {
        val transport = FakeSerialTransport()
        val controller = GrblController(transport)
        val machine = MachineManager(controller, statusPollIntervalMillis = 20L)
        machine.connect()
        val jobs = JobManager(JobConfig(statusPollMillis = 20L))
        jobs.attachMachine(controller, machine)
        jobs.load(TextGCodeSource("g92.nc", "G92 X0 Y0\nG1 X10 Y10 F1000\nM5\n"))
        withTimeout(5_000) {
            while (machine.snapshot.value.machineState != MachineState.Idle) delay(5)
        }
        val refused = jobs.start(laserOff = true)
        assertIs<JobStartResult.Rejected>(refused)
        assertEquals(MachineLimits.COORDINATES_CHANGED, refused.reason)
        controller.close()
    }
}
