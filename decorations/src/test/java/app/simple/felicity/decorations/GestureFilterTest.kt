package app.simple.felicity.decorations

import org.junit.Assert.assertEquals
import org.junit.Test

class GestureFilterTest {
    @Test fun liftDriftRestoresSettledValueButFlickSurvives() {
        val filter = GestureFilter()
        filter.start(0, 0f)
        filter.record(40, 35f)
        filter.record(150, 36f)
        filter.record(165, 37f)
        assertEquals(35f, filter.finish(170, 3f), 0f)
        filter.record(180, 53f)
        assertEquals(53f, filter.finish(181, 3f), 0f)
        assertEquals(53f, filter.finish(300, 3f), 0f)
    }

    @Test fun angleWrapDeadZoneAndJumpLimit() {
        assertEquals(2f, GestureFilter.delta(179f, -179f), 0f)
        assertEquals(0f, GestureFilter.delta(Float.NaN, 160f), 0f)
        assertEquals(0f, GestureFilter.delta(160f, Float.NaN), 0f)
        assertEquals(-18f, GestureFilter.delta(100f, 0f), 0f)
    }
}
