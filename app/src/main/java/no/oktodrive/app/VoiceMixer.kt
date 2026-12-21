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
        var rmsSquares = 0.0; var levelSamples = 0L; var levelPeak = 0; var levelClips = 0L
        var levelAt = now; var levelReported = false; var agcGain = 1f
        var lost = 0L
        var late = 0L
        var received = 0L
        var overflow = 0L
        var lastOverflowLog = -1000L
        var droppedOldest = 0L
        var duplicates = 0L
        var highQueue = 0; var decoded = 0L; var maxDecodeUs = 0L; var decodeErrors = 0L; var lastReport = now; var minSamples = Int.MAX_VALUE; var maxSamples = 0; var sequenceResets = 0L
    }
    private val streams = LinkedHashMap<Int, Stream>()
    var activeSpeakers = 0; private set
    private var renderCount = 0L
    private fun report(id: Int, s: Stream, now: Long, reason: String) {
        log("RX_STREAM sender=$id reason=$reason received=${s.received} plc=${s.lost} late=${s.late} overflow=${s.overflow} droppedOldest=${s.droppedOldest} duplicate=${s.duplicates} queue=${s.packets.size} highQueue=${s.highQueue} capacity=12 decoded=${s.decoded} decodeErrors=${s.decodeErrors} maxDecodeUs=${s.maxDecodeUs} minSamples=${if(s.decoded==0L) -1 else s.minSamples} maxSamples=${s.maxSamples} sequenceResets=${s.sequenceResets} jitterMs=${s.jitter.toInt()} expected=${s.expected} ageMs=${now-s.firstArrival}")
        s.lastReport=now
    }
    fun clear() { streams.clear(); activeSpeakers = 0 }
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
                s.sequenceResets++
                s.packets.clear(); s.decoder = OpusDecoder(48000, channels)
                s.expected = seq; s.startAt = now + 40; s.samples = 0; s.cursor = 0; s.missing = 0
            }
        }
        if (s.packets.size >= 12 && !s.packets.containsKey(seq)) {
            s.overflow++
            // Preserve prefill and the first decoded frame. Once playback is underway,
            // prefer recent audio over an ever-staler full queue.
            val cursor = s.expected
            val oldest = cursor?.let { start -> s.packets.keys.minByOrNull { (it - start) and 65535 } }
            val replace = s.firstDecoded && cursor != null && oldest != null &&
                ((seq - cursor) and 65535) > ((oldest - cursor) and 65535)
            if (replace && oldest != null) {
                s.packets.remove(oldest)
                if (s.expected == oldest) s.expected = (oldest + 1) and 65535
                s.droppedOldest++
            }
            if (now - s.lastOverflowLog >= 1000L) {
                s.lastOverflowLog = now
                log("RX queue overflow sender=$id; dropped=${if (replace) "oldest" else "newest"} total=${s.overflow}")
            }
            if (!replace) return
        }
        if (s.packets.putIfAbsent(seq, bytes) != null) s.duplicates++
        s.highQueue=maxOf(s.highQueue,s.packets.size)
        if (s.received % 250L == 0L) log("RX stats sender=$id packets=${s.received} lost=${s.lost} late=${s.late} jitterMs=${s.jitter.toInt()} queue=${s.packets.size} overflow=${s.overflow} duplicates=${s.duplicates}")
    }
    /** Always returns 20ms mono. Stereo clients are downmixed before summation. */
    fun render(now: Long, gain: Float, agc: Boolean, userGain: (Int) -> Float = { 1f }, muted: (Int) -> Boolean = { false }): ShortArray {
        val mix = IntArray(960)
        var active = 0
        val decoded = IntArray(960)
        val iterator = streams.entries.iterator()
        while (iterator.hasNext()) {
            val (id, s) = iterator.next()
            if (now - s.lastAt > 1500) { report(id,s,now,"idle"); iterator.remove(); continue }
            if (now-s.lastReport >= 1000) report(id,s,now,"periodic")
            if (muted(id)) { iterator.remove(); continue }
            if (now < s.startAt) continue
            decoded.fill(0)
            var produced = 0
            var frameSquares = 0.0
            for (i in mix.indices) {
                if (s.cursor >= s.samples) {
                    val seq = s.expected ?: break
                    val packet = s.packets.remove(seq)
                    if (packet == null && (s.missing >= 3 || now - s.lastAt > 100)) {
                        // Recover from a missing sequence instead of waiting forever for it.
                        val next = s.packets.keys.minByOrNull { (it - seq) and 65535 }
                        if (next == null) break
                        s.expected = next
                        s.missing = 0
                        s.sequenceResets++
                        s.decoder = OpusDecoder(48000, s.channels)
                        log("RX sequence recovery sender=$id from=$seq to=$next")
                        continue
                    }
                    s.expected = (seq + 1) and 65535
                    try {
                        val decodeStart = System.nanoTime()
                        s.samples = s.decoder.decode(packet, 0, packet?.size ?: 0, s.pcm, 0, if (packet == null) 960 else 5760, false)
                        s.maxDecodeUs=maxOf(s.maxDecodeUs,(System.nanoTime()-decodeStart)/1000)
                        s.decoded++; s.minSamples=minOf(s.minSamples,s.samples); s.maxSamples=maxOf(s.maxSamples,s.samples)
                        s.cursor = 0
                        if (packet != null && !s.firstDecoded) {
                            s.firstDecoded = true
                            log("RX_FIRST_DECODED sender=$id fromArrivalMs=${now - s.firstArrival} samples=${s.samples}")
                        }
                        if (packet == null) { s.lost++; s.missing++ } else s.missing = 0
                    } catch (e: Exception) {
                        s.decodeErrors++
                        log("RX decode error sender=$id type=${e.javaClass.simpleName}")
                        s.samples = 0; s.cursor = 0; break
                    }
                }
                if (s.cursor < s.samples) {
                    val offset = s.cursor++ * s.channels
                    val sample = if (s.channels == 1) s.pcm[offset].toInt() else (s.pcm[offset].toInt() + s.pcm[offset+1].toInt()) / 2
                    decoded[i] = sample
                    frameSquares += sample.toDouble() * sample
                    val magnitude = abs(sample)
                    s.levelPeak = maxOf(s.levelPeak, magnitude)
                    if (magnitude >= 32767) s.levelClips++
                    produced++
                }
            }
            if (produced > 0) {
                active++
                val rms = kotlin.math.sqrt(frameSquares / produced)
                // AGC is independent per speaker and never sees manual volume trim.
                if (agc && rms > 350) {
                    val target = (4200.0 / rms).toFloat().coerceIn(0.125f, 3f)
                    s.agcGain += (target - s.agcGain) * if (target < s.agcGain) 0.25f else 0.025f
                } else if (!agc) s.agcGain = 1f
                val trim = userGain(id).coerceIn(0.1f, 2f)
                val scale = (if (agc) s.agcGain else 1f) * trim
                for (i in mix.indices) mix[i] += (decoded[i] * scale).toInt()
                s.rmsSquares += frameSquares; s.levelSamples += produced
                if (now - s.levelAt >= 1000 || !s.levelReported) {
                    log("RX_LEVEL sender=$id rms=${kotlin.math.sqrt(s.rmsSquares / s.levelSamples).toInt()} peak=${s.levelPeak} clipped=${s.levelClips} samples=${s.levelSamples} agc=$agc agcGain=${s.agcGain} trim=$trim")
                    s.levelReported = true; s.levelAt = now; s.rmsSquares = 0.0; s.levelSamples = 0; s.levelPeak = 0; s.levelClips = 0
                }
            }
        }
        if (activeSpeakers != active) { activeSpeakers = active; log("RX simultaneousSpeakers=$active") }
        val peak = mix.maxOf { abs(it) }.coerceAtLeast(1)
        val rms = kotlin.math.sqrt(mix.sumOf { it.toDouble() * it } / 960)
        // Peak limiter is applied to the sum after individual volume adjustments.
        val scale = minOf(gain.coerceIn(0f, 2f), 30000f / peak)
        if (++renderCount % 250 == 0L && active > 0) log("RX_MIX rms=${rms.toInt()} peak=$peak scale=$scale agc=$agc gain=$gain active=$active")
        return ShortArray(960) { (mix[it] * scale).toInt().coerceIn(-30000, 30000).toShort() }
    }
}
