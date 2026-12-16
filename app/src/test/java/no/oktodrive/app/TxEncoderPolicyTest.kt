package no.oktodrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TxEncoderPolicyTest {
    @Test fun bitrateIsClampedToPilotRange() {
        assertEquals(16000, TxEncoderPolicy.normalizedBitrate(1000))
        assertEquals(24000, TxEncoderPolicy.normalizedBitrate(24000))
        assertEquals(48000, TxEncoderPolicy.normalizedBitrate(96000))
    }

    @Test fun preinitializeOnlyWhenConnectedAndIdle() {
        assertTrue(TxEncoderPolicy.shouldPreinitialize(running = true, talking = false, breakSending = false))
        assertFalse(TxEncoderPolicy.shouldPreinitialize(running = false, talking = false, breakSending = false))
        assertFalse(TxEncoderPolicy.shouldPreinitialize(running = true, talking = true, breakSending = false))
        assertFalse(TxEncoderPolicy.shouldPreinitialize(running = true, talking = false, breakSending = true))
    }

    @Test fun recreateOnlyOnResetFailureWhenMethodExists() {
        assertTrue(TxEncoderPolicy.shouldRecreateForResetFailure(resetSupported = true, resetApplied = false))
        assertFalse(TxEncoderPolicy.shouldRecreateForResetFailure(resetSupported = true, resetApplied = true))
        assertFalse(TxEncoderPolicy.shouldRecreateForResetFailure(resetSupported = false, resetApplied = false))
    }
}
