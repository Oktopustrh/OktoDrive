package no.oktodrive.app

internal object TxEncoderPolicy {
    fun normalizedBitrate(value: Int): Int = value.coerceIn(16000, 48000)
    fun shouldPreinitialize(running: Boolean, talking: Boolean, breakSending: Boolean): Boolean =
        running && !talking && !breakSending
    fun shouldRecreateForResetFailure(resetSupported: Boolean, resetApplied: Boolean): Boolean =
        resetSupported && !resetApplied
}
