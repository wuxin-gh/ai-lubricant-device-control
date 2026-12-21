package dev.devicecontrol.app.scripts

/**
 * `dc.action.showKeyboard()` 的可测骨架：点聚焦 editable → 轮询 INPUT_METHOD 窗口。
 *
 * 平台没有强制弹出键盘的 API（SoftKeyboardController 只能控制「是否允许显示」，
 * InputMethod 只能提交文本），因此这里做的是可达最优路径：恢复 SHOW_MODE_AUTO、
 * 聚焦输入框、再确认键盘窗口真的出现。ports 注入让 JVM 单测不依赖无障碍服务。
 */
class KeyboardShowFlow(
    /** 找到并点击了聚焦的 editable；false = 当前没有焦点输入框，直接失败。 */
    private val tapFocusEditable: () -> Boolean,
    /** 当前是否已出现 INPUT_METHOD 类型窗口（键盘可见）。 */
    private val inputMethodVisible: () -> Boolean,
    private val clock: () -> Long,
    private val sleeper: (Long) -> Unit,
    private val pollMs: Long = 100L,
) {
    fun run(timeoutMs: Long = 1_500L): Boolean {
        if (!tapFocusEditable()) return false
        val deadline = clock() + timeoutMs
        while (true) {
            if (inputMethodVisible()) return true
            if (clock() >= deadline) return false
            sleeper(pollMs)
        }
    }
}

/** `dc.action.paste()` 目标解析：显式 nodeId 优先，其次当前聚焦 editable。 */
object PasteTargets {
    fun resolve(
        explicitNodeId: String?,
        focusedEditableId: String?,
    ): String? =
        explicitNodeId?.trim()?.takeIf { it.isNotEmpty() }
            ?: focusedEditableId?.trim()?.takeIf { it.isNotEmpty() }
}
