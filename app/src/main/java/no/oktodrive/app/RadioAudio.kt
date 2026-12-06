package no.oktodrive.app

import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import com.github.manevolent.ts3j.audio.Microphone
import com.github.manevolent.ts3j.enums.CodecType
import com.github.manevolent.ts3j.protocol.socket.client.LocalTeamspeakClientSocket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/** Foreground-only experimental voice path, 48 kHz mono PCM. */
internal class RadioAudio(private val log: (String) -> Unit) : Microphone {
    private data class Frame(val sender: Int, val data: ByteArray, val codec: CodecType)
    private val incoming = ArrayBlockingQueue<Frame>(64)
    private val outgoing = ArrayBlockingQueue<ByteArray>(8)
    private val rx = AtomicLong()
    @Volatile private var speaker: Pair<Int, Long>? = null
    @Volatile var gain = 1f
    @Volatile var autoMute = false
    @Volatile var inWaitingRoom = false
    private val locallyMuted = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private val autoSuppressed = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private val speechStarts = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val speechLast = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    fun isMuted(id: Int) = id in locallyMuted || id in autoSuppressed
    fun setMuted(id: Int, value: Boolean) {
        if (value) locallyMuted.add(id) else { locallyMuted.remove(id); autoSuppressed.remove(id); speechStarts.remove(id); speechLast.remove(id) }
        if (value) incoming.removeIf { it.sender == id }
        log("LOCAL_MUTE sender=$id enabled=$value")
    }
    fun removeUser(id: Int) { locallyMuted.remove(id); autoSuppressed.remove(id); speechStarts.remove(id); speechLast.remove(id) }
    fun clearAutoMute() { autoSuppressed.clear(); speechStarts.clear(); speechLast.clear() }
    private fun acceptSpeech(id: Int): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val previous = speechLast.put(id, now)
        if (previous == null || now - previous > 2000L) speechStarts[id] = now
        if (autoMute && inWaitingRoom && now - (speechStarts[id] ?: now) >= 180000L && autoSuppressed.add(id)) {
            log("AUTO_MUTE sender=$id continuous_ms=180000")
        }
        return !isMuted(id)
    }
    @Volatile var rxAgc = true
    @Volatile var txAgc = true
    private var rxLevelGain = 1f
    private var rxLevelFrames = 0
    fun voiceStatus(): Pair<Int, Long>? = speaker
    fun clearSpeaker() { speaker = null; incoming.clear(); clearAutoMute() }
    fun isTransmitting() = talking
    private var pcmScratch = ByteArray(8192)
    private fun writePcm(track: AudioTrack, buf: java.nio.ByteBuffer, offset: Int, size: Int) {
        val source = buf.duplicate()
        source.position(offset); source.limit(offset + size)
        val manual = gain
        val written = if (manual == 1f && !rxAgc) {
            track.write(source, size, AudioTrack.WRITE_NON_BLOCKING)
        } else {
            if (pcmScratch.size < size) pcmScratch = ByteArray(size)
            source.get(pcmScratch, 0, size)
            val pcm = java.nio.ByteBuffer.wrap(pcmScratch).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            var peak = 1
            var squares = 0.0
            for (i in 0 until size - 1 step 2) {
                val sample = pcm.getShort(i).toInt()
                peak = maxOf(peak, kotlin.math.abs(sample))
                squares += sample.toDouble() * sample
            }
            val rms = kotlin.math.sqrt(squares / maxOf(1, size / 2))
            val target = if (rxAgc && rms > 350) (4200.0 / rms).toFloat().coerceIn(0.5f, 3f) else 1f
            rxLevelGain += (target - rxLevelGain) * if (target < rxLevelGain) 0.25f else 0.025f
            val g = minOf(manual * (if (rxAgc) rxLevelGain else 1f), 30000f / peak)
            if (++rxLevelFrames % 250 == 0) log("RX level rms=${rms.toInt()} peak=$peak gain=$g agc=$rxAgc")
            for (i in 0 until size - 1 step 2) {
                pcm.putShort(i, (pcm.getShort(i) * g).toInt().coerceIn(-30000,30000).toShort())
            }
            track.write(pcmScratch, 0, size, AudioTrack.WRITE_NON_BLOCKING)
        }
        check(written >= 0) { "AudioTrack write=$written" }
    }
    private val tx = AtomicLong()
    @Volatile private var running = false
    @Volatile private var talking = false
    @Volatile private var generation = 0
    @Volatile private var recording: AudioRecord? = null
    private var playbackThread: Thread? = null
    private var captureThread: Thread? = null
    private var client: LocalTeamspeakClientSocket? = null
    override fun getCodec() = CodecType.OPUS_VOICE
    override fun isReady() = running && talking && outgoing.isNotEmpty()
    @Synchronized override fun provide(): ByteArray {
        if (!running || !talking) return ByteArray(0)
        val data = outgoing.poll() ?: return ByteArray(0)
        val n = tx.incrementAndGet()
        if (n == 1L || n % 50 == 0L) log("TX Opus frames handed to TS3J=$n")
        return data
    }
    fun attach(socket: LocalTeamspeakClientSocket) {
        client = socket
        running = true
        socket.setVoiceHandler { packet ->
            if (running && packet.codecData.isNotEmpty()) {
                speaker = packet.clientId to android.os.SystemClock.elapsedRealtime()
                val n = rx.incrementAndGet()
                if (n == 1L || n % 50 == 0L) log("RX packet=$n codec=${packet.codecType} sender=${packet.clientId}")
                if (!acceptSpeech(packet.clientId)) return@setVoiceHandler
                if (!incoming.offer(Frame(packet.clientId, packet.codecData.copyOf(), packet.codecType))) {
                    incoming.poll()
                    incoming.offer(Frame(packet.clientId, packet.codecData.copyOf(), packet.codecType))
                }
            }
        }
        socket.setMicrophone(this)
        playbackThread = Thread({
            while (running && !Thread.currentThread().isInterrupted) {
                play()
                if (running) {
                    log("RX restarting playback after decoder/track failure")
                    try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                }
            }
        }, "TS-playback").apply { start() }
    }
    private fun format(channels: Int) = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, channels)
    private fun decoder(channels: Int): MediaCodec {
        val f = format(channels)
        val header = java.nio.ByteBuffer.allocate(19).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("OpusHead".toByteArray(Charsets.US_ASCII)).put(1.toByte()).put(channels.toByte())
            .putShort(0.toShort()).putInt(48000).putShort(0.toShort()).put(0.toByte())
        f.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(header.array()))
        f.setByteBuffer("csd-1", java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.nativeOrder()).putLong(0L).apply { flip() })
        f.setByteBuffer("csd-2", java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.nativeOrder()).putLong(80000000L).apply { flip() })
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply { configure(f, null, null, 0); start() }
    }
    private fun play() {
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        var sender = -1
        var channels = 0
        var timestamp = 0L
        try {
            while (running) {
                val frame = incoming.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                if (isMuted(frame.sender)) continue
                if (frame.codec != CodecType.OPUS_VOICE && frame.codec != CodecType.OPUS_MUSIC) continue
                val count = if (frame.codec == CodecType.OPUS_MUSIC) 2 else 1
                if (sender != frame.sender || channels != count || codec == null) {
                    codec?.release(); track?.release()
                    codec = decoder(count)
                    val mask = if (count == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                    track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(48000,mask,AudioFormat.ENCODING_PCM_16BIT), 7680)).setTransferMode(AudioTrack.MODE_STREAM).build()
                    track.play(); sender = frame.sender; channels = count; rxLevelGain = 1f
                    log("RX decoder started channels=$count sender=$sender")
                }
                val c = codec ?: continue
                val index = c.dequeueInputBuffer(10000)
                if (index >= 0) {
                    c.getInputBuffer(index)?.apply { clear(); put(frame.data) }
                    c.queueInputBuffer(index,0,frame.data.size,timestamp,0)
                    timestamp += 20000
                }
                val info = MediaCodec.BufferInfo()
                while (running) {
                    val out = c.dequeueOutputBuffer(info, 0)
                    if (out < 0) break
                    try {
                        val buf = c.getOutputBuffer(out)
                        val outputTrack = track
                        if (buf != null && outputTrack != null && info.size > 0 && !talking && !isMuted(sender)) {
                            writePcm(outputTrack, buf, info.offset, info.size)
                        }
                    } finally { c.releaseOutputBuffer(out,false) }
                }
            }
        } catch (e: Exception) { if (running) log("RX error: ${e.javaClass.simpleName}: ${e.message}; ${e.stackTrace.firstOrNull()}") }
        finally { runCatching { codec?.release() }; runCatching { track?.release() } }
    }
    @Synchronized fun press(): Boolean {
        if (!running || talking || captureThread?.isAlive == true || client?.state?.toString() != "CONNECTED") { log("PTT rejected: running=$running talking=$talking captureAlive=${captureThread?.isAlive} state=${client?.state}"); return false }
        outgoing.clear(); talking = true; val token = ++generation
        captureThread = Thread({ capture(token) }, "TS-capture").apply { start() }
        log("PTT pressed")
        return true
    }
    @Synchronized fun release() {
        talking = false; generation++; outgoing.clear()
        runCatching { recording?.stop() }
        log("PTT released; TX total=${tx.get()}")
    }
    private fun enableMicEffect(name: String, create: () -> AudioEffect?): AudioEffect? {
        val effect = runCatching(create).getOrNull()
        val enabled = effect?.let {
            runCatching { it.enabled || it.setEnabled(true) == AudioEffect.SUCCESS && it.enabled }.getOrDefault(false)
        } ?: false
        log("TX microphone effect $name enabled=$enabled")
        return effect
    }

    private fun capture(token: Int) {
        var echoCanceler: AudioEffect? = null
        var noiseSuppressor: AudioEffect? = null
        var agc: AudioEffect? = null
        var record: AudioRecord? = null
        var encoder: MediaCodec? = null
        try {
            val f = format(1).apply { setInteger(MediaFormat.KEY_BIT_RATE, 24000) }
            encoder = runCatching {
                val candidate = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                try {
                    candidate.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    candidate.start()
                    candidate
                } catch (e: Exception) { candidate.release(); throw e }
            }.onFailure { log("TX platform Opus unavailable: ${it.javaClass.simpleName}; using software encoder") }.getOrNull()
            val software = if (encoder == null) SoftwareOpusEncoder() else null
            log("TX encoder=${if (software != null) "software" else "platform"}")
            val size = maxOf(AudioRecord.getMinBufferSize(48000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT), 7680)
            record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,48000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,size)
            recording = record
            if (!talking || token != generation || !running) return
            val sessionId = record.audioSessionId
            echoCanceler = enableMicEffect("echo cancellation") {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId) else null
            }
            noiseSuppressor = enableMicEffect("noise suppression") {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId) else null
            }
            if (!talking || token != generation || !running) return
            if (txAgc) agc = enableMicEffect("automatic gain control") {
                if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sessionId) else null
            }
            record.startRecording(); log("Microphone started")
            var levelFrames = 0
            var txLevelGain = 1f
            val pcm = ByteArray(1920)
            var pts = 0L
            val info = MediaCodec.BufferInfo()
            while (running && talking && token == generation) {
                var filled = 0
                while (filled < pcm.size && talking && token == generation) {
                    val n = record.read(pcm,filled,pcm.size-filled)
                    if (n <= 0) throw IllegalStateException("AudioRecord read=$n")
                    filled += n
                }
                if (filled != pcm.size || !talking || token != generation) break
                val samples = java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                var peak = 1
                var squares = 0.0
                for (i in 0 until pcm.size step 2) {
                    val sample = samples.getShort(i).toInt()
                    peak = maxOf(peak, kotlin.math.abs(sample))
                    squares += sample.toDouble() * sample
                }
                val rms = kotlin.math.sqrt(squares / (pcm.size / 2))
                val nativeAgc = runCatching { agc?.enabled == true }.getOrDefault(false)
                val target = if (txAgc && !nativeAgc && rms > 450) (3800.0 / rms).toFloat().coerceIn(0.5f, 2f) else 1f
                txLevelGain += (target - txLevelGain) * if (target < txLevelGain) 0.25f else 0.025f
                val scale = minOf(if (txAgc && !nativeAgc) txLevelGain else 1f, 30000f / peak)
                for (i in 0 until pcm.size step 2) samples.putShort(i, (samples.getShort(i) * scale).toInt().coerceIn(-30000,30000).toShort())
                if (++levelFrames % 100 == 0) log("TX level rms=${rms.toInt()} peak=$peak gain=$scale nativeAgc=$nativeAgc")
                if (software != null) {
                    val bytes = software.encode(pcm)
                    synchronized(this) { if (talking && token == generation) outgoing.offer(bytes) }
                    continue
                }
                val platform = checkNotNull(encoder)
                val index = platform.dequeueInputBuffer(10000)
                if (index >= 0) {
                    platform.getInputBuffer(index)?.apply { clear(); put(pcm) }
                    platform.queueInputBuffer(index,0,pcm.size,pts,0); pts += 20000
                }
                while (talking && token == generation) {
                    val out = platform.dequeueOutputBuffer(info,0)
                    if (out < 0) break
                    val buf = platform.getOutputBuffer(out)
                    if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val bytes = ByteArray(info.size)
                        buf.position(info.offset); buf.get(bytes)
                        synchronized(this) { if (talking && token == generation) outgoing.offer(bytes) }
                    }
                    platform.releaseOutputBuffer(out,false)
                }
            }
        } catch (e: SecurityException) {
            if (talking && token == generation) log("TX microphone permission denied: ${e.javaClass.simpleName}")
        } catch (e: Exception) { if (talking && token == generation) log("TX error: ${e.javaClass.simpleName}: ${e.message}") }
        finally {
            runCatching { record?.stop() }
            runCatching { agc?.release() }
            runCatching { noiseSuppressor?.release() }
            runCatching { echoCanceler?.release() }
            runCatching { record?.release() }
            recording = null
            runCatching { encoder?.release() }
            synchronized(this) { if (token == generation) { talking = false; outgoing.clear() } }
            log("Microphone stopped")
        }
    }
    fun close() {
        running = false; release(); incoming.clear()
        client?.setVoiceHandler(null); client?.setMicrophone(null)
        playbackThread?.interrupt(); log("Audio closed RX=${rx.get()} TX=${tx.get()}")
    }
}
