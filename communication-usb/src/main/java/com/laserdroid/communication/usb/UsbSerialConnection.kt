package com.laserdroid.communication.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialPort
import java.io.IOException
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager

/** True when a serial driver exists for [device] (not a keyboard, a hub...). */
fun isUsbSerialAdapter(device: UsbDevice): Boolean =
    UsbSerialProber.getDefaultProber().probeDevice(device) != null

/**
 * Opens a USB serial adapter (CH340, CP210x, FTDI, PL2303, CDC/ACM)
 * with usb-serial-for-android at 115200 8N1 and forwards the
 * received bytes to [onDataReceived].
 *
 * Read errors (cable removed...) are reported to [onConnectionError].
 */
class UsbSerialConnection(
    context: Context
) {
    private var ioManager:
            SerialInputOutputManager? = null

    /** Called on the USB reader thread for every received chunk. */
    @Volatile
    var onDataReceived: ((ByteArray) -> Unit)? = null

    /** Called on the USB reader thread when reading fails. */
    @Volatile
    var onConnectionError: ((Exception) -> Unit)? = null

    private val usbManager =
        context.getSystemService(
            Context.USB_SERVICE
        ) as UsbManager

    private var deviceConnection:
            UsbDeviceConnection? = null

    @Volatile
    private var serialPort:
            UsbSerialPort? = null

    /** Opens the first port of [device]. Requires the USB permission. */
    fun open(
        device: UsbDevice
    ): UsbConnectionResult {

        if (!usbManager.hasPermission(device)) {
            return UsbConnectionResult.PermissionRequired
        }

        val driver =
            UsbSerialProber
                .getDefaultProber()
                .probeDevice(device)
                ?: return UsbConnectionResult.DriverNotFound

        val port =
            driver.ports.firstOrNull()
                ?: return UsbConnectionResult.PortNotFound

        val connection =
            usbManager.openDevice(device)
                ?: return UsbConnectionResult.OpenFailed(
                    "Android could not open the USB device."
                )

        return try {

            port.open(connection)

            port.setParameters(
                115200,
                8,
                UsbSerialPort.STOPBITS_1,
                UsbSerialPort.PARITY_NONE
            )

            val manager =
                SerialInputOutputManager(
                    port,
                    object :
                        SerialInputOutputManager.Listener {

                        override fun onNewData(
                            data: ByteArray
                        ) {
                            onDataReceived?.invoke(data)
                        }

                        override fun onRunError(
                            exception: Exception
                        ) {
                            onConnectionError
                                ?.invoke(exception)
                        }
                    }
                )

            /*
             * Several USB read requests kept queued: a packet that
             * arrives while the reader thread handles the previous one
             * has a buffer ready. Measured: whole "ok\r\n" packets lost
             * one by one with a single request (job stalls). Kept
             * optional: older stacks may refuse it.
             */
            runCatching {
                manager.readBufferSize = READ_BUFFER_BYTES
                manager.setReadQueue(READ_QUEUE_BUFFERS)
            }

            ioManager = manager

            manager.start()

            deviceConnection = connection
            serialPort = port

            UsbConnectionResult.Opened(
                driverName =
                    driver.javaClass.simpleName,
                portNumber = port.portNumber,
                baudRate = 115200
            )

        } catch (exception: Exception) {

            closePortQuietly(port)

            connection.close()

            UsbConnectionResult.OpenFailed(
                exception.message
                    ?: exception.javaClass.simpleName
            )
        }
    }

    /** Stops the reader and closes the port. Safe to call twice. */
    fun close() {

        ioManager?.stop()
        ioManager = null

        serialPort?.let { closePortQuietly(it) }

        deviceConnection?.close()

        serialPort = null
        deviceConnection = null
    }

    /** Blocking write (2 s timeout). Throws when the port is closed. */
    fun write(
        data: ByteArray
    ) {

        val port =
            serialPort
                ?: throw IllegalStateException(
                    "USB serial port is not open"
                )

        port.write(
            data,
            2_000
        )
    }

    private companion object {
        const val READ_BUFFER_BYTES = 256
        const val READ_QUEUE_BUFFERS = 8
    }

    /* The device may already be gone: a close failure is expected. */
    private fun closePortQuietly(port: UsbSerialPort) {
        try {
            port.close()
        } catch (exception: IOException) {
            // Port already closed or device removed.
        }
    }
}
