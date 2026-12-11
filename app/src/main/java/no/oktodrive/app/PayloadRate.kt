package no.oktodrive.app

/** Numeric payload counters only. No audio contents are stored or logged.
 * A measurement window covers active packet arrivals, not inter-burst silence.
 * TX handoff is not proof of successful network transmission.
 */
internal class PayloadRate(private val label: String, private val log: (String) -> Unit,
    private val now: () -> Long = android.os.SystemClock::elapsedRealtime) {
    private var start = -1L
    private var last = -1L
    private var bytes = 0L
    private var packets = 0L
    private var minBytes = Int.MAX_VALUE
    private var maxBytes = 0
    @Synchronized fun add(size: Int) {
        val t = now()
        if (last >= 0 && t - last > 500) flush()
        if (start < 0) start = t
        last = t
        bytes += size
        packets++
        minBytes = minOf(minBytes, size)
        maxBytes = maxOf(maxBytes, size)
        if (t - start >= 1000) flush()
    }
    @Synchronized fun flush() {
        if (packets == 0L) return
        val elapsed = last - start
        // Use the interval between first and last packet, with one mean packet interval
        // added for the first packet. Single packets have no measured elapsed rate.
        val rate = if (packets > 1 && elapsed > 0)
            (bytes * 8000.0 * (packets - 1) / (elapsed * packets)).toLong().toString()
            else "unknown"
        log("PAYLOAD_RATE $label bitsPerSec=$rate bytes=$bytes packets=$packets spanMs=$elapsed minPacketBytes=$minBytes maxPacketBytes=$maxBytes")
        start = -1L; last = -1L; bytes = 0; packets = 0; minBytes = Int.MAX_VALUE; maxBytes = 0
    }
}
