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
    private data class Frame(val sender: Int, val data: ByteArray, val codec: CodecType, val sequence: Int, val receivedAt: Long)
    private val incoming = ArrayBlockingQueue<Frame>(256)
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
    fun removeUser(id: Int) { incoming.removeIf { it.sender == id }; removed.offer(id); locallyMuted.remove(id); autoSuppressed.remove(id); speechStarts.remove(id); speechLast.remove(id) }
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
    @Volatile var txGain = 1f
    @Volatile var noiseReduction = true
    @Volatile var echoCancellation = true
    @Volatile var bitrate = 24000
    @Volatile private var playbackEpoch = 0
    private val removed = java.util.concurrent.ConcurrentLinkedQueue<Int>()
    private var rxLevelGain = 1f
    private var rxLevelFrames = 0
    fun voiceStatus(): Pair<Int, Long>? = speaker
    fun clearSpeaker() { playbackEpoch++; speaker = null; incoming.clear(); clearAutoMute() }
    fun isTransmitting() = talking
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
                if (!incoming.offer(Frame(packet.clientId, packet.codecData.copyOf(), packet.codecType, packet.packetId, android.os.SystemClock.elapsedRealtime()))) {
                    incoming.poll()
                    incoming.offer(Frame(packet.clientId, packet.codecData.copyOf(), packet.codecType, packet.packetId, android.os.SystemClock.elapsedRealtime()))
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
    private fun play() {
        var track: AudioTrack? = null
        val mixer = VoiceMixer(log)
        var epoch = playbackEpoch
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val begin = android.os.SystemClock.elapsedRealtime()
            val mask = AudioFormat.CHANNEL_OUT_MONO
            track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(48000,mask,AudioFormat.ENCODING_PCM_16BIT), 5760)).setTransferMode(AudioTrack.MODE_STREAM).build()
            check(track.state == AudioTrack.STATE_INITIALIZED)
            // Prime with silence before play; retain one track through quiet periods.
            track.write(ShortArray(960), 0, 960, AudioTrack.WRITE_BLOCKING)
            track.play()
            log("RX engine ready decoder=software-per-client startupMs=${android.os.SystemClock.elapsedRealtime()-begin} sampleRate=48000 route=${track.routedDevice?.type}")
            var frames = 0
            var underruns = 0
            while (running && !Thread.currentThread().isInterrupted) {
                if (epoch != playbackEpoch) { mixer.clear(); epoch = playbackEpoch; track.pause(); track.flush(); track.play() }
                while (true) { val id = removed.poll() ?: break; mixer.remove(id) }
                var handled = 0
                while (handled++ < 256) {
                    val frame = incoming.poll() ?: break
                    if (isMuted(frame.sender)) continue
                    val channels = when(frame.codec) { CodecType.OPUS_VOICE -> 1; CodecType.OPUS_MUSIC -> 2; else -> continue }
                    mixer.offer(frame.sender, frame.sequence, channels, frame.data, frame.receivedAt)
                }
                val samples = mixer.render(android.os.SystemClock.elapsedRealtime(), if (talking) 0f else gain, rxAgc, ::isMuted)
                var offset = 0
                while (running && offset < samples.size) {
                    val n = track.write(samples, offset, samples.size-offset, AudioTrack.WRITE_BLOCKING)
                    check(n > 0) { "AudioTrack write=$n" }; offset += n
                }
                if (++frames % 250 == 0) {
                    val count = track.underrunCount
                    if (count != underruns) { log("RX AudioTrack underruns=$count previous=$underruns"); underruns = count }
                }
            }
        } catch (e: Exception) { if (running) log("RX error: ${e.javaClass.simpleName}: ${e.message}") }
        finally { runCatching { track?.stop() }; runCatching { track?.release() } }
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
            val f = format(1).apply { setInteger(MediaFormat.KEY_BIT_RATE, bitrate) }
            encoder = runCatching {
                val candidate = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                try {
                    candidate.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    candidate.start()
                    candidate
                } catch (e: Exception) { candidate.release(); throw e }
            }.onFailure { log("TX platform Opus unavailable: ${it.javaClass.simpleName}; using software encoder") }.getOrNull()
            val software = if (encoder == null) SoftwareOpusEncoder(bitrate) else null
            log("TX encoder=${if (software != null) "software" else "platform"}")
            val size = maxOf(AudioRecord.getMinBufferSize(48000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT), 7680)
            record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,48000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,size)
            recording = record
            if (!talking || token != generation || !running) return
            val sessionId = record.audioSessionId
            echoCanceler = if (!echoCancellation) null else enableMicEffect("echo cancellation") {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId) else null
            }
            noiseSuppressor = if (!noiseReduction) null else enableMicEffect("noise suppression") {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId) else null
            }
            if (!talking || token != generation || !running) return
            if (txAgc) agc = enableMicEffect("automatic gain control") {
                if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sessionId) else null
            }
            record.startRecording(); log("Microphone started route=${record.routedDevice?.type} bitrate=$bitrate txGain=$txGain agc=$txAgc noise=$noiseReduction echo=$echoCancellation")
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
                val scale = minOf(txGain * if (txAgc && !nativeAgc) txLevelGain else 1f, 30000f / peak)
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
