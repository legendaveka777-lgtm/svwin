package su.svwin.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import su.svwin.data.AppSettings
import su.svwin.data.RoutingMode

/**
 * Mapping of the routing mode and the selected packages onto the builder
 * lists: the cases Android rejects (self, uninstalled apps) and the empty
 * allow list fallback are decided here, before the builder is touched.
 */
class SplitTunnelTest {

    private val self = "su.svwin"
    private val installed = setOf("com.example.browser", "com.example.chat", "com.example.bank")

    @Test
    fun allModeAddsNoFilter() {
        val plan = splitTunnelPlan(RoutingMode.ALL, installed, installed, self)

        assertTrue(plan.isEmpty)
    }

    @Test
    fun selectedModeAllowsOnlyInstalledSelection() {
        val plan = splitTunnelPlan(
            mode = RoutingMode.SELECTED_APPS,
            selected = setOf("com.example.chat", "com.example.browser", "com.gone.app"),
            installed = installed,
            selfPackage = self,
        )

        assertEquals(listOf("com.example.browser", "com.example.chat"), plan.allowed)
        assertTrue(plan.disallowed.isEmpty())
    }

    @Test
    fun selectedModeFallsBackToAllAppsWhenNothingIsUsable() {
        val plan = splitTunnelPlan(
            mode = RoutingMode.SELECTED_APPS,
            selected = setOf("com.gone.app"),
            installed = installed,
            selfPackage = self,
        )

        // An empty allow list would black out the device: no filter instead.
        assertTrue(plan.isEmpty)
    }

    @Test
    fun exceptModeDisallowsOnlyInstalledSelection() {
        val plan = splitTunnelPlan(
            mode = RoutingMode.EXCEPT_SELECTED,
            selected = setOf("com.example.bank", "com.gone.app"),
            installed = installed,
            selfPackage = self,
        )

        assertEquals(listOf("com.example.bank"), plan.disallowed)
        assertTrue(plan.allowed.isEmpty())
    }

    @Test
    fun exceptModeWithNothingSelectedIsAll() {
        val plan = splitTunnelPlan(RoutingMode.EXCEPT_SELECTED, emptySet(), installed, self)

        assertTrue(plan.isEmpty)
    }

    @Test
    fun startExtrasCarryThePerAppFilterForEveryEntryPoint() {
        // The tile and the widget start through VpnSession.connect, which
        // attaches exactly these extras: the filter must not be lost there.
        val settings = AppSettings(
            routingMode = RoutingMode.EXCEPT_SELECTED,
            selectedApps = setOf("com.example.chat", "com.example.bank"),
        )

        val extras = splitTunnelExtras(settings)

        assertEquals(RoutingMode.EXCEPT_SELECTED.name, extras.routingMode)
        assertEquals(listOf("com.example.bank", "com.example.chat"), extras.selectedApps)
    }

    @Test
    fun vpnAppItselfIsNeverListed() {
        val selected = setOf(self, "com.example.chat")

        val allow = splitTunnelPlan(RoutingMode.SELECTED_APPS, selected, installed + self, self)
        val deny = splitTunnelPlan(RoutingMode.EXCEPT_SELECTED, selected, installed + self, self)

        assertEquals(listOf("com.example.chat"), allow.allowed)
        assertEquals(listOf("com.example.chat"), deny.disallowed)
    }
}
