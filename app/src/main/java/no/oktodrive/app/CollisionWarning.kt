package no.oktodrive.app

import kotlin.math.PI
import kotlin.math.sin

/** Playback-only warning, two 60 ms tones separated by 60 ms. No TX PCM injection. */
internal class CollisionWarning {
    private var generation = Int.MIN_VALUE
    private var wasOverlapping = false
    private var position = -1
    private val tone = ShortArray(960) { i ->
        (sin(2.0 * PI * 1050.0 * i / 48000.0) * 2400.0).toInt().toShort()
    }
    private val silence = ShortArray(960)
    fun frame(transmitting: Boolean, token: Int, overlap: Boolean): ShortArray? {
        if (!transmitting || token != generation) {
            generation = token
            wasOverlapping = false
            position = -1
        }
        if (!transmitting) return null
        if (overlap && !wasOverlapping && position < 0) position = 0
        wasOverlapping = overlap
        if (position < 0) return null
        val result = if (position in 0..2 || position in 6..8) tone else silence
        if (++position >= 9) position = -1
        return result
    }
}
