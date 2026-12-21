package dev.devicecontrol.app.adb

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Android 自连 adb 通道的控制器。
 *
 * shellExecutor 由 [AdbBinary] 接线；[isReady] 是 capability 声明与 handler
 * 门控的唯一判据（under-declaring is safe）。
 */
class AdbController {

    /** 通道状态，随 device_status 事件上报服务端（网页徽标数据源）。 */
    data class State(
        val paired: Boolean = false,
        val connected: Boolean = false,
        /** 当前通道类型：tcpip / mdns / last-port；未连接为 null。 */
        val channel: String? = null,
    )

    @Volatile
    var state: State = State()
        private set

    /**
     * shell 执行钩子：adb 连接模块接线后注入。参数是完整命令行（已在调用侧
     * 过白名单），返回 (exitCode, stdout+stderr)。null = 通道未就绪。
     */
    @Volatile
    var shellExecutor: (suspend (command: String) -> Result<Pair<Int, String>>)? = null

    /** adb 通道是否就绪（已连接且 shell 钩子活着）。capability 声明与 handler 门控的唯一判据。 */
    val isReady: Boolean
        get() = state.connected && shellExecutor != null

    private val mutex = Mutex()

    /** adb 连接模块配对成功后调用；触发 capabilities-changed 事件由调用方负责。 */
    suspend fun setPaired(paired: Boolean) = mutex.withLock {
        state = state.copy(paired = paired)
    }

    /** 连接建立/断开时调用。[channel] 记录成功路径（tcpip/mdns/last-port），断开传 null。 */
    suspend fun setConnected(connected: Boolean, channel: String? = null) = mutex.withLock {
        state = state.copy(
            connected = connected,
            channel = if (connected) (channel ?: state.channel) else null,
        )
    }

    /**
     * 跑一条 shell 命令。通道未就绪返回 failure（调用方翻译成 not_ready）。
     * 白名单校验在 [dev.devicecontrol.app.command.CommandHandlers] 做。
     */
    suspend fun shell(command: String): Result<Pair<Int, String>> {
        val executor = shellExecutor
            ?: return Result.failure(IllegalStateException("adb channel not connected"))
        return executor(command)
    }
}
