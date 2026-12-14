package io.github.axon07.channelbox.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Whatever is pasted into the Xtream "Server" box, the server part is what's used. */
class NormalizeServerTest {
    @Test
    fun plain() {
        assertEquals("http://example.com:8080", normalizeServer("example.com:8080"))
        assertEquals("http://example.com:8080", normalizeServer("HTTP://Example.COM:8080/"))
        assertEquals("https://example.com/path", normalizeServer("https://example.com/path/"))
    }

    @Test
    fun wholeLinks() {
        assertEquals("http://example.com:8080", normalizeServer("http://example.com:8080/get.php?username=a&password=b&type=m3u_plus"))
        assertEquals("http://example.com:8080", normalizeServer("http://example.com:8080/player_api.php?username=a&password=b"))
        assertEquals("http://example.com", normalizeServer("http://example.com/xmltv.php?username=a&password=b"))
        assertEquals("http://example.com:8080", normalizeServer("http://example.com:8080/c/"))
    }
}
