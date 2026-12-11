package com.laserdroid.controllers.grbl

import kotlin.test.Test
import kotlin.test.assertEquals

class GrblDwellTest {

    @Test
    fun `dwell duration is read from G4 lines only`() {
        assertEquals(12_500L, GrblController.dwellMillis("G4 P12.5"))
        assertEquals(3_000L, GrblController.dwellMillis("g04p3"))
        assertEquals(0L, GrblController.dwellMillis("G1 X4 P3"))
        assertEquals(0L, GrblController.dwellMillis("G40"))
        assertEquals(0L, GrblController.dwellMillis("X127 S215"))
    }
}
