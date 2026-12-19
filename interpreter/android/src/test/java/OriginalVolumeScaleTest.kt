package app.interpreter.bili

import org.junit.Assert.assertEquals
import org.junit.Test

class OriginalVolumeScaleTest {
    @Test fun everySavedPercentageRoundTrips() {
        for (value in 0..100) {
            assertEquals(value, OriginalVolumeScale.percent(OriginalVolumeScale.position(value)))
        }
        assertEquals(OriginalVolumeScale.MAX * 3 / 4, OriginalVolumeScale.position(20))
        assertEquals(100, OriginalVolumeScale.percent(OriginalVolumeScale.MAX))
        for (step in 1..OriginalVolumeScale.MAX) {
            val delta = OriginalVolumeScale.percent(step) - OriginalVolumeScale.percent(step - 1)
            org.junit.Assert.assertTrue(delta in 0..1)
        }
    }
}
