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
        if (trace.size < 100) trace.add("+${android.os.SystemClock.elapsedRealtime() - started} ms: $message")
    }
    @Synchronized fun diagnostics(): String = trace.joinToString("\n")
    private var socket: LocalTeamspeakClientSocket? = null
    data class Channel(val id: Int, val name: String)
    data class Snapshot(val channels: List<Channel>, val activeId: Int?, val users: List<String>, val warning: String? = null)

    private fun snapshot(client: LocalTeamspeakClientSocket): Snapshot {
        val channels = client.listChannels().map { Channel(it.id, it.name) }
        val users = runCatching { client.listClients().toList() }
        val active = users.getOrNull()?.firstOrNull { it.id == client.clientId }?.channelId
        return Snapshot(channels, active, users.getOrNull()?.filter { it.channelId == active }?.map { it.nickname } ?: emptyList(), if (users.isFailure) "Brukerliste ikke tilgjengelig" else null)
    }

    fun switchChannel(id: Int, result: (Result<Snapshot>) -> Unit) {
        worker.execute {
            result(runCatching {
                val client = checkNotNull(socket) { "Ikke tilkoblet" }
                client.joinChannel(id, "")
                snapshot(client)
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
                    note("Handshake completed; requesting channels")
                    val channels = snapshot(client)
                    note("Channels received: ${channels.channels.size}")
                    socket = client
                    channels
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
        worker.execute {
            runCatching { socket?.close() }
            socket = null
        }
        worker.shutdown()
    }
}
