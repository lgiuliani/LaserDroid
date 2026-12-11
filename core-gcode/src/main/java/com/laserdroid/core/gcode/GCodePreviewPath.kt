package com.laserdroid.core.gcode

/**
 * Kind of a preview segment.
 */
object SegmentType {
    /** G0 rapid move. */
    const val RAPID: Byte = 0

    /** G1/G2/G3 with the laser off or at zero power. */
    const val TRAVEL: Byte = 1

    /** G1/G2/G3 with the laser emitting. */
    const val WORK: Byte = 2
}

/**
 * Compact, allocation-friendly list of line segments for preview.
 *
 * Segment i goes from (x1[i], y1[i]) to (x2[i], y2[i]), stored in
 * [coordinates] as 4 consecutive floats. [lineNumbers] gives the
 * original G-code line of each segment so that the preview can
 * separate executed and remaining parts.
 */
class GCodePreviewPath internal constructor(
    val segmentCount: Int,
    val coordinates: FloatArray,
    val types: ByteArray,
    val lineNumbers: IntArray,
    /**
     * True when [GCodeAnalyzer.maxPreviewSegments] was reached: the
     * preview was simplified (some segments skipped evenly over the
     * whole program). The streamed program is never affected.
     */
    val truncated: Boolean
) {
    companion object {
        val EMPTY = GCodePreviewPath(
            0, FloatArray(0), ByteArray(0), IntArray(0), false
        )
    }

    fun x1(index: Int): Float = coordinates[index * 4]
    fun y1(index: Int): Float = coordinates[index * 4 + 1]
    fun x2(index: Int): Float = coordinates[index * 4 + 2]
    fun y2(index: Int): Float = coordinates[index * 4 + 3]
}

/**
 * Growable builder for [GCodePreviewPath].
 *
 * Connected, collinear segments of the same type are merged (raster
 * scan lines: one segment per run instead of one per pixel). When the
 * limit is reached, every other segment is dropped and only one
 * incoming segment out of [stride] is kept afterwards: the preview
 * always covers the whole program, never only its beginning.
 */
internal class PreviewPathBuilder(
    private val maxSegments: Int
) {
    private var coordinates = FloatArray(1024 * 4)
    private var types = ByteArray(1024)
    private var lineNumbers = IntArray(1024)
    private var count = 0
    private var truncated = false
    private var stride = 1
    private var skipped = 0L

    fun add(
        x1: Double, y1: Double,
        x2: Double, y2: Double,
        type: Byte,
        lineNumber: Long
    ) {
        val line = lineNumber.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val startX = x1.toFloat()
        val startY = y1.toFloat()
        val endX = x2.toFloat()
        val endY = y2.toFloat()
        if (count > 0 && extendsLast(startX, startY, endX, endY, type)) {
            val base = (count - 1) * 4
            coordinates[base + 2] = endX
            coordinates[base + 3] = endY
            lineNumbers[count - 1] = line
            return
        }
        if (stride > 1 && (skipped++ % stride) != 0L) {
            return
        }
        if (count >= maxSegments) {
            decimate()
        }
        ensureCapacity(count + 1)
        val base = count * 4
        coordinates[base] = x1.toFloat()
        coordinates[base + 1] = y1.toFloat()
        coordinates[base + 2] = x2.toFloat()
        coordinates[base + 3] = y2.toFloat()
        types[count] = type
        lineNumbers[count] = line
        count++
    }

    /* Same type, starts where the last segment ends, same direction. */
    private fun extendsLast(startX: Float, startY: Float, endX: Float, endY: Float, type: Byte): Boolean {
        val last = count - 1
        if (types[last] != type) return false
        val base = last * 4
        val lastX1 = coordinates[base]
        val lastY1 = coordinates[base + 1]
        val lastX2 = coordinates[base + 2]
        val lastY2 = coordinates[base + 3]
        if (lastX2 != startX || lastY2 != startY) return false
        val ax = (lastX2 - lastX1).toDouble()
        val ay = (lastY2 - lastY1).toDouble()
        val bx = (endX - startX).toDouble()
        val by = (endY - startY).toDouble()
        val dot = ax * bx + ay * by
        if (dot <= 0.0) return false
        val cross = ax * by - ay * bx
        return kotlin.math.abs(cross) <= 1e-6 * (ax * ax + ay * ay + bx * bx + by * by)
    }

    /* Keeps every other segment; later segments are thinned the same way. */
    private fun decimate() {
        truncated = true
        var kept = 0
        for (index in 0 until count step 2) {
            System.arraycopy(coordinates, index * 4, coordinates, kept * 4, 4)
            types[kept] = types[index]
            lineNumbers[kept] = lineNumbers[index]
            kept++
        }
        count = kept
        stride *= 2
        skipped = 1
    }

    private fun ensureCapacity(required: Int) {
        if (required <= types.size) {
            return
        }
        val newSize = minOf(
            maxOf(types.size * 2, required),
            maxSegments
        )
        coordinates = coordinates.copyOf(newSize * 4)
        types = types.copyOf(newSize)
        lineNumbers = lineNumbers.copyOf(newSize)
    }

    fun build(): GCodePreviewPath {
        return GCodePreviewPath(
            segmentCount = count,
            coordinates = coordinates.copyOf(count * 4),
            types = types.copyOf(count),
            lineNumbers = lineNumbers.copyOf(count),
            truncated = truncated
        )
    }
}
