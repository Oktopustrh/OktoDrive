package no.oktodrive.app
import org.junit.Assert.*
import org.junit.Test
class TeamSpeakEngineTest {
    private class Transport:TeamSpeakTransport {var tx=false;override fun setTransmit(enabled:Boolean){tx=enabled};override fun setPlayback(enabled:Boolean){};override fun disconnect(){tx=false}}
    @Test fun muteAndConnectionLossRequireReleaseBeforeSendingAgain(){
        val t=Transport();val e=TeamSpeakEngine(t);e.onConnectionChanged(true);e.onPtt(true);assertTrue(t.tx)
        e.setMuted(true);assertFalse(t.tx);e.setMuted(false);e.onPtt(true);assertFalse(t.tx)
        e.onPtt(false);e.onPtt(true);assertTrue(t.tx);e.onConnectionChanged(false);assertFalse(t.tx)
        e.onConnectionChanged(true);e.onPtt(true);assertFalse(t.tx);e.onPtt(false);e.onPtt(true);assertTrue(t.tx)
        e.cancelPtt();assertFalse(t.tx)
    }
}
