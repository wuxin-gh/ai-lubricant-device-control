package dev.devicecontrol.app.install

import android.content.Context
import dev.devicecontrol.core.accessibility.AccessibilityEventTap
import dev.devicecontrol.core.accessibility.AccessibilityNodeData
import dev.devicecontrol.core.accessibility.ActionExecutor
import dev.devicecontrol.core.accessibility.BoundsData
import dev.devicecontrol.core.accessibility.ScreenReader
import dev.devicecontrol.core.accessibility.WindowData
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [InstallerConfirmer] 的编排测试：arm 闸、点击行为、完成不点打开、超时归因。
 * 用 MockK 替身 + 假 clock，不依赖真无障碍服务/receiver。
 */
class InstallerConfirmerTest {

    private val context: Context = mockk(relaxed = true)
    private val screenReader: ScreenReader = mockk(relaxed = true)
    private val actionExecutor: ActionExecutor = mockk(relaxed = true)
    private val registry = InstallJobRegistry()
    private val scope = CoroutineScope(Dispatchers.Default)

    private fun node(id: String, text: String, visible: Boolean = true) = AccessibilityNodeData(
        id = id,
        className = "android.widget.Button",
        text = text,
        bounds = BoundsData(10, 10, 200, 80),
        visible = visible,
        enabled = true,
        clickable = true,
    )

    private fun window(pkg: String, vararg buttons: AccessibilityNodeData, activity: String? = null) = WindowData(
        windowId = 1,
        windowType = "APPLICATION",
        packageName = pkg,
        activityName = activity,
        tree = AccessibilityNodeData(
            id = "root",
            className = "android.widget.FrameLayout",
            bounds = BoundsData(0, 0, 1000, 2000),
            visible = true,
            children = buttons.toList(),
        ),
    )

    private fun confirmer(): InstallerConfirmer = InstallerConfirmer(
        context = context,
        registry = registry,
        screenReader = screenReader,
        actionExecutor = actionExecutor,
        scope = scope,
        debounceMs = 1,
        watchdogTickMs = 500, // 两轮里都不会到超时（用假 clock 控制）
        installerNotFoundMs = 100_000,
        confirmTimeoutMs = 100_000,
        minClickIntervalMs = 0,
    )

    @AfterEach
    fun tearDown() {
        AccessibilityEventTap.removeListener("install-confirmer")
        scope.cancel()
    }

    @Test
    fun `unarmed confirmer never clicks`() = runBlocking {
        every { screenReader.readFreshWindows() } returns listOf(window("com.android.packageinstaller", node("b3", "安装")))
        val c = confirmer()
        c.start()
        coEvery { actionExecutor.clickNode(any(), any()) } returns Result.success(Unit)
        // 未 arm 时推一个事件：onEvent 直接 return，不会触发扫描。
        c.onEvent(AccessibilityEventTap.AccessibilityEventData(1, "com.android.packageinstaller", null, emptyList(), null, 0))
        delay(60)
        coVerify(exactly = 0) { actionExecutor.clickNode(any(), any()) }
    }

    @Test
    fun `armed clicks install button in installer window`() = runBlocking {
        registry.create("j1", "installer", confirm = true)
        every { screenReader.readFreshWindows() } returns
            listOf(window("com.android.packageinstaller", node("b_cancel", "取消"), node("b_install", "安装")))
        coEvery { actionExecutor.clickNode(any(), any()) } returns Result.success(Unit)
        val c = confirmer()
        c.start()
        c.arm("j1", "com.example", true)
        delay(200)
        coVerify(atLeast = 1) { actionExecutor.clickNode("b_install", any()) }
        coVerify(exactly = 0) { actionExecutor.clickNode("b_cancel", any()) }
        coVerify(exactly = 0) { actionExecutor.clickNode("b_open", any()) }
    }

    @Test
    fun `never clicks Open on success page, clicks Done and marks succeeded`() = runBlocking {
        registry.create("j1", "installer", confirm = true)
        every { screenReader.readFreshWindows() } returns
            listOf(window("com.android.packageinstaller", node("b_open", "打开"), node("b_done", "完成")))
        coEvery { actionExecutor.clickNode(any(), any()) } returns Result.success(Unit)
        val c = confirmer()
        c.start()
        c.arm("j1", "com.example", true)
        delay(200)
        coVerify(exactly = 0) { actionExecutor.clickNode("b_open", any()) }
        coVerify(atLeast = 1) { actionExecutor.clickNode("b_done", any()) }
        assertEquals("succeeded", registry.get("j1")!!.stage)
        assertEquals("installer_ui_done", registry.get("j1")!!.evidence)
    }

    @Test
    fun `needs user page fails with reason`() = runBlocking {
        registry.create("j1", "installer", confirm = true)
        every { screenReader.readFreshWindows() } returns
            listOf(window("com.miui.packageinstaller", node("msg", "请输入密码以继续")))
        coEvery { actionExecutor.clickNode(any(), any()) } returns Result.success(Unit)
        val c = confirmer()
        c.start()
        c.arm("j1", "com.example", true)
        delay(200)
        val job = registry.get("j1")!!
        assertEquals("failed", job.stage)
        assertEquals("needs_user_action", job.reason)
    }

    @Test
    fun `blocked policy fails with reason`() = runBlocking {
        registry.create("j1", "installer", confirm = true)
        every { screenReader.readFreshWindows() } returns
            listOf(window("com.android.packageinstaller", node("msg", "Play Protect 已阻止")))
        coEvery { actionExecutor.clickNode(any(), any()) } returns Result.success(Unit)
        val c = confirmer()
        c.start()
        c.arm("j1", "com.example", true)
        delay(200)
        assertEquals("blocked_by_policy", registry.get("j1")!!.reason)
    }

    @Test
    fun `non-installer window is ignored even when armed`() = runBlocking {
        registry.create("j1", "installer", confirm = true)
        every { screenReader.readFreshWindows() } returns
            listOf(window("com.example.other", node("b_allow", "允许")))
        coEvery { actionExecutor.clickNode(any(), any()) } returns Result.success(Unit)
        val c = confirmer()
        c.start()
        c.arm("j1", "com.example", true)
        delay(200)
        coVerify(exactly = 0) { actionExecutor.clickNode(any(), any()) }
        assertTrue(registry.get("j1")!!.stage == "awaiting_confirm")
    }
}