package no.oktodrive.app

/** Numeric summaries only; no PCM retained. */
internal object DiagnosticLevels {
    fun pcm16(pcm: ByteArray): String {
        var peak=0; var sum=0.0; var clipped=0
        for(i in 0 until pcm.size-1 step 2) {
            val x=((pcm[i].toInt() and 255) or (pcm[i+1].toInt() shl 8)).toShort().toInt()
            val a=kotlin.math.abs(x); peak=maxOf(peak,a); sum+=x.toDouble()*x
            if(a>=32767) clipped++
        }
        return "rms:${kotlin.math.sqrt(sum/maxOf(1,pcm.size/2)).toInt()},peak:$peak,clip:$clipped"
    }
}
