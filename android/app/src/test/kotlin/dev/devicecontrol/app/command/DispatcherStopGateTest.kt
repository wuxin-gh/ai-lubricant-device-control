package dev.devicecontrol.app.command

import dev.devicecontrol.app.protocol.CallFrame
import dev.devicecontrol.core.CommandIndicator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 本地急停门控在 dispatcher 层的语义测试：
 * 闸门激活时 mutating 命令直接拒（不执行 handler）、只读命令照常、停止类永远可用。
 */
class DispatcherStopGateTest {
    private var executed = false

    private fun dispatcher(
        blocked: Boolean,
        cmd: String,
    ) = CommandDispatcher(
        handlers = mapOf(
            cmd to { _: JsonObject ->
                executed = true
                buildJsonObject { put("done", true) }
            },
        ),
        indicator = CommandIndicator.NONE,
        isCommandBlocked = { blocked },
    )

    private fun call(cmd: String): CallFrame =
        CallFrame(
            type = "call",
            requestId = "req-1",
            cmd = cmd,
            args = JsonObject(emptyMap()),
            timeoutMs = 5_000,
        )

    @Test
    fun `blocked command rejects with not_ready and handler never runs`() = runBlocking {
        val d = dispatcher(blocked = true, cmd = "tap")
        executed = false
        val resp = d.dispatch(call("tap"))
        assertFalse(resp.ok)
        assertEquals("not_ready", resp.error?.code)
        assertFalse(executed)
        assertTrue(resp.error?.message?.contains("local emergency stop") == true)
    }

    @Test
    fun `unblocked command executes normally`() = runBlocking {
        val d = dispatcher(blocked = false, cmd = "tap")
        executed = false
        val resp = d.dispatch(call("tap"))
        assertTrue(resp.ok)
        assertTrue(executed)
    }
}
