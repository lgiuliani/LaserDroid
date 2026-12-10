package com.laserdroid.core.jobs

/**
 * Cumulated usage of the machine and maintenance counters.
 *
 * Laser time is the duration of the jobs run with the laser on
 * (pauses included). Maintenance is due when the laser time since the
 * last service reaches the interval.
 */
data class LaserStatistics(
    val laserMillis: Long = 0L,
    val jobMillis: Long = 0L,
    val jobsCompleted: Int = 0,
    /** [laserMillis] when the lens was last cleaned. */
    val lensServicedAtMillis: Long = 0L,
    /** [laserMillis] when the belts were last checked. */
    val beltsServicedAtMillis: Long = 0L
) {

    val laserSinceLensMillis: Long
        get() = (laserMillis - lensServicedAtMillis).coerceAtLeast(0L)

    val laserSinceBeltsMillis: Long
        get() = (laserMillis - beltsServicedAtMillis).coerceAtLeast(0L)

    val lensDue: Boolean
        get() = laserSinceLensMillis >= LENS_INTERVAL_MILLIS

    val beltsDue: Boolean
        get() = laserSinceBeltsMillis >= BELTS_INTERVAL_MILLIS

    /** Adds one finished job (completed, stopped or failed). */
    fun withJob(
        durationMillis: Long,
        laserOn: Boolean,
        completed: Boolean
    ): LaserStatistics {
        val duration = durationMillis.coerceAtLeast(0L)
        return copy(
            laserMillis = laserMillis + if (laserOn) duration else 0L,
            jobMillis = jobMillis + duration,
            jobsCompleted = jobsCompleted + if (completed) 1 else 0
        )
    }

    fun withLensServiced(): LaserStatistics = copy(lensServicedAtMillis = laserMillis)

    fun withBeltsServiced(): LaserStatistics = copy(beltsServicedAtMillis = laserMillis)

    companion object {
        /** Clean the lens every 10 h of laser. */
        const val LENS_INTERVAL_MILLIS = 10L * 3_600_000L

        /** Check belt tension and wheels every 50 h of laser. */
        const val BELTS_INTERVAL_MILLIS = 50L * 3_600_000L
    }
}
