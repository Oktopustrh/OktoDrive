package no.oktodrive.app

import android.content.Context
import com.github.manevolent.ts3j.identity.LocalIdentity
import com.github.manevolent.ts3j.protocol.socket.client.LocalTeamspeakClientSocket
import java.net.InetSocketAddress
import java.io.File
import java.util.concurrent.Executors

/** Control-plane prototype. Voice is not enabled by this adapter. */
internal class TeamSpeakConnection(context: Context) {
    private val identityFile = File(context.noBackupFilesDir, "ts-test-identity.ini")
    private val worker = Executors.newSingleThreadExecutor()
    private var socket: LocalTeamspeakClientSocket? = null

    fun connect(profile: TeamSpeakTestProfile, password: String,
                result: (Result<List<String>>) -> Unit) {
        worker.execute {
            val outcome = runCatching {
                socket?.close()
                socket = null
                val identity = if (identityFile.exists()) {
                    identityFile.inputStream().use { LocalIdentity.read(it) }
                } else {
                    LocalIdentity.generateNew(8).also { identity ->
                        val temporary = File(identityFile.parentFile, identityFile.name + ".tmp")
                        identity.save(temporary)
                        check(temporary.renameTo(identityFile)) { "Could not save TS identity" }
                    }
                }
                val client = LocalTeamspeakClientSocket()
                try {
                    client.setIdentity(identity)
                    client.setNickname(profile.nickname)
                    val address = InetSocketAddress(profile.host, profile.port)
                    require(!address.isUnresolved) { "Server DNS lookup failed" }
                    client.connect(address, password, 15000L)
                    val channels = client.listChannels().map { it.toString() }
                    socket = client
                    channels
                } catch (e: Exception) {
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
