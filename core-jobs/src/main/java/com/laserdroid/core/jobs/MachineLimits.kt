package com.laserdroid.core.jobs

import com.laserdroid.controllers.api.MachinePosition
import com.laserdroid.core.gcode.GCodeBounds
import java.util.Locale

/**
 * Checks that a program, a frame or a point stays inside the machine
 * travel ($130 / $131) once placed at the current work origin (WCO).
 *
 * GRBL machine space is either positive, [0, travel] (no homing, or
 * homing that sets the origin at the corner), or negative,
 * [-travel, 0] (GRBL default after homing). The machine is taken as
 * negative when it reports a clearly negative machine coordinate.
 */
object MachineLimits {

    /** Tolerance in millimeters (rounding, homing pull-off). */
    const val TOLERANCE_MM = 0.5

    /**
     * Returns a refusal message, or null when [bounds] (work
     * coordinates) fit in the machine travel. Unknown travel
     * (settings not read) is never refused.
     */
    fun check(
        bounds: GCodeBounds,
        workOffset: MachinePosition,
        travelX: Double?,
        travelY: Double?,
        machinePosition: MachinePosition
    ): String? {
        if (travelX == null || travelY == null || travelX <= 0.0 || travelY <= 0.0) {
            return null
        }

        val negative = machinePosition.x < -TOLERANCE_MM ||
                machinePosition.y < -TOLERANCE_MM
        val lowX = if (negative) -travelX else 0.0
        val highX = if (negative) 0.0 else travelX
        val lowY = if (negative) -travelY else 0.0
        val highY = if (negative) 0.0 else travelY

        val minX = bounds.minX + workOffset.x
        val maxX = bounds.maxX + workOffset.x
        val minY = bounds.minY + workOffset.y
        val maxY = bounds.maxY + workOffset.y

        val problems = mutableListOf<String>()
        if (bounds.width > travelX + 2 * TOLERANCE_MM) {
            problems += "width ${mm(bounds.width)} > X travel ${mm(travelX)}"
        } else if (minX < lowX - TOLERANCE_MM || maxX > highX + TOLERANCE_MM) {
            problems += "X ${mm(minX)}..${mm(maxX)} outside ${mm(lowX)}..${mm(highX)}"
        }
        if (bounds.height > travelY + 2 * TOLERANCE_MM) {
            problems += "height ${mm(bounds.height)} > Y travel ${mm(travelY)}"
        } else if (minY < lowY - TOLERANCE_MM || maxY > highY + TOLERANCE_MM) {
            problems += "Y ${mm(minY)}..${mm(maxY)} outside ${mm(lowY)}..${mm(highY)}"
        }

        if (problems.isEmpty()) {
            return null
        }
        return "Out of machine limits (machine coordinates): " +
                problems.joinToString("; ") +
                ". Move the work origin (SET ZERO) or resize the design."
    }

    private fun mm(value: Double): String = String.format(Locale.US, "%.1f mm", value)
}
