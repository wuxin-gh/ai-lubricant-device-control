package dev.devicecontrol.app

/**
 * Intent action constants and extras shared between [MainActivity] and
 * [ControlForegroundService]. In a top-level object so neither has to import the
 * other's companion just to reference a string constant.
 */
object ServiceActions {
    const val ACTION_PAIR = "dev.devicecontrol.action.PAIR"
    const val ACTION_UNPAIR = "dev.devicecontrol.action.UNPAIR"
    const val ACTION_DISCONNECT = "dev.devicecontrol.action.DISCONNECT"
    const val ACTION_CONNECT = "dev.devicecontrol.action.CONNECT"
    /** 手动重连自连 adb 通道（App 状态行的「重连」按钮）：立即跑一遍 connect 三路径。 */
    const val ACTION_ADB_RECONNECT = "dev.devicecontrol.action.ADB_RECONNECT"
    const val EXTRA_URL = "url"
    const val EXTRA_CODE = "code"
    // 节点经 `am start --es dc_url … --es dc_code …` 传入的配对信息
    // （MainActivity.handleLaunchPairingIntent 读取，实现零输入自动配对）。
    const val EXTRA_DC_URL = "dc_url"
    const val EXTRA_DC_CODE = "dc_code"
}
