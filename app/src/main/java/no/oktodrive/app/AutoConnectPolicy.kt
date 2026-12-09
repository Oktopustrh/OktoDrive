package no.oktodrive.app

internal object AutoConnectPolicy {
    fun shouldStart(enabled: Boolean, credentialsPresent: Boolean, activityRecreated: Boolean,
                    sessionWanted: Boolean): Boolean =
        enabled && credentialsPresent && (!activityRecreated || sessionWanted)

    fun retryable(error: Throwable): Boolean {
        val causes = generateSequence(error) { it.cause }.take(8).toList()
        // A server rejection needs user attention, not repeated login attempts.
        if (causes.any { it.javaClass.simpleName == "CommandException" || it is javax.net.ssl.SSLException ||
            it is java.security.cert.CertificateException }) return false
        return causes.any { it is java.io.IOException || it is java.util.concurrent.TimeoutException ||
            it is java.nio.channels.UnresolvedAddressException }
    }
}
