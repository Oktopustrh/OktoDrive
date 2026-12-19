package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test

class OpusAssertionRecoveryTest {
    @Test fun retriesWithFreshEncoder() {
        var calls = 0
        var rebuilds = 0
        val events = mutableListOf<String>()
        val packet = recoverOpusAssertion(
            encode = { if (++calls == 1) throw AssertionError("SILK"); 42 },
            rebuild = { rebuilds++ },
            report = { events.add(it) }
        )
        assertEquals(42, packet)
        assertEquals(2, calls)
        assertEquals(1, rebuilds)
        assertTrue(events.any { it.contains("RECOVERED") })
    }

    @Test fun repeatedAssertionBecomesRecoverableException() {
        var calls = 0
        var rebuilds = 0
        val events = mutableListOf<String>()
        try {
            recoverOpusAssertion<Int>(
                encode = { calls++; throw AssertionError("SILK") },
                rebuild = { rebuilds++ },
                report = { events.add(it) }
            )
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(e.cause is AssertionError)
        }
        assertEquals(2, calls)
        assertEquals(1, rebuilds)
        assertTrue(events.any { it.contains("FATAL") })
    }
}
