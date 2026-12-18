package no.oktodrive.app

import io.github.jaredmdobson.concentus.OpusDecoder
import org.junit.Assert.*
import org.junit.Test

class SoftwareOpusEncoderTest {
    @Test fun warmupLeavesEncoderReadyForIndependentSpeech() {
        val encoder = SoftwareOpusEncoder()
        assertTrue(encoder.warmUp())
        val pcm = ByteArray(1920)
        repeat(960) { i ->
            val v = if ((i / 48) % 2 == 0) 4000 else -4000
            pcm[i * 2] = v.toByte()
            pcm[i * 2 + 1] = (v shr 8).toByte()
        }
        val decoder = OpusDecoder(48000, 1)
        val packet = encoder.encode(pcm)
        assertEquals(960, decoder.decode(packet, 0, packet.size, ShortArray(960), 0, 960, false))
    }
}
