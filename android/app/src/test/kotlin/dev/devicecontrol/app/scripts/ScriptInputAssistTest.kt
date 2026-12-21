package dev.devicecontrol.app.scripts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScriptInputAssistTest {
    // ── showKeyboard 骨架 ────────────────────────────────────────────────────

    @Test
    fun `showKeyboard returns false without focused editable (never polls)`() {
        var polls = 0
        val flow = KeyboardShowFlow(
            tapFocusEditable = { false },
            inputMethodVisible = { polls++; true },
            clock = { 0L },
            sleeper = { },
        )
        assertFalse(flow.run())
        assertEquals(0, polls)
    }

    @Test
    fun `showKeyboard returns false when keyboard window never appears`() {
        var now = 0L
        var polls = 0
        val flow = KeyboardShowFlow(
            tapFocusEditable = { true },
            inputMethodVisible = { polls++; false },
            clock = { now },
            sleeper = { now += it },
            pollMs = 100L,
        )
        assertFalse(flow.run(timeoutMs = 500L))
        // 有焦点才轮询；超时后放弃
        assertTrue(polls >= 1)
    }

    @Test
    fun `showKeyboard returns true when keyboard window visible`() {
        var now = 0L
        val flow = KeyboardShowFlow(
            tapFocusEditable = { true },
            inputMethodVisible = { true },
            clock = { now },
            sleeper = { now += it },
        )
        assertTrue(flow.run())
    }

    // ── paste 目标解析 ───────────────────────────────────────────────────────

    @Test
    fun `paste target prefers explicit nodeId`() {
        assertEquals("n1", PasteTargets.resolve("n1", "n2"))
        assertEquals("n1", PasteTargets.resolve("  n1  ", null))
    }

    @Test
    fun `paste target falls back to focused editable`() {
        assertEquals("n2", PasteTargets.resolve(null, "n2"))
        assertEquals("n2", PasteTargets.resolve("   ", "n2"))
    }

    @Test
    fun `paste target is null when nothing available`() {
        assertNull(PasteTargets.resolve(null, null))
        assertNull(PasteTargets.resolve("  ", ""))
    }
}
