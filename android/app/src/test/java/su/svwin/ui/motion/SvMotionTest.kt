package su.svwin.ui.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SvMotionTest {

    @Test
    fun pressScaleIsSubtleButVisible() {
        assertTrue(SvMotion.pressScale < 1f)
        assertTrue(SvMotion.pressScale >= 0.9f)
    }

    @Test
    fun reducedMotionOnlyWhenAnimationScaleIsOff() {
        assertTrue(isReducedMotion(0f))
        assertTrue(isReducedMotion(-1f))
        assertFalse(isReducedMotion(0.5f))
        assertFalse(isReducedMotion(1f))
    }

    @Test
    fun reducedMotionCollapsesTheDuration() {
        assertEquals(0, SvMotion.reducedMotionDurationMs)
    }

    @Test
    fun spatialSpecsAreDistinct() {
        assertTrue(SvMotion.spatialFast != SvMotion.spatialDefault)
        assertTrue(SvMotion.spatialDefault != SvMotion.spatialSlow)
        assertTrue(SvMotion.effectsFast != SvMotion.effectsDefault)
    }
}
