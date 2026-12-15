package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test

class AutoConnectPolicyTest {
    @Test fun freshLaunchConnectsEvenAfterPreviousManualLogout() {
        assertTrue(AutoConnectPolicy.shouldStart(true, true, false, false))
    }
    @Test fun rotatingAfterManualLogoutDoesNotReconnect() {
        assertFalse(AutoConnectPolicy.shouldStart(true, true, true, false))
    }
    @Test fun disabledPreferenceOrMissingCredentialsPreventLogin() {
        assertFalse(AutoConnectPolicy.shouldStart(false, true, false, true))
        assertFalse(AutoConnectPolicy.shouldStart(true, false, false, true))
        assertTrue(AutoConnectPolicy.shouldStart(true, true, true, true))
    }
    @Test fun wrappedNetworkFailuresCanRetryButRejectedLoginAndTlsCannot() {
        class CommandException : java.io.IOException()
        assertTrue(AutoConnectPolicy.retryable(IllegalStateException(java.net.UnknownHostException())))
        assertTrue(AutoConnectPolicy.retryable(java.util.concurrent.TimeoutException()))
        assertFalse(AutoConnectPolicy.retryable(CommandException()))
        assertFalse(AutoConnectPolicy.retryable(javax.net.ssl.SSLHandshakeException("certificate")))
        assertFalse(AutoConnectPolicy.retryable(IllegalArgumentException("invalid server")))
    }
}
