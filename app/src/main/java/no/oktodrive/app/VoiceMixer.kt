package no.oktodrive.app

import io.github.jaredmdobson.concentus.OpusDecoder
import kotlin.math.abs

/** Single audio-thread owner. Independent sequence windows, jitter queues and Opus state. */
internal class VoiceMixer(private val log: (String) -> Unit = {}) {
    private class Stream(val channels: Int, now: Long) {
        var decoder = OpusDecoder(48000, channels)
        val packets = HashMap<Int, ByteArray>()
        var expected: Int? = null
        val firstArrival = now
        var firstDecoded = false
        var startAt = now + 40
        var lastAt = now
        var previousArrival = now
        var jitter = 0.0
        var pcm = ShortArray(5760 * channels)
        var samples = 0
        var cursor = 0
        var missing = 0
        var lost = 0L
        var late = 0L
        var received = 0L
        var overflow = 0L
        var duplicates = 0L
    }
    private val streams = LinkedHashMap<Int, Stream>()
    var activeSpeakers = 0; private set
    private var limiter = 1f
    fun clear() { streams.clear(); activeSpeakers = 0; limiter = 1f }
    fun remove(id: Int) { streams.remove(id) }
    fun offer(id: Int, sequence: Int, channels: Int, bytes: ByteArray, now: Long) {
        var s = streams[id]
        if (s == null || s.channels != channels || now - s.lastAt > 500) {
            if (s == null && streams.size >= 32) streams.remove(streams.entries.minBy { it.value.lastAt }.key)
            s = Stream(channels, now); streams[id] = s
            log("RX stream start sender=$id channels=$channels jitterTargetMs=40 idleReset=true")
        }
        s.jitter += (abs(now - s.previousArrival - 20).toDouble() - s.jitter) / 16
        s.previousArrival = now; s.lastAt = now; s.received++
        val seq = sequence and 65535
        val expected = s.expected
        if (expected == null) s.expected = seq
        else {
            val distance = (seq - expected) and 65535
            if (distance > 32768) {
                // Permit reordering during initial prefill, including 16-bit wrap.
                if (now < s.startAt && ((expected - seq) and 65535) <= 3) s.expected = seq
                else { s.late++; return }
            } else if (distance > 50) {
                s.packets.clear(); s.decoder = OpusDecoder(48000, channels)
                s.expected = seq; s.startAt = now + 40; s.samples = 0; s.cursor = 0
            }
        }
        if (s.packets.size >= 12 && !s.packets.containsKey(seq)) {
            // Preserve queued speech rather than discarding the entire burst.
            // Drop only the newest arrival when the bounded jitter buffer is full.
            s.overflow++
            log("RX queue overflow sender=$id; newest packet dropped")
            return
        }
        if (s.packets.putIfAbsent(seq, bytes) != null) s.duplicates++
        if (s.received % 250L == 0L) log("RX stats sender=$id packets=${s.received} lost=${s.lost} late=${s.late} jitterMs=${s.jitter.toInt()} queue=${s.packets.size} overflow=${s.overflow} duplicates=${s.duplicates}")
    }
    /** Always returns 20ms mono. Stereo clients are downmixed before summation. */
    fun render(now: Long, gain: Float, agc: Boolean, muted: (Int) -> Boolean = { false }): ShortArray {
        val mix = IntArray(960)
        var active = 0
        val iterator = streams.entries.iterator()
        while (iterator.hasNext()) {
            val (id, s) = iterator.next()
            if (now - s.lastAt > 1500) { iterator.remove(); continue }
            if (muted(id)) { iterator.remove(); continue }
            if (now < s.startAt) continue
            var produced = 0
            for (i in mix.indices) {
                if (s.cursor >= s.samples) {
                    val seq = s.expected ?: break
                    val packet = s.packets.remove(seq)
                    if (packet == null && (s.missing >= 3 || now - s.lastAt > 100)) break
                    s.expected = (seq + 1) and 65535
                    try {
                        s.samples = s.decoder.decode(packet, 0, packet?.size ?: 0, s.pcm, 0, if (packet == null) 960 else 5760, false)
                        s.cursor = 0
                        if (packet != null && !s.firstDecoded) {
                            s.firstDecoded = true
                            log("RX_FIRST_DECODED sender=$id fromArrivalMs=${now - s.firstArrival} samples=${s.samples}")
                        }
                        if (packet == null) { s.lost++; s.missing++ } else s.missing = 0
                    } catch (e: Exception) {
                        log("RX decode error sender=$id type=${e.javaClass.simpleName}")
                        s.samples = 0; s.cursor = 0; break
                    }
                }
                if (s.cursor < s.samples) {
                    val offset = s.cursor++ * s.channels
                    mix[i] += if (s.channels == 1) s.pcm[offset].toInt() else (s.pcm[offset].toInt() + s.pcm[offset+1].toInt()) / 2
                    produced++
                }
            }
            if (produced > 0) active++
        }
        if (activeSpeakers != active) { activeSpeakers = active; log("RX simultaneousSpeakers=$active") }
        val peak = mix.maxOf { abs(it) }.coerceAtLeast(1)
        val rms = kotlin.math.sqrt(mix.sumOf { it.toDouble() * it } / 960)
        val target = if (agc && rms > 350) (4200.0 / rms).toFloat().coerceIn(0.5f, 3f) else 1f
        limiter += (target - limiter) * if (target < limiter) 0.25f else 0.025f
        // Peak limiter is applied to the sum, so simultaneous speakers cannot wrap PCM.
        val scale = minOf(gain.coerceIn(0f, 2f) * if (agc) limiter else 1f, 30000f / peak)
        return ShortArray(960) { (mix[it] * scale).toInt().coerceIn(-30000, 30000).toShort() }
    }
}
