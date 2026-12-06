package no.oktodrive.app

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder

/** 20 ms, 48 kHz mono fallback for radios without a platform Opus encoder. */
internal class SoftwareOpusEncoder(private val requestedBitrate: Int = 24000) {
    private val encoder = OpusEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
        bitrate = requestedBitrate.coerceIn(12000, 48000)
        complexity = 3
    }
    private val samples = ShortArray(960)
    private val packet = ByteArray(1275)

    fun encode(pcm: ByteArray): ByteArray {
        require(pcm.size == samples.size * 2)
        for (i in samples.indices) {
            samples[i] = ((pcm[2 * i].toInt() and 255) or (pcm[2 * i + 1].toInt() shl 8)).toShort()
        }
        val size = encoder.encode(samples, 0, samples.size, packet, 0, packet.size)
        check(size > 0) { "Software Opus returned $size" }
        return packet.copyOf(size)
    }
}
