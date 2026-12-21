package dev.devicecontrol.app.install

import dev.devicecontrol.core.accessibility.AccessibilityNodeData
import dev.devicecontrol.core.accessibility.WindowData

/**
 * 安装器 UI 的纯逻辑判定（无 Android 依赖，可直接 JUnit 覆盖）。
 *
 * 输入是已解析的窗口树（[WindowData]），输出是"下一步做什么"：
 * 点某个节点 / 点某坐标 / 等一等 / 判定需要人工 / 判定被策略阻断。
 * 真正的点击由 [InstallerConfirmer] 交给 ActionExecutor 执行。
 */
object InstallerUiHeuristics {

    /** 判定结果。 */
    sealed interface Decision {
        /** 点这个节点（nodeId + 坐标兜底）。 */
        data class Click(val nodeId: String, val text: String, val cx: Int, val cy: Int) : Decision

        /** 当前没有可点的目标，等下一轮事件。 */
        data object Wait : Decision

        /** 出现了需要人工的页面（密码/纯净模式）。 */
        data class NeedsUser(val evidence: String) : Decision

        /** 被系统策略阻断。 */
        data class Blocked(val evidence: String) : Decision
    }

    /**
     * 在给定窗口中找属于安装器的那个窗口（白名单 + 可选 Activity 限定）。
     * 返回命中的窗口；无命中返回 null（安全闸：此时绝不动作）。
     */
    fun matchInstallerWindow(windows: List<WindowData>): WindowData? {
        // 取 z 序最高的命中窗口（listFiles 按 z-order，后面的更靠上）。
        return windows.lastOrNull { w ->
            val pkg = w.packageName ?: return@lastOrNull false
            if (pkg !in InstallerOemTable.INSTALLER_PACKAGES) return@lastOrNull false
            val allowedActivities = InstallerOemTable.ACTIVITY_ALLOW[pkg]
            if (allowedActivities != null) {
                val act = (w.activityName ?: w.title).orEmpty()
                allowedActivities.any { act.contains(it) }
            } else {
                true
            }
        }
    }

    /**
     * 扫描该窗口整棵树，返回决策。
     *
     * 顺序：先判阻断/需人工（它们可能比按钮先出现），再判完成页，最后判安装确认页。
     * 完成页优先于安装确认页：成功页里可能残留「安装」字样，误点没意义，而「完成」
     * 才是收尾。**永不返回「打开」**。
     */
    fun decide(window: WindowData): Decision {
        val nodes = flatten(window.tree)

        // 1. 策略阻断 / 需人工：按全树文本识别。
        val allText = nodes.mapNotNull { it.text ?: it.contentDescription }.joinToString("\n")
        InstallerOemTable.BLOCKED_TEXTS.firstOrNull { allText.contains(it, ignoreCase = true) }?.let {
            return Decision.Blocked(it)
        }
        InstallerOemTable.NEEDS_USER_TEXTS.firstOrNull { allText.contains(it, ignoreCase = true) }?.let {
            return Decision.NeedsUser(it)
        }

        // 2. 成功页：有「完成/关闭」就先点它（不点打开）。
        val complete = pickButton(nodes, InstallerOemTable.COMPLETE_TEXTS)
        if (complete != null) return clickOf(complete)

        // 3. 安装确认页：点「安装/继续安装/仍要安装」。
        val installBtn = pickButton(nodes, InstallerOemTable.INSTALL_CONFIRM_TEXTS)
        if (installBtn != null) return clickOf(installBtn)

        return Decision.Wait
    }

    private fun clickOf(node: AccessibilityNodeData): Decision.Click {
        val b = node.bounds
        return Decision.Click(
            nodeId = node.id,
            text = node.text ?: node.contentDescription.orEmpty(),
            cx = (b.left + b.right) / 2,
            cy = (b.top + b.bottom) / 2,
        )
    }

    /**
     * 按候选文本顺序找第一个可点的节点（contains，忽略大小写），并过滤排除词。
     * 候选顺序即优先级：先「继续安装」再「安装」，避免把「安装应用」里的子串误判。
     */
    private fun pickButton(nodes: List<AccessibilityNodeData>, candidates: List<String>): AccessibilityNodeData? {
        for (candidate in candidates) {
            val hit = nodes.firstOrNull { node ->
                val label = node.text ?: node.contentDescription ?: return@firstOrNull false
                if (label.contains(candidate, ignoreCase = true) && isSafe(label) && node.visible) {
                    true
                } else {
                    false
                }
            }
            if (hit != null) return hit
        }
        return null
    }

    /** 排除词过滤：标签命中任一排除词即不许点。 */
    fun isSafe(label: String): Boolean =
        InstallerOemTable.EXCLUDE_TEXTS.none { label.contains(it, ignoreCase = true) }

    /** 深度优先展开整棵树。 */
    private fun flatten(root: AccessibilityNodeData): List<AccessibilityNodeData> {
        val out = ArrayList<AccessibilityNodeData>(64)
        fun walk(n: AccessibilityNodeData) {
            out.add(n)
            for (c in n.children) walk(c)
        }
        walk(root)
        return out
    }
}