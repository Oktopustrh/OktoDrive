package no.oktodrive.app

internal object DiagnosticIssueRetention {
    fun prune(files: List<java.io.File>, maximumFiles: Int, maximumBytes: Long) {
        var bytes = 0L
        files.sortedByDescending { it.lastModified() }.forEachIndexed { index, file ->
            bytes += file.length()
            if (index >= maximumFiles || bytes > maximumBytes) file.delete()
        }
    }
}

internal data class DiagnosticPeerRequest(val id: String, val markedAt: Long, val channelId: Int)

internal object DiagnosticUploadPolicy {
    fun enabled(explicitConsent: Boolean?, legacyEndpoint: Boolean, hasToken: Boolean): Boolean =
        explicitConsent ?: (legacyEndpoint && hasToken)
    fun eligibleReceiver(enabled: Boolean, approved: Boolean): Boolean = enabled && approved
}

internal sealed class DiagnosticPeerMessage {
    data class Request(val event: DiagnosticPeerRequest) : DiagnosticPeerMessage()
    data class Ack(val id: String) : DiagnosticPeerMessage()
}

internal object DiagnosticPeerProtocol {
    private val idPattern = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    fun request(event: DiagnosticPeerRequest) =
        "OKTODIAG|1|R|${event.id}|${event.markedAt}|${event.channelId}"
    fun ack(id: String) = "OKTODIAG|1|A|$id"
    fun parse(value: String): DiagnosticPeerMessage? {
        if (value.length !in 16..160) return null
        val fields = value.split('|')
        if (fields.size < 4 || fields[0] != "OKTODIAG" || fields[1] != "1") return null
        val id = fields[3]
        if (!idPattern.matches(id)) return null
        return when (fields[2]) {
            "R" -> {
                if (fields.size != 6) return null
                val at = fields[4].toLongOrNull() ?: return null
                val channel = fields[5].toIntOrNull() ?: return null
                if (at <= 0 || channel < 0) return null
                DiagnosticPeerMessage.Request(DiagnosticPeerRequest(id, at, channel))
            }
            "A" -> if (fields.size == 4) DiagnosticPeerMessage.Ack(id) else null
            else -> null
        }
    }
}

internal class DiagnosticPeerCoordinator(
    private val maximum: Int = 5,
    private val timeoutMs: Long = 5000
) {
    private data class Event(
        val channelId: Int,
        val startedAt: Long,
        private val maximum: Int,
        private val timeoutMs: Long
    ) {
        private val receiverIds = LinkedHashSet<Int>()
        fun acknowledge(receiverId: Int, receiverChannel: Int?, now: Long): Boolean {
            if (receiverId < 0 || receiverChannel != channelId ||
                now - startedAt >= timeoutMs || receiverIds.size >= maximum ||
                !receiverIds.add(receiverId)
            ) return false
            return true
        }
        fun receivers(): List<Int> = receiverIds.toList()
    }

    private val events = LinkedHashMap<String, Event>()

    @Synchronized
    fun begin(id: String, channelId: Int, now: Long) {
        if (events.size >= 32) events.remove(events.keys.first())
        events[id] = Event(channelId, now, maximum, timeoutMs)
    }

    @Synchronized
    fun acknowledge(id: String, receiverId: Int, receiverChannel: Int?, now: Long): Boolean =
        events[id]?.acknowledge(receiverId, receiverChannel, now) == true

    @Synchronized
    @Suppress("UNUSED_PARAMETER")
    fun finish(id: String, now: Long): List<Int> {
        val event = events.remove(id) ?: return emptyList()
        return event.receivers()
    }
}
