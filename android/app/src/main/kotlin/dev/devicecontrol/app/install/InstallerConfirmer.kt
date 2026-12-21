package dev.devicecontrol.app.install

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import dev.devicecontrol.core.accessibility.AccessibilityEventTap
import dev.devicecontrol.core.accessibility.ActionExecutor
import dev.devicecontrol.core.accessibility.ScreenReader
import dev.devicecontrol.core.accessibility.WindowData
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * 系统安装器确认框的自动点击器（设备端）。
 *
 * 只在"本 App 刚交接了一个 APK"（armed）且屏幕上出现**白名单安装器窗口**时才动作。
 * arm/disarm 直接挂在 install job 上：
 *  - arm：`ApkInstaller` 在吊起系统安装器之前调用（此时已有期望包名）；
 *  - disarm：收到期望包的 PACKAGE_ADDED/PACKAGE_REPLACED（成功），或超时归因，或
 *    job 终结、服务销毁。
 *
 * 事件驱动、单消费者、只读窗口树：
 *  - [onEvent] 在无障碍服务主线程被调用，只做入队（绝不同步读树/点击）；
 *  - 去抖 200ms 后 `scanOnce()`：`screenReader.readFreshWindows()` → 白名单窗口 →
 *    `InstallerUiHeuristics.decide` → 点击。
 *
 * HyperOS 注意：弹框可见期间频繁抓取（uiautomator dump/截图）会让安全中心取消安装。
 * 本类只用无障碍窗口树（`readFreshWindows`），不截图、不 dump，并靠去抖 + 每 job
 * 点击上限限频——这是对那条红线的实现级规避。
 *
 * 安全闸（硬性）：
 *  - 未 arm 不点；
 *  - 窗口包名不在白名单、或 MIUI securitycenter 不是 ADB 安装页 → 不点；
 *  - 按钮文案命中排除词（打开/取消/允许/推广位…）→ 不点；
 *  - 「打开」永不点（装完不自动拉起应用）。
 */
class InstallerConfirmer(
    private val context: Context,
    private val registry: InstallJobRegistry,
    private val screenReader: ScreenReader,
    private val actionExecutor: ActionExecutor,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val debounceMs: Long = DEBOUNCE_MS,
    private val installerNotFoundMs: Long = INSTALLER_NOT_FOUND_MS,
    private val confirmTimeoutMs: Long = CONFIRM_TIMEOUT_MS,
    private val watchdogTickMs: Long = WATCHDOG_TICK_MS,
    private val minClickIntervalMs: Long = MIN_CLICK_INTERVAL_MS,
) : AccessibilityEventTap.Listener {

    private data class Armed(
        val jobId: String,
        val expectedPackage: String?,
        val armedAt: Long,
        val deadlineMs: Long,
    )

    private val armed = AtomicReference<Armed?>(null)
    private val scanSignal = Channel<Unit>(Channel.CONFLATED)
    private var consumer: Job? = null
    private var watchdog: Job? = null
    private var receiver: BroadcastReceiver? = null

    private var lastClickSig: String = ""
    private var lastClickAt: Long = 0
    private var clickCount: Int = 0
    private var sawInstallerWindow: Boolean = false

    /** 挂上事件订阅（幂等）。服务/连接建立时调用一次。 */
    fun start() {
        if (consumer != null) return
        AccessibilityEventTap.addListener(LISTENER_ID, this)
        consumer = scope.launch(dispatcher) {
            for (signal in scanSignal) {
                delay(debounceMs)
                scanOnce()
            }
        }
        Log.i(TAG, "started")
    }

    /** 摘掉订阅 + disarm + 注销 receiver。服务销毁/断连时调用。 */
    fun stop() {
        AccessibilityEventTap.removeListener(LISTENER_ID)
        consumer?.cancel()
        consumer = null
        disarmAll("service stopped")
        scanSignal.close()
        Log.i(TAG, "stopped")
    }

    /**
     * arm 一个 job。会在吊起安装器前调用。新 arm 覆盖旧 arm：同一时刻屏幕上只可能
     * 有一个安装器框，旧的标 FAILED(superseded) 并卸载它的 receiver。
     */
    fun arm(jobId: String, expectedPackage: String?, confirm: Boolean) {
        if (!confirm) return
        // 覆盖旧 arm：旧 job 视为被取代（若还没终结）。
        armed.getAndSet(null)?.let { old ->
            if (registry.get(old.jobId)?.isTerminal == false) {
                registry.fail(old.jobId, "superseded by job $jobId", reason = "superseded")
            }
        }
        unregisterReceiver()
        val now = clock()
        armed.set(Armed(jobId, expectedPackage, now, now + confirmTimeoutMs))
        registry.update(
            jobId,
            dev.devicecontrol.app.install.InstallJobRegistry.Stage.AWAITING_CONFIRM,
            90, armedAt = now,
        )
        lastClickSig = ""
        lastClickAt = 0
        clickCount = 0
        sawInstallerWindow = false
        registerReceiver()
        // 有些 ROM 交接后不重发窗口事件：主动触发一次扫描。
        scanSignal.trySend(Unit)
        startWatchdog()
    }

    /** 解除 arm（不改变 job 状态；调用方负责写终态）。 */
    fun disarm(jobId: String) {
        val cur = armed.get()
        if (cur?.jobId == jobId) {
            armed.set(null)
            unregisterReceiver()
            watchdog?.cancel()
            watchdog = null
        }
    }

    fun disarmAll(reason: String) {
        armed.getAndSet(null)?.let { old ->
            if (registry.get(old.jobId)?.isTerminal == false) {
                registry.fail(old.jobId, "install confirm aborted: $reason", reason = reason)
            }
        }
        unregisterReceiver()
        watchdog?.cancel()
        watchdog = null
    }

    // ── 事件入口（无障碍主线程；只入队）──────────────────────────────────────

    override fun onEvent(event: AccessibilityEventTap.AccessibilityEventData) {
        val cur = armed.get() ?: return
        val pkg = event.packageName ?: return
        if (pkg !in InstallerOemTable.INSTALLER_PACKAGES) return
        if (clock() > cur.deadlineMs) return
        scanSignal.trySend(Unit)
    }

    // ── 扫描 ─────────────────────────────────────────────────────────────────

    private suspend fun scanOnce() {
        val cur = armed.get() ?: return
        val windows: List<WindowData> = runCatching { screenReader.readFreshWindows() }
            .onFailure { Log.w(TAG, "readFreshWindows failed", it) }
            .getOrNull() ?: return
        val window = InstallerUiHeuristics.matchInstallerWindow(windows)
        if (window == null) {
            // 交接后一直没见到安装器窗口 → 由 watchdog 归因 installer_not_found。
            return
        }
        sawInstallerWindow = true
        when (val decision = InstallerUiHeuristics.decide(window)) {
            is InstallerUiHeuristics.Decision.Click -> {
                if (isDuplicateClick(decision)) return
                performClick(decision, windows)
                clickCount++
                if (decision.text in InstallerOemTable.COMPLETE_TEXTS ||
                    InstallerOemTable.COMPLETE_TEXTS.any { decision.text.contains(it, true) }
                ) {
                    // 点了「完成」：安装已落盘但可能还没等到 PACKAGE_ADDED，先以 UI 证据
                    // 兜底成功（若 receiver 随后也到，终态 latch 会忽略）。
                    succeed(cur.jobId, evidence = "installer_ui_done")
                }
            }
            is InstallerUiHeuristics.Decision.NeedsUser -> {
                fail(cur.jobId, "installer needs user action: ${decision.evidence}", reason = "needs_user_action")
            }
            is InstallerUiHeuristics.Decision.Blocked -> {
                fail(cur.jobId, "installer blocked by policy: ${decision.evidence}", reason = "blocked_by_policy")
            }
            InstallerUiHeuristics.Decision.Wait -> {
                // 页面可能是过渡态（扫描中/加载中），等下一个事件。
            }
        }
    }

    private fun isDuplicateClick(d: InstallerUiHeuristics.Decision.Click): Boolean {
        val sig = "${d.text}|${d.cx}|${d.cy}"
        val now = clock()
        if (sig == lastClickSig && now - lastClickAt < minClickIntervalMs) return true
        if (clickCount >= MAX_CLICKS) return true
        lastClickSig = sig
        lastClickAt = now
        return false
    }

    private suspend fun performClick(d: InstallerUiHeuristics.Decision.Click, windows: List<WindowData>) {
        val viaNode = actionExecutor.clickNode(d.nodeId, windows)
        if (viaNode.isSuccess) {
            Log.i(TAG, "clicked node '${d.text}'")
            return
        }
        // 节点不可点/已 stale：退回按坐标点（dispatchGesture）。
        val viaTap = actionExecutor.tap(d.cx.toFloat(), d.cy.toFloat())
        if (viaTap.isSuccess) {
            Log.i(TAG, "tapped coords for '${d.text}' at (${d.cx},${d.cy})")
        } else {
            Log.w(TAG, "click failed for '${d.text}': ${viaNode.exceptionOrNull()?.message} / ${viaTap.exceptionOrNull()?.message}")
        }
    }

    // ── 成功/失败 ────────────────────────────────────────────────────────────

    private fun succeed(jobId: String, evidence: String) {
        registry.update(
            jobId,
            dev.devicecontrol.app.install.InstallJobRegistry.Stage.SUCCEEDED,
            100, evidence = evidence,
        )
        disarm(jobId)
        Log.i(TAG, "install job $jobId succeeded ($evidence)")
    }

    private fun fail(jobId: String, error: String, reason: String) {
        registry.fail(jobId, error, reason = reason)
        disarm(jobId)
        Log.w(TAG, "install job $jobId failed ($reason): $error")
    }

    // ── 看门狗（超时归因）────────────────────────────────────────────────────

    private fun startWatchdog() {
        watchdog?.cancel()
        watchdog = scope.launch(dispatcher) {
            while (true) {
                delay(watchdogTickMs)
                val cur = armed.get() ?: return@launch
                val now = clock()
                if (!sawInstallerWindow && now - cur.armedAt > installerNotFoundMs) {
                    fail(cur.jobId, "no installer window appeared after handoff", reason = "installer_not_found")
                    return@launch
                }
                if (now > cur.deadlineMs) {
                    fail(cur.jobId, "install confirmation timed out", reason = "timeout")
                    return@launch
                }
            }
        }
    }

    // ── PACKAGE_ADDED / REPLACED receiver ────────────────────────────────────

    private fun registerReceiver() {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val action = intent.action ?: return
                if (action != Intent.ACTION_PACKAGE_ADDED && action != Intent.ACTION_PACKAGE_REPLACED) return
                val pkg = intent.data?.schemeSpecificPart ?: return
                val cur = armed.get() ?: return
                // 期望包未知时，只在已见到安装器窗口的前提下接受（降低误判）。
                val match = when (val expected = cur.expectedPackage) {
                    null -> sawInstallerWindow
                    else -> pkg == expected
                }
                if (!match) return
                succeed(cur.jobId, evidence = if (action == Intent.ACTION_PACKAGE_REPLACED) "package_replaced" else "package_added")
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        runCatching {
            ContextCompat.registerReceiver(context, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
        }.onFailure { Log.w(TAG, "register package receiver failed", it) }
    }

    private fun unregisterReceiver() {
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
    }

    companion object {
        private const val TAG = "DC:InstallerConfirmer"
        private const val LISTENER_ID = "install-confirmer"
        /** 事件去抖：合并突发窗口事件，避免高频读树。 */
        private const val DEBOUNCE_MS = 200L
        /** 同相位同位置点击的最小间隔，防连点触发 ROM 防自动化。 */
        private const val MIN_CLICK_INTERVAL_MS = 1200L
        /** 每个 job 的点击上限（安装→完成一般 2-3 次）。 */
        private const val MAX_CLICKS = 6
        /** 交接后多久没见到安装器窗口判 installer_not_found。 */
        private const val INSTALLER_NOT_FOUND_MS = 8_000L
        /** 整体确认超时。 */
        private const val CONFIRM_TIMEOUT_MS = 120_000L
        private const val WATCHDOG_TICK_MS = 1_000L
    }
}