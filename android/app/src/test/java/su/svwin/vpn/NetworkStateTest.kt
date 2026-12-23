package su.svwin.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

/** Policy that decides whether auto mode may probe the whole server list. */
class NetworkStateTest {

    @Test
    fun noInternetCapabilityMeansUnavailable() {
        assertEquals(NetworkState.UNAVAILABLE, networkStateOf(hasInternet = false, validated = false))
        // A validated flag without internet capability is contradictory; the
        // stronger "nothing to probe" answer wins.
        assertEquals(NetworkState.UNAVAILABLE, networkStateOf(hasInternet = false, validated = true))
    }

    @Test
    fun anUnvalidatedOrCaptiveNetworkIsRestricted() {
        assertEquals(NetworkState.RESTRICTED, networkStateOf(hasInternet = true, validated = false))
        assertEquals(
            NetworkState.RESTRICTED,
            networkStateOf(hasInternet = true, validated = true, captivePortal = true),
        )
    }

    @Test
    fun aValidatedNetworkIsTrusted() {
        assertEquals(NetworkState.VALIDATED, networkStateOf(hasInternet = true, validated = true))
    }
}
