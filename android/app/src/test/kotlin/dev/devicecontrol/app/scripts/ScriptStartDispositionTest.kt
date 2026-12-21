package dev.devicecontrol.app.scripts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** [ScriptRuntimeManager.startDisposition]：start 幂等 vs 换版本重启的判定表。 */
class ScriptStartDispositionTest {
    @Test
    fun dispositionTable() {
        // 无活实例：一律 FRESH（请求什么版本都走正常拉起）
        assertEquals("FRESH", ScriptRuntimeManager.startDisposition(null, null))
        assertEquals("FRESH", ScriptRuntimeManager.startDisposition(null, "4"))
        // 活实例 + 未指定版本（=用 current_version）：幂等
        assertEquals("IDEMPOTENT", ScriptRuntimeManager.startDisposition("4", null))
        // 活实例 + 同版本：幂等
        assertEquals("IDEMPOTENT", ScriptRuntimeManager.startDisposition("4", "4"))
        // 活实例 + 新版本：重启（这是系统脚本更新能落地的关键路径）
        assertEquals("RESTART", ScriptRuntimeManager.startDisposition("4", "5"))
        // 活实例 + 旧版本（服务端回滚场景）：也重启
        assertEquals("RESTART", ScriptRuntimeManager.startDisposition("5", "4"))
    }
}
