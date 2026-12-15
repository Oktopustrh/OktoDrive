package no.oktodrive.app

/** Suppress delayed duplicate vendor/key events for the same physical AFK press. */
internal class AfkActionGate(private val intervalMs: Long = 1200L) {
    private var lastAccepted: Long? = null
    fun accept(now: Long): Boolean {
        val previous = lastAccepted
        if (previous != null && now - previous in 0 until intervalMs) return false
        lastAccepted = now
        return true
    }
}

/** Only a confirmed transition from AFK to a real voice channel can clear local AFK. */
internal fun shouldRecoverExternalAfkMove(
    muted: Boolean, pending: Boolean, previousName: String?, nextName: String?,
    changedChannel: Boolean, nextDecorative: Boolean
): Boolean = muted && !pending && changedChannel && !nextDecorative &&
    previousName?.trim()?.equals("AFK", ignoreCase = true) == true &&
    !nextName.isNullOrBlank() && !nextName.trim().equals("AFK", ignoreCase = true)
