package dev.devicecontrol.app.scripts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ScriptStopLatchTest {
    @TempDir
    lateinit var root: File

    private fun latch(): ScriptStopLatch = ScriptStopLatch(File(root, "scripts/.stop_latch"))

    @Test
    fun `inactive until activated`() {
        val l = latch()
        assertFalse(l.isActive())
        assertEquals(0L, l.activatedAtMs())
    }

    @Test
    fun `activate persists across instances`() {
        val l = latch()
        l.activate(1234L)
        // 新实例模拟进程重启：落盘文件仍在，闸门保持激活。
        assertTrue(ScriptStopLatch(File(root, "scripts/.stop_latch")).isActive())
        assertEquals(1234L, l.activatedAtMs())
    }

    @Test
    fun `clear removes the gate`() {
        val l = latch()
        l.activate()
        assertTrue(l.isActive())
        l.clear()
        assertFalse(l.isActive())
        // 再次激活可用（停止→恢复→再停止 的循环）。
        l.activate(42L)
        assertTrue(l.isActive())
        assertEquals(42L, l.activatedAtMs())
    }

    @Test
    fun `corrupted file is treated as active`() {
        val file = File(root, "scripts/.stop_latch")
        file.parentFile.mkdirs()
        file.writeText("not-a-number")
        val l = ScriptStopLatch(file)
        // 内容损坏时保守视为激活：坏文件绝不能意外解除安全闸门。
        assertTrue(l.isActive())
        assertEquals(0L, l.activatedAtMs())
    }
}
