package no.oktodrive.app

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Timing only: contains no audio samples, credentials or user names. */
internal class TxBurstTrace(private val now: () -> Long, private val log: (String) -> Unit,
                            idleBeforeMs: Long) {
    private val started = now()
    private val captureStarted = AtomicLong(-1)
    private val firstPcm = AtomicLong(-1)
    private val firstEncoded = AtomicLong(-1)
    private val firstProvided = AtomicLong(-1)
    private val released = AtomicLong(-1)
    private val encoded = AtomicLong()
    private val provided = AtomicLong()
    private val emptyPolls = AtomicLong()
    private val finished = AtomicBoolean()
    init { log("TX_BURST start idleBeforeMs=$idleBeforeMs") }
    private fun first(field: AtomicLong, event: String) {
        val delay = now() - started
        if (field.compareAndSet(-1, delay)) log("TX_BURST $event delayMs=$delay")
    }
    fun captureStarted() = first(captureStarted, "captureStarted")
    fun pcm() = first(firstPcm, "firstPcm")
    fun encoded() { encoded.incrementAndGet(); first(firstEncoded, "firstEncoded") }
    fun provided() { provided.incrementAndGet(); first(firstProvided, "firstProvided") }
    fun emptyPoll() { emptyPolls.incrementAndGet() }
    fun released() { released.compareAndSet(-1, now() - started) }
    fun finish() {
        if (finished.compareAndSet(false, true)) log("TX_BURST summary durationMs=${released.get()} " +
            "captureStartedMs=${captureStarted.get()} firstPcmMs=${firstPcm.get()} " +
            "firstEncodedMs=${firstEncoded.get()} firstProvidedMs=${firstProvided.get()} " +
            "encoded=${encoded.get()} provided=${provided.get()} emptyPolls=${emptyPolls.get()}")
    }
}
