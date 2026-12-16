package no.oktodrive.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PttSendHealthTest {
    @Test fun firstHandoffHasThreeHundredMilliseconds() {
        assertNull(PttSendHealth.faultAt(now = 1150, startedAt = 1000, lastHandoffAt = 0))
        assertNull(PttSendHealth.faultAt(now = 1299, startedAt = 1000, lastHandoffAt = 0))
        assertEquals("PTT technical fault: no voice-send within 300ms",
            PttSendHealth.faultAt(now = 1300, startedAt = 1000, lastHandoffAt = 0))
    }

    @Test fun successfulHandoffAvoidsStartupFaultAndDropoutThresholdIsUnchanged() {
        assertNull(PttSendHealth.faultAt(now = 1300, startedAt = 1000, lastHandoffAt = 1280))
        assertNull(PttSendHealth.faultAt(now = 1429, startedAt = 1000, lastHandoffAt = 1280))
        assertEquals("PTT technical fault: voice-send dropout during held PTT",
            PttSendHealth.faultAt(now = 1430, startedAt = 1000, lastHandoffAt = 1280))
    }
}
