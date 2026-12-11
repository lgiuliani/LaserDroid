package com.laserdroid.ui.job

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.withMatrix
import com.laserdroid.R
import com.laserdroid.core.gcode.GCodeAnalysis
import com.laserdroid.core.gcode.GCodePreviewPath
import com.laserdroid.core.gcode.SegmentType
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/**
 * Lightweight G-code preview.
 *
 * - Rapid / travel / engraving segments in distinct colors.
 * - Executed part (up to the current line) highlighted.
 * - Start point and current head position.
 * - Pinch to zoom, drag to pan, double tap to fit.
 * - Light millimetre grid (adaptive step) with mm / cm labels.
 * - The fit uses the view padding: overlays drawn over the view
 *   (landscape) do not hide the program at first display.
 *
 * Segments are grouped by type once per program, so a frame costs
 * at most six drawLines() calls whatever the program size. Lines are
 * hairlines (stroke width 0), unaffected by the zoom matrix.
 */
class GCodePreviewView @JvmOverloads constructor(
    context: Context,
    attributes: AttributeSet? = null,
    defaultStyleAttribute: Int = 0
) : View(context, attributes, defaultStyleAttribute) {

    private class TypedSegments(
        val points: FloatArray,
        val lineNumbers: IntArray
    ) {
        val count: Int get() = lineNumbers.size

        /** Number of segments whose line is <= [line]. */
        fun executedCount(line: Long): Int {
            var low = 0
            var high = count
            while (low < high) {
                val middle = (low + high) ushr 1
                if (lineNumbers[middle] <= line) {
                    low = middle + 1
                } else {
                    high = middle
                }
            }
            return low
        }
    }

    private var rapid: TypedSegments? = null
    private var travel: TypedSegments? = null
    private var work: TypedSegments? = null

    private var minX = 0f
    private var minY = 0f
    private var maxX = 1f
    private var maxY = 1f
    private var startX: Float? = null
    private var startY: Float? = null
    private var machineWidth: Float? = null
    private var machineHeight: Float? = null

    private var executedLine: Long = 0L
    private var headX: Float? = null
    private var headY: Float? = null

    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    private val baseMatrix = Matrix()
    private val inverseMatrix = Matrix()
    private val matrixValues = FloatArray(9)
    private val cornerBuffer = FloatArray(4)
    private val gridBuffer = FloatArray(4 * MAX_GRID_LINES)
    private val majorBuffer = FloatArray(4 * MAX_GRID_LINES)
    private val drawMatrix = Matrix()
    private val pointBuffer = FloatArray(2)

    /* Colors follow the light / dark theme (values / values-night). */
    private fun themeColor(id: Int): Int = ContextCompat.getColor(context, id)

    private val rapidPaint = hairline(themeColor(R.color.ld_preview_rapid))
    private val travelPaint = hairline(themeColor(R.color.ld_preview_travel))
    private val workPaint = hairline(themeColor(R.color.ld_preview_work))
    private val donePaint = hairline(themeColor(R.color.ld_preview_done))
    private val machinePaint = hairline(themeColor(R.color.ld_preview_machine))
    private val axisPaint = hairline(themeColor(R.color.ld_preview_axis))
    private val gridPaint = hairline(themeColor(R.color.ld_preview_grid))
    private val gridMajorPaint = hairline(themeColor(R.color.ld_preview_grid_major))

    private val gridTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = themeColor(R.color.ld_preview_grid_text)
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, 10f, resources.displayMetrics
        )
    }

    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = themeColor(R.color.ld_preview_head)
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }

    private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = themeColor(R.color.ld_preview_done)
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = themeColor(R.color.ld_text_secondary)
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics
        )
    }

    private fun hairline(value: Int): Paint {
        return Paint().apply {
            color = value
            strokeWidth = 0f
            style = Paint.Style.STROKE
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val previous = zoom
                zoom = (zoom * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                val factor = zoom / previous
                panX = detector.focusX - (detector.focusX - panX) * factor
                panY = detector.focusY - (detector.focusY - panY) * factor
                invalidate()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                panX -= distanceX
                panY -= distanceY
                invalidate()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                resetView()
                return true
            }

            override fun onDown(e: MotionEvent): Boolean = true
        }
    )

    init {
        setBackgroundColor(themeColor(R.color.ld_preview_background))
    }

    /*
     * ------------------------------------------------------------
     * Public API
     * ------------------------------------------------------------
     */

    fun setProgram(
        analysis: GCodeAnalysis?,
        machineTravelX: Double?,
        machineTravelY: Double?
    ) {
        machineWidth = machineTravelX?.toFloat()
        machineHeight = machineTravelY?.toFloat()

        if (analysis == null) {
            rapid = null
            travel = null
            work = null
            startX = null
            startY = null
            executedLine = 0L
            computeBaseMatrix()
            invalidate()
            return
        }

        val preview = analysis.preview
        rapid = extract(preview, SegmentType.RAPID)
        travel = extract(preview, SegmentType.TRAVEL)
        work = extract(preview, SegmentType.WORK)

        val bounds = analysis.totalBounds
        minX = minOf(bounds?.minX?.toFloat() ?: 0f, 0f)
        minY = minOf(bounds?.minY?.toFloat() ?: 0f, 0f)
        maxX = maxOf(bounds?.maxX?.toFloat() ?: 1f, minX + 1f)
        maxY = maxOf(bounds?.maxY?.toFloat() ?: 1f, minY + 1f)
        startX = analysis.startX?.toFloat()
        startY = analysis.startY?.toFloat()
        executedLine = 0L

        resetView()
    }

    /** Segments up to [line] are drawn as executed. */
    fun setExecutedLine(line: Long) {
        if (line != executedLine) {
            executedLine = line
            invalidate()
        }
    }

    /** Head position in work coordinates, or null to hide it. */
    fun setHeadPosition(x: Double?, y: Double?) {
        val newX = x?.toFloat()
        val newY = y?.toFloat()
        if (newX != headX || newY != headY) {
            headX = newX
            headY = newY
            invalidate()
        }
    }

    fun resetView() {
        zoom = 1f
        panX = 0f
        panY = 0f
        computeBaseMatrix()
        invalidate()
    }

    /*
     * ------------------------------------------------------------
     * Geometry
     * ------------------------------------------------------------
     */

    private fun extract(preview: GCodePreviewPath, type: Byte): TypedSegments {
        var count = 0
        for (index in 0 until preview.segmentCount) {
            if (preview.types[index] == type) count++
        }
        val points = FloatArray(count * 4)
        val lines = IntArray(count)
        var target = 0
        for (index in 0 until preview.segmentCount) {
            if (preview.types[index] != type) continue
            System.arraycopy(preview.coordinates, index * 4, points, target * 4, 4)
            lines[target] = preview.lineNumbers[index]
            target++
        }
        return TypedSegments(points, lines)
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        computeBaseMatrix()
    }

    /*
     * Fit the program (and the origin) in the view, Y axis upwards.
     */
    private fun computeBaseMatrix() {
        val margin = 12f * resources.displayMetrics.density
        val left = paddingLeft + margin
        val top = paddingTop + margin
        val availableWidth = (width - paddingLeft - paddingRight - 2 * margin).coerceAtLeast(1f)
        val availableHeight = (height - paddingTop - paddingBottom - 2 * margin).coerceAtLeast(1f)
        val spanX = (maxX - minX).coerceAtLeast(0.001f)
        val spanY = (maxY - minY).coerceAtLeast(0.001f)
        val scale = minOf(availableWidth / spanX, availableHeight / spanY)
        val offsetX = left + (availableWidth - spanX * scale) / 2f
        val offsetY = top + (availableHeight - spanY * scale) / 2f

        baseMatrix.reset()
        baseMatrix.postTranslate(-minX, -maxY)
        baseMatrix.postScale(scale, -scale)
        baseMatrix.postTranslate(offsetX, offsetY)
    }

    private fun mapPoint(x: Float, y: Float): FloatArray {
        pointBuffer[0] = x
        pointBuffer[1] = y
        drawMatrix.mapPoints(pointBuffer)
        return pointBuffer
    }

    /*
     * ------------------------------------------------------------
     * Drawing
     * ------------------------------------------------------------
     */

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        drawMatrix.set(baseMatrix)
        drawMatrix.postScale(zoom, zoom)
        drawMatrix.postTranslate(panX, panY)

        if (rapid == null && travel == null && work == null) {
            canvas.drawText("No program", paddingLeft + 16f, height / 2f, textPaint)
            return
        }

        drawGrid(canvas)

        canvas.withMatrix(drawMatrix) {
            drawMachineArea(this)
            drawGroup(this, rapid, rapidPaint)
            drawGroup(this, travel, travelPaint)
            drawGroup(this, work, workPaint)
        }

        drawMarkers(canvas)
    }

    private fun drawMachineArea(canvas: Canvas) {
        val machineX = machineWidth
        val machineY = machineHeight
        if (machineX != null && machineY != null) {
            canvas.drawRect(0f, 0f, machineX, machineY, machinePaint)
        }
        val length = maxOf(maxX - minX, maxY - minY) * 0.05f
        canvas.drawLine(0f, 0f, length, 0f, axisPaint)
        canvas.drawLine(0f, 0f, 0f, length, axisPaint)
    }

    /*
     * Millimetre grid drawn in screen space (hairlines, constant
     * width whatever the zoom). The 1-2-5 step keeps two lines at
     * least MIN_GRID_SPACING_DP apart; every 5th line (2nd for a
     * 5 step) is darker and labelled. Labels sit along the bottom
     * and left edges of the clear area (inside the padding).
     */
    private fun drawGrid(canvas: Canvas) {
        val density = resources.displayMetrics.density
        drawMatrix.getValues(matrixValues)
        val pixelsPerMm = matrixValues[Matrix.MSCALE_X]
        if (pixelsPerMm <= 0f || !drawMatrix.invert(inverseMatrix)) return

        val step = gridStep(MIN_GRID_SPACING_DP * density / pixelsPerMm)
        val majorEvery = if (isFiveStep(step)) 2L else 5L
        val majorStep = step * majorEvery

        /* Visible area in work coordinates (Y axis upwards). */
        val w = width.toFloat()
        val h = height.toFloat()
        cornerBuffer[0] = 0f
        cornerBuffer[1] = 0f
        cornerBuffer[2] = w
        cornerBuffer[3] = h
        inverseMatrix.mapPoints(cornerBuffer)
        val worldLeft = minOf(cornerBuffer[0], cornerBuffer[2])
        val worldRight = maxOf(cornerBuffer[0], cornerBuffer[2])
        val worldBottom = minOf(cornerBuffer[1], cornerBuffer[3])
        val worldTop = maxOf(cornerBuffer[1], cornerBuffer[3])

        var minor = 0
        var major = 0

        var index = floor(worldLeft / step).toLong()
        while (index * step <= worldRight && minor < MAX_GRID_LINES && major < MAX_GRID_LINES) {
            val x = mapPoint((index * step).toFloat(), 0f)[0]
            if (index % majorEvery == 0L) {
                setLine(majorBuffer, major++, x, 0f, x, h)
            } else {
                setLine(gridBuffer, minor++, x, 0f, x, h)
            }
            index++
        }
        index = floor(worldBottom / step).toLong()
        while (index * step <= worldTop && minor < MAX_GRID_LINES && major < MAX_GRID_LINES) {
            val y = mapPoint(0f, (index * step).toFloat())[1]
            if (index % majorEvery == 0L) {
                setLine(majorBuffer, major++, 0f, y, w, y)
            } else {
                setLine(gridBuffer, minor++, 0f, y, w, y)
            }
            index++
        }
        if (minor > 0) canvas.drawLines(gridBuffer, 0, minor * 4, gridPaint)
        if (major > 0) canvas.drawLines(majorBuffer, 0, major * 4, gridMajorPaint)

        val textGap = 3f * density
        val textHeight = gridTextPaint.textSize
        val labelY = h - paddingBottom - textGap
        val labelX = paddingLeft + textGap
        val minLabelSpacing = 40f * density

        /* X labels along the bottom edge. */
        var last = Float.NEGATIVE_INFINITY
        index = ceil(worldLeft / majorStep).toLong()
        while (index * majorStep <= worldRight) {
            val value = index * majorStep
            val x = mapPoint(value.toFloat(), 0f)[0]
            if (x > labelX + minLabelSpacing && x < w - paddingRight - minLabelSpacing &&
                x - last >= minLabelSpacing
            ) {
                canvas.drawText(formatLength(value, majorStep), x + textGap, labelY, gridTextPaint)
                last = x
            }
            index++
        }

        /* Y labels along the left edge. */
        last = Float.POSITIVE_INFINITY
        index = ceil(worldBottom / majorStep).toLong()
        while (index * majorStep <= worldTop) {
            val value = index * majorStep
            val y = mapPoint(0f, value.toFloat())[1]
            if (y > paddingTop + 48f * density && y < labelY - 2f * textHeight &&
                last - y >= 2f * textHeight
            ) {
                canvas.drawText(formatLength(value, majorStep), labelX, y - textGap, gridTextPaint)
                last = y
            }
            index++
        }

        /* Scale reminder in the top-right corner: size of one square. */
        val legend = "\u25A1 " + formatLength(step, step)
        canvas.drawText(
            legend,
            w - paddingRight - textGap - gridTextPaint.measureText(legend),
            paddingTop + textHeight + textGap,
            gridTextPaint
        )
    }

    private fun setLine(buffer: FloatArray, line: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        val offset = line * 4
        buffer[offset] = x0
        buffer[offset + 1] = y0
        buffer[offset + 2] = x1
        buffer[offset + 3] = y1
    }

    /** Smallest 1-2-5 step (mm) not below [minimum]. */
    private fun gridStep(minimum: Float): Double {
        var magnitude = 0.01
        while (magnitude < 1e6) {
            for (factor in GRID_FACTORS) {
                val step = magnitude * factor
                if (step >= minimum) return step
            }
            magnitude *= 10.0
        }
        return magnitude
    }

    private fun isFiveStep(step: Double): Boolean {
        val normalized = step / 10.0.pow(floor(log10(step)))
        return abs(normalized - 5.0) < 0.01
    }

    /** Value in mm, cm or m depending on the label step. */
    private fun formatLength(value: Double, step: Double): String {
        return when {
            step >= 1000.0 -> trim(value / 1000.0) + " m"
            step >= 10.0 -> trim(value / 10.0) + " cm"
            else -> trim(value) + " mm"
        }
    }

    private fun trim(value: Double): String {
        val rounded = Math.round(value * 100.0) / 100.0
        return if (rounded == floor(rounded)) {
            rounded.toLong().toString()
        } else {
            String.format(Locale.US, "%s", rounded)
        }
    }

    private fun drawGroup(canvas: Canvas, group: TypedSegments?, paint: Paint) {
        if (group == null || group.count == 0) return
        val executed = if (executedLine > 0L) group.executedCount(executedLine) else 0
        if (executed > 0) {
            canvas.drawLines(group.points, 0, executed * 4, donePaint)
        }
        val remaining = group.count - executed
        if (remaining > 0) {
            canvas.drawLines(group.points, executed * 4, remaining * 4, paint)
        }
    }

    private fun drawMarkers(canvas: Canvas) {
        val density = resources.displayMetrics.density

        val sx = startX
        val sy = startY
        if (sx != null && sy != null) {
            val point = mapPoint(sx, sy)
            canvas.drawCircle(point[0], point[1], 4f * density, startPaint)
        }

        val hx = headX
        val hy = headY
        if (hx != null && hy != null) {
            val point = mapPoint(hx, hy)
            val size = 8f * density
            canvas.drawLine(point[0] - size, point[1], point[0] + size, point[1], headPaint)
            canvas.drawLine(point[0], point[1] - size, point[0], point[1] + size, headPaint)
        }
    }

    /*
     * ------------------------------------------------------------
     * Touch
     * ------------------------------------------------------------
     */

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            performClick()
        }
        return true
    }

    /* Accessibility services trigger clicks through this. */
    override fun performClick(): Boolean = super.performClick()

    private companion object {
        /* Below 1: zoom out beyond the fit (2 x smaller at most). */
        const val MIN_ZOOM = 0.5f
        const val MAX_ZOOM = 200f
        const val MIN_GRID_SPACING_DP = 16f
        const val MAX_GRID_LINES = 256
        val GRID_FACTORS = doubleArrayOf(1.0, 2.0, 5.0)
    }
}
