package dev.devicecontrol.app.scripts

import dev.devicecontrol.core.accessibility.AccessibilityEventTap
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Rhino 沙箱 + 桥接层的语义测试。纯 JVM：Rhino 是纯 Java 引擎，单测里能完整
 * 执行脚本——这也是选 Rhino 而不是 quickjs-android 的核心收益之一。
 *
 * 注意：脚本用 IIFE 包装取值——`evaluateString` 是顶层语句，JS 顶层不允许 return。
 */
class RhinoScriptEngineTest {
    // ── 测试桩 ────────────────────────────────────────────────────────────────

    private class FakeOps : ScriptDeviceOps {
        var screenJson = """{"screen":{"w":1080,"h":2340},"tree":"#0 win"}"""
        var lastTapped: String? = null
        var foreground = """{"package":"com.tencent.mm"}"""

        override fun readScreenJson(): String = screenJson
        override fun screenshotJson(): String? = """{"format":"jpeg","w":700,"h":1500,"b64":"Zm9v"}"""

        override fun tap(
            x: Float,
            y: Float,
        ) {
            lastTapped = "tap $x,$y"
        }

        override fun tapNode(nodeId: String) {
            lastTapped = "node $nodeId"
        }

        override fun swipe(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            durationMs: Long,
        ) {
        }

        override fun typeText(text: String) = throw AssertionError("not expected in test")
        override fun setText(
            nodeId: String,
            text: String,
        ) = throw AssertionError("not expected in test")

        override fun accessibilityReady(): Boolean = throw AssertionError("not expected in test")
        override fun showKeyboard(): Boolean = throw AssertionError("not expected in test")
        override fun paste(
            text: String,
            nodeId: String?,
        ) = throw AssertionError("not expected in test")

        override fun pressKey(key: String) = throw AssertionError("not expected in test")
        override fun back() = throw AssertionError("not expected in test")
        override fun home() = throw AssertionError("not expected in test")

        override fun openApp(pkg: String) {
            lastTapped = "open $pkg"
        }

        override fun foregroundJson(): String = foreground
    }

    private class FakeSocketFactory : ScriptSocketFactory {
        val sockets = mutableListOf<FakeSocket>()

        class FakeSocket : ScriptSocket {
            val sent = mutableListOf<String>()
            var closed = false

            override fun send(text: String): Boolean {
                sent.add(text)
                return true
            }

            override fun close() {
                closed = true
            }
        }

        override fun connect(
            url: String,
            headers: Map<String, String>,
            listener: ScriptSocketListener,
        ): ScriptSocket {
            val socket = FakeSocket()
            sockets.add(socket)
            return socket
        }
    }

    private fun bridge(
        permissions: List<String>,
        ops: ScriptDeviceOps = FakeOps(),
        sockets: FakeSocketFactory = FakeSocketFactory(),
        logs: MutableList<String> = mutableListOf(),
        abort: () -> ScriptAbortReason? = { null },
        serverUrl: () -> String? = { null },
    ): ScriptBridge =
        ScriptBridge(
            scriptId = "test.bot",
            manifest = ScriptManifest(id = "test.bot", permissions = permissions),
            argsJson = buildJsonObject { put("group", "测试群") },
            ops = ops,
            socketFactory = sockets,
            logSink = { logs.add(it) },
            abortReason = abort,
            serverUrlProvider = serverUrl,
        )

    private fun evaluateScript(
        script: String,
        permissions: List<String>,
        abort: () -> ScriptAbortReason? = { null },
        ops: ScriptDeviceOps = FakeOps(),
        logs: MutableList<String> = mutableListOf(),
    ): Any? {
        val bridge = bridge(permissions, ops = ops, logs = logs, abort = abort)
        val engine = RhinoScriptEngine(abortReason = abort, installGlobals = bridge::install)
        try {
            return engine.evaluate(script, "test.js")
        } finally {
            bridge.close()
        }
    }

    // ── 引擎 ─────────────────────────────────────────────────────────────────

    @Test
    fun `evaluate returns the script result`() {
        val result = evaluateScript("1 + 2", permissions = emptyList())
        assertEquals(3.0, (result as Number).toDouble())
    }

    @Test
    fun `infinite loop is aborted by the instruction observer`() {
        val started = System.currentTimeMillis()
        val thrown = assertThrows<ScriptAbortedError> {
            evaluateScript("while (true) {}", permissions = emptyList(), abort = { ScriptAbortReason.TIMEOUT })
        }
        assertEquals(ScriptAbortReason.TIMEOUT, thrown.reason)
        assertTrue(System.currentTimeMillis() - started < 10_000, "abort must be fast, not spin forever")
    }

    @Test
    fun `sandbox blocks java class access`() {
        val result = evaluateScript(
            """
            (function () {
              try {
                var runtime = java.lang.Runtime.getRuntime();
                return "leaked";
              } catch (e) {
                return "blocked: " + e;
              }
            })()
            """.trimIndent(),
            permissions = emptyList(),
        )
        val message = result.toString()
        assertTrue(message.startsWith("blocked:"), "java access must fail, got: $message")
    }

    // ── 桥接层 ────────────────────────────────────────────────────────────────

    @Test
    fun `dc_log reaches the sink`() {
        val logs = mutableListOf<String>()
        val result = evaluateScript(
            "(function () { dc.log('你好'); return 'ok'; })()",
            permissions = listOf(ScriptPermissions.LOG),
            logs = logs,
        )
        assertEquals("ok", result.toString())
        assertEquals(listOf("你好"), logs)
    }

    @Test
    fun `dc_log without permission throws`() {
        val result = evaluateScript(
            """
            (function () {
              try { dc.log('nope'); return "allowed"; }
              catch (e) { return String(e); }
            })()
            """.trimIndent(),
            permissions = emptyList(),
        )
        val message = result.toString()
        assertTrue("permission denied by script manifest: log" in message, "got: $message")
    }

    @Test
    fun `dc_args is the JSON the runtime started the script with`() {
        val result = evaluateScript("dc.args()", permissions = emptyList())
        assertTrue(result.toString().contains("测试群"))
    }

    @Test
    fun `dc_serverUrl returns the paired server ws origin without a permission gate`() {
        val bridge = bridge(permissions = emptyList(), serverUrl = { "https://relay.example.com:8443/" })
        val engine = RhinoScriptEngine(abortReason = { null }, installGlobals = bridge::install)
        val result = try {
            engine.evaluate("dc.serverUrl()", "test.js")
        } finally {
            bridge.close()
        }
        assertEquals("wss://relay.example.com:8443", result.toString())
    }

    @Test
    fun `dc_serverUrl is empty when unpaired`() {
        val bridge = bridge(permissions = emptyList(), serverUrl = { null })
        val engine = RhinoScriptEngine(abortReason = { null }, installGlobals = bridge::install)
        val result = try {
            engine.evaluate("dc.serverUrl()", "test.js")
        } finally {
            bridge.close()
        }
        assertEquals("", result.toString())
    }

    @Test
    fun `screen domain passes through device ops`() {
        val ops = FakeOps()
        val result = evaluateScript(
            "dc.screen.state()",
            permissions = listOf(ScriptPermissions.SCREEN),
            ops = ops,
        )
        assertEquals(ops.screenJson, result.toString())
    }

    @Test
    fun `action domain reaches device ops`() {
        val ops = FakeOps()
        val result = evaluateScript(
            "(function () { dc.action.tap(10, 20); dc.action.tapNode('n7'); return 'done'; })()",
            permissions = listOf(ScriptPermissions.ACTION),
            ops = ops,
        )
        assertEquals("done", result.toString())
        assertEquals("node n7", ops.lastTapped)
    }

    @Test
    fun `events domain drains enqueued events as a JSON array`() {
        val bridge = bridge(permissions = listOf(ScriptPermissions.EVENTS))
        bridge.onEvent(
            AccessibilityEventTap.AccessibilityEventData(
                eventType = 2048,
                packageName = "com.tencent.mm",
                className = "com.tencent.mm.ui.LauncherUI",
                texts = listOf("群消息一", "群消息二"),
                contentDescription = null,
                atMs = 1_700_000_000_000,
            ),
        )
        val engine = RhinoScriptEngine(abortReason = { null }, installGlobals = bridge::install)
        val result = try {
            engine.evaluate("dc.events.poll(0)", "test.js")
        } finally {
            bridge.close()
        }
        val json = result.toString()
        assertTrue("\"pkg\":\"com.tencent.mm\"" in json, "got: $json")
        assertTrue("群消息一" in json)
    }

    @Test
    fun `events_poll times out to null`() {
        val result = evaluateScript(
            "dc.events.poll(0)",
            permissions = listOf(ScriptPermissions.EVENTS),
        )
        assertEquals(null, result)
    }

    @Test
    fun `net domain round-trips through the socket factory`() {
        val sockets = FakeSocketFactory()
        val bridge = bridge(permissions = listOf(ScriptPermissions.NET), sockets = sockets)
        val engine = RhinoScriptEngine(abortReason = { null }, installGlobals = bridge::install)
        val result = try {
            engine.evaluate(
                """
                (function () {
                  var id = dc.net.wsConnect("wss://example.test/relay", {"x-script-id": "test.bot"});
                  dc.net.wsSend(id, "hello");
                  var reply = dc.net.wsPoll(id, 0);
                  return id + "|" + reply;
                })()
                """.trimIndent(),
                "test.js",
            )
        } finally {
            bridge.close()
        }
        val socket = sockets.sockets.single()
        assertEquals(listOf("hello"), socket.sent)
        // 测试桩不回消息不关连接：0ms 预算内无消息 → null（"1|null"）。
        assertEquals("1|null", result.toString())
    }

    @Test
    fun `abort mid-script unwinds with the right status reason`() {
        val thrown = assertThrows<ScriptAbortedError> {
            evaluateScript(
                "(function () { dc.sleep(60_000); return 'never'; })()",
                permissions = emptyList(),
                abort = { ScriptAbortReason.STOPPED },
            )
        }
        assertEquals(ScriptAbortReason.STOPPED, thrown.reason)
    }
}
