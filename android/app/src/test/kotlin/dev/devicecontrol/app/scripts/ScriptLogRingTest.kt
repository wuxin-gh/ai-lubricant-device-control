package dev.devicecontrol.app.scripts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScriptLogRingTest {
    @Test
    fun `appends with timestamp and trims to byte cap dropping oldest`() {
        val ring = ScriptLogRing(maxBytes = 200, nowMs = { 0 })
        for (i in 1..50) ring.append("line-$i-" + "x".repeat(10))
        assertTrue(ring.byteCount <= 200, "cap must hold, was ${ring.byteCount}")
        val tail = ring.snapshot(maxBytes = 10_000)
        assertTrue("line-50-" in tail, "newest line must survive")
        assertFalse("line-1-" in tail, "oldest line must be dropped")
    }

    @Test
    fun `snapshot honours line limit`() {
        val ring = ScriptLogRing(maxBytes = 10_000, nowMs = { 0 })
        for (i in 1..5) ring.append("l$i")
        val tail = ring.snapshot(maxBytes = 10_000, maxLines = 2)
        assertTrue("l5" in tail)
        assertTrue("l4" in tail)
        assertFalse("l3" in tail)
    }

    @Test
    fun `snapshot honours byte budget from the tail`() {
        val ring = ScriptLogRing(maxBytes = 10_000, nowMs = { 0 })
        ring.append("first-" + "a".repeat(100))
        ring.append("last")
        // 预算只装得下最后一行。
        val tail = ring.snapshot(maxBytes = 40)
        assertTrue("last" in tail)
        assertFalse("first" in tail)
    }

    @Test
    fun `oversized single line is kept`() {
        val ring = ScriptLogRing(maxBytes = 10, nowMs = { 0 })
        ring.append("y".repeat(100))
        val tail = ring.snapshot(maxBytes = 10_000)
        assertEquals(1, tail.lines().count { it.isNotEmpty() })
    }

    @Test
    fun `clear empties the ring`() {
        val ring = ScriptLogRing(nowMs = { 0 })
        ring.append("a")
        ring.clear()
        assertEquals(0, ring.byteCount)
        assertEquals("", ring.snapshot())
    }
}
