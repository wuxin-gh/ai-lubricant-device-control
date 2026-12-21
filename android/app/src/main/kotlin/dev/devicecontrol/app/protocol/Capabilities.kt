package dev.devicecontrol.app.protocol

/**
 * The command set this device declares at registration. The server gates every inbound `call`
 * against this list (`hub.Supports`), so undeclared commands never reach the wire — over-declaring
 * is the bug, under-declaring is safe.
 *
 * This matches the spec §8 vocabulary plus the two non-privileged extensions
 * (`get_foreground_app`, `open_url`) and exactly the commands the app implements in
 * [dev.devicecontrol.app.command.CommandDispatcher]. Keeping it as one list, not scattered
 * strings, prevents drift between what is registered and what is handled.
 */
object Capabilities {
    /**
     * What this build implements on the accessibility path. Not what a given device
     * can do — see [forApiLevel].
     */
    val ALL: List<String> =
        listOf(
            "get_screen_state",
            "tap",
            "long_press",
            "double_tap",
            "swipe",
            "scroll",
            "scroll_to_node",
            "type_text",
            "set_text",
            "press_key",
            "dismiss_keyboard",
            "press_back",
            "press_home",
            "press_recents",
            "open_app",
            "list_apps",
            "get_foreground_app",
            "open_url",
        )

    /**
     * 应用安装（install_apk/install_status）：**恒声明，不依赖 adb**。路由由调用参数
     * route=auto|adb|installer 决定：adb 就绪且允许时走 adb 静默安装（`adb install -r`），
     * 否则/失败时走设备侧下载 → FileProvider → ACTION_VIEW 系统安装器（confirm=true 时
     * 由设备端 InstallerConfirmer 自动确认）。install_status 查询同一任务的生命周期。
     * 恒声明：即使 adb 未就绪，installer 降级路径始终可用。
     */
    val INSTALL_COMMANDS: List<String> = listOf("install_apk", "install_status")

    /**
     * 应用卸载：设备侧 ACTION_DELETE（/ 应用详情页）弹系统卸载确认，同样由用户点确认。
     * 不走 adb `pm uninstall`，恒声明。
     */
    val UNINSTALL_COMMANDS: List<String> = listOf("uninstall_app")

    /**
     * 无障碍脚本运行时（script_*）：与 adb/IME 无关，恒声明。运行时未接线时
     * handler 会回 unsupported——声明了但没接线属于装配错误，宁可让调用方拿到
     * 明确错误也不隐藏能力面。
     */
    val SCRIPT_COMMANDS: List<String> = listOf(
        "script_deploy",
        "script_start",
        "script_stop",
        "script_status",
        "script_list",
        "script_log",
        "script_remove",
    )

    /**
     * Commands that need the accessibility IME (`AccessibilityService.onCreateInputMethod`,
     * API 33+). On older platforms `TypeInputController.isReady()` can never become true, so
     * declaring these would only buy the caller a round-trip to learn that.
     */
    private val REQUIRES_ACCESSIBILITY_IME = setOf("type_text")

    /** API level at which the accessibility IME became available. */
    const val MIN_SDK_FOR_IME = 33

    /**
     * What THIS device can actually do, as opposed to what the app implements ([ALL]).
     *
     * Under-declaring is safe: the server gates every `call` against this list
     * (`hub.Supports`), so a command left out here never reaches the wire. Over-declaring is
     * the bug — it makes the caller discover the gap only after a failed command.
     *
     * `press_key` stays declared below API 33 because `back`/`home` route through global
     * actions rather than the IME; the remaining keys report `unsupported`. Protocol v0 has
     * no way to say "partially supported", and those two keys are the common case.
     *
     * 安装/卸载命令恒声明：install_apk 优先 adb 静默（就绪时）、降级系统安装器；
     * uninstall_app 走 `ACTION_DELETE`。两者都不因 adb 未就绪而撤声明。
     * adb 独占命令（shell/语义化 settings/权限授予/push 文件 + 录屏三件）2026-11
     * 恢复：自连 adb 通道（127.0.0.1:5555）就绪时由装配点以 adbReady=true 声明，
     * 未就绪不声明（under-declaring is safe）。
     */
    fun forApiLevel(sdkInt: Int, adbReady: Boolean = false): List<String> {
        val base = if (sdkInt >= MIN_SDK_FOR_IME) ALL else ALL.filterNot { it in REQUIRES_ACCESSIBILITY_IME }
        return buildList {
            addAll(base)
            addAll(INSTALL_COMMANDS)
            addAll(UNINSTALL_COMMANDS)
            addAll(SCRIPT_COMMANDS)
            if (adbReady) addAll(ADB_COMMANDS)
            if (adbReady) addAll(RECORD_COMMANDS)
        }
    }

    /**
     * adb 独占命令（spec §8.9，2026-11 恢复）：shell/语义化 settings/权限授予/
     * push 文件 + 录屏三件。通道未就绪时不声明。
     */
    val ADB_COMMANDS: List<String> = listOf(
        "shell",
        "set_device_setting",
        "grant_permission",
        "push_file",
    )

    /** 录屏三件（adb shell screenrecord）：与 ADB_COMMANDS 同门控。 */
    val RECORD_COMMANDS: List<String> = listOf(
        "screen_record_start",
        "screen_record_stop",
        "screen_record_status",
    )
}
