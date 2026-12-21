package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test
import io.github.jaredmdobson.concentus.OpusEncoder
import io.github.jaredmdobson.concentus.OpusApplication
import kotlin.math.*

class VoiceMixerTest {
    private fun encoder() = OpusEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply { bitrate = 24000 }
    private fun tone(e: OpusEncoder, frequency: Double, frame: Int, amplitude: Int = 12000): ByteArray {
        val pcm = ShortArray(960) { (sin(2*PI*frequency*(frame*960+it)/48000)*amplitude).toInt().toShort() }
        val out = ByteArray(1275); val size = e.encode(pcm,0,960,out,0,out.size)
        return out.copyOf(size)
    }
    private fun power(data: List<Short>, frequency: Double): Double {
        var re=0.0; var im=0.0
        data.forEachIndexed { i,v -> re+=v*cos(2*PI*frequency*i/48000); im+=v*sin(2*PI*frequency*i/48000) }
        return hypot(re,im)/data.size
    }
    @Test fun individualTrimWorksWithAgcEnabledAndDoesNotAlterOtherTalker() {
        val a = encoder(); val b = encoder()
        val normal = VoiceMixer(); val adjusted = VoiceMixer()
        val baseline = mutableListOf<Short>(); val quieter = mutableListOf<Short>()
        for (i in 0..100) {
            val x = tone(a, 440.0, i, 9000); val y = tone(b, 970.0, i, 9000)
            val now = i * 20L
            for (m in listOf(normal, adjusted)) { m.offer(1,i,1,x,now); m.offer(2,i,1,y,now) }
            val n = normal.render(now, 1f, true)
            val q = adjusted.render(now, 1f, true, userGain = { if (it == 1) 0.25f else 1f })
            if (i > 30) { baseline.addAll(n.toList()); quieter.addAll(q.toList()) }
        }
        assertTrue(power(quieter,440.0) < power(baseline,440.0) * 0.4)
        assertTrue(power(quieter,970.0) > power(baseline,970.0) * 0.8)
    }
    @Test fun simultaneousTalkersRetainBothTonesAndNeverClip() {
        val a=encoder(); val b=encoder(); val mixer=VoiceMixer(); val output=mutableListOf<Short>()
        for (i in 0..60) {
            mixer.offer(1,i,1,tone(a,440.0,i),i*20L)
            mixer.offer(2,i,1,tone(b,970.0,i),i*20L)
            val pcm=mixer.render(i*20L,1f,false)
            assertTrue(pcm.all { abs(it.toInt())<=30000 })
            if(i>10) output.addAll(pcm.toList())
        }
        assertTrue("first talker audible",power(output,440.0)>1000)
        assertTrue("second talker audible",power(output,970.0)>1000)
        assertEquals(2,mixer.activeSpeakers)
    }
    @Test fun reordersPacketsAtStartAndHandlesSequenceWrap() {
        val e=encoder(); val mixer=VoiceMixer(); val logs=mutableListOf<String>(); val reference=VoiceMixer(logs::add)
        val packets=(0..3).map { tone(e,440.0,it) }
        val seq=intArrayOf(65534,65535,0,1)
        reference.offer(1,seq[0],1,packets[0],0)
        mixer.offer(1,seq[1],1,packets[1],0)
        mixer.offer(1,seq[0],1,packets[0],10)
        for(i in 1..3) { reference.offer(1,seq[i],1,packets[i],i*10L); if(i>1) mixer.offer(1,seq[i],1,packets[i],i*10L) }
        assertArrayEquals(reference.render(60,1f,false),mixer.render(60,1f,false))
    }
    @Test fun idleReactivationResetsDecoderInsteadOfReplayingStaleAudio() {
        val logs=mutableListOf<String>(); val m=VoiceMixer(logs::add); val e=encoder()
        m.offer(1,0,1,tone(e,440.0,0),0); m.render(40,1f,false)
        m.offer(1,100,1,tone(encoder(),970.0,0),10000)
        assertTrue(m.render(10000,1f,false).all { it==0.toShort() })
        assertTrue(m.render(10040,1f,false).any { it!=0.toShort() })
        assertEquals(2,logs.count { it.contains("stream start") })
    }
    @Test fun overflowPreservesBeginningOfQueuedSpeech() {
        val e = encoder()
        val m = VoiceMixer()
        val reference = VoiceMixer()
        for (i in 0..12) {
            val bytes = tone(e, 440.0, i)
            m.offer(1, i, 1, bytes, i.toLong())
            if (i < 12) reference.offer(1, i, 1, bytes, i.toLong())
        }
        assertArrayEquals(reference.render(40, 1f, false), m.render(40, 1f, false))
    }
    @Test fun muteAndChannelClearDropQueuedAudio() {
        val m=VoiceMixer();m.offer(1,0,1,tone(encoder(),440.0,0),0)
        assertTrue(m.render(40,1f,false) { true }.all { it==0.toShort() })
        m.offer(2,0,1,tone(encoder(),440.0,0),60);m.clear()
        assertTrue(m.render(100,1f,false).all { it==0.toShort() })
    }
    @Test fun missingPacketsConcealedWithoutUnboundedPlayback() {
        val m=VoiceMixer();m.offer(1,0,1,tone(encoder(),440.0,0),0)
        for(i in 2..20) m.render(i*20L,1f,false)
        assertTrue(m.render(500,1f,false).all { it==0.toShort() })
        assertEquals(0,m.activeSpeakers)
    }
    @Test fun firstFramesAfterTwoMinutesMatchAFreshDecoderWithoutOneSecondWarmup() {
        val existing = VoiceMixer()
        existing.offer(1, 65534, 1, tone(encoder(), 440.0, 0), 0)
        existing.render(40, 1f, false)
        existing.render(2000, 1f, false)
        val fresh = VoiceMixer()
        val e = encoder()
        for (i in 0..8) {
            val time = 120000L + i * 20
            val bytes = tone(e, 970.0, i)
            existing.offer(1, i, 1, bytes, time)
            fresh.offer(1, i, 1, bytes, time)
            assertArrayEquals(fresh.render(time, 1f, false), existing.render(time, 1f, false))
        }
        assertEquals(1, existing.activeSpeakers)
    }

    @Test fun activeOverflowReplacesOldestAndRemainsBounded() {
        val log = mutableListOf<String>()
        val mixer = VoiceMixer(log::add)
        val enc = encoder()
        for (i in 0..2) mixer.offer(1, i, 1, tone(enc, 440.0, i), i * 20L)
        mixer.render(40, 1f, false)
        for (i in 3..25) mixer.offer(1, i, 1, tone(enc, 440.0, i), 60L + i)
        assertTrue(log.any { it.contains("dropped=oldest") })
        mixer.render(1100, 1f, false)
        val report = log.last { it.startsWith("RX_STREAM") }
        assertTrue(report.contains("capacity=12"))
        assertTrue(report.contains("droppedOldest="))
    }
}
