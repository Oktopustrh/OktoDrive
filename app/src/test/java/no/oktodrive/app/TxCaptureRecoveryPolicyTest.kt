package no.oktodrive.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TxCaptureRecoveryPolicyTest {
    @Test fun stuckReadOrStartRequestsAsyncStopAndBlocksParallelPtt() {
        assertTrue(TxCaptureRecoveryPolicy.shouldRequestAsyncStop(recordingActive = true, captureThreadAlive = true))
        assertFalse(
            TxCaptureRecoveryPolicy.canStartPtt(
                running = true,
                talking = false,
                locallySilent = false,
                connected = true,
                recordingActive = true,
                captureStopInProgress = false
            )
        )
    }

    @Test fun releaseThenRepressAllowedAfterCaptureCleanupCompletes() {
        assertFalse(
            TxCaptureRecoveryPolicy.canStartPtt(
                running = true,
                talking = false,
                locallySilent = false,
                connected = true,
                recordingActive = false,
                captureStopInProgress = true
            )
        )
        assertTrue(
            TxCaptureRecoveryPolicy.canStartPtt(
                running = true,
                talking = false,
                locallySilent = false,
                connected = true,
                recordingActive = false,
                captureStopInProgress = false
            )
        )
    }

    @Test fun disconnectOrNotConnectedNeverStartsPttOrBreak() {
        assertFalse(
            TxCaptureRecoveryPolicy.canStartPtt(
                running = true,
                talking = false,
                locallySilent = false,
                connected = false,
                recordingActive = false,
                captureStopInProgress = false
            )
        )
        assertFalse(
            TxCaptureRecoveryPolicy.canStartBreak(
                running = true,
                talking = false,
                locallySilent = false,
                connected = false,
                cooldownPassed = true,
                recordingActive = false,
                captureStopInProgress = false
            )
        )
    }
}
