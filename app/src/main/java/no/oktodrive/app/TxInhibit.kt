package no.oktodrive.app

internal object TxInhibit {
    private const val REMOTE_ACTIVITY_MS = 450L

    fun normalBlocked(lastRemotePacketAt: Long?, now: Long, overrideUntil: Long): Boolean =
        lastRemotePacketAt != null &&
            now - lastRemotePacketAt < REMOTE_ACTIVITY_MS &&
            now >= overrideUntil

    fun retainsLocalTransmission(talking: Boolean): Boolean = talking
}
