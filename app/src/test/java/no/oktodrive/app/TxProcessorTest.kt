package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class TxProcessorTest {
    private fun pcm(samples: ShortArray) = ByteArray(samples.size * 2).also { bytes ->
        samples.forEachIndexed { i, s -> bytes[i * 2] = s.toByte(); bytes[i * 2 + 1] = (s.toInt() shr 8).toByte() }
    }
    private fun samples(bytes: ByteArray) = ShortArray(bytes.size / 2) { i ->
        ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
    }
    @Test fun neutralSettingsPreserveEveryPcmValue() {
        val bytes = pcm(ShortArray(65536) { (it - 32768).toShort() })
        val original = bytes.copyOf()
        assertEquals(0, TxProcessor(0, 0).process(bytes))
        assertArrayEquals(original, bytes)
    }
    @Test fun positiveAndNegativeGainChangeAmplitude() {
        for (db in listOf(-12, -6, 6, 12)) {
            val bytes = pcm(shortArrayOf(1000, -1000))
            assertEquals(0, TxProcessor(db, 0).process(bytes))
            val expected = (1000 * 10.0.pow(db / 20.0)).toInt()
            assertEquals(expected, samples(bytes)[0].toInt())
            assertEquals(-expected, samples(bytes)[1].toInt())
        }
    }
    @Test fun gainClipsWithoutWrappingPolarity() {
        val bytes = pcm(shortArrayOf(30000, -30000))
        assertEquals(2, TxProcessor(12, 0).process(bytes))
        assertArrayEquals(shortArrayOf(32767, -32768), samples(bytes))
    }
    @Test fun warmEqReducesTrebleAndPreservesLowVoiceFrequencies() {
        fun response(db: Int, hz: Double): Double {
            val bytes = pcm(ShortArray(48000) { (8000 * sin(2 * PI * hz * it / 48000)).toInt().toShort() })
            TxProcessor(0, db).process(bytes)
            return sqrt(samples(bytes).drop(9600).map { it.toDouble().pow(2) }.average())
        }
        for (db in listOf(-3, -6)) {
            val low = response(db, 250.0) / response(0, 250.0)
            val high = response(db, 8000.0) / response(0, 8000.0)
            assertEquals(1.0, low, 0.02)
            assertEquals(10.0.pow(db / 20.0), high, 0.03)
        }
    }
    @Test fun eqStateIsContinuousAcrossAudioFrames() {
        val bytes = pcm(ShortArray(1920) { (8000 * sin(2 * PI * 1100 * it / 48000)).toInt().toShort() })
        val whole = bytes.copyOf()
        TxProcessor(3, -6).process(whole)
        val first = bytes.copyOfRange(0, 1920)
        val second = bytes.copyOfRange(1920, bytes.size)
        val streaming = TxProcessor(3, -6)
        streaming.process(first); streaming.process(second)
        assertArrayEquals(whole, first + second)
    }
    @Test fun freshEqAndGainKeepDigitalZeroSilent() {
        for (db in listOf(0, -3, -6)) {
            val bytes = ByteArray(1920)
            assertEquals(0, TxProcessor(12, db).process(bytes))
            assertArrayEquals(ByteArray(1920), bytes)
        }
    }
    @Test fun lightCompressionPreservesQuietAudioAndReducesLoudSustainedAudio() {
        val processor = TxProcessor(0, 0, compressStrongSignals = true)
        val quiet = pcm(ShortArray(960) { 1000 })
        val original = quiet.copyOf()
        processor.process(quiet)
        assertArrayEquals(original, quiet)
        val loud = pcm(ShortArray(960) { 28000 })
        processor.process(loud)
        assertTrue(samples(loud).last() in 14000..27999)
        val zero = pcm(ShortArray(960))
        processor.process(zero)
        assertArrayEquals(pcm(ShortArray(960)), zero)
    }
}
