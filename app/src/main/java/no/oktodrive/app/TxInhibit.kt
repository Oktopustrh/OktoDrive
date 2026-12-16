package no.oktodrive.app

internal object TxInhibit {
    private const val REMOTE_ACTIVITY_MS = 450L
    private const val BREAK_OVERRIDE_MS = 5000L

    internal enum class Decision { GRANTED, BLOCKED_REMOTE_BUSY }

    internal class Gate {
        private enum class Owner { NONE, REMOTE, LOCAL, BREAK }
        private var owner = Owner.NONE
        private var remoteActiveUntil = 0L
        private var breakOverrideUntil = 0L

        @Synchronized
        fun noteRemoteVoice(now: Long) {
            if (now + REMOTE_ACTIVITY_MS > remoteActiveUntil) remoteActiveUntil = now + REMOTE_ACTIVITY_MS
            if (owner != Owner.LOCAL && owner != Owner.BREAK) owner = Owner.REMOTE
        }

        @Synchronized
        fun requestNormalPtt(now: Long, inhibitEnabled: Boolean): Decision {
            if (!inhibitEnabled || now < breakOverrideUntil) {
                owner = Owner.LOCAL
                return Decision.GRANTED
            }
            if (owner != Owner.LOCAL && now < remoteActiveUntil) return Decision.BLOCKED_REMOTE_BUSY
            owner = Owner.LOCAL
            return Decision.GRANTED
        }

        @Synchronized
        fun startBreak() {
            owner = Owner.BREAK
            breakOverrideUntil = 0L
        }

        @Synchronized
        fun finishBreak(now: Long, success: Boolean) {
            if (owner == Owner.BREAK) owner = if (now < remoteActiveUntil) Owner.REMOTE else Owner.NONE
            if (success) breakOverrideUntil = now + BREAK_OVERRIDE_MS
        }

        @Synchronized
        fun releaseLocal(now: Long) {
            if (owner == Owner.LOCAL) owner = if (now < remoteActiveUntil) Owner.REMOTE else Owner.NONE
        }

        @Synchronized
        fun clear() {
            owner = Owner.NONE
            remoteActiveUntil = 0L
            breakOverrideUntil = 0L
        }
    }

    fun retainsLocalTransmission(talking: Boolean): Boolean = talking
}
