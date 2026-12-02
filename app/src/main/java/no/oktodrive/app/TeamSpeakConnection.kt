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

    fun connect(profile: TeamSpeakTestProfile, password: String,
                result: (Result<List<String>>) -> Unit) {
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
                client.setExceptionHandler { e -> note("Protocol error: " + e.javaClass.name + " at " + (e.stackTrace.firstOrNull()?.toString() ?: "unknown")) }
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
                    observer.scheduleAtFixedRate({
                        val state = client.state.toString()
                        if (state != lastState) { lastState = state; note("Protocol state: $state") }
                    }, 0, 200, TimeUnit.MILLISECONDS)
                    try { client.connect(address, password, 30000L) }
                    finally { observer.shutdownNow() }
                    note("Handshake completed; requesting channels")
                    val channels = client.listChannels().map { it.toString() }
                    note("Channels received: ${channels.size}")
                    socket = client
                    channels
                } catch (e: Exception) {
                    note("Connection failed: ${e.javaClass.simpleName}")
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
