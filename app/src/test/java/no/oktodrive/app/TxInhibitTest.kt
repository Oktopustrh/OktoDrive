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

    @Test fun remoteSpeechPreemptsOrdinaryPttButNotBreak() {
        assertTrue(TxInhibit.preemptsLocalTransmission(talking = true, breakSending = false))
        assertFalse(TxInhibit.preemptsLocalTransmission(talking = true, breakSending = true))
        assertFalse(TxInhibit.preemptsLocalTransmission(talking = false, breakSending = false))
    }
}
