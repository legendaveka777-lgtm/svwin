package su.svwin.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SubscriptionStateTest {

    private val proxyA = SubscriptionOutbound("A", "vless", JSONObject("""{"tag":"A"}"""))
    private val proxyB = SubscriptionOutbound("B", "trojan", null)
    private val direct = SubscriptionOutbound("", "direct", null)

    private val state = SubscriptionState(
        url = "https://panel.example/sub",
        loaded = LoadedSubscription(outbounds = listOf(proxyA, proxyB, direct)),
        selectedTag = "B",
    )

    @Test
    fun resolvesSelectedServerByTag() {
        assertEquals(proxyB, state.selected)
    }

    @Test
    fun selectableListHidesUntaggedOutbounds() {
        assertEquals(listOf(proxyA, proxyB), state.selectableOutbounds)
    }

    @Test
    fun missingOrUntaggedSelectionResolvesToNull() {
        assertNull(state.copy(selectedTag = "gone").selected)
        assertNull(state.copy(selectedTag = "").selected)
        assertNull(SubscriptionState().selected)
    }

    @Test
    fun selectionIsImmutableCopy() {
        assertEquals("A", state.withSelection("A").selectedTag)
        assertEquals("B", state.selectedTag)
    }

    @Test
    fun derivedListsAreCachedPerStateInstance() {
        // Repeated reads from composables must not re-filter the whole list.
        assertSame(state.selectableOutbounds, state.selectableOutbounds)
        assertSame(state.selected, state.selected)
        // A copy has its own cache but the same entries.
        val other = state.copy(selectedTag = "A")
        assertNotSame(state.selectableOutbounds, other.selectableOutbounds)
        assertEquals(state.selectableOutbounds, other.selectableOutbounds)
    }
}
