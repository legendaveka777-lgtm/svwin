package su.svwin.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DestinationTest {

    @Test
    fun hasFourTopLevelDestinations() {
        assertEquals(4, Destination.entries.size)
    }

    @Test
    fun aboutIsNestedUnderSettingsAndNotATab() {
        assertTrue(Destination.entries.none { it.route == Destination.ABOUT_ROUTE })
    }

    @Test
    fun routesAreUniqueAndNonBlank() {
        val routes = Destination.entries.map { it.route }
        assertTrue(routes.none { it.isBlank() })
        assertEquals(routes.size, routes.toSet().size)
    }

    @Test
    fun connectIsTheStartDestination() {
        assertEquals(Destination.CONNECT, Destination.start)
        assertEquals("connect", Destination.start.route)
    }

    @Test
    fun everyDestinationHasALabel() {
        Destination.entries.forEach { destination ->
            assertTrue("missing label for $destination", destination.labelRes != 0)
        }
    }

    @Test
    fun navigationDirectionFollowsTabOrder() {
        // Connect -> Traffic -> Servers -> Settings is forward, the reverse is backward.
        assertEquals(1, navigationDirection("connect", "traffic"))
        assertEquals(1, navigationDirection("traffic", "servers"))
        assertEquals(1, navigationDirection("connect", "servers"))
        assertEquals(1, navigationDirection("servers", "settings"))
        assertEquals(-1, navigationDirection("settings", "connect"))
        assertEquals(-1, navigationDirection("traffic", "connect"))
        assertEquals(-1, navigationDirection("servers", "connect"))
    }

    @Test
    fun navigationDirectionTreatsUnknownRoutesAsForward() {
        // About is pushed on top of Settings; a fresh route has no index.
        assertEquals(1, navigationDirection("settings", Destination.ABOUT_ROUTE))
        assertEquals(1, navigationDirection(null, "connect"))
        assertEquals(1, navigationDirection("connect", null))
    }
}
