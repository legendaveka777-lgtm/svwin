package su.svwin.ui.motion

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SvHapticsThrottleTest {

    @Test
    fun firstPulseAlwaysEmits() {
        assertTrue(shouldEmitHaptic(now = 0L, lastEmittedAt = null))
    }

    @Test
    fun pulsesInsideTheWindowAreDropped() {
        assertFalse(shouldEmitHaptic(now = 1_000L + 39L, lastEmittedAt = 1_000L))
    }

    @Test
    fun pulsesAfterTheWindowEmit() {
        assertTrue(shouldEmitHaptic(now = 1_000L + 40L, lastEmittedAt = 1_000L))
        assertTrue(shouldEmitHaptic(now = 1_000L + 500L, lastEmittedAt = 1_000L))
    }
}
