package no.oktodrive.app

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder

/** 20 ms, 48 kHz mono fallback for radios without a platform Opus encoder. */
internal class SoftwareOpusEncoder(
    private val requestedBitrate: Int = 24000,
    private val log: (String) -> Unit = {}
) {
    private fun newEncoder() = OpusEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
        bitrate = requestedBitrate.coerceIn(12000, 48000)
        complexity = 3
    }
    private var encoder = newEncoder()
    private val resetMethod = encoder.javaClass.methods.firstOrNull {
        it.parameterTypes.isEmpty() && it.name.equals("resetState", ignoreCase = true)
    }
    private val samples = ShortArray(960)
    private val packet = ByteArray(1275)

    fun targetBitrate(): Int = requestedBitrate.coerceIn(12000, 48000)
    fun supportsResetState(): Boolean = resetMethod != null
    fun tryResetState(): Boolean = runCatching { resetMethod?.invoke(encoder); resetMethod != null }.getOrDefault(false)

    /** Exercise the real encoder path with synthetic PCM only. Never enqueue a warm-up packet. */
    fun warmUp(): Boolean {
        if (!supportsResetState()) return false
        val pcm = ByteArray(1920)
        for (i in 0 until 960) {
            val sample = if ((i / 48) % 2 == 0) 1200 else -1200
            pcm[i * 2] = sample.toByte()
            pcm[i * 2 + 1] = (sample shr 8).toByte()
        }
        repeat(3) { encode(pcm) }
        return tryResetState()
    }

    fun diagnostics(): String {
        val names = listOf("getBitrate","getComplexity","getUseVBR","getUseConstrainedVBR","getUseInbandFEC","getUseDTX","getPacketLossPercent","getBandwidth","getMaxBandwidth","getApplication","getSignalType","getLookahead")
        val values = names.joinToString(" ") { name ->
            val value = runCatching { encoder.javaClass.methods.firstOrNull { it.name.equals(name,ignoreCase=true) && it.parameterTypes.isEmpty() }?.invoke(encoder) }.getOrNull()
            "$name=${value ?: "unavailable"}"
        }
        return "OPUS_SETTINGS requested=$requestedBitrate sampleRate=48000 channels=1 frameMs=20 resetState=${supportsResetState()} $values"
    }

    @Synchronized fun encode(pcm: ByteArray): ByteArray {
        require(pcm.size == samples.size * 2)
        for (i in samples.indices) {
            samples[i] = ((pcm[2 * i].toInt() and 255) or (pcm[2 * i + 1].toInt() shl 8)).toShort()
        }
        val size = recoverOpusAssertion(
            encode = { encoder.encode(samples, 0, samples.size, packet, 0, packet.size) },
            rebuild = { encoder = newEncoder() },
            report = log
        )
        check(size > 0) { "Software Opus returned $size" }
        return packet.copyOf(size)
    }
}

/** Concentus can throw AssertionError internally (not an Exception). Retry once with a
 * completely new codec, then fail the burst safely instead of terminating Android. */
internal fun <T> recoverOpusAssertion(
    encode: () -> T,
    rebuild: () -> Unit,
    report: (String) -> Unit
): T {
    try {
        return encode()
    } catch (first: AssertionError) {
        report("TX_ENCODER_ASSERTION action=recreate-and-retry")
        try {
            rebuild()
            return encode().also { report("TX_ENCODER_RECOVERED action=continue") }
        } catch (second: AssertionError) {
            report("TX_ENCODER_FATAL action=abort-burst type=AssertionError")
            throw IllegalStateException("Software Opus assertion after fresh encoder", second)
        }
    }
}
