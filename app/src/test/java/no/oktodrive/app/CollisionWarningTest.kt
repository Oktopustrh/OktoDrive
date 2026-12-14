package no.oktodrive.app
import org.junit.Assert.*
import org.junit.Test
class CollisionWarningTest {
    @Test fun twoTonesOncePerOverlap() {
        val w = CollisionWarning()
        val frames = (0..8).map { w.frame(true, 1, true)!! }
        for (i in frames.indices) assertEquals(i in 0..2 || i in 6..8, frames[i].any { it != 0.toShort() })
        assertNull(w.frame(true, 1, true))
        assertNull(w.frame(true, 1, false))
        assertNotNull(w.frame(true, 1, true))
    }
    @Test fun releaseAndNewPttResetWarning() {
        val w = CollisionWarning()
        assertNotNull(w.frame(true, 1, true))
        assertNull(w.frame(false, 2, true))
        assertNotNull(w.frame(true, 3, true))
    }
}
