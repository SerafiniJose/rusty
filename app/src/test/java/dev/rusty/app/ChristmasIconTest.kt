package dev.rusty.app

import java.time.LocalDate
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChristmasIconTest {

    @Test fun `hat shows from 21 december to 6 january only`() {
        assertFalse(ChristmasIcon.isSeason(LocalDate.of(2026, 12, 20)))
        assertTrue(ChristmasIcon.isSeason(LocalDate.of(2026, 12, 21)))
        assertTrue(ChristmasIcon.isSeason(LocalDate.of(2026, 12, 31)))
        assertTrue(ChristmasIcon.isSeason(LocalDate.of(2027, 1, 1)))
        assertTrue(ChristmasIcon.isSeason(LocalDate.of(2027, 1, 6)))
        assertFalse(ChristmasIcon.isSeason(LocalDate.of(2027, 1, 7)))
        assertFalse(ChristmasIcon.isSeason(LocalDate.of(2026, 11, 21)))
    }
}
