package no.oktodrive.app

import android.content.Context
import com.github.manevolent.ts3j.identity.LocalIdentity
import com.github.manevolent.ts3j.protocol.socket.client.LocalTeamspeakClientSocket
import java.net.InetSocketAddress
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Control-plane prototype. Voice is not enabled by this adapter. */
internal class TeamSpeakConnection(private val context: Context) {
    private val identityFile = File(context.noBackupFilesDir, "ts-test-identity.ini")
    private val worker = Executors.newSingleThreadExecutor()
    private val trace = mutableListOf<String>()
    private val started = android.os.SystemClock.elapsedRealtime()
    private val sessionId = java.util.UUID.randomUUID().toString()
    @Volatile private var sensitivePassword = ""
    @Synchronized private fun note(message: String) {
        if (trace.size >= 5000) trace.removeAt(0)
        val safe = if (sensitivePassword.isBlank()) message else message.replace(sensitivePassword, "[redacted]")
        val line = "+${android.os.SystemClock.elapsedRealtime() - started} ms [${Thread.currentThread().name}] state=${socket?.state ?: "NONE"}: $safe"
        trace.add(line)
        DiagnosticJournal.write(context, "session=$sessionId $line")
    }
    @Synchronized fun diagnostics(): String = "OktoDrive TS ${BuildConfig.VERSION_NAME} / Android ${android.os.Build.VERSION.SDK_INT}\n" + trace.joinToString("\n")
    @Volatile private var socket: LocalTeamspeakClientSocket? = null
    @Volatile private var audio: RadioAudio? = null
    fun sendBreak(done: (Boolean) -> Unit): Boolean = connected() && audio?.sendBreak(done) == true
    fun pressPtt(): Boolean = audio?.press() == true
    fun pressSilenceTest(): Boolean = audio?.press(digitalSilence = true) == true
    fun releasePtt() { audio?.release() }
    private var listDenied = true
    private val directory = ClientDirectory()
    @Volatile private var fullRoster = false
    private var rosterAt = 0L
    private var rosterRetryAt = 0L
    private val resolvingNames = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    @Volatile private var closing = false
    fun connected(): Boolean = !closing && socket?.state?.toString() == "CONNECTED"
    fun logUi(message: String) { note("UI $message") }
    private val diagnosticPeers = DiagnosticPeerCoordinator(maximum = 32, timeoutMs = 30000)
    private val capablePeers = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    private var lastAdvertisedCapability: Boolean? = null
    private val capabilityProbeAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private val capabilityPollQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun pollDiagnosticCapability() {
        if (!connected() || closing || !capabilityPollQueued.compareAndSet(false, true)) return
        runCatching { worker.execute {
            try {
                if (!connected()) return@execute
                advertiseDiagnosticCapability()
                if (!RemoteDiagnostics.eligibleSynchronizedReceiver(context)) return@execute
                val channel = ownChannel ?: return@execute
                val id = eventLocations.entries.firstOrNull { (id, where) ->
                    where == channel && id != socket?.clientId && (capabilityProbeAt[id] ?: -60000L) + 60000L <= now()
                }?.key ?: return@execute
                capabilityProbeAt[id] = now()
                command("DIAGNOSTIC_PROBE client=$id") { requireConnected().getClientInfo(id) }.getOrNull()?.let { info ->
                    if (eventLocations[id] == channel) saveClient(id, info.map)
                }
            } finally { capabilityPollQueued.set(false) }
        } }.onFailure { capabilityPollQueued.set(false) }
    }
    private val capabilityMarker = "OKTODRIVE_DIAG_1"
    private fun advertiseDiagnosticCapability() {
        val eligible = RemoteDiagnostics.eligibleSynchronizedReceiver(context)
        if (!connected() || lastAdvertisedCapability == eligible) return
        command("DIAGNOSTIC_CAPABILITY enabled=$eligible") {
            val cmd = com.github.manevolent.ts3j.command.SingleCommand("clientupdate", com.github.manevolent.ts3j.protocol.ProtocolRole.CLIENT)
            cmd.add(com.github.manevolent.ts3j.command.parameter.CommandSingleParameter("client_meta_data", if (eligible) capabilityMarker else ""))
            requireConnected().executeCommand(cmd).complete()
        }.onSuccess { lastAdvertisedCapability = eligible }
    }
    @Volatile private var transportDiagnosticsTask: java.util.concurrent.ScheduledFuture<*>? = null
    fun coordinateDiagnosticIssue(id: String, markedAt: Long) {
        val channel = ownChannel ?: return
        if (!connected() || !RemoteDiagnostics.eligibleSynchronizedReceiver(context)) return
        diagnosticPeers.begin(id, channel, android.os.SystemClock.elapsedRealtime())
        val message = DiagnosticPeerProtocol.request(DiagnosticPeerRequest(id, markedAt, channel))
        val receivers = eventLocations.filterValues { it == channel }.keys
            .filter { it != socket?.clientId && it in capablePeers }.sorted().take(32)
        note("DIAGNOSTIC_TARGETS id=$id candidates=${receivers.size}")
        worker.execute {
            if (!closing) {
                receivers.forEach { receiver ->
                    if (closing) return@forEach
                    command("DIAGNOSTIC_EVENT receiver=$receiver") {
                        val active = requireConnected()
                        if ((ownChannel ?: eventLocations[active.clientId]) == channel)
                            active.sendPrivateMessage(receiver, message)
                    }.onFailure { note("DIAGNOSTIC_COORDINATION send failed type=${it.javaClass.simpleName}") }
                }
            }
        }
        watchdog.schedule({
            val selected = diagnosticPeers.finish(id, android.os.SystemClock.elapsedRealtime())
            note("DIAGNOSTIC_COORDINATION id=$id selected=${selected.size} timeoutMs=30000")
        }, 30000, TimeUnit.MILLISECONDS)
    }
    private fun requireConnected(): LocalTeamspeakClientSocket {
        check(connected()) { "Forbindelsen er brutt" }
        return checkNotNull(socket)
    }
    private fun commandError(e: Throwable): com.github.manevolent.ts3j.command.CommandException? =
        generateSequence(e) { it.cause }.filterIsInstance<com.github.manevolent.ts3j.command.CommandException>().firstOrNull()
    private fun skipDenied(e: Throwable): Boolean {
        val err = commandError(e) ?: return false
        val message = err.message.orEmpty().lowercase()
        return message.contains("permission") || message.contains("password") || message.contains("channel full") || message.contains("max clients") || message.contains("talk power")
    }
    private val deniedUntil = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    fun canBrowse(channel: Channel) = !channel.decorative && !channel.locked && (deniedUntil[channel.id] ?: 0L) <= now()
    private var nextMoveAt = 0L
    private var floodUntil = 0L
    private fun now() = android.os.SystemClock.elapsedRealtime()
    private fun move(id: Int, client: LocalTeamspeakClientSocket): Result<Unit> {
        if (now() < floodUntil) return Result.failure(IllegalStateException("Kanalbytte midlertidig satt på pause (serverens flombeskyttelse)"))
        val wait = nextMoveAt - now()
        if (wait > 0) {
            note("MOVE throttle wait=${wait}ms")
            Thread.sleep(wait)
        }
        requireConnected()
        nextMoveAt = now() + 350L
        val result = command("clientmove id=$id name=${eventChannels[id]?.name}") { client.joinChannel(id, "") }
        val err = result.exceptionOrNull()
        if (err != null) {
            if (commandError(err)?.errorId == 524) {
                floodUntil = now() + 15000L
                note("FLOOD protection active; pausing moves for 15000ms")
            } else if (skipDenied(err)) {
                deniedUntil[id] = now() + 120000L
                note("MOVE denied cached id=$id TTL=120000ms")
            }
        } else deniedUntil.remove(id)
        return result
    }
    fun browse(ids: List<Int>, result: (Result<Snapshot>) -> Unit) {
        worker.execute {
            result(runCatching {
                val client = requireConnected()
                note("BROWSE start candidates=${ids.size} active=$ownChannel")
                var moved = false
                var attempts = 0
                for (id in ids.distinct()) {
                    requireConnected()
                    val target = eventChannels[id]
                    if (id == ownChannel) continue
                    if (target == null || target.locked || target.decorative) { note("BROWSE skip local id=$id"); continue }
                    if ((deniedUntil[id] ?: 0L) > now()) { note("BROWSE skip cached denial id=$id"); continue }
                    if (++attempts > 5) break
                    val attempt = move(id, client)
                    if (attempt.isSuccess) {
                        ownChannel = id; audio?.clearSpeaker(); moved = true
                        note("BROWSE success id=$id")
                        break
                    }
                    val error = attempt.exceptionOrNull()!!
                    if (!connected() || !skipDenied(error)) throw error
                    note("BROWSE skip denied id=$id error=${commandError(error)?.errorId}")
                }
                check(moved) { "Ingen tilgjengelig kanal i denne retningen" }
                eventSnapshot()
            })
        }
    }
    private val eventChannels = java.util.concurrent.ConcurrentHashMap<Int, Channel>()
    private val eventUsers = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val eventLocations = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    @Volatile private var ownChannel: Int? = null
    fun speakerIdentity(id: Int) = "$sessionId:${directory.generation(id)}"
    fun speakerName(id: Int): String {
        directory.name(id)?.let { return it }
        if (connected() && (resolvingNames[id] ?: 0L) < now()) {
            resolvingNames[id] = now() + 30000L
            runCatching { worker.execute { if (!closing) command("clientinfo id=$id") { requireConnected().getClientInfo(id) }.getOrNull()?.let { saveClient(id, it.map) } } }
        }
        return "Klient $id"
    }
    private fun saveClient(id: Int, fields: Map<String, String>, joining: Boolean = false) {
        if (joining) { capablePeers.remove(id); capabilityProbeAt.remove(id); eventUids.remove(id); audio?.removeUser(id) }
        fields["client_meta_data"]?.let { if (it == capabilityMarker) capablePeers.add(id) else capablePeers.remove(id) }
        val uid = fields["client_unique_identifier"]?.takeIf { it.isNotBlank() }
        val name = fields["client_nickname"]?.takeIf { it.isNotBlank() }
        val type = fields["client_type"]?.toIntOrNull()
        val bot = fields["client_is_bot"]?.let { it == "1" }
            ?: name?.let { it.contains("sinusbot", true) || it.equals("musicbot", true) }
        directory.update(id, name, uid, (fields["ctid"] ?: fields["cid"])?.toIntOrNull(), type, bot, joining)
        directory.name(id)?.let { eventUsers[id] = it } ?: eventUsers.remove(id)
        uid?.let { eventUids[id] = it; restoreUserMute(id) }
    }
    fun voiceStatus(): Pair<Int, Long>? = audio?.voiceStatus()
    fun logIssueSpeaker() {
        val voice = voiceStatus()
        if (voice != null) note("ISSUE_TALKER sender=${voice.first} ageMs=${now() - voice.second} ${describeSpeaker(voice.first)}")
        else note("ISSUE_TALKER sender=unknown")
    }
    private val eventUids = java.util.concurrent.ConcurrentHashMap<Int, String>()
    data class LocalUser(val id: Int, val name: String, val muted: Boolean, val speaking: Boolean)
    private val mutePrefs = context.getSharedPreferences("local_mutes", Context.MODE_PRIVATE)
    private val userGainPrefs = context.getSharedPreferences("local_rx_gains", Context.MODE_PRIVATE)
    fun speakerUid(id: Int): String? = eventUids[id]?.takeIf { ownChannel != null && eventLocations[id] == ownChannel }
    fun speakerGain(uid: String): Int = userGainPrefs.getInt(uid, 0).coerceIn(-20, 6)
    fun setSpeakerGain(uid: String, value: Int) {
        val db = value.coerceIn(-20, 6)
        userGainPrefs.edit().putInt(uid, db).apply()
        eventUids.forEach { (id, known) -> if (known == uid) audio?.setUserGain(id, db) }
    }
    private fun describeSpeaker(id: Int): String {
        val uid = eventUids[id]
        val alias = directory.name(id)?.replace(Regex("[\\r\\n\\t]"), " ")?.take(80) ?: "unknown"
        // Stable pseudonym across pilot logs; avoid disclosing raw TeamSpeak UID.
        val key = uid?.let { java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8)).take(12).joinToString("") { b -> "%02x".format(b.toInt() and 255) } } ?: "unknown"
        return "talker=$alias uidHash=$key"
    }
    fun localUsers(): List<LocalUser> {
        val active = ownChannel ?: cached.activeId
        val voice = voiceStatus()
        return eventLocations.entries.filter { it.value == active && it.key != socket?.clientId }
            .map { LocalUser(it.key, speakerName(it.key), audio?.isMuted(it.key) == true,
                voice?.first == it.key && android.os.SystemClock.elapsedRealtime() - voice.second < 900L) }
            .sortedWith(compareByDescending<LocalUser> { it.speaking }.thenBy { it.name.lowercase() })
    }
    fun muteUser(id: Int, value: Boolean) {
        if (!eventLocations.containsKey(id)) return
        audio?.setMuted(id, value)
        eventUids[id]?.let { mutePrefs.edit().putBoolean(it, value).apply() }
        DiagnosticJournal.requestUpload(context)
    }
    private fun restoreUserMute(id: Int) {
        val uid = eventUids[id] ?: return
        if (mutePrefs.getBoolean(uid, false)) audio?.setMuted(id, true)
        audio?.setUserGain(id, speakerGain(uid))
    }
    fun setAutoMute(enabled: Boolean) {
        audio?.let { it.autoMute = enabled; if (!enabled) it.clearAutoMute() }
    }
    private fun updateWaitingRoom() {
        val waiting = ownChannel?.let { eventChannels[it]?.name?.trim()?.equals("Venterommet", true) } == true
        audio?.let { if (it.inWaitingRoom != waiting) it.clearAutoMute(); it.inWaitingRoom = waiting }
    }
    fun serverUserCount(): Int? = if (fullRoster && connected()) directory.count() else null
    fun channelUserCount(): Int? = if (connected() && ownChannel != null) directory.count(ownChannel) else null
    fun setAudioOptions(attenuationDb: Int, bitrate: Int, useMic: Boolean, speexDb: Int, gainDb: Int, eqDb: Int) {
        audio?.let {
            it.txAttenuationDb = attenuationDb
            it.bitrate = bitrate.coerceIn(16000, 48000)
            it.txUseMic = useMic
            it.txSpeexDb = speexDb
            it.txGainDb = gainDb.coerceIn(-12, 12)
            it.txEqDb = eqDb.coerceIn(-24, 0)
        }
    }
    fun setTxDoubleLock(enabled: Boolean) { audio?.txDoubleLockEnabled = enabled }
    fun logEffectiveAudioSettings(rxGain: Float) {
        val a = audio ?: return
        note(
            "AUDIO_SETTINGS txSource=${if (a.txUseMic) "MIC" else "VOICE_RECOGNITION"} " +
                "txBitrate=${a.bitrate} txSpeexDb=${a.txSpeexDb} txAttenuationDb=${a.txAttenuationDb} " +
            "txGainDb=${a.txGainDb} txEqDb=${a.txEqDb} txDoubleLock=${a.txDoubleLockEnabled} rxGain=${(rxGain * 100).toInt()} " +
                "rxAgc=${a.rxAgc}"
        )
    }
    fun setVolume(value: Float) { audio?.gain = value }
    fun setLocalSilence(value: Boolean) { audio?.setLocalSilence(value) }
    fun signalAfk(value: Boolean, done: (Result<Unit>) -> Unit) {
        worker.execute {
            done(command("AFK clientupdate muted=$value") {
                val cmd = com.github.manevolent.ts3j.command.SingleCommand("clientupdate", com.github.manevolent.ts3j.protocol.ProtocolRole.CLIENT)
                val flag = if (value) "1" else "0"
                cmd.add(com.github.manevolent.ts3j.command.parameter.CommandSingleParameter("client_input_muted", flag))
                cmd.add(com.github.manevolent.ts3j.command.parameter.CommandSingleParameter("client_output_muted", flag))
                requireConnected().executeCommand(cmd).complete()
                Unit
            })
        }
    }
    fun setReceiveAgc(enabled: Boolean) { audio?.rxAgc = enabled }
    fun isTransmitting(): Boolean = audio?.isTransmitting() == true
    private fun eventSnapshot(): Snapshot {
        updateWaitingRoom()
        val active = ownChannel ?: socket?.let { eventLocations[it.clientId] } ?: cached.activeId
        return Snapshot(orderedChannels().ifEmpty { cached.channels }, active,
            eventLocations.filterValues { it == active }.keys.mapNotNull { eventUsers[it] }.sorted(),
            if (eventChannels.isEmpty() && cached.channels.isEmpty()) "Ingen kanaldata mottatt" else null)
    }
    data class Channel(val id: Int, val name: String, val parent: Int = 0, val order: Int = 0, val locked: Boolean = false) {
        val decorative: Boolean get() = name.startsWith("[") && name.substringBefore("]").contains("spacer", ignoreCase = true)
    }
    private fun orderedChannels(): List<Channel> {
        val all = eventChannels.values.toList()
        val out = mutableListOf<Channel>()
        val seen = mutableSetOf<Int>()
        fun visit(parent: Int) {
            val remaining = all.filter { it.parent == parent && it.id !in seen }.toMutableList()
            var previous = 0
            while (remaining.isNotEmpty()) {
                val next = remaining.firstOrNull { it.order == previous } ?: remaining.minByOrNull { it.id } ?: break
                remaining.remove(next)
                if (seen.add(next.id)) { out.add(next); visit(next.id) }
                previous = next.id
            }
        }
        visit(0)
        all.sortedBy { it.id }.forEach { if (seen.add(it.id)) out.add(it) }
        return out
    }
    private fun saveChannel(id: Int, fields: Map<String, String>) {
        val old = eventChannels[id]
        val name = fields["channel_name"] ?: old?.name ?: return
        eventChannels[id] = Channel(id, name, (fields["pid"] ?: fields["cpid"])?.toIntOrNull() ?: old?.parent ?: 0, fields["channel_order"]?.toIntOrNull() ?: old?.order ?: 0, fields["channel_flag_password"]?.let { it == "1" } ?: old?.locked ?: false)
    }
    data class Snapshot(val channels: List<Channel>, val activeId: Int?, val users: List<String>, val warning: String? = null)

    private val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
    private var networkCallbackRegistered = false
    private fun networkSummary(): String {
        val net = connectivity.activeNetwork ?: return "no active network"
        val caps = connectivity.getNetworkCapabilities(net) ?: return "network=$net capabilities unavailable"
        val links = connectivity.getLinkProperties(net)
        return "network=$net wifi=${caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)} cellular=${caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)} vpn=${caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)} validated=${caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)} interface=${links?.interfaceName} IPv4=${links?.linkAddresses?.any { it.address is java.net.Inet4Address }} IPv6=${links?.linkAddresses?.any { it.address is java.net.Inet6Address }} dnsCount=${links?.dnsServers?.size}"
    }
    private var lastNetworkSummary = ""
    @Synchronized private fun noteNetworkChange() {
        val summary = networkSummary()
        if (summary != lastNetworkSummary) { lastNetworkSummary = summary; note("NETWORK changed; $summary") }
    }
    private val networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) { note("NETWORK available $network; ${networkSummary()}") }
        override fun onLost(network: android.net.Network) { note("NETWORK lost $network; ${networkSummary()}") }
        override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) { noteNetworkChange() }
        override fun onLinkPropertiesChanged(network: android.net.Network, links: android.net.LinkProperties) { noteNetworkChange() }
    }
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var cached = Snapshot(emptyList(), null, emptyList(), "Henter kanaldata")
    private fun <T> command(name: String, block: () -> T): Result<T> {
        val thread = Thread.currentThread()
        val begin = android.os.SystemClock.elapsedRealtime()
        note("COMMAND START: $name")
        val timer = watchdog.schedule({
            note("COMMAND TIMEOUT: $name (8 seconds)")
            thread.interrupt()
        }, 8, TimeUnit.SECONDS)
        return try {
            val value = block()
            note("COMMAND OK: $name duration=${android.os.SystemClock.elapsedRealtime()-begin}ms")
            Result.success(value)
        } catch (e: Exception) {
            val error = commandError(e)
            val message = (error?.message ?: e.message.orEmpty()).replace(Regex("[\\r\\n]"), " ").take(200)
            note("COMMAND FAILED: $name duration=${android.os.SystemClock.elapsedRealtime()-begin}ms type=${e.javaClass.simpleName} code=${error?.errorId} message=$message stack=${e.stackTrace.firstOrNull()}")
            Result.failure(e)
        } finally {
            timer.cancel(false)
            Thread.interrupted()
        }
    }

    private fun snapshot(client: LocalTeamspeakClientSocket): Snapshot {
        if (listDenied) {
            if (now() >= rosterRetryAt && now() - rosterAt >= 30000L) {
                rosterAt = now()
                val roster = command("clientlist roster") { client.listClients().toList() }
                if (roster.isSuccess) {
                    val users = roster.getOrThrow()
                    val ids = users.map { it.id }.toSet()
                    eventLocations.keys.filter { it !in ids }.forEach { eventLocations.remove(it); directory.leave(it) }
                    users.forEach { saveClient(it.id, it.map); eventLocations[it.id] = it.channelId }
                    fullRoster = true
                } else { fullRoster = false; rosterRetryAt = now() + 120000L }
            }
            return eventSnapshot()
        }
        note("Snapshot start, state=${client.state}")
        val channels = command("channellist") { client.listChannels().map { Channel(it.id, it.name) } }
        val users = command("clientlist") { client.listClients().toList() }
        channels.getOrNull()?.forEach { eventChannels[it.id] = it }
        users.getOrNull()?.forEach { saveClient(it.id, it.map); eventLocations[it.id] = it.channelId }
        val active = users.getOrNull()?.firstOrNull { it.id == client.clientId }?.channelId
        val warning = listOfNotNull(
            if (channels.isFailure) "Kanalliste utilgjengelig" else null,
            if (users.isFailure) "Brukerliste utilgjengelig" else null
        ).joinToString("; ").ifEmpty { null }
        cached = Snapshot(channels.getOrNull() ?: cached.channels, active ?: cached.activeId,
            users.getOrNull()?.filter { it.channelId == active }?.map { it.nickname } ?: emptyList(), warning)
        if (channels.isFailure && users.isFailure) { listDenied = true; note("List polling suspended for this connection") }
        note("Snapshot complete: channels=${cached.channels.size}, users=${cached.users.size}, active=${cached.activeId}")
        return eventSnapshot()
    }

    fun switchChannel(id: Int, result: (Result<Snapshot>) -> Unit) {
        worker.execute {
            result(runCatching {
                val client = requireConnected()
                check(eventChannels[id]?.decorative != true) { "Dette er en skillelinje" }
                move(id, client).getOrThrow()
                ownChannel = id
                audio?.clearSpeaker()
                eventSnapshot()
            })
        }
    }

    fun refresh(result: (Result<Snapshot>) -> Unit) {
        worker.execute { result(runCatching { advertiseDiagnosticCapability(); snapshot(requireConnected()) }) }
    }

    fun connect(profile: TeamSpeakTestProfile, password: String,
                result: (Result<Snapshot>) -> Unit) {
        sensitivePassword = password
        note("LOGIN_ATTEMPT")
        val approvedHosts = setOf("ts.veiensvenner.no", "veiensvenner.no")
        if (profile.host.lowercase().trimEnd('.') !in approvedHosts) {
            note("EXTERNAL_SERVER host=${profile.host.take(253)} port=${profile.port} app=${BuildConfig.VERSION_NAME}")
        }
        DiagnosticJournal.requestUpload(context)
        worker.execute {
            val outcome = runCatching {
                socket?.close()
                socket = null
                note("NETWORK initial: ${networkSummary()}")
                if (!networkCallbackRegistered) { runCatching { connectivity.registerDefaultNetworkCallback(networkCallback); networkCallbackRegistered = true }.onFailure { note("NETWORK callback error: ${it.javaClass.simpleName}") } }
                note("Loading local identity")
                val identity = if (identityFile.exists()) {
                    identityFile.inputStream().use { LocalIdentity.read(it) }
                } else {
                    LocalIdentity.generateNew(8).also { identity ->
                        val temporary = File(identityFile.parentFile, identityFile.name + ".tmp")
                        identity.save(temporary)
                        check(temporary.renameTo(identityFile)) { "Could not save TS identity" }
                    }
                }
                note("Identity ready")
                val client = LocalTeamspeakClientSocket()
                client.addListener(object : com.github.manevolent.ts3j.event.TS3Listener {
                    override fun onTextMessage(e: com.github.manevolent.ts3j.event.TextMessageEvent) {
                        if (e.invokerId == client.clientId) return
                        val parsed = DiagnosticPeerProtocol.parse(e.message) ?: return
                        when (parsed) {
                            is DiagnosticPeerMessage.Request -> {
                                val channel = ownChannel ?: eventLocations[client.clientId] ?: return
                                if (e.map["targetmode"] != "1" || e.map["target"]?.toIntOrNull() != client.clientId ||
                                    parsed.event.channelId != channel ||
                                    eventLocations[e.invokerId]?.takeIf { it == channel } == null ||
                                    !RemoteDiagnostics.eligibleSynchronizedReceiver(context)
                                ) return
                                logIssueSpeaker()
                                DiagnosticJournal.markPeerIssue(context, parsed.event.id, parsed.event.markedAt) { saved ->
                                    if (saved && !closing && connected()) worker.execute {
                                        command("DIAGNOSTIC_ACK") { requireConnected().sendPrivateMessage(e.invokerId,
                                            DiagnosticPeerProtocol.ack(parsed.event.id)) }
                                            .onFailure { note("DIAGNOSTIC_ACK failed type=${it.javaClass.simpleName}") }
                                    }
                                }
                            }
                            is DiagnosticPeerMessage.Ack -> {
                                if (e.map["targetmode"] != "1") return
                                val accepted = diagnosticPeers.acknowledge(parsed.id, e.invokerId,
                                    eventLocations[e.invokerId], android.os.SystemClock.elapsedRealtime())
                                if (!accepted) note("DIAGNOSTIC_COORDINATION ackIgnored id=${parsed.id}")
                            }
                        }
                    }
                    override fun onChannelList(e: com.github.manevolent.ts3j.event.ChannelListEvent) {
                        saveChannel(e.channelId, e.map)
                        note("EVENT channel id=${e.channelId} name=${eventChannels[e.channelId]?.name} locked=${eventChannels[e.channelId]?.locked}")
                    }
                    override fun onChannelCreate(e: com.github.manevolent.ts3j.event.ChannelCreateEvent) {
                        saveChannel(e.channelId, e.map)
                    }
                    override fun onChannelEdit(e: com.github.manevolent.ts3j.event.ChannelEditedEvent) {
                        saveChannel(e.channelId, e.map)
                    }
                    override fun onChannelMoved(e: com.github.manevolent.ts3j.event.ChannelMovedEvent) {
                        e.map["cid"]?.toIntOrNull()?.let { saveChannel(it, e.map) }
                    }
                    override fun onChannelDeleted(e: com.github.manevolent.ts3j.event.ChannelDeletedEvent) {
                        e.map["cid"]?.toIntOrNull()?.let { eventChannels.remove(it) }
                    }
                    override fun onClientJoin(e: com.github.manevolent.ts3j.event.ClientJoinEvent) {
                        saveClient(e.clientId, e.map, true)
                        e.map["client_unique_identifier"]?.takeIf { it.isNotBlank() }?.let { eventUids[e.clientId] = it; restoreUserMute(e.clientId) }
                        eventLocations[e.clientId] = e.clientTargetId
                        if (e.clientId == client.clientId) ownChannel = e.clientTargetId
                        note("EVENT client join id=${e.clientId} channel=${e.clientTargetId}")
                    }
                    override fun onDisconnected(e: com.github.manevolent.ts3j.event.DisconnectedEvent) {
                        note("EVENT disconnected intentional=$closing reason=${e.map["reasonid"]} message=${e.map["reasonmsg"]}")
                        audio?.close()
                        fullRoster = false
                        DiagnosticJournal.requestUpload(context)
                    }
                    override fun onClientMoved(e: com.github.manevolent.ts3j.event.ClientMovedEvent) {
                        note("EVENT move client=${e.clientId} target=${e.targetChannelId}")
                        eventLocations[e.clientId] = e.targetChannelId
                        directory.update(e.clientId, channel = e.targetChannelId)
                        if (e.clientId == client.clientId) { ownChannel = e.targetChannelId; audio?.clearSpeaker() }
                    }
                    override fun onClientLeave(e: com.github.manevolent.ts3j.event.ClientLeaveEvent) {
                        eventLocations.remove(e.clientId)
                        capablePeers.remove(e.clientId)
                        capabilityProbeAt.remove(e.clientId)
                        directory.leave(e.clientId); eventUids.remove(e.clientId); audio?.removeUser(e.clientId)
                    }
                    override fun onClientChanged(e: com.github.manevolent.ts3j.event.ClientUpdatedEvent) {
                        saveClient(e.clientId, e.map)
                        e.map["client_unique_identifier"]?.takeIf { it.isNotBlank() }?.let { eventUids[e.clientId] = it; restoreUserMute(e.clientId) }
                    }
                })
                val protocolError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
                fun describe(e: Throwable) {
                    var cause: Throwable? = e
                    repeat(8) {
                        val current = cause ?: return
                        var message = current.message.orEmpty()
                        if (password.isNotEmpty()) message = message.replace(password, "[redacted]")
                        // Never expose raw commands, long encoded values or credential fields.
                        message = message.replace(Regex("(?i)(password|secret|token|private.?key|identity|alpha|beta|omega|proof|license)\\s*[=:]\\s*\\S+"), "[redacted]")
                            .replace(Regex("[A-Za-z0-9+/=_-]{32,}"), "[redacted]")
                            .replace(Regex("[\\r\\n]"), " ").take(240)
                        note("Cause: ${current.javaClass.name}: $message at ${current.stackTrace.firstOrNull() ?: "unknown"}")
                        cause = current.cause
                    }
                }
                client.setExceptionHandler { e ->
                    protocolError.compareAndSet(null, e)
                    describe(e)
                    note("NETWORK at protocol error: ${networkSummary()}")
                }
                try {
                    client.setIdentity(identity)
                    client.setNickname(profile.nickname)
                    val addresses = java.net.InetAddress.getAllByName(profile.host)
                    note("DNS candidates: " + addresses.joinToString { it.hostAddress ?: "unknown" })
                    val ipv4 = addresses.firstOrNull { it is java.net.Inet4Address }
                        ?: throw java.net.UnknownHostException("No IPv4 address found")
                    val address = InetSocketAddress(ipv4, profile.port)
                    note("IPv4-only diagnostic test")
                    note("DNS resolved: ${address.address.hostAddress}:${address.port}")
                    val observer = Executors.newSingleThreadScheduledExecutor()
                    var lastState = ""
                    val connectionThread = Thread.currentThread()
                    val connectingSeen = java.util.concurrent.atomic.AtomicBoolean(false)
                    observer.scheduleAtFixedRate({
                        val state = client.state.toString()
                        if (state != lastState) { lastState = state; note("Protocol state: $state") }
                        if (state == "CONNECTING" || state == "RETRIEVING_DATA") connectingSeen.set(true)
                        if (state == "DISCONNECTED" && (connectingSeen.get() || protocolError.get() != null)) {
                            note("Handshake ended before CONNECTED")
                            connectionThread.interrupt()
                        }
                    }, 0, 200, TimeUnit.MILLISECONDS)
                    try { client.connect(address, if (password.isEmpty()) "" else com.github.manevolent.ts3j.util.Ts3Crypt.hashPassword(password), 30000L) }
                    finally {
                        observer.shutdownNow()
                        Thread.interrupted()
                    }
                    note("Handshake completed, state=${client.state}; returning connection before channel queries")
                    socket = client
                    transportDiagnosticsTask = watchdog.scheduleAtFixedRate({
                        val sample = runCatching {
                            client.javaClass.getMethod("getTransportDiagnostics").invoke(client) as String
                        }.getOrElse { "udpDiagnosticsUnavailable=1" }
                        note("TS3J_TRANSPORT $sample")
                        pollDiagnosticCapability()
                    }, 10, 10, TimeUnit.SECONDS)
                    command("channelsubscribeall") { client.subscribeAll() }
                    runCatching {
                        RadioAudio(::note) { context.resources.openRawResource(R.raw.oktodrive_break).use { it.readBytes() } }.also { audio = it; it.identifySpeaker = ::describeSpeaker; it.attach(client); eventUids.keys.forEach(::restoreUserMute); updateWaitingRoom() }
                    }.onFailure { note("Audio initialization failed: ${it.javaClass.simpleName}"); audio?.close(); audio = null }
                    RemoteDiagnostics.connected(context)
                    DiagnosticJournal.reportHardware(context)
                    advertiseDiagnosticCapability()
                    pollDiagnosticCapability()
                    eventSnapshot()
                } catch (e: Exception) {
                    note("Connection failed: ${e.javaClass.simpleName}")
                    if (protocolError.get() == null) describe(e)
                    runCatching { client.close() }
                    throw e
                }
            }
            note(if (outcome.isSuccess) "LOGIN_SUCCESS" else "LOGIN_FAILURE type=${outcome.exceptionOrNull()?.javaClass?.simpleName}")
            DiagnosticJournal.requestUpload(context)
            result(outcome)
        }
    }

    private val closeCallbacks = mutableListOf<() -> Unit>()
    private var closed = false

    fun close(done: (() -> Unit)? = null) {
        synchronized(this) {
            if (closed) {
                done?.invoke()
                return
            }
            if (done != null) closeCallbacks.add(done)
            if (closing) return
            closing = true
        }
        audio?.release()
        worker.execute {
            try {
                note("DISCONNECT intentional=true requested")
                audio?.close()
                audio = null
                command("disconnect") { socket?.disconnect() }
                runCatching { socket?.close() }
                socket = null
                note("Disconnected")
                DiagnosticJournal.requestUpload(context)
            } finally {
                if (networkCallbackRegistered) {
                    runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
                    networkCallbackRegistered = false
                }
                transportDiagnosticsTask?.cancel(false)
                transportDiagnosticsTask = null
                watchdog.shutdownNow()
                val callbacks = synchronized(this) {
                    closed = true
                    closeCallbacks.toList().also { closeCallbacks.clear() }
                }
                callbacks.forEach { runCatching { it() } }
            }
        }
        worker.shutdown()
    }
}
