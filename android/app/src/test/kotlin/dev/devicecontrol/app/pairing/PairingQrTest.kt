package dev.devicecontrol.app.pairing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * 扫码配对二维码契约：`ailubricant://pair?v=1&server=<urlencoded>&code=<code>`。
 * 纯 JVM 测试（PairingQr 不碰 android.*）。
 */
class PairingQrTest {
    @Test
    fun `parses the canonical payload`() {
        val p = PairingQr.parse("ailubricant://pair?v=1&server=http%3A%2F%2F10.0.0.2%3A8001&code=abcd-efgh")
        assertEquals("http://10.0.0.2:8001", p?.server)
        assertEquals("ABCDEFGH", p?.code)
    }

    @Test
    fun `unencoded server and https are accepted`() {
        val p = PairingQr.parse("ailubricant://pair?v=1&server=https://dev.example.com:8443&code=ABCD1234")
        assertEquals("https://dev.example.com:8443", p?.server)
        assertEquals("ABCD1234", p?.code)
    }

    @Test
    fun `parameter order and extra parameters do not matter`() {
        val p = PairingQr.parse("ailubricant://pair?code=ABCD1234&server=http://h:1&v=1&note=hello")
        assertEquals("http://h:1", p?.server)
        assertEquals("ABCD1234", p?.code)
    }

    @Test
    fun `trailing slash on server and trailing slash before query are tolerated`() {
        val p = PairingQr.parse("ailubricant://pair/?server=http%3A%2F%2Fh%3A1%2F&code=ABCD1234&v=1")
        assertEquals("http://h:1", p?.server)
    }

    @Test
    fun `scheme and host are case insensitive`() {
        val p = PairingQr.parse("AILUBRICANT://PAIR?v=1&server=http://h:1&code=ABCD1234")
        assertEquals("ABCD1234", p?.code)
    }

    @Test
    fun `version may be omitted but an unknown version is rejected`() {
        assertEquals("ABCD1234", PairingQr.parse("ailubricant://pair?server=http://h:1&code=ABCD1234")?.code)
        assertNull(PairingQr.parse("ailubricant://pair?v=2&server=http://h:1&code=ABCD1234"))
    }

    @Test
    fun `wrong scheme or host is rejected`() {
        assertNull(PairingQr.parse("https://pair?v=1&server=http://h:1&code=ABCD1234"))
        assertNull(PairingQr.parse("ailubricant://pairing?v=1&server=http://h:1&code=ABCD1234"))
        assertNull(PairingQr.parse("ailubricant://other?v=1&server=http://h:1&code=ABCD1234"))
    }

    @Test
    fun `missing or non-http server is rejected`() {
        assertNull(PairingQr.parse("ailubricant://pair?v=1&code=ABCD1234"))
        assertNull(PairingQr.parse("ailubricant://pair?v=1&server=&code=ABCD1234"))
        assertNull(PairingQr.parse("ailubricant://pair?v=1&server=ws%3A%2F%2Fh%3A1&code=ABCD1234"))
        assertNull(PairingQr.parse("ailubricant://pair?v=1&server=http%3A%2F%2F&code=ABCD1234"))
    }

    @Test
    fun `code must normalize to eight characters`() {
        assertNull(PairingQr.parse("ailubricant://pair?v=1&server=http://h:1&code=ABCD123"))
        assertNull(PairingQr.parse("ailubricant://pair?v=1&server=http://h:1&code="))
        assertNull(PairingQr.parse("ailubricant://pair?v=1&server=http://h:1&code=ABCD-123-45"))
        // 非字母数字混入会被剥掉，剩下的仍要正好 8 位。
        assertEquals("ABCD1234", PairingQr.parse("ailubricant://pair?v=1&server=http://h:1&code=AB CD_1234")?.code)
    }

    @Test
    fun `plain text or unrelated urls are rejected`() {
        assertNull(PairingQr.parse("hello world"))
        assertNull(PairingQr.parse("http://example.com"))
        assertNull(PairingQr.parse(""))
    }

    @Test
    fun `normalizeCode matches the server alphabet rule`() {
        assertEquals("ABCDEFGH", PairingQr.normalizeCode("abcd-efgh"))
        assertEquals("A1B2C3D4", PairingQr.normalizeCode(" a1b2 c3d4 "))
    }
}
