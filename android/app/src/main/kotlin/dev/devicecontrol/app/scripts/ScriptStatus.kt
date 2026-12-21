package dev.devicecontrol.app.scripts

/**
 * 脚本运行状态机 + watchdog 判定策略。纯逻辑独立成文件，便于单测钉住语义。
 *
 * 状态流转：
 * ```
 * not_deployed ──deploy──▶ (未运行) ──start──▶ starting ──▶ running ──┬─▶ exited（入口正常返回）
 *                                              │                      ├─▶ crashed（未捕获异常）
 *                                              ├─▶ crashed（加载失败） ├─▶ timeout（timeout_ms 预算耗尽）
 *                                              └─▶ killed（启动中被停）├─▶ hung（2×heartbeat_ms 无进展）
 *                                                                     └─▶ killed（外部停止）
 * 终态 ──start──▶ starting（重启）；remove──▶ not_deployed
 * ```
 */
enum class ScriptRunStatus {
    NOT_DEPLOYED,
    STARTING,
    RUNNING,
    EXITED,
    CRASHED,
    TIMEOUT,
    HUNG,
    KILLED,
    ;

    val wire: String
        get() = name.lowercase()

    companion object {
        fun fromWire(value: String?): ScriptRunStatus? =
            entries.firstOrNull { it.wire == value?.lowercase() }
    }
}

/** 期望状态：服务端对账层的权威字段，脚本 start/stop 时写回 state.json。 */
enum class ScriptDesired {
    RUNNING,
    STOPPED,
    ;

    val wire: String
        get() = name.lowercase()

    companion object {
        fun fromWire(value: String?): ScriptDesired? =
            entries.firstOrNull { it.wire == value?.lowercase() }
    }
}

object ScriptStateMachine {
    fun canTransition(
        from: ScriptRunStatus,
        to: ScriptRunStatus,
    ): Boolean =
        when (from) {
            ScriptRunStatus.NOT_DEPLOYED -> to == ScriptRunStatus.STARTING
            ScriptRunStatus.STARTING -> to in setOf(ScriptRunStatus.RUNNING, ScriptRunStatus.CRASHED, ScriptRunStatus.KILLED)
            ScriptRunStatus.RUNNING -> to in setOf(
                ScriptRunStatus.EXITED,
                ScriptRunStatus.CRASHED,
                ScriptRunStatus.TIMEOUT,
                ScriptRunStatus.HUNG,
                ScriptRunStatus.KILLED,
            )
            else -> to == ScriptRunStatus.STARTING || to == ScriptRunStatus.NOT_DEPLOYED
        }
}

/** 强杀原因：决定终态归类（TIMEOUT→timeout、HUNG→hung、STOPPED→killed）。 */
enum class ScriptAbortReason {
    STOPPED,
    TIMEOUT,
    HUNG,
}

/**
 * Watchdog 判定。纯函数：
 *  - 假死：距上次桥接调用进展超过 2×heartbeat_ms（睡眠/轮询按 100ms 切片更新进展，
 *    因此只有"不经过桥接 API 的纯计算死循环"才会触发）；
 *  - 超时：timeout_ms > 0 且已超过总预算；
 *  - 巡检间隔：heartbeat_ms/2，夹在 [100ms, 30s]。
 */
object ScriptWatchdogPolicy {
    fun isHung(
        lastProgressAtMs: Long,
        nowMs: Long,
        heartbeatMs: Long,
    ): Boolean = nowMs - lastProgressAtMs > 2 * heartbeatMs

    fun isPastDeadline(
        startedAtMs: Long,
        nowMs: Long,
        timeoutMs: Long,
    ): Boolean = timeoutMs > 0 && nowMs - startedAtMs >= timeoutMs

    fun watchdogIntervalMs(heartbeatMs: Long): Long =
        (heartbeatMs / 2).coerceIn(100L, 30_000L)
}
