package de.zimmerkamera

import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar

class LogicTest {
    @Test fun passtZurWebseite() {
        val c = Crypto("ABCDEFGHJKLM")
        assertEquals("zk3de3a9cdc8aed1f8047926abec238221", c.camId)
        assertEquals("{\"k\":\"hello\",\"x\":\"ä\"}", c.open("v1", c.camId, "BwcHBwcHBwcHBwcHmjqjCTtd56KKjXuPehvJgj+KlZ/uQNWdKroRFJP/cQZUBHqclzs="))
        assertEquals("hallo", c.open("a", "b", c.seal("a", "b", "hallo")))
        try { c.open("x", "b", c.seal("a", "b", "hallo")); fail() } catch (_: java.security.GeneralSecurityException) {}
    }
    private fun at(day: Int, h: Int, m: Int) = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, day, h, m) }   // 21.12.2026 = Montag
    @Test fun zeitplan() {
        val werktag = Plan(31, 480, 960, false, false)
        assertTrue(werktag.active(at(21, 8, 0))); assertFalse(werktag.active(at(21, 16, 0))); assertFalse(werktag.active(at(26, 10, 0)))
        val nacht = Plan(1, 1320, 360, false, false)
        assertTrue(nacht.active(at(21, 23, 0))); assertTrue(nacht.active(at(22, 5, 59))); assertFalse(nacht.active(at(22, 23, 0))); assertFalse(nacht.active(at(21, 5, 0)))
    }
}
