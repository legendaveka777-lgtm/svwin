package su.svwin.ui.settings

import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HwidEditorTest {

    @Test
    fun rapidInputKeepsEveryCharacterAndPersistsOnce() = runTest {
        val persisted = mutableListOf<String>()
        val editor = HwidEditor(scope = backgroundScope, persist = { persisted.add(it) })

        var typed = ""
        "abcdef".forEach { char ->
            typed += char
            editor.onValueChange(typed)
        }

        assertEquals("abcdef", editor.value.value)
        assertTrue("nothing persisted before the debounce", persisted.isEmpty())

        advanceTimeBy(HwidEditor.DEFAULT_DEBOUNCE_MS + 1)
        runCurrent()

        assertEquals(listOf("abcdef"), persisted)
    }

    @Test
    fun flushPersistsImmediately() = runTest {
        val persisted = mutableListOf<String>()
        val editor = HwidEditor(scope = backgroundScope, persist = { persisted.add(it) })

        editor.onValueChange("abc")
        editor.flush()
        runCurrent()

        assertEquals(listOf("abc"), persisted)
    }

    @Test
    fun failedWriteIsReportedAndKeepsDraft() = runTest {
        val editor = HwidEditor(
            scope = backgroundScope,
            persist = { throw IOException("disk full") },
        )

        editor.onValueChange("abc")
        advanceTimeBy(HwidEditor.DEFAULT_DEBOUNCE_MS + 1)
        runCurrent()

        assertTrue(editor.saveFailed.value)
        assertEquals("abc", editor.value.value)
    }

    @Test
    fun successfulWriteClearsPreviousError() = runTest {
        var fail = true
        val editor = HwidEditor(
            scope = backgroundScope,
            persist = { if (fail) throw IOException("disk full") },
        )

        editor.onValueChange("a")
        advanceTimeBy(HwidEditor.DEFAULT_DEBOUNCE_MS + 1)
        runCurrent()
        assertTrue(editor.saveFailed.value)

        fail = false
        editor.onValueChange("ab")
        advanceTimeBy(HwidEditor.DEFAULT_DEBOUNCE_MS + 1)
        runCurrent()

        assertFalse(editor.saveFailed.value)
        assertEquals("ab", editor.value.value)
    }

    @Test
    fun flushWithoutEditDoesNotPersistTheDefault() = runTest {
        val persisted = mutableListOf<String>()
        val editor = HwidEditor(scope = backgroundScope, persist = { persisted.add(it) })

        editor.flush()
        runCurrent()

        assertTrue(persisted.isEmpty())
    }

    @Test
    fun flushBeforeSeedDoesNotOverwriteStoredValue() = runTest {
        val persisted = mutableListOf<String>()
        val editor = HwidEditor(scope = backgroundScope, persist = { persisted.add(it) })

        // Cold DataStore: a spurious focus callback flushes before the stored
        // value arrives.
        editor.flush()
        runCurrent()
        editor.seed("stored")

        assertEquals("stored", editor.value.value)
        assertTrue(persisted.isEmpty())
    }

    @Test
    fun seedAfterFlushDoesNotOverwriteSavedDraft() = runTest {
        val persisted = mutableListOf<String>()
        val editor = HwidEditor(scope = backgroundScope, persist = { persisted.add(it) })

        editor.onValueChange("mine")
        editor.flush()
        runCurrent()
        editor.seed("stored")

        assertEquals("mine", editor.value.value)
        assertEquals(listOf("mine"), persisted)
    }

    @Test
    fun seedDoesNotOverwriteDraftAfterEditing() = runTest {
        val editor = HwidEditor(scope = backgroundScope, persist = {})

        editor.onValueChange("mine")
        editor.seed("stored")

        assertEquals("mine", editor.value.value)
    }

    @Test
    fun seedAppliesStoredValueBeforeEditing() = runTest {
        val editor = HwidEditor(scope = backgroundScope, persist = {})

        editor.seed("stored")

        assertEquals("stored", editor.value.value)
    }

    @Test
    fun commitPersistsImmediatelyWithoutDebounce() = runTest {
        val persisted = mutableListOf<String>()
        val editor = HwidEditor(scope = backgroundScope, persist = { persisted.add(it) })

        editor.commit("1")
        runCurrent()

        assertEquals("1", editor.value.value)
        assertEquals(listOf("1"), persisted)
    }

    @Test
    fun seedAfterCommitDoesNotOverwriteSavedValue() = runTest {
        val persisted = mutableListOf<String>()
        val editor = HwidEditor(scope = backgroundScope, persist = { persisted.add(it) })

        editor.commit("mine")
        runCurrent()
        editor.seed("stored")

        assertEquals("mine", editor.value.value)
        assertEquals(listOf("mine"), persisted)
    }

    @Test
    fun initialValueIsUsedUntilSeedArrives() = runTest {
        val editor = HwidEditor(scope = backgroundScope, persist = {}, initialValue = "")

        assertEquals("", editor.value.value)

        editor.seed("stored")

        assertEquals("stored", editor.value.value)
    }
}
