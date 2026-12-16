package no.oktodrive.app

/** Timing diagnostics for local audio handoff. Not part of the transmit gate. */
internal object PttSendHealth {
    const val FIRST_HANDOFF_TIMEOUT_MS = 300L
    private const val HANDOFF_DROPOUT_MS = 150L

    fun faultAt(now: Long, startedAt: Long, lastHandoffAt: Long): String? = when {
        lastHandoffAt == 0L && now - startedAt >= FIRST_HANDOFF_TIMEOUT_MS ->
            "PTT technical fault: no voice-send within ${FIRST_HANDOFF_TIMEOUT_MS}ms"
        lastHandoffAt > 0L && now - lastHandoffAt >= HANDOFF_DROPOUT_MS ->
            "PTT technical fault: voice-send dropout during held PTT"
        else -> null
    }
}
