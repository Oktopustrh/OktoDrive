package no.oktodrive.app

internal object TxCaptureRecoveryPolicy {
    fun canStartPtt(
        running: Boolean,
        talking: Boolean,
        locallySilent: Boolean,
        connected: Boolean,
        recordingActive: Boolean,
        captureStopInProgress: Boolean
    ): Boolean = running && !talking && !locallySilent && connected && !recordingActive && !captureStopInProgress

    fun canStartBreak(
        running: Boolean,
        talking: Boolean,
        locallySilent: Boolean,
        connected: Boolean,
        cooldownPassed: Boolean,
        recordingActive: Boolean,
        captureStopInProgress: Boolean
    ): Boolean =
        running && !talking && !locallySilent && connected && cooldownPassed && !recordingActive && !captureStopInProgress

    fun shouldRequestAsyncStop(recordingActive: Boolean, captureThreadAlive: Boolean): Boolean =
        recordingActive || captureThreadAlive
}
