package dev.devicecontrol.app.scripts

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * `dc.accessibilityReady()` 桥接语义：
 *  - 不走 manifest 权限门（与 serverUrl 同级的运行时引导信息）；
 *  - 返回 ops 的真实判定结果（app 侧三元：系统开关 + 启用列表 + 实例在）；
 *  - status 出参 `a11y_ready` 与它同源。
 */
class AccessibilityReadyBridgeTest {
    private class ReadyFakeOps(
        private val ready: Boolean,
    ) : ScriptDeviceOps by FakeOpsDelegates.default() {
        override fun accessibilityReady(): Boolean = ready
    }

    /** 最小 FakeOps 代理：默认实现全部抛错（不进桥接就断言失败），只覆写被测方法。 */
    private open class FakeOpsDelegates private constructor() {
        companion object {
            fun default(): ScriptDeviceOps = object : ScriptDeviceOps {
                override fun readScreenJson(): String = throw AssertionError("unexpected")
                override fun screenshotJson(): String? = throw AssertionError("unexpected")
                override fun tap(x: Float, y: Float) = throw AssertionError("unexpected")
                override fun tapNode(nodeId: String) = throw AssertionError("unexpected")
                override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) =
                    throw AssertionError("unexpected")
                override fun accessibilityReady(): Boolean = throw AssertionError("unexpected")
                override fun showKeyboard(): Boolean = throw AssertionError("unexpected")
                override fun paste(text: String, nodeId: String?) = throw AssertionError("unexpected")
                override fun typeText(text: String) = throw AssertionError("unexpected")
                override fun setText(nodeId: String, text: String) = throw AssertionError("unexpected")
                override fun pressKey(key: String) = throw AssertionError("unexpected")
                override fun back() = throw AssertionError("unexpected")
                override fun home() = throw AssertionError("unexpected")
                override fun openApp(pkg: String) = throw AssertionError("unexpected")
                override fun foregroundJson(): String = "{}"
            }
        }
    }

    private fun evaluate(
        ready: Boolean,
        permissions: List<String>,
    ): Any? {
        val engine = RhinoScriptEngine(
            abortReason = { null },
            installGlobals = { cx, scope ->
                ScriptBridge(
                    scriptId = "test.bot",
                    manifest = ScriptManifest(id = "test.bot", permissions = permissions),
                    argsJson = kotlinx.serialization.json.buildJsonObject { },
                    ops = ReadyFakeOps(ready),
                    socketFactory = object : ScriptSocketFactory {
                        override fun connect(url: String, headers: Map<String, String>, listener: ScriptSocketListener) =
                            throw AssertionError("unexpected")
                    },
                    logSink = {},
                    abortReason = { null },
                ).install(cx, scope)
            },
        )
        return engine.evaluate("dc.accessibilityReady()", "test.js")
    }

    @Test
    fun `returns true when ops reports ready`() {
        assertEquals(true, evaluate(ready = true, permissions = emptyList()))
    }

    @Test
    fun `returns false when ops reports not ready`() {
        assertEquals(false, evaluate(ready = false, permissions = emptyList()))
    }

    @Test
    fun `bypasses manifest permission gate (no action permission needed)`() {
        // 权限列表为空仍能拿到值：引导信息同 serverUrl，不走权限门。
        // （若走了权限门，桥接会抛 permission denied，evaluate 会炸。）
        val result = evaluate(ready = true, permissions = emptyList())
        assertTrue((result as Boolean))
    }
}
