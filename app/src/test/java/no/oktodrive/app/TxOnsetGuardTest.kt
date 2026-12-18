package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test

class TxOnsetGuardTest {
    private fun pcm(value: Int): ByteArray = ByteArray(1920) { i -> if (i % 2 == 0) value.toByte() else (value shr 8).toByte() }
    @Test fun restoresAnExtinguishedOnsetButOnlyForFiveFrames() {
        val guard = TxOnsetGuard()
        val dry = pcm(1000)
        val first = pcm(0)
        guard.remember(dry)
        assertTrue(guard.protect(first))
        assertArrayEquals(dry, first)
        repeat(4) { guard.remember(dry); assertTrue(guard.protect(pcm(0))) }
        val later = pcm(0)
        guard.remember(dry)
        assertFalse(guard.protect(later))
        assertArrayEquals(pcm(0), later)
    }
    @Test fun leavesSilenceAndHealthyFilterOutputAlone() {
        val guard = TxOnsetGuard()
        val wet = pcm(800)
        guard.remember(pcm(1000))
        assertFalse(guard.protect(wet))
        assertArrayEquals(pcm(800), wet)
        val quiet = pcm(0)
        guard.remember(pcm(1))
        assertFalse(guard.protect(quiet))
        assertArrayEquals(pcm(0), quiet)
    }
}
