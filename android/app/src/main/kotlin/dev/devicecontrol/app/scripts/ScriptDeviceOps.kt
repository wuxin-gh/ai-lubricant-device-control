package dev.devicecontrol.app.scripts

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import dev.devicecontrol.app.CoreGraph
import dev.devicecontrol.core.accessibility.DeviceControlAccessibilityService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * 脚本可见的设备操作面。桥接层（[ScriptBridge]）管权限与切片，这里只管"怎么做"。
 * 每个方法失败抛异常（消息进脚本的异常对象）；成功无返回值。
 *
 * 抽成接口的原因：JVM 单测可以伪造设备（不用真无障碍服务）直接跑脚本语义。
 */
interface ScriptDeviceOps {
    /** 当前屏幕状态（§8.2 TSV + 屏幕信息），JSON 字符串。 */
    fun readScreenJson(): String

    /** 截图（JPEG base64），JSON 字符串；无障碍未就绪/截取失败返回 null。 */
    fun screenshotJson(): String?

    fun tap(
        x: Float,
        y: Float,
    )

    fun tapNode(nodeId: String)

    fun swipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
    )

    /** 无障碍服务当前是否就绪（instance != null）。 */
    /** 无障碍就绪 && 未急停闸门——两者任一不满足，脚本都该跳过操作（控制不可用）。 */
    fun accessibilityReady(): Boolean

    fun typeText(text: String)

    /**
     * 尽力唤起系统键盘：把 SoftKeyboardController 的 showMode 恢复成 AUTO（若被设
     * 成 HIDDEN），点击当前聚焦的 editable，再轮询 INPUT_METHOD 窗口是否出现。
     * 平台没有「强制弹出」API，这是可达的最优路径；返回真实结果，不假装成功。
     */
    fun showKeyboard(): Boolean

    /**
     * 剪贴板粘贴：写剪贴板 → 对目标 editable 执行 ACTION_PASTE → 读回文本校验。
     * [nodeId] 为空时用当前聚焦的 editable。Android 10+ 写剪贴板受限时返回 false。
     */
    fun paste(
        text: String,
        nodeId: String?,
    ): Boolean

    fun setText(
        nodeId: String,
        text: String,
    )

    fun pressKey(key: String)

    fun back()

    fun home()

    fun openApp(pkg: String)

    /** 前台应用 JSON：{"package":"...","activity":"..."}；无观察结果时 "{}"。 */
    fun foregroundJson(): String
}

/** 生产实现：走 [CoreGraph]（与 24 个命令 handler 同一套 core 语义）。 */
class CoreGraphDeviceOps(
    private val graph: CoreGraph,
    private val context: Context,
) : ScriptDeviceOps {
    override fun readScreenJson(): String {
        val screen = graph.screenReader.readFresh()
        val rendered = graph.screenReader.render(screen)
        return buildJsonObject {
            putJsonObject("screen") {
                put("w", rendered.screenInfo.width)
                put("h", rendered.screenInfo.height)
                put("density", rendered.screenInfo.densityDpi)
                put("orientation", rendered.screenInfo.orientation)
            }
            put("tree", rendered.tsv)
        }.toString()
    }

    override fun screenshotJson(): String? =
        runBlocking {
            graph.screenCapture.captureScreenshot().getOrNull()
        }?.let { shot ->
            buildJsonObject {
                put("format", shot.format)
                put("w", shot.width)
                put("h", shot.height)
                put("b64", shot.data)
            }.toString()
        }

    override fun tap(
        x: Float,
        y: Float,
    ) {
        runBlocking { graph.actionExecutor.tap(x, y) }.getOrElse { throw it }
    }

    override fun tapNode(nodeId: String) {
        runBlocking {
            val windows = graph.screenReader.readFreshWindows()
            graph.actionExecutor.clickNode(nodeId, windows)
        }.getOrElse { throw it }
    }

    override fun swipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
    ) {
        runBlocking { graph.actionExecutor.swipe(x1, y1, x2, y2, durationMs) }.getOrElse { throw it }
    }

    override fun typeText(text: String) {
        // 与命令路径 type_text 同语义：IME 不可用必须显式报错而不是静默零输入。
        if (!graph.typeInputController.isReady()) {
            throw IllegalStateException("accessibility IME not available (API 33+; focus an editable field first)")
        }
        if (!graph.typeInputController.commitText(text, newCursorPosition = 1)) {
            throw IllegalStateException("input connection unavailable; focus an editable field first")
        }
    }

    override fun setText(
        nodeId: String,
        text: String,
    ) {
        runBlocking {
            val windows = graph.screenReader.readFreshWindows()
            graph.actionExecutor.setTextOnNode(nodeId, text, windows)
        }.getOrElse { throw it }
    }

    /**
     * 无障碍可用三元判定（对齐 [dev.devicecontrol.app.net.DeviceInfo.accessibilityEnabled]）：
     * 系统总开关开 + 本服务在启用列表 + 服务实例在。任一不满足即 false——
     * 比裸判 instance 更准：设置里关掉开关的瞬间 instance 可能还没被清。
     */
    override fun accessibilityReady(): Boolean {
        if (DeviceControlAccessibilityService.instance == null) return false
        return runCatching {
            if (android.provider.Settings.Secure.getInt(
                    context.contentResolver,
                    android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,
                    0,
                ) != 1
            ) {
                return false
            }
            val enabled = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ) ?: return false
            enabled.contains(
                context.packageName + "/dev.devicecontrol.core.accessibility.DeviceControlAccessibilityService",
            )
        }.getOrDefault(false)
    }

    override fun showKeyboard(): Boolean {
        val service = DeviceControlAccessibilityService.instance ?: return false
        // 1) 允许键盘显示（若之前被设成 HIDDEN，先恢复 AUTO）
        runCatching {
            val controller = service.softKeyboardController
            if (controller.showMode == android.accessibilityservice.AccessibilityService.SHOW_MODE_HIDDEN) {
                controller.showMode = android.accessibilityservice.AccessibilityService.SHOW_MODE_AUTO
            }
        }.onFailure { android.util.Log.w(TAG, "restore showMode failed", it) }

        val flow = KeyboardShowFlow(
            tapFocusEditable = {
                // 有 focused 标记优先，否则取任一可见 editable；都没有 = 无焦点，直接失败。
                val allNodes = runCatching { graph.screenReader.readFresh() }
                    .getOrNull()
                    ?.windows
                    ?.asSequence()
                    ?.flatMap { flatten(it.tree).asSequence() }
                    ?.toList()
                    ?: return@KeyboardShowFlow false
                val target = allNodes.firstOrNull { it.editable && it.focusable && it.visible }
                    ?: allNodes.firstOrNull { it.editable && it.visible }
                if (target == null) {
                    android.util.Log.i(TAG, "showKeyboard: no focused editable")
                    return@KeyboardShowFlow false
                }
                runCatching {
                    val cx = (target.bounds.left + target.bounds.right) / 2
                    val cy = (target.bounds.top + target.bounds.bottom) / 2
                    runBlocking { graph.actionExecutor.tap(cx.toFloat(), cy.toFloat()) }
                }.onFailure { android.util.Log.w(TAG, "showKeyboard: tap editable failed", it) }
                true
            },
            inputMethodVisible = {
                runCatching { graph.screenReader.readFreshWindows().any { it.windowType == "INPUT_METHOD" } }
                    .getOrDefault(false)
            },
            clock = { SystemClock.elapsedRealtime() },
            sleeper = { Thread.sleep(it) },
            pollMs = KEYBOARD_POLL_MS,
        )
        return flow.run(KEYBOARD_WAIT_MS)
    }

    override fun paste(
        text: String,
        nodeId: String?,
    ): Boolean {
        val service = DeviceControlAccessibilityService.instance ?: return false
        // 1) 写剪贴板（Android 10+ 后台写可能被拒：失败返回 false，不抛）
        val written = runCatching {
            val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("dc", text))
            true
        }.onFailure { android.util.Log.w(TAG, "paste: setPrimaryClip denied", it) }.getOrDefault(false)
        if (!written) return false

        val windows = graph.screenReader.readFreshWindows()
        val targetId = PasteTargets.resolve(nodeId, findFocusedEditableId(windows)) ?: return false
        runBlocking {
            graph.actionExecutor.pasteOnNode(targetId, windows)
        }.getOrElse {
            android.util.Log.w(TAG, "paste: ACTION_PASTE failed", it)
            return false
        }
        // 2) 读回校验：目标文本包含 text 前缀
        Thread.sleep(PASTE_VERIFY_DELAY_MS)
        val after = runCatching {
            graph.screenReader.readFresh().windows.asSequence().flatMap { flatten(it.tree).asSequence() }
                .firstOrNull { it.id == targetId }
        }.getOrNull() ?: return false
        val probe = text.take(PASTE_VERIFY_PREFIX)
        return (after.text ?: "").contains(probe)
    }

    /** 广度优先收集节点（可空）。 */
    private fun flatten(root: dev.devicecontrol.core.accessibility.AccessibilityNodeData): List<dev.devicecontrol.core.accessibility.AccessibilityNodeData> {
        val out = ArrayList<dev.devicecontrol.core.accessibility.AccessibilityNodeData>()
        val queue = ArrayDeque<dev.devicecontrol.core.accessibility.AccessibilityNodeData>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            out.add(n)
            queue.addAll(n.children)
        }
        return out
    }

    private fun findFocusedEditableId(windows: List<dev.devicecontrol.core.accessibility.WindowData>): String? =
        windows.asSequence()
            .flatMap { flatten(it.tree).asSequence() }
            .firstOrNull { it.editable && it.focusable && it.visible }
            ?.id

    override fun pressKey(key: String) {
        when (key.lowercase()) {
            "back" -> runBlocking { graph.actionExecutor.pressBack() }.getOrElse { throw it }
            "home" -> runBlocking { graph.actionExecutor.pressHome() }.getOrElse { throw it }
            else -> {
                val keyCode = KEY_CODES[key.lowercase()]
                    ?: throw IllegalArgumentException("unknown key: $key")
                if (!graph.typeInputController.isReady()) {
                    throw IllegalStateException("accessibility IME not available (API 33+)")
                }
                val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
                val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
                if (!graph.typeInputController.sendKeyEvent(down) || !graph.typeInputController.sendKeyEvent(up)) {
                    throw IllegalStateException("input connection unavailable")
                }
            }
        }
    }

    override fun back() {
        runBlocking { graph.actionExecutor.pressBack() }.getOrElse { throw it }
    }

    override fun home() {
        runBlocking { graph.actionExecutor.pressHome() }.getOrElse { throw it }
    }

    override fun openApp(pkg: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: throw IllegalArgumentException("no launchable activity found for package: $pkg")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        // 与 open_app 命令同款二次尝试：第一次可能输给 BAL attach 竞态/ROM 后台弹窗开关。
        context.startActivity(intent)
        if (!waitForForeground(pkg)) {
            throw IllegalStateException(
                "did not come to the foreground: $pkg — check display-over-other-apps and ROM background pop-up settings",
            )
        }
    }

    override fun foregroundJson(): String {
        val service = DeviceControlAccessibilityService.instance ?: return "{}"
        // 实时查询：缓存包名只在窗口切换事件时更新——目标 App 本来就在前台时
        // 永远读不到（脚本会误判"没打开"并无限重试），所以走 live 回退。
        val pkg = service.getLiveForegroundPackage() ?: return "{}"
        return buildJsonObject {
            put("package", pkg)
            service.getCurrentActivityName()?.let { put("activity", it) }
        }.toString()
    }

    private fun waitForForeground(pkg: String): Boolean {
        val service = DeviceControlAccessibilityService.instance ?: return true // 无服务无法验证，按 best-effort
        val deadline = SystemClock.elapsedRealtime() + FOREGROUND_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (service.getLiveForegroundPackage() == pkg) return true
            Thread.sleep(FOREGROUND_POLL_MS)
        }
        // 最后一次用实时查询判定；查询不到（窗口树暂不可用）按 best-effort 放行，
        // 不要把"无法验证"当成"没打开"——脚本会据此无限重试。
        val live = service.getLiveForegroundPackage() ?: return true
        return live == pkg
    }

    companion object {
        private const val TAG = "DC:ScriptOps"
        private const val FOREGROUND_TIMEOUT_MS = 1500L
        private const val FOREGROUND_POLL_MS = 150L
        private const val KEYBOARD_WAIT_MS = 1_500L
        private const val KEYBOARD_POLL_MS = 100L
        private const val PASTE_VERIFY_DELAY_MS = 200L
        private const val PASTE_VERIFY_PREFIX = 20

        /** 与命令路径 press_key 的键表一致（CommandHandlers 私有，这里保持独立副本）。 */
        private val KEY_CODES = mapOf(
            "enter" to android.view.KeyEvent.KEYCODE_ENTER,
            "return" to android.view.KeyEvent.KEYCODE_ENTER,
            "tab" to android.view.KeyEvent.KEYCODE_TAB,
            "delete" to android.view.KeyEvent.KEYCODE_DEL,
            "backspace" to android.view.KeyEvent.KEYCODE_DEL,
            "escape" to android.view.KeyEvent.KEYCODE_ESCAPE,
            "space" to android.view.KeyEvent.KEYCODE_SPACE,
            "dpad_up" to android.view.KeyEvent.KEYCODE_DPAD_UP,
            "dpad_down" to android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            "dpad_left" to android.view.KeyEvent.KEYCODE_DPAD_LEFT,
            "dpad_right" to android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
            "dpad_center" to KeyEvent.KEYCODE_DPAD_CENTER,
        )
    }
}

/** WebSocket 工厂接口（测试可伪造）。 */
interface ScriptSocketFactory {
    fun connect(
        url: String,
        headers: Map<String, String>,
        listener: ScriptSocketListener,
    ): ScriptSocket
}

interface ScriptSocketListener {
    fun onMessage(text: String)

    fun onClosed(
        code: Int,
        reason: String?,
    )
}

interface ScriptSocket {
    fun send(text: String): Boolean

    fun close()
}

/** OkHttp 生产实现。失败（onFailure）按 onClosed(code=-1) 上报。 */
class OkHttpSocketFactory(
    private val client: OkHttpClient,
) : ScriptSocketFactory {
    override fun connect(
        url: String,
        headers: Map<String, String>,
        listener: ScriptSocketListener,
    ): ScriptSocket {
        val request = okhttp3.Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> addHeader(k, v) }
        }.build()
        val ws = client.newWebSocket(
            request,
            object : okhttp3.WebSocketListener() {
                override fun onMessage(
                    webSocket: okhttp3.WebSocket,
                    text: String,
                ) {
                    listener.onMessage(text)
                }

                override fun onClosed(
                    webSocket: okhttp3.WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    listener.onClosed(code, reason)
                }

                override fun onFailure(
                    webSocket: okhttp3.WebSocket,
                    t: Throwable,
                    response: okhttp3.Response?,
                ) {
                    listener.onClosed(-1, t.message)
                }
            },
        )
        return object : ScriptSocket {
            override fun send(text: String): Boolean = ws.send(text)

            override fun close() {
                ws.close(1000, null)
            }
        }
    }
}
