package com.ethan.localagent.agent

import com.ethan.localagent.adb.AdbReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ToolsTest {
    @Test fun `adb replies end at the marker, not at the end of the stream`() {
        assertNull(AdbReply.parse("half an answ", "__EXIT="))
        assertNull(AdbReply.parse("out\n__EXIT=1", "__EXIT="))
        assertEquals(12 to "a\nb\n", AdbReply.parse("a\r\nb\r\n__EXIT=12__\r\n", "__EXIT="))
    }

    @Test fun `apps are found by the name people use`() {
        val apps = listOf("YouTube Music" to "com.google.android.apps.youtube.music", "YouTube" to "com.google.android.youtube", "Files" to "com.motorola.files", "My Files Pro" to "x.y")
        assertEquals("com.google.android.youtube", PhoneController.matchApp("youtube", apps))
        assertEquals("com.google.android.youtube", PhoneController.matchApp("YouTube app", apps))
        assertEquals("com.google.android.youtube", PhoneController.matchApp("com.android.youtube", apps))
        assertEquals("com.google.android.apps.youtube.music", PhoneController.matchApp("youtube music", apps))
        assertEquals("com.motorola.files", PhoneController.matchApp("motorola", apps))
        assertNull(PhoneController.matchApp("netflix", apps))
    }

    @Test fun `web pages become readable text`() {
        val html = "<html><head><title>x</title></head><body><nav>Menu</nav><h1>Hi</h1><p>a &amp; b &lt;c&gt;</p><script>evil()</script><ul><li>one</li></ul></body></html>"
        assertEquals("Hi\na & b <c>\n- one", WebTools.htmlToText(html))
        assertEquals("found", WebTools.searchText("event: message\ndata: {\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"found\"}]}}\n"))
    }

    @Test fun `the web tools stay off the local network`() {
        for (ip in listOf("127.0.0.1", "192.168.1.1", "10.0.0.2", "169.254.1.1", "100.100.1.1", "::1", "fd00::1")) assertTrue(ip, WebTools.isPrivate(InetAddress.getByName(ip)))
        for (ip in listOf("1.1.1.1", "100.10.0.1", "2606:4700::1111")) assertFalse(ip, WebTools.isPrivate(InetAddress.getByName(ip)))
    }

    @Test fun `write_file asks for the path before the text`() {
        val p = AGENT_TOOLS.first { it.name == "write_file" }.params.map { it.name }
        assertEquals("path", p.sorted().first())
    }
}
