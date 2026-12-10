package com.laserdroid.core.jobs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LaserStatisticsTest {

    private val hour = 3_600_000L

    @Test
    fun `laser time counts only jobs with the laser on`() {
        val stats = LaserStatistics()
            .withJob(2 * hour, laserOn = true, completed = true)
            .withJob(hour, laserOn = false, completed = true)
            .withJob(hour, laserOn = true, completed = false)

        assertEquals(3 * hour, stats.laserMillis)
        assertEquals(4 * hour, stats.jobMillis)
        assertEquals(2, stats.jobsCompleted)
    }

    @Test
    fun `maintenance becomes due and is reset by the service`() {
        var stats = LaserStatistics().withJob(9 * hour, laserOn = true, completed = true)
        assertFalse(stats.lensDue)
        stats = stats.withJob(hour, laserOn = true, completed = true)
        assertTrue(stats.lensDue)
        assertFalse(stats.beltsDue)

        stats = stats.withLensServiced()
        assertFalse(stats.lensDue)
        assertEquals(0L, stats.laserSinceLensMillis)
        assertEquals(10 * hour, stats.laserSinceBeltsMillis)

        stats = stats.withJob(40 * hour, laserOn = true, completed = true)
        assertTrue(stats.beltsDue)
        assertTrue(stats.withLensServiced().withBeltsServiced().let { !it.lensDue && !it.beltsDue })
    }

    @Test
    fun `negative durations are ignored`() {
        assertEquals(0L, LaserStatistics().withJob(-5, laserOn = true, completed = false).laserMillis)
    }
}
