package no.oktodrive.app

import org.junit.Assert.*
import org.junit.Test

class LastSpeakerNameTest {
    @Test fun delayedNameArrivesWithoutAnotherVoicePacket() {
        val label = LastSpeakerName()
        assertEquals("Klient 430", label.update(430, "session:1", "Klient 430"))
        assertEquals("Odd Skaset (B8000)", label.update(430, "session:1", "Odd Skaset (B8000)"))
        assertEquals("Odd Skaset (B8000)", label.update(430, "session:1", "Klient 430"))
    }
    @Test fun reusedClientIdAndNewSessionNeverShowPreviousPerson() {
        val label = LastSpeakerName()
        label.update(430, "session:1", "Odd")
        assertEquals("Klient 430", label.update(430, "session:2", "Klient 430"))
        label.update(430, "session:2", "Tone")
        assertEquals("Klient 430", label.update(430, "new-session:1", "Klient 430"))
    }
    @Test fun clearRemovesReleasedSpeaker() {
        val label = LastSpeakerName()
        label.update(430, "session:1", "Odd")
        label.clear()
        assertEquals("Klient 430", label.update(430, "session:1", "Klient 430"))
    }
}
