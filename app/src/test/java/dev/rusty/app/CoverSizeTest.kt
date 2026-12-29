package dev.rusty.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverSizeTest {

    @Test fun `unknown or missing pref falls back to small`() {
        assertEquals(CoverSize.SMALL, CoverSize.fromPrefValue(null))
        assertEquals(CoverSize.SMALL, CoverSize.fromPrefValue("bogus"))
    }

    @Test fun `sizes round-trip through their pref value`() {
        for (size in CoverSize.values()) {
            assertEquals(size, CoverSize.fromPrefValue(size.prefValue))
        }
    }

    @Test fun `side px matches the echo show 8 layout numbers`() {
        // Echo Show 8: density 1.3333, content height 741px (= 556dp after insets).
        val density = 1.3333f
        val height = 741
        assertEquals(385, CoverSizeSettings.sidePx(CoverSize.SMALL, height, density))
        assertEquals(656, CoverSizeSettings.sidePx(CoverSize.LARGE, height, density))
        val medium = CoverSizeSettings.sidePx(CoverSize.MEDIUM, height, density)
        assertTrue("MEDIUM ($medium) should sit between SMALL and LARGE", medium > 385 && medium < 656)
    }

    @Test fun `large cover still fits on the echo show 8 landscape`() {
        // 1221px content width; the info column needs its 336dp (448px) transport row.
        assertEquals(CoverSize.LARGE, CoverSizeSettings.fit(CoverSize.LARGE, 1221, 741, 1.3333f, 448))
    }

    @Test fun `a narrow four to three screen steps large down to medium`() {
        assertEquals(CoverSize.MEDIUM, CoverSizeSettings.fit(CoverSize.LARGE, 980, 724, 1f, 336))
    }

    @Test fun `a roomy screen never enlarges a smaller choice`() {
        assertEquals(CoverSize.SMALL, CoverSizeSettings.fit(CoverSize.SMALL, 1221, 741, 1.3333f, 448))
        assertEquals(CoverSize.MEDIUM, CoverSizeSettings.fit(CoverSize.MEDIUM, 1221, 741, 1.3333f, 448))
    }

    @Test fun `nothing fitting still yields small`() {
        assertEquals(CoverSize.SMALL, CoverSizeSettings.fit(CoverSize.LARGE, 500, 741, 1.3333f, 448))
    }
}