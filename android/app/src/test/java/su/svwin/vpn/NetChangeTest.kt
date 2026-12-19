package su.svwin.vpn

import org.junit.Assert.assertEquals
import org.junit.Test
import su.svwin.data.MtuMode

/**
 * Network-change fast path decisions (): rebind in place first,
 * restart only on rebind failure or a significant automatic MTU move.
 */
class NetChangeTest {

    @Test
    fun successfulRebindKeepsTheTunnelEvenWhenMtuMovedALittle() {
        // Wi-Fi 1500 -> cellular 1480 with 60 overhead: 1440 -> 1420,
        // inside the restart threshold, the live TUN is kept.
        assertEquals(
            NetChangePolicy.Action.REBIND_ONLY,
            NetChangePolicy.decide(MtuMode.AUTO, 1440, 1420, rebindOk = true),
        )
        assertEquals(
            NetChangePolicy.Action.REBIND_ONLY,
            NetChangePolicy.decide(MtuMode.AUTO, 1440, 1440, rebindOk = true),
        )
    }

    @Test
    fun significantAutomaticMtuMoveRestarts() {
        // 1440 -> 1332 (cellular 1400 minus ws overhead): beyond the
        // 40-byte threshold, the TUN must be rebuilt with the new MTU.
        assertEquals(
            NetChangePolicy.Action.RESTART,
            NetChangePolicy.decide(MtuMode.AUTO, 1440, 1332, rebindOk = true),
        )
    }

    @Test
    fun manualMtuNeverRestartsForMtuReasons() {
        // The user's explicit MTU is kept across network changes; only a
        // failed rebind may restart (in MANUAL too: a dead tunnel is
        // worse than a rebuilt one).
        assertEquals(
            NetChangePolicy.Action.REBIND_ONLY,
            NetChangePolicy.decide(MtuMode.MANUAL, 1500, 1200, rebindOk = true),
        )
    }

    /**
     * An unknown link is not a 1500-byte link: the default is the *initial*
     * guess for a fresh TUN, not an update for a live one. Treating it as an
     * update would jump 1440 -> 1500 exactly when the device lost its network
     * and rebuild the tunnel for a value no measurement supports.
     */
    @Test
    fun unknownNetworkKeepsTheLiveMtu() {
        assertEquals(1440, NetChangePolicy.nextMtu(MtuMode.AUTO, 1440, null, 60))
        assertEquals(
            NetChangePolicy.Action.REBIND_ONLY,
            NetChangePolicy.decide(
                MtuMode.AUTO,
                1440,
                NetChangePolicy.nextMtu(MtuMode.AUTO, 1440, null, 60),
                rebindOk = true,
            ),
        )
        // A real link still recomputes (and restarts on a big move).
        assertEquals(1340, NetChangePolicy.nextMtu(MtuMode.AUTO, 1440, 1400, 60))
        assertEquals(
            NetChangePolicy.Action.RESTART,
            NetChangePolicy.decide(
                MtuMode.AUTO,
                1440,
                NetChangePolicy.nextMtu(MtuMode.AUTO, 1440, 1400, 60),
                rebindOk = true,
            ),
        )
        // Manual MTU is never changed by a network callback.
        assertEquals(1440, NetChangePolicy.nextMtu(MtuMode.MANUAL, 1440, 1400, 60))
    }

    @Test
    fun failedRebindAlwaysFallsBackToRestart() {
        assertEquals(
            NetChangePolicy.Action.RESTART,
            NetChangePolicy.decide(MtuMode.AUTO, 1440, 1440, rebindOk = false),
        )
        assertEquals(
            NetChangePolicy.Action.RESTART,
            NetChangePolicy.decide(MtuMode.MANUAL, 1500, 1500, rebindOk = false),
        )
    }
}
