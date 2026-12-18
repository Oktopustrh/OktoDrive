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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Foreground-only experimental voice path, 48 kHz mono PCM. */
internal class RadioAudio(
    private val log: (String) -> Unit,
    private val breakWave: () -> ByteArray = { error("BREAK resource unavailable") }
) : Microphone {
    private data class Frame(val sender: Int, val data: ByteArray, val codec: CodecType, val sequence: Int, val receivedAt: Long)
    private val incoming = ArrayBlockingQueue<Frame>(256)
    private val outgoing = ArrayBlockingQueue<ByteArray>(8)
    private val rx = AtomicLong()
    private val txPayloadRate = PayloadRate("TX_HANDOFF", log)
    private val rxPayloadRates = java.util.concurrent.ConcurrentHashMap<Int, PayloadRate>()
    private val txEncodedRate = PayloadRate("TX_ENCODED", log)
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
    fun removeUser(id: Int) { rxPayloadRates.remove(id)?.flush(); incoming.removeIf { it.sender == id }; removed.offer(id); locallyMuted.remove(id); autoSuppressed.remove(id); speechStarts.remove(id); speechLast.remove(id) }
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
    @Volatile var txUseMic = false
    @Volatile var txSpeexDb = 0
    @Volatile var txAttenuationDb = 0
    @Volatile var txGainDb = 0
    @Volatile var txEqDb = 0
    @Volatile var txDoubleLockEnabled = true
    @Volatile var bitrate = 24000
        set(value) {
            val normalized = TxEncoderPolicy.normalizedBitrate(value)
            field = normalized
            if (TxEncoderPolicy.shouldPreinitialize(running, talking, breakSending)) {
                ensureSessionEncoder(normalized, "bitrate-change")
            }
        }
    @Volatile private var playbackEpoch = 0
    private val removed = java.util.concurrent.ConcurrentLinkedQueue<Int>()
    @Volatile private var collisionSpeech: Pair<Int, Long>? = null
    private var rxLevelGain = 1f
    private var rxLevelFrames = 0
    fun voiceStatus(): Pair<Int, Long>? = speaker
    fun clearSpeaker() {
        if (breakSending) release()
        txInhibit.clear()
        playbackEpoch++
        speaker = null
        collisionSpeech = null
        incoming.clear()
        clearAutoMute()
    }
    fun isTransmitting() = talking
    private val tx = AtomicLong()
    @Volatile private var txTrace: TxBurstTrace? = null
    private var previousPttRelease = 0L
    private val previousRxArrival = AtomicLong()
    @Volatile private var running = false
    @Volatile private var talking = false
    @Volatile private var captureReady = false
    @Volatile private var generation = 0
    @Volatile private var activePttToken = 0
    @Volatile private var pttStartedAt = 0L
    @Volatile private var lastProvidedAt = 0L
    @Volatile private var pttFaultLoggedToken = -1
    @Volatile private var recording: AudioRecord? = null
    private val lifecycleWatchdog = Executors.newSingleThreadScheduledExecutor()
    private val captureRecovery = Executors.newSingleThreadExecutor()
    private val captureStopInProgress = AtomicBoolean(false)
    private val encoderLock = Any()
    @Volatile private var sessionEncoder: SoftwareOpusEncoder? = null
    @Volatile private var sessionEncoderBitrate = -1
    @Volatile private var sessionEncoderCreatedAt = 0L
    @Volatile private var sessionEncoderResetCount = 0
    @Volatile private var sessionEncoderBurstCount = 0
    private var playbackThread: Thread? = null
    private var captureThread: Thread? = null
    private var client: LocalTeamspeakClientSocket? = null
    private val txInhibit = TxInhibit.Gate()
    private fun requestCaptureStop(reason: String) {
        val record = recording
        val thread = captureThread
        if (!TxCaptureRecoveryPolicy.shouldRequestAsyncStop(record != null, thread?.isAlive == true)) return
        if (!captureStopInProgress.compareAndSet(false, true)) return
        captureRecovery.execute {
            try {
                log("TX_CAPTURE_STOP reason=$reason")
                runCatching { record?.stop() }
                // The capture thread owns AudioRecord release in its finally block.
                // Do not release native recording while another thread may be reading it.
                thread?.interrupt()
                thread?.takeIf { it !== Thread.currentThread() }?.let { active ->
                    runCatching { active.join(500) }
                    if (active.isAlive) {
                        log("TX_CAPTURE_STOP reason=$reason timeoutMs=500")
                        runCatching { active.interrupt() }
                    } else if (captureThread === active) {
                        captureThread = null
                    }
                }
            } finally {
                captureStopInProgress.set(false)
            }
        }
    }
    private fun ensureSessionEncoder(targetBitrate: Int, reason: String): SoftwareOpusEncoder {
        synchronized(encoderLock) {
            val normalized = TxEncoderPolicy.normalizedBitrate(targetBitrate)
            val current = sessionEncoder
            if (current != null && sessionEncoderBitrate == normalized) return current
            return createSessionEncoderLocked(normalized, reason)
        }
    }
    private fun createSessionEncoderLocked(normalizedBitrate: Int, reason: String): SoftwareOpusEncoder {
        val now = android.os.SystemClock.elapsedRealtime()
        val initStarted = System.nanoTime()
        val created = SoftwareOpusEncoder(normalizedBitrate)
        sessionEncoder = created
        sessionEncoderBitrate = created.targetBitrate()
        sessionEncoderCreatedAt = now
        sessionEncoderResetCount = 0
        sessionEncoderBurstCount = 0
        log(
            "TX_ENCODER_INIT reason=$reason bitrate=${created.targetBitrate()} initUs=${(System.nanoTime() - initStarted) / 1000} " +
                "resetStateSupported=${created.supportsResetState()}"
        )
        return created
    }
    private fun prepareEncoderBurst(targetBitrate: Int, reason: String): SoftwareOpusEncoder {
        synchronized(encoderLock) {
            val normalized = TxEncoderPolicy.normalizedBitrate(targetBitrate)
            val encoder = if (sessionEncoder != null && sessionEncoderBitrate == normalized) {
                sessionEncoder!!
            } else {
                createSessionEncoderLocked(normalized, reason)
            }
            val now = android.os.SystemClock.elapsedRealtime()
            val ageMs = if (sessionEncoderCreatedAt == 0L) -1 else now - sessionEncoderCreatedAt
            val burstNumber = sessionEncoderBurstCount + 1
            val resetStarted = System.nanoTime()
            val resetApplied = encoder.tryResetState()
            val resetUs = (System.nanoTime() - resetStarted) / 1000
            val resetSupported = encoder.supportsResetState()
            if (TxEncoderPolicy.shouldRecreateForResetFailure(resetSupported, resetApplied)) {
                val recreated = createSessionEncoderLocked(normalized, "$reason-reset-fallback")
                sessionEncoderBurstCount = burstNumber
                log(
                    "TX_ENCODER_RESET reason=$reason bitrate=${recreated.targetBitrate()} state=fallback_recreate resetUs=$resetUs " +
                        "encoderAgeMs=$ageMs burst=$burstNumber resets=$sessionEncoderResetCount"
                )
                return recreated
            }
            sessionEncoderBurstCount = burstNumber
            if (resetApplied) sessionEncoderResetCount += 1
            log(
                "TX_ENCODER_RESET reason=$reason bitrate=${encoder.targetBitrate()} " +
                    "state=${if (resetApplied) "applied" else if (resetSupported) "failed" else "unsupported"} resetUs=$resetUs " +
                    "encoderAgeMs=$ageMs burst=$burstNumber resets=$sessionEncoderResetCount"
            )
            return encoder
        }
    }
    override fun getCodec() = CodecType.OPUS_VOICE
    @Volatile private var locallySilent = false
    @Synchronized fun setLocalSilence(value: Boolean) {
        if (locallySilent == value) return
        locallySilent = value
        if (value) {
            release()
            txDrainUntil = 0
            outgoing.clear()
        }
        clearSpeaker()
        log("AFK local silence=$value")
    }
    @Volatile private var txDrainUntil = 0L
    private fun canDrainTx() = !locallySilent && (talking || android.os.SystemClock.elapsedRealtime() < txDrainUntil)
    override fun isReady(): Boolean {
        val active = running && canDrainTx()
        // TS3J interprets false as END OF SPEECH. An empty queue during PTT is
        // temporary starvation; provide() returning empty skips that timer tick.
        if (!active && !talking) { txTrace?.finish(); txPayloadRate.flush() }
        return active
    }
    @Synchronized override fun provide(): ByteArray {
        if (!running || !canDrainTx()) return ByteArray(0)
        val now = android.os.SystemClock.elapsedRealtime()
        val data = outgoing.poll() ?: run {
            if (talking) txTrace?.emptyPoll()
            checkPttSendHealth(now, activePttToken)
            return ByteArray(0)
        }
        if (talking && !breakSending && activePttToken == generation && lastProvidedAt == 0L) {
            log("PTT_FIRST_HANDOFF elapsedMs=${now - pttStartedAt}")
        }
        lastProvidedAt = now
        txTrace?.provided()
        txPayloadRate.add(data.size)
        val n = tx.incrementAndGet()
        if (n == 1L || n % 50 == 0L) log("TX Opus frames handed to TS3J=$n")
        return data
    }
    @Synchronized
    private fun logPttFaultOnce(token: Int, reason: String) {
        if (pttFaultLoggedToken == token) return
        pttFaultLoggedToken = token
        log(reason)
    }

    @Synchronized
    private fun checkPttSendHealth(now: Long, token: Int) {
        if (!talking || breakSending || token != activePttToken || token != generation) return
        val reason = PttSendHealth.faultAt(now, pttStartedAt, lastProvidedAt) ?: return
        logPttFaultOnce(token, reason)
    }
    fun attach(socket: LocalTeamspeakClientSocket) {
        client = socket
        running = true
        // Attach runs on the connection worker, not the PTT/audio thread.
        // A small one-time warm-up exercises the software encoder without using the microphone.
        synchronized(encoderLock) {
            val encoder = ensureSessionEncoder(bitrate, "session-attach")
            val started = System.nanoTime()
            val warmed = runCatching { encoder.warmUp() }.getOrDefault(false)
            if (!warmed) createSessionEncoderLocked(bitrate, "warmup-fallback")
            log("TX_ENCODER_WARMUP applied=$warmed tookUs=${(System.nanoTime()-started)/1000} transmitted=0")
        }
        log("DEVICE manufacturer=${android.os.Build.MANUFACTURER} model=${android.os.Build.MODEL} android=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT} app=${BuildConfig.VERSION_NAME}")
        socket.setVoiceHandler { packet ->
            if (running && !locallySilent && packet.codecData.isNotEmpty() && packet.clientId != socket.clientId) {
                val arrival = android.os.SystemClock.elapsedRealtime()
                if (rxPayloadRates.size < 256 || rxPayloadRates.containsKey(packet.clientId)) {
                    rxPayloadRates.getOrPut(packet.clientId) { PayloadRate("RX sender=${packet.clientId}", log) }.add(packet.codecData.size)
                }
                val previous = previousRxArrival.getAndSet(arrival)
                if (previous == 0L || arrival - previous >= 2000L)
                    log("RX_AFTER_IDLE sender=${packet.clientId} idleMs=${if (previous == 0L) -1 else arrival - previous}")
                txInhibit.noteRemoteVoice(arrival)
                if (!acceptSpeech(packet.clientId)) return@setVoiceHandler
                speaker = packet.clientId to arrival
                if (TxInhibit.retainsLocalTransmission(talking)) {
                    log("PTT floor retained localFirst=true remote speaker=${packet.clientId}")
                }
                val n = rx.incrementAndGet()
                if (n == 1L || n % 50 == 0L) log("RX packet=$n codec=${packet.codecType} sender=${packet.clientId}")
                collisionSpeech = packet.clientId to arrival
                if (!incoming.offer(Frame(packet.clientId, packet.codecData.copyOf(), packet.codecType, packet.packetId, android.os.SystemClock.elapsedRealtime()))) {
                    incoming.poll()
                    log("RX ingress queue overflow; oldest frame dropped")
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
        val collision = CollisionWarning()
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
            var previousLoop = android.os.SystemClock.elapsedRealtime()
            var lastLagLog = 0L
            var maxWriteUs = 0L; var maxRenderUs = 0L; var highQueue = 0; var ageHigh = 0L
            while (running && !Thread.currentThread().isInterrupted) {
                val loopNow = android.os.SystemClock.elapsedRealtime()
                if (loopNow - previousLoop > 120L)
                    log("RX_PLAYBACK_GAP elapsedMs=${loopNow - previousLoop}")
                previousLoop = loopNow
                var maxQueueAge = 0L
                highQueue = maxOf(highQueue, incoming.size)
                if (epoch != playbackEpoch) { mixer.clear(); epoch = playbackEpoch; track.pause(); track.flush(); track.play() }
                while (true) { val id = removed.poll() ?: break; mixer.remove(id) }
                var handled = 0
                while (handled++ < 256) {
                    val frame = incoming.poll() ?: break
                    maxQueueAge = maxOf(maxQueueAge, android.os.SystemClock.elapsedRealtime() - frame.receivedAt)
                    if (isMuted(frame.sender)) continue
                    val channels = when(frame.codec) { CodecType.OPUS_VOICE -> 1; CodecType.OPUS_MUSIC -> 2; else -> continue }
                    mixer.offer(frame.sender, frame.sequence, channels, frame.data, frame.receivedAt)
                }
                if (maxQueueAge > 120L && loopNow - lastLagLog >= 1000L) {
                    lastLagLog = loopNow
                    log("RX_PACKET_QUEUE_AGE maxMs=$maxQueueAge pending=${incoming.size}")
                }
                ageHigh = maxOf(ageHigh, maxQueueAge)
                val renderStart = System.nanoTime()
                val samples = mixer.render(android.os.SystemClock.elapsedRealtime(), if (talking || locallySilent) 0f else gain, rxAgc, ::isMuted)
                val other = collisionSpeech
                val overlap = other != null && !isMuted(other.first) && loopNow - other.second in 0L..300L
                val warning = collision.frame(talking && !locallySilent && !silenceTest, generation, overlap)
                if (warning != null) warning.copyInto(samples)
                maxRenderUs = maxOf(maxRenderUs, (System.nanoTime()-renderStart)/1000)
                val writeStart = System.nanoTime()
                var offset = 0
                while (running && offset < samples.size) {
                    val n = track.write(samples, offset, samples.size-offset, AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0) { "AudioTrack write=$n" }
                    if (n == 0) {
                        if ((System.nanoTime()-writeStart)/1000000 > 60L) {
                            log("RX AudioTrack stalled; restarting output")
                            throw IllegalStateException("AudioTrack stalled")
                        }
                        Thread.sleep(2)
                    } else offset += n
                }
                maxWriteUs = maxOf(maxWriteUs, (System.nanoTime()-writeStart)/1000)
                if (++frames % 250 == 0) {
                    log("RX_TIMING ingressHigh=$highQueue capacity=256 maxAgeMs=$ageHigh maxRenderUs=$maxRenderUs maxWriteUs=$maxWriteUs rate=${track.sampleRate} bufferFrames=${track.bufferSizeInFrames} playbackHead=${track.playbackHeadPosition} route=${track.routedDevice?.type} threadCpuMs=${android.os.Debug.threadCpuTimeNanos()/1000000}")
                    highQueue=0; ageHigh=0; maxRenderUs=0; maxWriteUs=0
                    val count = track.underrunCount
                    if (count != underruns) { log("RX AudioTrack underruns=$count previous=$underruns"); underruns = count }
                }
            }
        } catch (e: Exception) { if (running) log("RX error: ${e.javaClass.simpleName}: ${e.message}") }
        finally { runCatching { track?.stop() }; runCatching { track?.release() } }
    }
    @Volatile private var breakSending = false
    private var lastBreak = -15000L
    fun channelBusy(): Boolean = speaker?.second?.let {
        android.os.SystemClock.elapsedRealtime() - it < 450L
    } == true
    @Synchronized fun sendBreak(done: (Boolean) -> Unit): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val connected = client?.state?.toString() == "CONNECTED"
        val cooldownPassed = now - lastBreak >= 15000L
        if (!TxCaptureRecoveryPolicy.canStartBreak(
                running = running,
                talking = talking,
                locallySilent = locallySilent,
                connected = connected,
                cooldownPassed = cooldownPassed,
                recordingActive = recording != null,
                captureStopInProgress = captureStopInProgress.get()
            )
        ) {
            if (TxCaptureRecoveryPolicy.shouldRequestAsyncStop(recording != null, captureThread?.isAlive == true)) {
                requestCaptureStop("break-rejected")
            }
            return false
        }
        lastBreak = now
        txInhibit.startBreak()
        outgoing.clear(); txDrainUntil = 0; talking = true; breakSending = true
        val token = ++generation
        captureThread = Thread({
            var success = false
            try {
                val encoder = prepareEncoderBurst(bitrate, "break")
                val wave = breakWave()
                val buffer = java.nio.ByteBuffer.wrap(wave).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                fun tag(offset: Int) = String(wave, offset, 4, Charsets.US_ASCII)
                require(wave.size >= 44 && tag(0) == "RIFF" && tag(8) == "WAVE")
                var offset = 12
                var validFormat = false
                var samples: ByteArray? = null
                while (offset <= wave.size - 8) {
                    val size = buffer.getInt(offset + 4)
                    val start = offset + 8
                    require(size >= 0 && size <= wave.size - start)
                    when (tag(offset)) {
                        "fmt " -> {
                            require(size >= 16)
                            validFormat = buffer.getShort(start).toInt() == 1 &&
                                buffer.getShort(start + 2).toInt() == 1 &&
                                buffer.getInt(start + 4) == 48000 &&
                                buffer.getShort(start + 12).toInt() == 2 &&
                                buffer.getShort(start + 14).toInt() == 16
                        }
                        "data" -> samples = wave.copyOfRange(start, start + size)
                    }
                    offset = start + size + (size and 1)
                }
                val source = requireNotNull(samples)
                require(validFormat && source.isNotEmpty() && source.size % 2 == 0)
                for (start in source.indices step 1920) {
                    val pcm = ByteArray(1920)
                    source.copyInto(pcm, 0, start, minOf(start + pcm.size, source.size))
                    val encoded = encoder.encode(pcm)
                    synchronized(this) {
                        if (!running || !talking || token != generation) throw InterruptedException()
                        if (!outgoing.offer(encoded)) throw IllegalStateException("BREAK queue full")
                    }
                    Thread.sleep(20)
                }
                val deadline = android.os.SystemClock.elapsedRealtime() + 250
                while (outgoing.isNotEmpty() && android.os.SystemClock.elapsedRealtime() < deadline && token == generation) Thread.sleep(10)
                success = outgoing.isEmpty() && token == generation
            } catch (e: Exception) { log("BREAK failed: ${e.javaClass.simpleName}") }
            finally {
                synchronized(this) {
                    if (token == generation) {
                        talking = false; generation++; outgoing.clear(); txDrainUntil = 0
                    } else success = false
                    txInhibit.finishBreak(android.os.SystemClock.elapsedRealtime(), success)
                    breakSending = false
                }
                log("BREAK handed off=$success")
                done(success)
            }
        }, "TS-break").apply { start() }
        return true
    }
    @Volatile private var silenceTest = false
    @Synchronized fun press(digitalSilence: Boolean = false): Boolean {
        val connected = client?.state?.toString() == "CONNECTED"
        val canStart = TxCaptureRecoveryPolicy.canStartPtt(
            running = running,
            talking = talking,
            locallySilent = locallySilent,
            connected = connected,
            recordingActive = recording != null,
            captureStopInProgress = captureStopInProgress.get()
        )
        if (!canStart) {
            if (TxCaptureRecoveryPolicy.shouldRequestAsyncStop(recording != null, captureThread?.isAlive == true)) {
                requestCaptureStop("ptt-rejected")
            }
            log(
                "PTT rejected: running=$running talking=$talking recordingActive=${recording != null} " +
                    "captureStopInProgress=${captureStopInProgress.get()} captureAlive=${captureThread?.isAlive} state=${client?.state}"
            )
            return false
        }
        if (!digitalSilence && txInhibit.requestNormalPtt(android.os.SystemClock.elapsedRealtime(), txDoubleLockEnabled) ==
            TxInhibit.Decision.BLOCKED_REMOTE_BUSY) {
            log("PTT blocked: channel busy")
            return false
        }
        txDrainUntil = 0; outgoing.clear(); captureReady = false; talking = true; val token = ++generation
        activePttToken = token
        pttStartedAt = android.os.SystemClock.elapsedRealtime()
        lastProvidedAt = 0L
        pttFaultLoggedToken = -1
        silenceTest = digitalSilence
        txTrace?.finish()
        txPayloadRate.flush(); txEncodedRate.flush()
        val now = pttStartedAt
        val idleBeforeMs = if (previousPttRelease == 0L) -1 else now - previousPttRelease
        log("PTT_START reason=${if (digitalSilence) "digital-silence" else "voice"} idleBeforeMs=$idleBeforeMs")
        val trace = TxBurstTrace(android.os.SystemClock::elapsedRealtime, log,
            idleBeforeMs)
        txTrace = trace
        val source = if (txUseMic) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val speexDb = txSpeexDb
        captureThread = Thread({ if (digitalSilence) captureSilence(token) else capture(token, source, speexDb, trace) }, "TS-capture").apply { start() }
        lifecycleWatchdog.schedule({
            if (running && talking && token == generation && !captureReady) {
                log("PTT capture timeout after 1500ms idleBeforeMs=$idleBeforeMs; recovering")
                release()
            }
        }, 1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        lifecycleWatchdog.schedule({
            synchronized(this) {
                if (running && talking && token == generation) {
                    checkPttSendHealth(android.os.SystemClock.elapsedRealtime(), token)
                }
            }
        }, PttSendHealth.FIRST_HANDOFF_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        log("PTT pressed")
        return true
    }
    @Synchronized fun release() {
        if (talking) {
            previousPttRelease = android.os.SystemClock.elapsedRealtime()
            txTrace?.released()
        }
        if (breakSending) { txDrainUntil = 0; outgoing.clear() }
        else if (silenceTest) {
            silenceTest = false
            txDrainUntil = 0
            outgoing.clear()
        } else if (talking) {
            txDrainUntil = android.os.SystemClock.elapsedRealtime() + 200L
        }
        txInhibit.releaseLocal(android.os.SystemClock.elapsedRealtime())
        talking = false; generation++
        requestCaptureStop("release")
        log("PTT released; TX total=${tx.get()}")
    }
    private fun disableMicEffect(name: String, create: () -> AudioEffect?): AudioEffect? {
        val effect = runCatching(create).getOrNull()
        val enabled = effect?.let {
            runCatching {
                it.setEnabled(false)
                it.enabled
            }.getOrNull()
        }
        log("TX microphone effect $name requested=off actual=${enabled ?: "unknown"}")
        return effect
    }

    private fun captureSilence(token: Int) {
        val clock = android.os.SystemClock::elapsedRealtime
        val deadline = clock() + 10_000L
        try {
            val encoder = prepareEncoderBurst(bitrate, "digital-silence")
            log(encoder.diagnostics())
            val silence = ByteArray(1920)
            captureReady = true
            log("TX digital silence test started")
            while (running && talking && token == generation && clock() < deadline) {
                val frameStarted = clock()
                val bytes = encoder.encode(silence)
                txEncodedRate.add(bytes.size)
                synchronized(this) {
                    if (running && talking && token == generation && clock() < deadline) {
                        if (!outgoing.offer(bytes)) log("TX silence queue overflow; frame dropped")
                    }
                }
                Thread.sleep((20L - (clock() - frameStarted)).coerceAtLeast(1L))
            }
        } catch (e: Exception) {
            if (talking && token == generation) log("TX digital silence test error: ${e.message}")
        } finally {
            synchronized(this) { if (token == generation) release() }
            log("TX digital silence test stopped")
        }
    }

    private fun capture(token: Int, source: Int, speexDb: Int, trace: TxBurstTrace) {
        var speex: SpeexTx? = null
        var echoCanceler: AudioEffect? = null
        var noiseSuppressor: AudioEffect? = null
        var agc: AudioEffect? = null
        var record: AudioRecord? = null
        try {
            // A single 20 ms software path avoids device-specific codec buffering and startup delay.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val startup = android.os.SystemClock.elapsedRealtime()
            val sendBitrate = bitrate
            val sendAttenuationDb = txAttenuationDb.coerceIn(0, 9)
            val sendGainDb = txGainDb.coerceIn(-12, 12)
            val sendEqDb = txEqDb
            val processor = TxProcessor(sendGainDb - sendAttenuationDb, sendEqDb, compressStrongSignals = true)
            
            val size = maxOf(AudioRecord.getMinBufferSize(48000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT), 7680)
            record = AudioRecord(source,48000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,size)
            recording = record
            if (!talking || token != generation || !running) return
            val sessionId = record.audioSessionId
            echoCanceler = disableMicEffect("echo cancellation") {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId) else null
            }
            noiseSuppressor = disableMicEffect("noise suppression") {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId) else null
            }
            if (!talking || token != generation || !running) return
            agc = disableMicEffect("automatic gain control") {
                if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sessionId) else null
            }
            if (!talking || token != generation || !running) return
            record.startRecording()
            log("TX_MIC_STARTED elapsedMs=${android.os.SystemClock.elapsedRealtime()-startup}")
            trace.captureStarted()
            val software = prepareEncoderBurst(sendBitrate, "ptt")
            log(software.diagnostics())
            log("TX encoder=software frameMs=20 tailDrainMs=200")
            log("TX capture actualSampleRate=${record.sampleRate} channels=${record.channelCount} format=${record.audioFormat} bufferFrames=${record.bufferSizeInFrames}")
            if (speexDb < 0) {
                speex = runCatching { SpeexTx(speexDb) }.getOrElse {
                    log("TX Speex unavailable: ${it.javaClass.simpleName}")
                    null
                }
            }
            val sourceName = if (source == MediaRecorder.AudioSource.MIC) "MIC" else "VOICE_RECOGNITION"
            log("TX Speex requestedDb=$speexDb active=${speex != null}")
            log("TX baseline source=$sourceName route=${record.routedDevice?.type} bitrate=$sendBitrate attenuationDb=$sendAttenuationDb gainDb=$sendGainDb eqDb=$sendEqDb")
            var levelFrames = 0
            var readCalls = 0L; var readBytes = 0L; var maxReadUs = 0L; var maxEncodeUs = 0L; var maxProcessUs = 0L
            val pcm = ByteArray(1920)
            val onsetGuard = if (speex != null) TxOnsetGuard() else null
            while (running && talking && token == generation) {
                var filled = 0
                while (filled < pcm.size && talking && token == generation) {
                    val readStart = System.nanoTime()
                    val n = record.read(pcm,filled,pcm.size-filled)
                    maxReadUs = maxOf(maxReadUs, (System.nanoTime()-readStart)/1000)
                    readCalls++; if (n > 0) readBytes += n
                    if (n <= 0) throw IllegalStateException("AudioRecord read=$n")
                    filled += n
                }
                if (filled != pcm.size || !talking || token != generation) break
                trace.pcm()
                captureReady = true
                val sampleLevel = levelFrames % 100 == 0
                val rawLevel = if (sampleLevel) DiagnosticLevels.pcm16(pcm) else ""
                val processStart = System.nanoTime()
                onsetGuard?.remember(pcm)
                speex?.process(pcm)
                val filteredLevel = if (sampleLevel) DiagnosticLevels.pcm16(pcm) else ""
                val onsetProtected = onsetGuard?.protect(pcm) == true
                if (onsetProtected) log("TX onset protection frame=$levelFrames")
                val clipped = processor.process(pcm)
                maxProcessUs = maxOf(maxProcessUs, (System.nanoTime()-processStart)/1000)
                // Level diagnostics only on the sampled frame, not every audio frame.
                if (sampleLevel) {
                    val processedLevel = DiagnosticLevels.pcm16(pcm)
                    log("TX_STAGES raw=$rawLevel afterSpeex=$filteredLevel afterGainEq=$processedLevel onsetProtected=$onsetProtected")
                    val level = processedLevel.substringBefore(",clip:").replace("rms:", "rms=").replace(",peak:", " peak=")
                    log("TX level $level clipped=$clipped route=${record.routedDevice?.type}")
                }
                levelFrames++
                val encodeStart = System.nanoTime()
                val bytes = software.encode(pcm)
                maxEncodeUs = maxOf(maxEncodeUs, (System.nanoTime()-encodeStart)/1000)
                if (sampleLevel) {
                    log("TX_TIMING reads=$readCalls readBytes=$readBytes maxReadUs=$maxReadUs maxEncodeUs=$maxEncodeUs maxProcessUs=$maxProcessUs queue=${outgoing.size} capacity=8 threadCpuMs=${android.os.Debug.threadCpuTimeNanos()/1000000}")
                    readCalls=0; readBytes=0; maxReadUs=0; maxEncodeUs=0; maxProcessUs=0
                }
                txEncodedRate.add(bytes.size)
                trace.encoded()
                synchronized(this) {
                    if (talking && token == generation && !outgoing.offer(bytes)) {
                        outgoing.poll()
                        outgoing.offer(bytes)
                        log("TX queue overflow; oldest frame dropped")
                    }
                }
            }
        } catch (e: SecurityException) {
            if (talking && token == generation) log("TX microphone permission denied: ${e.javaClass.simpleName}")
        } catch (e: Exception) { if (talking && token == generation) log("TX error: ${e.javaClass.simpleName}: ${e.message}") }
        finally {
            runCatching { speex?.close() }
            runCatching { record?.stop() }
            runCatching { agc?.release() }
            runCatching { noiseSuppressor?.release() }
            runCatching { echoCanceler?.release() }
            runCatching { record?.release() }
            recording = null
            synchronized(this) {
                if (token == generation) {
                    trace.released()
                    talking = false
                    txInhibit.releaseLocal(android.os.SystemClock.elapsedRealtime())
                    txDrainUntil = android.os.SystemClock.elapsedRealtime() + 200L
                }
            }
            txEncodedRate.flush()
            log("Microphone stopped")
        }
    }
    fun close() {
        running = false; release(); txTrace?.finish(); txDrainUntil = 0; outgoing.clear(); incoming.clear()
        client?.setVoiceHandler(null); client?.setMicrophone(null)
        txPayloadRate.flush(); txEncodedRate.flush(); rxPayloadRates.values.forEach { it.flush() }; rxPayloadRates.clear()
        synchronized(encoderLock) {
            sessionEncoder = null
            sessionEncoderBitrate = -1
            sessionEncoderCreatedAt = 0L
            sessionEncoderResetCount = 0
            sessionEncoderBurstCount = 0
        }
        lifecycleWatchdog.shutdownNow()
        requestCaptureStop("close")
        captureThread?.takeIf { it !== Thread.currentThread() }?.let { thread ->
            thread.interrupt()
            runCatching { thread.join(500) }
            if (thread.isAlive) {
                log("Audio close capture thread still stopping after 500ms; capture thread retains release ownership")
                runCatching { recording?.stop() }
                runCatching { thread.join(500) }
                if (thread.isAlive) log("Audio close capture thread did not stop after 1000ms")
            }
        }
        playbackThread?.interrupt()
        playbackThread?.takeIf { it !== Thread.currentThread() }?.let { thread ->
            runCatching { thread.join(500) }
            if (thread.isAlive) log("Audio close playback thread still stopping after 500ms")
        }
        captureRecovery.shutdownNow()
        log("Audio closed RX=${rx.get()} TX=${tx.get()}")
    }
}
