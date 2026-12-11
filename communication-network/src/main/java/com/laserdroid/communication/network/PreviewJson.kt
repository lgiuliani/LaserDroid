package com.laserdroid.communication.network

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.hypot

/**
 * Encodes a job preview for the web page, reduced to at most
 * [maxSegments] segments.
 *
 * Consecutive, connected segments of the same type are merged while
 * the merged segment stays shorter than a tolerance; the tolerance
 * doubles until the result fits. A merged segment keeps the line
 * number of its last part, so "executed" coloring stays correct.
 *
 * JSON: {"id":..,"n":N,"b":[minX,minY,maxX,maxY],
 *        "s":[x1,y1,x2,y2,...],"t":"0122..","l":[line,...]}
 */
object PreviewJson {

    const val DEFAULT_MAX_SEGMENTS = 15_000

    /** Binary preview: full detail of large jobs (same as the phone). */
    const val BINARY_MAX_SEGMENTS = 400_000

    /** Reduced segments: 4 floats, 1 type and 1 line per segment. */
    class Reduced(
        val coordinates: FloatArray,
        val types: ByteArray,
        val lineNumbers: IntArray
    ) {
        val count: Int get() = types.size
    }

    fun reduce(
        count: Int,
        coordinates: FloatArray,
        types: ByteArray,
        lineNumbers: IntArray,
        maxSegments: Int = DEFAULT_MAX_SEGMENTS
    ): Reduced {
        if (count <= maxSegments) {
            return Reduced(
                coordinates.copyOf(count * 4),
                types.copyOf(count),
                lineNumbers.copyOf(count)
            )
        }
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (index in 0 until count * 4 step 2) {
            minX = minOf(minX, coordinates[index]); maxX = maxOf(maxX, coordinates[index])
            minY = minOf(minY, coordinates[index + 1]); maxY = maxOf(maxY, coordinates[index + 1])
        }
        val diagonal = hypot((maxX - minX).toDouble(), (maxY - minY).toDouble())
        var tolerance = (diagonal / 2_000.0).coerceAtLeast(1e-3)
        while (tolerance <= diagonal * 2.0 + 1.0) {
            val reduced = merge(count, coordinates, types, lineNumbers, tolerance, maxSegments)
            if (reduced != null) return reduced
            tolerance *= 2.0
        }
        // Too many separate paths to merge: keep evenly spaced segments.
        val step = count.toDouble() / maxSegments
        val outCoordinates = FloatArray(maxSegments * 4)
        val outTypes = ByteArray(maxSegments)
        val outLines = IntArray(maxSegments)
        for (index in 0 until maxSegments) {
            val source = (index * step).toInt().coerceAtMost(count - 1)
            System.arraycopy(coordinates, source * 4, outCoordinates, index * 4, 4)
            outTypes[index] = types[source]
            outLines[index] = lineNumbers[source]
        }
        return Reduced(outCoordinates, outTypes, outLines)
    }

    /**
     * Binary preview, little-endian: int32 n, float32 bounds[4] (NaN
     * when unknown), float32 coordinates[4n], int32 lines[n], uint8 types[n].
     */
    fun encodeBinary(
        reduced: Reduced,
        minX: Double?, minY: Double?, maxX: Double?, maxY: Double?
    ): ByteArray {
        val n = reduced.count
        val buffer = ByteBuffer.allocate(4 + 16 + n * 16 + n * 4 + n).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(n)
        listOf(minX, minY, maxX, maxY).forEach { buffer.putFloat(it?.toFloat() ?: Float.NaN) }
        buffer.asFloatBuffer().put(reduced.coordinates, 0, n * 4)
        buffer.position(buffer.position() + n * 16)
        buffer.asIntBuffer().put(reduced.lineNumbers, 0, n)
        buffer.position(buffer.position() + n * 4)
        buffer.put(reduced.types, 0, n)
        return buffer.array()
    }

    /** Returns null when the result exceeds [maxSegments]. */
    private fun merge(
        count: Int,
        coordinates: FloatArray,
        types: ByteArray,
        lineNumbers: IntArray,
        tolerance: Double,
        maxSegments: Int
    ): Reduced? {
        val outCoordinates = FloatArray(maxSegments * 4)
        val outTypes = ByteArray(maxSegments)
        val outLines = IntArray(maxSegments)
        var size = 0
        var index = 0
        while (index < count) {
            if (size == maxSegments) return null
            val type = types[index]
            val startX = coordinates[index * 4]
            val startY = coordinates[index * 4 + 1]
            var endX = coordinates[index * 4 + 2]
            var endY = coordinates[index * 4 + 3]
            var line = lineNumbers[index]
            index++
            while (index < count && types[index] == type) {
                val base = index * 4
                val connected = coordinates[base] == endX && coordinates[base + 1] == endY
                val nextX = coordinates[base + 2]
                val nextY = coordinates[base + 3]
                if (!connected || hypot((nextX - startX).toDouble(), (nextY - startY).toDouble()) > tolerance) {
                    break
                }
                endX = nextX
                endY = nextY
                line = lineNumbers[index]
                index++
            }
            val base = size * 4
            outCoordinates[base] = startX
            outCoordinates[base + 1] = startY
            outCoordinates[base + 2] = endX
            outCoordinates[base + 3] = endY
            outTypes[size] = type
            outLines[size] = line
            size++
        }
        return Reduced(outCoordinates.copyOf(size * 4), outTypes.copyOf(size), outLines.copyOf(size))
    }

    fun encode(
        id: String,
        reduced: Reduced,
        minX: Double?, minY: Double?, maxX: Double?, maxY: Double?
    ): String {
        val builder = StringBuilder(64 + reduced.count * 36)
        builder.append("{\"id\":").append(LiveStreamServer.jsonString(id))
        builder.append(",\"n\":").append(reduced.count)
        if (minX != null && minY != null && maxX != null && maxY != null) {
            builder.append(",\"b\":[").append(number(minX)).append(',').append(number(minY))
                .append(',').append(number(maxX)).append(',').append(number(maxY)).append(']')
        }
        builder.append(",\"s\":[")
        reduced.coordinates.forEachIndexed { index, value ->
            if (index > 0) builder.append(',')
            builder.append(number(value.toDouble()))
        }
        builder.append("],\"t\":\"")
        reduced.types.forEach { builder.append(('0'.code + it).toChar()) }
        builder.append("\",\"l\":[")
        reduced.lineNumbers.forEachIndexed { index, value ->
            if (index > 0) builder.append(',')
            builder.append(value)
        }
        return builder.append("]}").toString()
    }

    /** Two decimals, trailing zeros removed. */
    private fun number(value: Double): String {
        val text = String.format(Locale.US, "%.2f", value)
        return text.trimEnd('0').trimEnd('.').let { if (it == "-0") "0" else it }
    }
}
