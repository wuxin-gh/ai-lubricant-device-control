package dev.devicecontrol.app.net

import dev.devicecontrol.app.adb.AdbController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 自连 adb 通道的 UI 快照（App 本机状态行 + 重连按钮的数据源）。
 *
 * 与 [ConnectionStateHolder] 同形态：服务是唯一写者，Activity 只收集。
 * 网页侧的 adb 状态走 WsClient 的 device_status 事件，两条路互不相干——
 * 这台手机自己要看得出「adb 通道通没通」，不必依赖网页。
 */
data class AdbUiState(
    /** adb 通道是否就绪（连上本机 adbd 且 shell 钩子活着）。 */
    val connected: Boolean = false,
    /** 成功路径：tcpip / mdns / last-port；未连接为 null。 */
    val channel: String? = null,
    /** 手动「重连」进行中（按钮置灰 + 状态行显示「正在重连…」）。 */
    val attempting: Boolean = false,
)

object AdbStateHolder {
    private val _state = MutableStateFlow(AdbUiState())
    val state: StateFlow<AdbUiState> = _state.asStateFlow()

    /** 自愈循环每 tick / 连接结果落地时推一次；StateFlow 按值去重，不会白刷 UI。 */
    fun set(source: AdbController.State) = _state.update {
        it.copy(connected = source.connected, channel = source.channel)
    }

    fun setAttempting(attempting: Boolean) = _state.update {
        it.copy(attempting = attempting)
    }
}
