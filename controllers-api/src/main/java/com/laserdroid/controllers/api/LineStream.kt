package com.laserdroid.controllers.api

/**
 * Pipelined line channel used by character-counting streaming.
 *
 * Lines are written without waiting for their acknowledgement; the
 * caller keeps the sum of the unacknowledged line lengths below
 * [bufferSizeBytes]. Acknowledgements are returned in sending order.
 *
 * While a stream is open, the controller line protocol belongs to
 * it: [CncController.executeCommand] waits until [close]. Realtime
 * commands (status, pause, overrides, reset) are not affected.
 */
interface LineStream {

    /** Usable size of the controller receive buffer, bytes. */
    val bufferSizeBytes: Int

    /**
     * Writes [command] followed by a newline, without waiting.
     * Throws [IllegalStateException] if the link is closed.
     */
    suspend fun send(command: String)

    /**
     * Next acknowledgement, in sending order: [CommandResult.Acknowledged]
     * or [CommandResult.Rejected] for a line; [CommandResult.Alarm],
     * [CommandResult.Reset] or [CommandResult.Disconnected] end the stream.
     *
     * [CommandResult.Timeout] when no data at all was received from the
     * controller during [inactivityTimeoutMillis].
     */
    suspend fun nextResult(inactivityTimeoutMillis: Long): CommandResult

    /**
     * Releases the line protocol. The answers of lines still in the
     * controller buffer are discarded until the next reset.
     */
    fun close()
}
