package dev.devicecontrol.app.install

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [InstallJobRegistry] 的状态机测试：单调、终态 latch、多 job 进度流。 */
class InstallJobRegistryTest {

    @Test
    fun `stage never regresses`() {
        val r = InstallJobRegistry()
        r.create("j1", "installer")
        r.update("j1", InstallJobRegistry.Stage.DOWNLOADING, 30)
        // 迟到的 started 事件（服务端 ack 竞态）不能把 downloading 打回起点。
        r.update("j1", InstallJobRegistry.Stage.STARTED, 0)
        assertEquals("downloading", r.get("j1")!!.stage)
        assertEquals(30, r.get("j1")!!.progress)
    }

    @Test
    fun `terminal state is latched`() {
        val r = InstallJobRegistry()
        r.create("j1", "adb")
        r.update("j1", InstallJobRegistry.Stage.SUCCEEDED, 100, evidence = "adb")
        r.update("j1", InstallJobRegistry.Stage.FAILED, 100, error = "late failure")
        r.update("j1", InstallJobRegistry.Stage.INSTALLING, 50)
        val job = r.get("j1")!!
        assertEquals("succeeded", job.stage)
        assertEquals("adb", job.evidence)
        assertTrue(job.isTerminal)
        assertNotNull(job.terminalAt)
    }

    @Test
    fun `route can change within same stage on adb fallback`() {
        val r = InstallJobRegistry()
        r.create("j1", "adb")
        r.update("j1", InstallJobRegistry.Stage.INSTALLING, 80, route = "adb")
        r.update("j1", InstallJobRegistry.Stage.INSTALLING, 85, route = "installer", error = "adb failed")
        assertEquals("installer", r.get("j1")!!.route)
    }

    @Test
    fun `awaiting_confirm then succeeded via package evidence`() {
        val r = InstallJobRegistry()
        r.create("j1", "installer", confirm = true)
        r.update("j1", InstallJobRegistry.Stage.AWAITING_CONFIRM, 95)
        r.update("j1", InstallJobRegistry.Stage.SUCCEEDED, 100, evidence = "package_added")
        assertEquals("succeeded", r.get("j1")!!.stage)
        assertEquals("package_added", r.get("j1")!!.evidence)
    }

    @Test
    fun `fail writes reason`() {
        val r = InstallJobRegistry()
        r.create("j1", "installer")
        r.fail("j1", "needs password", reason = "needs_user_action")
        val job = r.get("j1")!!
        assertEquals("failed", job.stage)
        assertEquals("needs_user_action", job.reason)
    }

    @Test
    fun `progress flow emits per job without cross-talk`() = runBlocking {
        val r = InstallJobRegistry()
        r.create("a", "installer")
        r.create("b", "installer")
        val seenA = mutableListOf<String>()
        val collector = CoroutineScope(Dispatchers.Default).launch {
            r.progressFlow.collect { if (it.jobId == "a") seenA.add(it.stage) }
        }
        delay(100)
        r.update("b", InstallJobRegistry.Stage.DOWNLOADING, 10)
        r.update("a", InstallJobRegistry.Stage.DOWNLOADING, 20)
        r.update("b", InstallJobRegistry.Stage.INSTALLING, 80)
        r.update("a", InstallJobRegistry.Stage.AWAITING_CONFIRM, 95)
        delay(50)
        collector.cancel()
        // a 的 collector 只看到 a 的事件，且不被 b 覆盖。
        assertTrue(seenA.contains("downloading"))
        assertTrue(seenA.contains("awaiting_confirm"))
        assertTrue(seenA.none { it == "installing" })
    }

    @Test
    fun `unknown job update is ignored`() {
        val r = InstallJobRegistry()
        r.update("nope", InstallJobRegistry.Stage.INSTALLING, 50)
        assertNull(r.get("nope"))
    }
}