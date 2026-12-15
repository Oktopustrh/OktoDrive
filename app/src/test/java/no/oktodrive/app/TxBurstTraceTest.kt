package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test

class TxBurstTraceTest {
    @Test fun separatesCaptureEncodingAndTransportAndSummarizesOnce() {
        var clock = 1000L
        val logs = mutableListOf<String>()
        val trace = TxBurstTrace({ clock }, logs::add, 120000)
        clock = 1010; trace.captureStarted()
        trace.emptyPoll()
        clock = 1020; trace.pcm()
        clock = 1030; trace.encoded()
        clock = 1060; trace.provided()
        clock = 1080; trace.pcm(); trace.encoded(); trace.provided()
        clock = 1100; trace.released()
        clock = 1300; trace.finish(); trace.finish()
        assertTrue(logs.any { it.contains("idleBeforeMs=120000") })
        assertEquals(1, logs.count { it.contains("firstPcm delayMs=20") })
        val summary = logs.single { it.contains("summary") }
        assertTrue(summary.contains("durationMs=100"))
        assertTrue(summary.contains("captureStartedMs=10 firstPcmMs=20 firstEncodedMs=30 firstProvidedMs=60"))
        assertTrue(summary.contains("encoded=2 provided=2 emptyPolls=1"))
    }
    @Test fun noAudioIsReportedAsMissingInsteadOfZeroLatency() {
        val logs = mutableListOf<String>()
        val trace = TxBurstTrace({ 0L }, logs::add, -1)
        trace.released(); trace.finish()
        assertTrue(logs.last().contains("captureStartedMs=-1 firstPcmMs=-1 firstEncodedMs=-1 firstProvidedMs=-1"))
    }
}
