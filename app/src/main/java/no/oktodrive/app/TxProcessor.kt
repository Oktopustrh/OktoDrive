package no.oktodrive.app

import kotlin.math.*

/** TX only, 48 kHz mono PCM16. One instance per PTT keeps EQ state across frames. */
internal class TxProcessor(gainDb: Int, eqDb: Int, private val compressStrongSignals: Boolean = false) {
    private val gain = 10.0.pow(gainDb.coerceIn(-21, 12) / 20.0)
    private val shelfDb = eqDb.coerceIn(-24, 0)
    private val bypass = gainDb == 0 && shelfDb == 0 && !compressStrongSignals
    private var envelope = 0.0
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var z1 = 0.0
    private var z2 = 0.0

    init {
        // RBJ high shelf at 2 kHz, slope S=1. Lower treble without boosting bass.
        val a = 10.0.pow(shelfDb / 40.0)
        val omega = 2.0 * PI * 2000.0 / 48000.0
        val c = cos(omega)
        val alpha = sin(omega) / 2.0 * sqrt(2.0)
        val beta = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1) - (a - 1) * c + beta
        b0 = a * ((a + 1) + (a - 1) * c + beta) / a0
        b1 = -2 * a * ((a - 1) + (a + 1) * c) / a0
        b2 = a * ((a + 1) + (a - 1) * c - beta) / a0
        a1 = 2 * ((a - 1) - (a + 1) * c) / a0
        a2 = ((a + 1) - (a - 1) * c - beta) / a0
    }

    /** Returns number of samples clipped; saturates instead of wrapping PCM. */
    fun process(pcm: ByteArray): Int {
        require(pcm.size % 2 == 0)
        if (bypass) return 0
        var clipped = 0
        for (i in pcm.indices step 2) {
            val raw = ((pcm[i].toInt() and 255) or (pcm[i + 1].toInt() shl 8)).toShort().toDouble()
            val filtered = if (shelfDb == 0) raw else {
                val y = b0 * raw + z1
                z1 = b1 * raw - a1 * y + z2
                z2 = b2 * raw - a2 * y
                y
            }
            // Downward compression only: no raising of idle noise, no added lookahead.
            val compressed = if (compressStrongSignals) {
                val amplitude = abs(filtered)
                envelope += (amplitude - envelope) * if (amplitude > envelope) 0.025 else 0.00035
                val reduction = if (envelope > 14000.0) (14000.0 + (envelope - 14000.0) * 0.5) / envelope else 1.0
                filtered * reduction
            } else filtered
            val scaled = compressed * gain
            if (scaled > 32767 || scaled < -32768) clipped++
            val sample = scaled.coerceIn(-32768.0, 32767.0).toInt()
            pcm[i] = sample.toByte()
            pcm[i + 1] = (sample shr 8).toByte()
        }
        return clipped
    }
}
