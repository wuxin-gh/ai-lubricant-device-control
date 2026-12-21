package dev.devicecontrol.app.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * `onFailure` 异常 → 人话断开原因（随下次 register 的 device_info.last_error 上报）。
 *
 * 修复前 closeCode=-1 一律记「网络错误」，服务端重启（EOF/RST）与手机断网
 * 在网页上无法区分。这里钉住分类映射，防止回归成笼统文案。
 */
class FailureClassificationTest {
    @Test
    fun `server restart surfaces as server disconnect`() {
        assertEquals("服务端断开连接", classifyFailure(EOFException()))
        assertEquals("服务端断开连接", classifyFailure(SocketException("Connection reset")))
        // OkHttp 在服务端优雅关闭时也常给 "Socket closed"。
        assertEquals("服务端断开连接", classifyFailure(SocketException("Socket closed")))
    }

    @Test
    fun `unreachable server and bad address are distinct from generic network error`() {
        assertEquals(
            "连不上服务器（网络不可达或地址错误）",
            classifyFailure(ConnectException("Connection refused")),
        )
        assertEquals(
            "连不上服务器（网络不可达或地址错误）",
            classifyFailure(UnknownHostException("bad.host")),
        )
        assertEquals(
            "连不上服务器（网络不可达或地址错误）",
            classifyFailure(NoRouteToHostException("no route")),
        )
    }

    @Test
    fun `timeout covers network switch and missing pong`() {
        assertEquals("网络超时", classifyFailure(SocketTimeoutException("timeout")))
    }

    @Test
    fun `unknown throwable degrades to a labeled message`() {
        val msg = classifyFailure(IllegalStateException("boom"))
        assertTrue(msg.startsWith("网络错误"), "unexpected fallback: $msg")
        assertTrue("IllegalStateException" in msg, "fallback should name the class: $msg")
    }
}
