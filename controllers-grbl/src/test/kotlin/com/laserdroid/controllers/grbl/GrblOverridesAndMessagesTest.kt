package com.laserdroid.controllers.grbl

import com.laserdroid.controllers.api.ControllerEvent
import com.laserdroid.controllers.api.OverrideCommand
import com.laserdroid.controllers.api.OverrideValues
import com.laserdroid.simulator.FakeSerialTransport
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GrblOverridesAndMessagesTest {

    @Test
    fun `error and alarm codes have texts`() {
        assertEquals("error:22 Undefined feed rate: F missing", GrblMessages.describeError(22))
        assertEquals(
            "ALARM:1 Hard limit triggered: position lost, home again (\$H)",
            GrblMessages.describeAlarm(1)
        )
        assertEquals("error:99", GrblMessages.describeError(99))
        assertEquals("error:?", GrblMessages.describeError(null))
        assertNull(GrblMessages.alarmText(42))
        (1..38).filter { it !in 18..19 }.forEach { code ->
            kotlin.test.assertNotNull(GrblMessages.errorText(code), "error $code")
        }
        (1..9).forEach { code ->
            kotlin.test.assertNotNull(GrblMessages.alarmText(code), "alarm $code")
        }
    }

    @Test
    fun `parser reads the Ov field`() {
        val status = GrblParser().parse(
            "<Run|MPos:1.000,2.000,0.000|FS:1200,800|Ov:120,50,90>"
        )
        status as GrblResponse.Status
        assertEquals(listOf(120, 50, 90), status.overrides)
    }

    @Test
    fun `overrides are published from status reports and reset by a restart`() =
        runBlocking {
            val transport = FakeSerialTransport()
            transport.respondToStatusQueries = false
            val controller = GrblController(transport)
            controller.connect()

            transport.emitIncomingText("<Run|MPos:0.000,0.000,0.000|FS:0,0|Ov:110,100,80>\r\n")
            withTimeout(1_000) {
                controller.overrides.first { it == OverrideValues(110, 100, 80) }
            }

            // A report without Ov keeps the last values.
            transport.emitIncomingText("<Run|MPos:1.000,0.000,0.000|FS:0,0>\r\n")
            delay(50)
            assertEquals(OverrideValues(110, 100, 80), controller.overrides.value)

            transport.emitIncomingText("Grbl 1.1h ['\$' for help]\r\n")
            withTimeout(1_000) {
                controller.overrides.first { it == OverrideValues.DEFAULT }
            }
            controller.close()
        }

    @Test
    fun `override commands are single realtime bytes`() = runBlocking {
        val transport = FakeSerialTransport()
        val controller = GrblController(transport)
        controller.connect()

        controller.applyOverride(OverrideCommand.FEED_PLUS_10)
        controller.applyOverride(OverrideCommand.SPINDLE_MINUS_10)
        controller.applyOverride(OverrideCommand.FEED_RESET)
        controller.applyOverride(OverrideCommand.RAPID_25)

        val bytes = transport.realtimeCommands.filter { (it.toInt() and 0xFF) >= 0x90 }
        assertEquals(
            listOf(0x91, 0x9B, 0x90, 0x97).map { it.toByte() },
            bytes
        )
        assertEquals(0, transport.simulator.receivedCommands.size)
        controller.close()
    }

    @Test
    fun `error events carry the readable text`() = runBlocking {
        val transport = FakeSerialTransport()
        transport.simulator.errorAtCommand = 1
        transport.simulator.errorCode = 22
        val controller = GrblController(transport)
        controller.connect()

        val event = async(start = CoroutineStart.UNDISPATCHED) {
            controller.events.first { it is ControllerEvent.ErrorReceived }
        }
        controller.executeCommand("G1 X10")
        val error = withTimeout(1_000) { event.await() } as ControllerEvent.ErrorReceived
        assertEquals("error:22 Undefined feed rate: F missing", error.message)
        controller.close()
    }
}
