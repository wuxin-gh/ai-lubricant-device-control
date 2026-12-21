package dev.devicecontrol.app.scripts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScriptStatusTest {
    @Test
    fun `starting can only reach running crashed or killed`() {
        assertTrue(ScriptStateMachine.canTransition(ScriptRunStatus.STARTING, ScriptRunStatus.RUNNING))
        assertTrue(ScriptStateMachine.canTransition(ScriptRunStatus.STARTING, ScriptRunStatus.CRASHED))
        assertTrue(ScriptStateMachine.canTransition(ScriptRunStatus.STARTING, ScriptRunStatus.KILLED))
        assertFalse(ScriptStateMachine.canTransition(ScriptRunStatus.STARTING, ScriptRunStatus.EXITED))
        assertFalse(ScriptStateMachine.canTransition(ScriptRunStatus.STARTING, ScriptRunStatus.HUNG))
    }

    @Test
    fun `running can reach every terminal state`() {
        for (terminal in listOf(
            ScriptRunStatus.EXITED,
            ScriptRunStatus.CRASHED,
            ScriptRunStatus.TIMEOUT,
            ScriptRunStatus.HUNG,
            ScriptRunStatus.KILLED,
        )) {
            assertTrue(
                ScriptStateMachine.canTransition(ScriptRunStatus.RUNNING, terminal),
                "running -> $terminal must be legal",
            )
        }
    }

    @Test
    fun `terminal states restart or reset only`() {
        assertTrue(ScriptStateMachine.canTransition(ScriptRunStatus.CRASHED, ScriptRunStatus.STARTING))
        assertTrue(ScriptStateMachine.canTransition(ScriptRunStatus.TIMEOUT, ScriptRunStatus.NOT_DEPLOYED))
        assertFalse(ScriptStateMachine.canTransition(ScriptRunStatus.CRASHED, ScriptRunStatus.RUNNING))
        assertFalse(ScriptStateMachine.canTransition(ScriptRunStatus.EXITED, ScriptRunStatus.HUNG))
    }

    @Test
    fun `not deployed must start to begin`() {
        assertTrue(ScriptStateMachine.canTransition(ScriptRunStatus.NOT_DEPLOYED, ScriptRunStatus.STARTING))
        assertFalse(ScriptStateMachine.canTransition(ScriptRunStatus.NOT_DEPLOYED, ScriptRunStatus.RUNNING))
    }

    @Test
    fun `wire names round-trip`() {
        for (status in ScriptRunStatus.entries) {
            assertEquals(status, ScriptRunStatus.fromWire(status.wire))
        }
        assertEquals(ScriptRunStatus.HUNG, ScriptRunStatus.fromWire("HUNG"))
        assertEquals(null, ScriptRunStatus.fromWire("bogus"))
    }

    @Test
    fun `hung requires progress older than twice heartbeat`() {
        // 恰好 2x 不算（严格大于），差 1ms 才算。
        assertFalse(ScriptWatchdogPolicy.isHung(0, 10_000, heartbeatMs = 5_000))
        assertFalse(ScriptWatchdogPolicy.isHung(1, 10_000, heartbeatMs = 5_000))
        assertTrue(ScriptWatchdogPolicy.isHung(0, 10_001, heartbeatMs = 5_000))
    }

    @Test
    fun `deadline of zero means unlimited`() {
        assertFalse(ScriptWatchdogPolicy.isPastDeadline(0, 10_000_000, timeoutMs = 0))
        assertFalse(ScriptWatchdogPolicy.isPastDeadline(0, 9_999, timeoutMs = 10_000))
        assertTrue(ScriptWatchdogPolicy.isPastDeadline(0, 10_000, timeoutMs = 10_000))
    }

    @Test
    fun `watchdog interval is half heartbeat clamped`() {
        assertEquals(500L, ScriptWatchdogPolicy.watchdogIntervalMs(1_000))
        assertEquals(100L, ScriptWatchdogPolicy.watchdogIntervalMs(100))
        assertEquals(30_000L, ScriptWatchdogPolicy.watchdogIntervalMs(120_000))
    }
}
