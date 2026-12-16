package no.oktodrive.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class TxInhibitTest {
    @Test fun firstRemoteSpeakerBlocksNormalPttUntilRemoteWindowExpires() {
        val gate = TxInhibit.Gate()
        gate.noteRemoteVoice(1_000L)
        assertEquals(TxInhibit.Decision.BLOCKED_REMOTE_BUSY, gate.requestNormalPtt(1_200L, inhibitEnabled = true))
        assertEquals(TxInhibit.Decision.GRANTED, gate.requestNormalPtt(1_451L, inhibitEnabled = true))
    }

    @Test fun activeLocalTransmissionRetainsFloorUntilReleased() {
        val gate = TxInhibit.Gate()
        gate.requestNormalPtt(1_000L, inhibitEnabled = true)
        gate.noteRemoteVoice(1_050L)
        assertEquals(TxInhibit.Decision.GRANTED, gate.requestNormalPtt(1_100L, inhibitEnabled = true))
        gate.releaseLocal(1_120L)
        assertEquals(TxInhibit.Decision.BLOCKED_REMOTE_BUSY, gate.requestNormalPtt(1_140L, inhibitEnabled = true))
        assertTrue(TxInhibit.retainsLocalTransmission(talking = true))
        assertFalse(TxInhibit.retainsLocalTransmission(talking = false))
    }

    @Test fun breakOverrideAndDisableBypassOnlyInhibitCheck() {
        val gate = TxInhibit.Gate()
        gate.noteRemoteVoice(1_000L)
        assertEquals(TxInhibit.Decision.BLOCKED_REMOTE_BUSY, gate.requestNormalPtt(1_100L, inhibitEnabled = true))
        assertEquals(TxInhibit.Decision.GRANTED, gate.requestNormalPtt(1_100L, inhibitEnabled = false))
        gate.releaseLocal(1_200L)
        gate.startBreak()
        gate.finishBreak(1_210L, success = true)
        gate.noteRemoteVoice(1_300L)
        assertEquals(TxInhibit.Decision.GRANTED, gate.requestNormalPtt(1_320L, inhibitEnabled = true))
    }
}
