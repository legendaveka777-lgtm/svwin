package su.svwin.ui.connect

import org.junit.Assert.assertEquals
import org.junit.Test

/** Parsing of the `banditPreferred` document into a full failover order. */
class AutoBanditTest {

    @Test
    fun nativeOrderIsKeptAndMissingKeysFollowInInputOrder() {
        assertEquals(
            listOf("b", "a", "c"),
            preferredOrderFromNative("""{"order":["b","a"]}""", listOf("a", "b", "c")),
        )
    }

    @Test
    fun absentOrCorruptDocumentKeepsTheInputOrder() {
        assertEquals(listOf("a", "b"), preferredOrderFromNative("{}", listOf("a", "b")))
        assertEquals(
            listOf("a", "b"),
            preferredOrderFromNative("not json", listOf("a", "b")),
        )
    }

    @Test
    fun unknownAndDuplicateEntriesAreDropped() {
        assertEquals(
            listOf("b", "a"),
            preferredOrderFromNative("""{"order":["b","zzz","b"]}""", listOf("a", "b")),
        )
    }

    @Test
    fun everyInputKeyAppearsExactlyOnce() {
        val keys = listOf("a", "b", "c", "d")
        val order = preferredOrderFromNative("""{"order":["d","b"]}""", keys)
        assertEquals(keys.toSet(), order.toSet())
        assertEquals(keys.size, order.size)
    }
}
