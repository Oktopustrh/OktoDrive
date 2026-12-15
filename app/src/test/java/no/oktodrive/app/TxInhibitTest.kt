package no.oktodrive.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TxInhibitTest {
    @Test fun normalPttIsBlockedOnlyDuringRecentRemoteActivity() {
        assertTrue(TxInhibit.normalBlocked(1_000L, 1_449L, 0L))
        assertFalse(TxInhibit.normalBlocked(1_000L, 1_450L, 0L))
        assertFalse(TxInhibit.normalBlocked(1_000L, 1_100L, 1_101L))
        assertTrue(TxInhibit.normalBlocked(1_000L, 1_100L, 1_100L))
        assertFalse(TxInhibit.normalBlocked(null, 1_100L, 0L))
    }

    @Test fun activeLocalTransmissionRetainsFloorUntilReleased() {
        assertTrue(TxInhibit.retainsLocalTransmission(talking = true))
        assertFalse(TxInhibit.retainsLocalTransmission(talking = false))
    }
}
