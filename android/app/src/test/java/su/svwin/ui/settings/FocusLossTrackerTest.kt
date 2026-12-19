package su.svwin.ui.settings

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FocusLossTrackerTest {

    @Test
    fun attachAndRecompositionWithoutFocusLossDoNotFlush() {
        var calls = 0
        val tracker = FocusLossTracker { calls++ }

        tracker.onFocusChanged(false) // attach with Inactive
        tracker.onFocusChanged(false) // recomposition while unfocused
        assertEquals(0, calls)

        tracker.onFocusChanged(true) // focused
        tracker.onFocusChanged(true) // recomposition while focused
        assertEquals(0, calls)
    }

    @Test
    fun realFocusLossFlushesExactlyOnce() {
        var calls = 0
        val tracker = FocusLossTracker { calls++ }

        tracker.onFocusChanged(true)
        tracker.onFocusChanged(false)
        assertEquals(1, calls)

        tracker.onFocusChanged(false) // repeated Inactive updates
        assertEquals(1, calls)
    }

    @Test
    fun focusLossPersistsTheLatestDraft() = runTest {
        val persisted = mutableListOf<String>()
        val editor = HwidEditor(scope = backgroundScope, persist = { persisted.add(it) })
        val tracker = FocusLossTracker { editor.flush() }

        tracker.onFocusChanged(false) // attach, nothing edited yet
        editor.onValueChange("abc")
        tracker.onFocusChanged(true)
        tracker.onFocusChanged(false)
        runCurrent()

        assertEquals(listOf("abc"), persisted)
    }
}
