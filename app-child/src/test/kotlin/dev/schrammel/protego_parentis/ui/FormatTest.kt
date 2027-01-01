package dev.schrammel.protego_parentis.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalTime

/**
 * [dev.schrammel.protego_parentis.format.DurationFormatTest] covers the duration
 * thresholds now that duration formatting itself lives outside `ui`; this is
 * what is left that is specific to this module.
 */
class FormatTest {

    @Test
    fun `times are zero padded`() {
        assertEquals("07:00", formatTime(LocalTime.of(7, 0)))
        assertEquals("22:30", formatTime(LocalTime.of(22, 30)))
        assertEquals("00:05", formatTime(LocalTime.of(0, 5)))
    }
}

class LimitSliderTest {

    @Test
    fun `progress and minutes round-trip on step boundaries across the whole range`() {
        listOf(0, 5, 30, 120, 240, 270, 360, 720, 1200, 1440).forEach { minutes ->
            assertEquals(minutes, LimitSlider.minutesFor(LimitSlider.progressFor(minutes)))
        }
    }

    @Test
    fun `a value between steps snaps to the nearest step and initial label matches thumb`() {
        assertEquals(5, LimitSlider.snapMinutes(7))
        assertEquals(25, LimitSlider.snapMinutes(23))
        assertEquals(LimitSlider.minutesFor(LimitSlider.progressFor(23)), LimitSlider.snapMinutes(23))
    }

    @Test
    fun `a positive budget never snaps to zero`() {
        listOf(1, 2, 3, 4).forEach { assertEquals(5, LimitSlider.snapMinutes(it)) }
        assertEquals(0, LimitSlider.progressFor(0))
    }

    @Test
    fun `progress is clamped to the slider range`() {
        assertEquals(0, LimitSlider.progressFor(-30))
        assertEquals(LimitSlider.MAX_STEPS, LimitSlider.progressFor(100_000))
        assertEquals(LimitSlider.MAX_MINUTES, LimitSlider.minutesFor(100_000))
    }

    @Test
    fun `the slider spans zero to MAX_DAILY_LIMIT (24 hours)`() {
        assertEquals(0, LimitSlider.minutesFor(0))
        assertEquals(4 * 60, LimitSlider.minutesFor(48))
        assertEquals(24 * 60, LimitSlider.minutesFor(LimitSlider.MAX_STEPS))
    }
}
