package com.laserdroid.communication.usb

import android.hardware.usb.UsbDevice
import com.laserdroid.communication.api.ConnectionState
import com.laserdroid.communication.api.SerialTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * [SerialTransport] over a [UsbSerialConnection].
 */
class UsbSerialTransport(
    private val connection: UsbSerialConnection,
    private val device: UsbDevice
) : SerialTransport {

    private val _connectionState =
        MutableStateFlow<ConnectionState>(
            ConnectionState.Disconnected
        )

    override val connectionState:
            StateFlow<ConnectionState>
        get() = _connectionState

    /*
     * Filled from the USB reader thread with tryEmit: the buffer
     * must absorb collector hiccups, a dropped chunk would lose
     * an "ok" (chunks are small, 1024 slots cost little).
     */
    private val _incomingData =
        MutableSharedFlow<ByteArray>(
            extraBufferCapacity = 1_024
        )

    override val incomingData:
            Flow<ByteArray>
        get() = _incomingData

    /** Received chunks lost because the collector lagged (diagnostic). */
    @Volatile
    var droppedChunks = 0
        private set

    init {
        connection.onDataReceived = { data ->

            if (!_incomingData.tryEmit(data.copyOf())) {
                // Collector too slow: answers ("ok") are lost.
                droppedChunks++
                android.util.Log.e(
                    "LaserDroid",
                    "USB receive buffer full: ${data.size} bytes dropped (total $droppedChunks chunks)"
                )
            }
        }

        connection.onConnectionError = {
                exception ->

            _connectionState.value =
                ConnectionState.Error(
                    exception
                )
        }
    }

    override suspend fun connect() {

        if (
            _connectionState.value ==
            ConnectionState.Connected
        ) {
            return
        }

        _connectionState.value =
            ConnectionState.Connecting

        when (
            val result =
                connection.open(device)
        ) {

            is UsbConnectionResult.Opened -> {

                _connectionState.value =
                    ConnectionState.Connected
            }

            UsbConnectionResult.PermissionRequired -> {

                _connectionState.value =
                    ConnectionState.Error(
                        SecurityException(
                            "USB permission is required"
                        )
                    )
            }

            UsbConnectionResult.DriverNotFound -> {

                _connectionState.value =
                    ConnectionState.Error(
                        IllegalStateException(
                            "No compatible USB serial driver"
                        )
                    )
            }

            UsbConnectionResult.PortNotFound -> {

                _connectionState.value =
                    ConnectionState.Error(
                        IllegalStateException(
                            "No USB serial port found"
                        )
                    )
            }

            is UsbConnectionResult.OpenFailed -> {

                _connectionState.value =
                    ConnectionState.Error(
                        IllegalStateException(
                            result.message
                        )
                    )
            }
        }
    }

    override suspend fun disconnect() {

        connection.close()

        _connectionState.value =
            ConnectionState.Disconnected
    }

    override suspend fun write(
        data: ByteArray
    ) {

        check(
            _connectionState.value ==
                    ConnectionState.Connected
        ) {
            "USB serial transport is not connected"
        }

        connection.write(data)
    }
}