package dev.devicecontrol.app.scripts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** dc.serverUrl() 的规范化规则（与 WsClient.wsUrl 同口径）。 */
class ScriptServerUrlTest {
    @Test
    fun `http becomes ws`() {
        assertEquals("ws://10.0.0.5:8000", ScriptServerUrl.toWsOrigin("http://10.0.0.5:8000"))
    }

    @Test
    fun `https becomes wss`() {
        assertEquals("wss://api.example.com", ScriptServerUrl.toWsOrigin("https://api.example.com"))
    }

    @Test
    fun `ws and wss pass through unchanged`() {
        assertEquals("ws://host:9000", ScriptServerUrl.toWsOrigin("ws://host:9000"))
        assertEquals("wss://host", ScriptServerUrl.toWsOrigin("wss://host"))
    }

    @Test
    fun `trailing slashes are stripped`() {
        assertEquals("ws://host:8000", ScriptServerUrl.toWsOrigin("http://host:8000/"))
        assertEquals("wss://host", ScriptServerUrl.toWsOrigin("https://host///"))
    }

    @Test
    fun `legacy credential path suffix is stripped`() {
        assertEquals("wss://host", ScriptServerUrl.toWsOrigin("https://host/mcp/device-control"))
    }

    @Test
    fun `bare host defaults to ws like the pairing flow`() {
        assertEquals("ws://192.168.1.10:8000", ScriptServerUrl.toWsOrigin("192.168.1.10:8000"))
    }

    @Test
    fun `empty and blank credentials yield empty string`() {
        assertEquals("", ScriptServerUrl.toWsOrigin(null))
        assertEquals("", ScriptServerUrl.toWsOrigin(""))
        assertEquals("", ScriptServerUrl.toWsOrigin("   "))
        assertEquals("", ScriptServerUrl.toWsOrigin("/"))
    }

    @Test
    fun `unknown scheme yields empty string instead of guessing`() {
        assertEquals("", ScriptServerUrl.toWsOrigin("ftp://host:21"))
    }
}
