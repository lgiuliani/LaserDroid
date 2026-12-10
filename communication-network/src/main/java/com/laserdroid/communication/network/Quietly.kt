package com.laserdroid.communication.network

import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CancellationException

/*
 * Cleanup helpers for sockets: the peer may already be gone, so
 * failures are expected and ignored. Cancellation is always rethrown.
 */

/** Closes [resource] (null allowed), ignoring I/O errors. */
internal fun closeQuietly(resource: Closeable?) {
    try {
        resource?.close()
    } catch (exception: IOException) {
        // Already closed or connection reset.
    }
}

/** Runs a best-effort send / notification, ignoring its failure. */
internal suspend inline fun sendQuietly(block: () -> Unit) {
    try {
        block()
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: Exception) {
        // Peer gone: nothing left to tell it.
    }
}
