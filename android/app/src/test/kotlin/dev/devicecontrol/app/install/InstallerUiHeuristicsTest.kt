package dev.devicecontrol.app.install

import dev.devicecontrol.core.accessibility.AccessibilityNodeData
import dev.devicecontrol.core.accessibility.BoundsData
import dev.devicecontrol.core.accessibility.WindowData
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [InstallerUiHeuristics] 的纯逻辑测试：按钮选择、排除词、白名单、归因。 */
class InstallerUiHeuristicsTest {

    private fun node(
        id: String,
        text: String? = null,
        cls: String = "android.widget.Button",
        visible: Boolean = true,
        children: List<AccessibilityNodeData> = emptyList(),
    ) = AccessibilityNodeData(
        id = id,
        className = cls,
        text = text,
        bounds = BoundsData(0, 0, 100, 50),
        visible = visible,
        enabled = true,
        clickable = true,
        children = children,
    )

    private fun window(
        pkg: String,
        root: AccessibilityNodeData,
        activity: String? = null,
    ) = WindowData(
        windowId = 1,
        windowType = "APPLICATION",
        packageName = pkg,
        activityName = activity,
        tree = root,
    )

    @Test
    fun `matchInstallerWindow accepts whitelisted package`() {
        val w = window("com.android.packageinstaller", node("root", cls = "android.widget.FrameLayout"))
        assertEquals(w, InstallerUiHeuristics.matchInstallerWindow(listOf(w)))
    }

    @Test
    fun `matchInstallerWindow rejects non-installer package`() {
        val w = window("com.example.other", node("root", cls = "android.widget.FrameLayout"))
        assertNull(InstallerUiHeuristics.matchInstallerWindow(listOf(w)))
    }

    @Test
    fun `matchInstallerWindow enforces MIUI securitycenter activity qualifier`() {
        val wrong = window(
            "com.miui.securitycenter",
            node("root", cls = "android.widget.FrameLayout"),
            activity = "com.miui.permcenter.permissions.PermissionsEditorActivity",
        )
        assertNull(InstallerUiHeuristics.matchInstallerWindow(listOf(wrong)))

        val right = window(
            "com.miui.securitycenter",
            node("root", cls = "android.widget.FrameLayout"),
            activity = "com.miui.permcenter.install.AdbInstallActivity",
        )
        assertEquals(right, InstallerUiHeuristics.matchInstallerWindow(listOf(right)))
    }

    @Test
    fun `decide clicks install button`() {
        val root = node(
            "root", cls = "android.widget.FrameLayout",
            children = listOf(node("btn_cancel", "取消"), node("btn_install", "安装")),
        )
        val d = InstallerUiHeuristics.decide(window("com.android.packageinstaller", root))
        assertTrue(d is InstallerUiHeuristics.Decision.Click)
        assertEquals("btn_install", (d as InstallerUiHeuristics.Decision.Click).nodeId)
    }

    @Test
    fun `decide prefers Done over Install on success page`() {
        val root = node(
            "root", cls = "android.widget.FrameLayout",
            children = listOf(node("btn_open", "打开"), node("btn_done", "完成"), node("btn_install", "安装")),
        )
        val d = InstallerUiHeuristics.decide(window("com.android.packageinstaller", root))
        assertTrue(d is InstallerUiHeuristics.Decision.Click)
        assertEquals("btn_done", (d as InstallerUiHeuristics.Decision.Click).nodeId)
    }

    @Test
    fun `decide never clicks Open`() {
        val root = node(
            "root", cls = "android.widget.FrameLayout",
            children = listOf(node("btn_open", "打开")),
        )
        val d = InstallerUiHeuristics.decide(window("com.android.packageinstaller", root))
        assertTrue(d is InstallerUiHeuristics.Decision.Wait)
    }

    @Test
    fun `decide reports blocked policy`() {
        val root = node(
            "root", cls = "android.widget.FrameLayout",
            children = listOf(node("msg", "Play Protect 已阻止", cls = "android.widget.TextView")),
        )
        val d = InstallerUiHeuristics.decide(window("com.android.packageinstaller", root))
        assertTrue(d is InstallerUiHeuristics.Decision.Blocked)
    }

    @Test
    fun `decide reports needs user`() {
        val root = node(
            "root", cls = "android.widget.FrameLayout",
            children = listOf(node("msg", "请输入密码以继续", cls = "android.widget.TextView")),
        )
        val d = InstallerUiHeuristics.decide(window("com.miui.packageinstaller", root))
        assertTrue(d is InstallerUiHeuristics.Decision.NeedsUser)
    }

    @Test
    fun `isSafe rejects promotional and open buttons`() {
        assertFalse(InstallerUiHeuristics.isSafe("打开"))
        assertFalse(InstallerUiHeuristics.isSafe("还喜欢"))
        assertFalse(InstallerUiHeuristics.isSafe("官方安装"))
        assertFalse(InstallerUiHeuristics.isSafe("允许"))
        assertTrue(InstallerUiHeuristics.isSafe("安装"))
        assertTrue(InstallerUiHeuristics.isSafe("完成"))
    }

    @Test
    fun `decide ignores invisible button`() {
        val root = node(
            "root", cls = "android.widget.FrameLayout",
            children = listOf(node("btn_install", "安装", visible = false)),
        )
        val d = InstallerUiHeuristics.decide(window("com.android.packageinstaller", root))
        assertTrue(d is InstallerUiHeuristics.Decision.Wait)
    }
}