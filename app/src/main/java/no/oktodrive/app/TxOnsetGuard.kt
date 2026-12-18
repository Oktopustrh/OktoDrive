package no.oktodrive.app

/** Protect the first 100 ms against an almost silent newly initialized Speex filter.
 * No added buffering delay: dry samples are retained for this frame only. */
internal class TxOnsetGuard {
    private val dry = ByteArray(1920)
    private var frames = 0
    fun remember(pcm: ByteArray) { if (frames < 5) pcm.copyInto(dry) }
    fun protect(pcm: ByteArray): Boolean {
        if (frames >= 5) return false
        frames++
        var dryEnergy = 0L
        var wetEnergy = 0L
        for (i in pcm.indices step 2) {
            val a = sample(dry, i).toLong()
            val b = sample(pcm, i).toLong()
            dryEnergy += a * a
            wetEnergy += b * b
        }
        // Restore only when meaningful input was almost extinguished by the filter.
        // The dry floor fades over five frames; normal processing is untouched.
        if (dryEnergy < 960L * 64 * 64 || wetEnergy * 16 >= dryEnergy) return false
        val dryWeight = 6 - frames
        for (i in pcm.indices step 2) {
            val value = (sample(dry, i) * dryWeight + sample(pcm, i) * (5 - dryWeight)) / 5
            pcm[i] = value.toByte()
            pcm[i + 1] = (value shr 8).toByte()
        }
        return true
    }
    private fun sample(bytes: ByteArray, i: Int): Int =
        ((bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)).toShort().toInt()
}
