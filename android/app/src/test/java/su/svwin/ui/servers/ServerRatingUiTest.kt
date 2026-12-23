package su.svwin.ui.servers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rating badge already names the state, so the numeric chip is kept only
 * where it adds a fact: a measured RTT, a real failure reason or «unsupported».
 * Checking/Idle would just repeat the badge.
 */
class ServerRatingUiTest {

    @Test
    fun `measured answer keeps the rtt chip`() {
        assertTrue(ratingShowsPingDetails(PingState.Ok(ms = 42)))
    }

    @Test
    fun `failed probe keeps the reason`() {
        assertTrue(ratingShowsPingDetails(PingState.Failed(PingFailure.TIMEOUT)))
    }

    @Test
    fun `unavailable build is still explained`() {
        assertTrue(ratingShowsPingDetails(PingState.Unavailable))
    }

    @Test
    fun `checking is already said by the badge`() {
        assertFalse(ratingShowsPingDetails(PingState.Checking))
    }

    @Test
    fun `idle has nothing to add`() {
        assertFalse(ratingShowsPingDetails(PingState.Idle))
    }
}
