package app.brix.streaming.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

/** Аудит 09.11, О1: в лог должен уходить хост, а не адрес с токеном. */
class LogRedactionTest {

    @Test
    fun `в лог попадает только хост и порт`() {
        assertEquals(
            "widget.donationalerts.com",
            hostForLog("https://widget.donationalerts.com/alert/TOKEN123?token=SECRET"),
        )
        assertEquals(
            "example.com:8443",
            hostForLog("http://example.com:8443/path?x=1#frag"),
        )
        assertEquals("not-a-url", hostForLog("not-a-url/path?secret=1"))
    }

    @Test
    fun `userinfo и хвост адреса не утекают`() {
        assertEquals("host:443", hostForLog("https://user:pass@host:443/a/b"))
    }

    @Test
    fun `пустой адрес не роняет лог`() {
        assertEquals("<empty>", hostForLog(""))
        assertEquals("<empty>", hostForLog("   "))
        assertEquals("<empty>", hostForLog("https:///path"))
    }
}
