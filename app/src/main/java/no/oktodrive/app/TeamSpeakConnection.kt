package no.oktodrive.app

import android.content.Context
import com.github.manevolent.ts3j.identity.LocalIdentity
import com.github.manevolent.ts3j.protocol.socket.client.LocalTeamspeakClientSocket
import java.net.InetSocketAddress
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Control-plane prototype. Voice is not enabled by this adapter. */
internal class TeamSpeakConnection(context: Context) {
    private val identityFile = File(context.noBackupFilesDir, "ts-test-identity.ini")
    private val worker = Executors.newSingleThreadExecutor()
    private val trace = mutableListOf<String>()
    private val started = android.os.SystemClock.elapsedRealtime()
    @Synchronized private fun note(message: String) {
        if (trace.size >= 1000) trace.removeAt(0)
        trace.add("+${android.os.SystemClock.elapsedRealtime() - started} ms: $message")
    }
    @Synchronized fun diagnostics(): String = "OktoDrive TS 0.2.2 / Android ${android.os.Build.VERSION.SDK_INT}\n" + trace.joinToString("\n")
    @Volatile private var socket: LocalTeamspeakClientSocket? = null
    @Volatile private var audio: RadioAudio? = null
    fun pressPtt(): Boolean = audio?.press() == true
    fun releasePtt() { audio?.release() }
    private var listDenied = true
    private val eventChannels = java.util.concurrent.ConcurrentHashMap<Int, Channel>()
    private val eventUsers = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val eventLocations = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    @Volatile private var ownChannel: Int? = null
    fun speakerName(id: Int): String = eventUsers[id] ?: "Klient $id"
    fun voiceStatus(): Pair<Int, Long>? = audio?.voiceStatus()
    fun setVolume(value: Float) { audio?.gain = value }
    fun isTransmitting(): Boolean = audio?.isTransmitting() == true
    private fun eventSnapshot(): Snapshot {
        val active = ownChannel ?: socket?.let { eventLocations[it.clientId] } ?: cached.activeId
        return Snapshot(orderedChannels().ifEmpty { cached.channels }, active,
            eventLocations.filterValues { it == active }.keys.mapNotNull { eventUsers[it] }.sorted(),
            if (eventChannels.isEmpty() && cached.channels.isEmpty()) "Ingen kanaldata mottatt" else null)
    }
    data class Channel(val id: Int, val name: String, val parent: Int = 0, val order: Int = 0)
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
        eventChannels[id] = Channel(id, name, (fields["pid"] ?: fields["cpid"])?.toIntOrNull() ?: old?.parent ?: 0, fields["channel_order"]?.toIntOrNull() ?: old?.order ?: 0)
    }
    data class Snapshot(val channels: List<Channel>, val activeId: Int?, val users: List<String>, val warning: String? = null)

    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private var cached = Snapshot(emptyList(), null, emptyList(), "Henter kanaldata")
    private fun <T> command(name: String, block: () -> T): Result<T> {
        val thread = Thread.currentThread()
        note("COMMAND START: $name")
        val timer = watchdog.schedule({
            note("COMMAND TIMEOUT: $name (8 seconds)")
            thread.interrupt()
        }, 8, TimeUnit.SECONDS)
        return try {
            val value = block()
            note("COMMAND OK: $name")
            Result.success(value)
        } catch (e: Exception) {
            note("COMMAND FAILED: $name: ${e.javaClass.simpleName}; ${e.stackTrace.firstOrNull()}")
            Result.failure(e)
        } finally {
            timer.cancel(false)
            Thread.interrupted()
        }
    }

    private fun snapshot(client: LocalTeamspeakClientSocket): Snapshot {
        if (listDenied) return eventSnapshot()
        note("Snapshot start, state=${client.state}")
        val channels = command("channellist") { client.listChannels().map { Channel(it.id, it.name) } }
        val users = command("clientlist") { client.listClients().toList() }
        channels.getOrNull()?.forEach { eventChannels[it.id] = it }
        users.getOrNull()?.forEach { eventUsers[it.id] = it.nickname; eventLocations[it.id] = it.channelId }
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
                val client = checkNotNull(socket) { "Ikke tilkoblet" }
                command("clientmove channel=$id") { client.joinChannel(id, "") }.getOrThrow()
                ownChannel = id
                audio?.clearSpeaker()
                eventSnapshot()
            })
        }
    }

    fun refresh(result: (Result<Snapshot>) -> Unit) {
        worker.execute { result(runCatching { snapshot(checkNotNull(socket)) }) }
    }

    fun connect(profile: TeamSpeakTestProfile, password: String,
                result: (Result<Snapshot>) -> Unit) {
        worker.execute {
            val outcome = runCatching {
                socket?.close()
                socket = null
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
                    override fun onChannelList(e: com.github.manevolent.ts3j.event.ChannelListEvent) {
                        saveChannel(e.channelId, e.map)
                        note("EVENT channel id=${e.channelId}")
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
                        eventUsers[e.clientId] = e.clientNickname
                        eventLocations[e.clientId] = e.clientTargetId
                        if (e.clientId == client.clientId) ownChannel = e.clientTargetId
                        note("EVENT client join id=${e.clientId} channel=${e.clientTargetId}")
                    }
                    override fun onClientMoved(e: com.github.manevolent.ts3j.event.ClientMovedEvent) {
                        eventLocations[e.clientId] = e.targetChannelId
                        if (e.clientId == client.clientId) { ownChannel = e.targetChannelId; audio?.clearSpeaker() }
                    }
                    override fun onClientLeave(e: com.github.manevolent.ts3j.event.ClientLeaveEvent) {
                        eventLocations.remove(e.clientId)
                    }
                    override fun onClientChanged(e: com.github.manevolent.ts3j.event.ClientUpdatedEvent) {
                        e.map["client_nickname"]?.let { eventUsers[e.clientId] = it }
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
                    runCatching { RadioAudio(::note).also { audio = it; it.attach(client) } }.onFailure { note("Audio initialization failed: ${it.javaClass.simpleName}"); audio?.close(); audio = null }
                    eventSnapshot()
                } catch (e: Exception) {
                    note("Connection failed: ${e.javaClass.simpleName}")
                    if (protocolError.get() == null) describe(e)
                    runCatching { client.close() }
                    throw e
                }
            }
            result(outcome)
        }
    }

    fun close() {
        audio?.release()
        worker.execute {
            note("Disconnect requested")
            audio?.close(); audio = null
            command("disconnect") { socket?.disconnect() }
            runCatching { socket?.close() }
            socket = null
            note("Disconnected")
            watchdog.shutdownNow()
        }
        worker.shutdown()
    }
}
