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
