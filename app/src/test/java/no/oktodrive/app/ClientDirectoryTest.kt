package no.oktodrive.app
import org.junit.Assert.*
import org.junit.Test
class ClientDirectoryTest {
    @Test fun sameUidRejoiningWithPartialFieldsKeepsName() {
        val d = ClientDirectory()
        d.update(430, "Odd Skaset B8000", "a", 1, 0)
        d.leave(430)
        d.update(430, uid = "a", channel = 2, newPresence = true)
        assertEquals("Odd Skaset B8000", d.name(430))
        assertEquals(1, d.count(2))
    }
    @Test fun retainsNameAcrossBlankUpdatesAndLeave() {
        val d=ClientDirectory();d.update(430,"Odd Skaset B8000","a",1,0)
        d.update(430,"Klient 430");d.update(430,"");d.leave(430)
        assertEquals("Odd Skaset B8000",d.name(430));assertEquals(0,d.count())
    }
    @Test fun clientIdReuseDoesNotLeakOldNameOrUid() {
        val d=ClientDirectory();d.update(430,"Odd","a",1,0);d.leave(430)
        d.update(430,uid="b",channel=2,type=0,newPresence=true)
        assertNull(d.name(430));assertEquals("b",d.uid(430))
    }
    @Test fun countsAfkButExcludesQueryAndIdentifiedBots() {
        val d=ClientDirectory();d.update(1,"Odd","a",1,0);d.update(2,"Tone","b",99,0)
        d.update(3,"query","c",1,1);d.update(4,"SinusBot","d",1,0,true)
        assertEquals(2,d.count());assertEquals(1,d.count(99));assertEquals(1,d.count(1))
        d.update(5,"Unknown",channel=1);assertNull(d.count());assertNull(d.count(1))
    }
}
