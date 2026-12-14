package no.oktodrive.app
import org.junit.Assert.*
import org.junit.Test
class AfkActionGateTest {
    @Test fun delayedDuplicateCannotImmediatelyLeaveAfk() {
        val gate = AfkActionGate()
        assertTrue(gate.accept(0))
        assertFalse(gate.accept(161))
        assertFalse(gate.accept(900))
        assertTrue(gate.accept(1200))
    }
    @Test fun ignoredEventsDoNotExtendLockout() {
        val gate = AfkActionGate()
        assertTrue(gate.accept(100))
        assertFalse(gate.accept(1299))
        assertTrue(gate.accept(1300))
    }
    @Test fun externalAfkExitOnlyForConfirmedRealChannelMove() {
        assertTrue(shouldRecoverExternalAfkMove(true, false, "AFK", "Test", true, false))
        assertFalse(shouldRecoverExternalAfkMove(true, true, "AFK", "Test", true, false))
        assertFalse(shouldRecoverExternalAfkMove(false, false, "AFK", "Test", true, false))
        assertFalse(shouldRecoverExternalAfkMove(true, false, "Test", "Other", true, false))
        assertFalse(shouldRecoverExternalAfkMove(true, false, "AFK", null, true, false))
        assertFalse(shouldRecoverExternalAfkMove(true, false, "AFK", "Test", true, true))
        assertFalse(shouldRecoverExternalAfkMove(true, false, "AFK", "AFK", true, false))
        assertFalse(shouldRecoverExternalAfkMove(true, false, "AFK", "Test", false, false))
    }
}
