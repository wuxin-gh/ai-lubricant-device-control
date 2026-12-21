package dev.devicecontrol.app

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import dev.devicecontrol.app.command.CommandDispatcher
import dev.devicecontrol.app.command.CommandHandlers
import dev.devicecontrol.app.net.ConnectionState
import dev.devicecontrol.app.net.ConnectionStateHolder
import dev.devicecontrol.app.net.PairingClient
import dev.devicecontrol.app.net.WsClient
import dev.devicecontrol.app.storage.CredentialStore
import dev.devicecontrol.app.storage.DeviceCredential
import dev.devicecontrol.app.ui.MainActivity
import dev.devicecontrol.core.accessibility.OverlayCommandIndicator
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

/**
 * The foreground service that owns the [WsClient] connection loop.
 *
 * Why a foreground service: the device dials the server (NAT traversal), so the
 * connection must outlive the Activity — the user will background the app, the
 * screen will turn off, and Doze would freeze a background process and stall
 * heartbeats → 4010. A foreground service with `foregroundServiceType="specialUse"`
 * (Android 14+) is the contract that keeps us running.
 *
 * The persistent notification is a privacy obligation, not decoration: it says the
 * device is being remotely controlled, so a user who didn't initiate a session
 * sees it. [FOREGROUND_NOTIFICATION_ID] is fixed so the notification is updated in
 * place rather than stacking.
 */
class ControlForegroundService : Service() {
    // scope 兜底异常处理器：连接循环/配对循环里的任何未捕获异常只记日志，
    // 不再带崩进程（此前一次网络拨号异常 = 整个 app 崩溃 → START_STICKY 拉起
    // → 重连 → 再崩，即「连接中/重试中循环 + 程序崩溃」的观感）。
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, t ->
                android.util.Log.e("DC:Service", "connection task failed", t)
                ConnectionStateHolder.set(ConnectionState.Disconnected(reason = "连接异常，稍后自动重试", willRetry = false))
            },
    )
    private var wsClient: WsClient? = null
    private var connectJob: Job? = null
    private val credentialStore by lazy { CredentialStore(this) }
    /** 保持唤醒开关（MainActivity 本地设置）：服务活着就得把 wakelock 补上——
     *  进程重启/服务重拉后 Activity 不会自动再来一次。unpair 兜底释放。 */
    private val keepAwakeManager by lazy {
        dev.devicecontrol.app.storage.KeepAwakeManager.get(this).apply {
            // 状态 → overlay 窗口：开关/降亮变化同步到无障碍 overlay（Android 13+
            // 后台 App 的睡眠锁会被系统忽略，防息屏靠 overlay 的 KEEP_SCREEN_ON）。
            overlaySink = { enabled, dimmed ->
                dev.devicecontrol.app.ui.KeepAwakeOverlayHolder.get(applicationContext)
                    .apply(enabled, dimmed)
            }
            // 状态 → 统一气泡：显隐/颜色随保持唤醒与降亮态刷新。
            onStateChanged = { _, _ -> refreshControlBubble() }
        }
    }
    /** 保持唤醒 overlay 装配（气泡接管「碰一下就恢复亮度」，见 controlBubble）。 */
    private fun wireKeepAwakeOverlay() {
        dev.devicecontrol.app.ui.KeepAwakeOverlayHolder.get(applicationContext)
        // 用户拧系统亮度滑条 = 明确的「我要亮」：降亮中立即退出（覆盖不撤的话
        // 滑条毫无效果——0.3.23 用户反馈的「调高亮度也没用」即此）。
        keepAwakeManager.registerBrightnessObserver()
    }
    /**
     * 共享 HTTP 客户端。`pingInterval` 是 WebSocket 死链检测的唯一手段：
     * OkHttp 的 WS 不受 readTimeout 约束，不配 ping 就没有任何存活检查——
     * WiFi↔蜂窝切换 / NAT 老化后半开连接会一直停在「已连接」假象（应用层心跳
     * 只写进本地缓冲，不报错）。配 20s 后收不到 pong 会主动 fail → 走既有退避重连。
     */
    private val okHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(20, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }
    private val pairingClient by lazy { PairingClient(okHttpClient) }

    /** A scope that watches the WsClient state and mirrors it into the holder. */
    private var stateMirrorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(FOREGROUND_NOTIFICATION_ID, buildNotification(getString(R.string.status_connecting)))
        // 保持唤醒：按持久化状态补 wakelock（开关开着时进程重启/服务重拉后自动恢复）。
        keepAwakeManager.acquireIfEnabled()
        // 触摸把手回调：点把手 = 用户活动，立即恢复亮档。
        wireKeepAwakeOverlay()
        // 用户触摸信号：无障碍服务经 motionEventSources 观察所有 App 的真实触摸
        // （API 26+，不依赖触摸浏览模式），接到计数器——降亮期间 2s 快巡检读计数
        // 恢复亮档（触摸后 ~2s 内恢复，任何前台 App 下都有效）。
        dev.devicecontrol.core.accessibility.DeviceControlAccessibilityService.keepAwakeActivityListener = {
            keepAwakeManager.onUserTouch()
        }
        // 空闲降亮巡检：开关开着且 3 分钟无操作 → 降为 dim 档（屏幕不灭只压暗）；
        // 任何远程命令/脚本活动经 noteActivity 立即恢复。循环幂等，多次 start 不叠加。
        startKeepAwakeTicker()
        // 网络变化监听：WiFi↔蜂窝切换后旧 socket 绑在消失的接口上，主动重拨
        // 免等 pingInterval/TCP 超时。幂等（回调只注册一次）。
        registerNetworkCallback()
        // 安装确认器：挂无障碍事件订阅（幂等；未 arm 时零动作）。
        installerConfirmer.start()

        when (intent?.action) {
            ServiceActions.ACTION_PAIR -> {
                val url = intent.getStringExtra(ServiceActions.EXTRA_URL)
                val code = intent.getStringExtra(ServiceActions.EXTRA_CODE)
                if (url == null || code == null) {
                    ConnectionStateHolder.set(ConnectionState.Fatal(reason = "地址或配对码缺失", needsRePair = true))
                } else {
                    pair(url, code)
                }
            }
            ServiceActions.ACTION_UNPAIR -> unpair()
            ServiceActions.ACTION_DISCONNECT -> disconnect()
            ServiceActions.ACTION_CONNECT -> startConnection()
            ServiceActions.ACTION_ADB_RECONNECT -> reconnectAdb()
            else -> {
                // No action (or boot start): (re)start connection loop if we have creds.
                if (connectJob == null || connectJob?.isActive != true) {
                    startConnection()
                }
            }
        }
        return START_STICKY
    }



    /** install_apk job registry + executor (adb silent first, fall back to system installer).
     *  Service-scoped so install_status survives across connections. */
    private val installJobs by lazy { dev.devicecontrol.app.install.InstallJobRegistry() }
    private val apkInstaller by lazy { dev.devicecontrol.app.install.ApkInstaller(installJobs, okHttpClient) }

    /**
     * 系统安装器确认框的自动点击器（设备端）。arm/disarm 由 ApkInstaller 在交接触发，
     * PACKAGE_ADDED/REPLACED 或超时归因驱动终态。start() 在服务创建时挂事件订阅。
     */
    private val installerConfirmer by lazy {
        dev.devicecontrol.app.install.InstallerConfirmer(
            context = this,
            registry = installJobs,
            screenReader = (applicationContext as ControlApplication).coreGraph.screenReader,
            actionExecutor = (applicationContext as ControlApplication).coreGraph.actionExecutor,
            scope = scope,
        )
    }

    // ── 自连 adb 通道（2026-11 节点 adb 链路恢复）────────────────────────────
    // AdbBinary.connect() 的主路径是 127.0.0.1:5555（节点 USB 侧 adb tcpip 5555
    // 开启）；RSA 授权弹窗由无障碍运行时自动点。自愈循环 20s 一轮。
    private val adbController by lazy { dev.devicecontrol.app.adb.AdbController() }
    private val adbBinary by lazy { dev.devicecontrol.app.adb.AdbBinary(this, adbController) }
    private var adbSelfHealJob: kotlinx.coroutines.Job? = null
    /** 手动「重连 ADB」进行中的任务（按钮连续点击/自愈循环并发时去重）。 */
    private var adbReconnectJob: kotlinx.coroutines.Job? = null
    /** connect() 串行化：自愈循环、重连后补连、手动重连三处可能同时触发。 */
    private val adbConnectMutex = Mutex()

    // ── 录屏（adb shell screenrecord）────────────────────────────────────────
    private val screenRecordJobs by lazy { dev.devicecontrol.app.record.ScreenRecordJobRegistry() }
    private val screenRecorder by lazy {
        dev.devicecontrol.app.record.ScreenRecorder(
            screenRecordJobs,
            okHttpClient,
            serverUrlProvider = { credentialStore.load()?.serverUrl?.trimEnd('/') + "/mcp/device-control" },
            deviceTokenProvider = { credentialStore.load()?.token },
        )
    }

    /** 最近一次上报的 adb 通道就绪态；null=还没报过（首次 tick 必报一次）。 */
    @Volatile
    private var lastReportedAdbReady: Boolean? = null

    /**
     * adb 通道就绪态变化 → capabilities-changed（ADB/录屏命令声明/撤销）+
     * device_status（网页「初始化」判据 adb_connected）。**掉线也必须报**，否则
     * 服务端仍以为 shell/录屏可用，调用全撞 not_ready。
     */
    private fun reportAdbStateIfChanged() {
        val ready = adbController.isReady
        // 本机 UI（App 状态行）先无条件同步一份：服务端上报按 ready 翻转节流，
        // 但 channel 可能变（tcpip→mdns）而不翻转 ready；StateFlow 按值去重。
        dev.devicecontrol.app.net.AdbStateHolder.set(adbController.state)
        if (ready == lastReportedAdbReady) return
        lastReportedAdbReady = ready
        android.util.Log.i("DC:Service", "adb channel ready=$ready channel=${adbController.state.channel}")
        val client = wsClient ?: return
        client.emitCapabilitiesChanged(
            dev.devicecontrol.app.protocol.Capabilities.forApiLevel(Build.VERSION.SDK_INT, ready),
        )
        client.emitEvent("device_status", dev.devicecontrol.app.net.DeviceInfo.adbStatus(adbController.state))
    }

    /**
     * adb 自愈循环：连接活着就不动；掉线时每 20s 重试 connect（含 tcpip 主路径）。
     *
     * 开关守护（AdbWifiSettingGuard，借鉴 adb-guardian）：无线调试开关是 mDNS 兜底
     * 路径的前提，重启/网络确认/误碰都会把它关掉。通道可用时补一次 pm grant
     * （幂等）；通道掉线且已授权时先写回 `adb_wifi_enabled=1` 再重连——重启后
     * 不需要 USB 或人工去开发者选项，两路都自愈。
     */
    /**
     * adb 通道刚连上就立刻做的维护（**不等**自愈循环下一 tick，最多省 20s �等）：
     * 补 WRITE_SECURE_SETTINGS 授权 + 解「受限设置」锁开无障碍（幂等，失败不致命
     * ——自愈循环 20s 后还会兜底重试）。
     */
    private suspend fun adbPostConnectMaintenance() {
        dev.devicecontrol.app.adb.AdbWifiSettingGuard.ensureGranted(this, adbController)
        dev.devicecontrol.app.adb.AdbWifiSettingGuard.ensureAccessibilityEnabled(this, adbController)
    }

    /**
     * 手动重连自连 adb 通道（App 状态行的「重连」按钮）。不等自愈循环下一 tick：
     * 先写回被关掉的无线调试开关（已授权时），再跑 connect 三路径，成功立刻做
     * 授权/解锁维护。结果经 [AdbStateHolder] 反映到 UI；attempting 期间按钮置灰。
     */
    private fun reconnectAdb() {
        if (adbReconnectJob?.isActive == true) return
        adbReconnectJob = scope.launch {
            dev.devicecontrol.app.net.AdbStateHolder.setAttempting(true)
            try {
                dev.devicecontrol.app.adb.AdbWifiSettingGuard.ensureWirelessDebugEnabled(this@ControlForegroundService)
                if (adbConnectMutex.withLock { adbBinary.connect() }) {
                    adbPostConnectMaintenance()
                }
            } catch (t: Throwable) {
                android.util.Log.w("DC:Service", "manual adb reconnect failed", t)
            } finally {
                // 无论成败都把最新状态推给 UI + 服务端（ready 翻转才上报事件）。
                reportAdbStateIfChanged()
                dev.devicecontrol.app.net.AdbStateHolder.setAttempting(false)
            }
        }
    }

    private fun startAdbSelfHeal() {
        if (adbSelfHealJob?.isActive == true) return
        adbSelfHealJob = scope.launch {
            while (isActive) {
                try {
                    if (adbController.isReady) {
                        // 通道活着：顺手补一次性授权（已授权时零成本直接返回）。
                        dev.devicecontrol.app.adb.AdbWifiSettingGuard.ensureGranted(this@ControlForegroundService, adbController)
                        // 无障碍被「受限设置」锁住时自解锁+自启（Android 13+ adb 侧载）。
                        dev.devicecontrol.app.adb.AdbWifiSettingGuard.ensureAccessibilityEnabled(this@ControlForegroundService, adbController)
                    } else {
                        // 通道掉线：已授权则先把被关掉的无线调试开关写回，再重连。
                        dev.devicecontrol.app.adb.AdbWifiSettingGuard.ensureWirelessDebugEnabled(this@ControlForegroundService)
                        if (adbConnectMutex.withLock { adbBinary.connect() }) {
                            // 重连成功：立刻做授权/解锁维护（本轮内完成，不等下一 tick）。
                            adbPostConnectMaintenance()
                        }
                    }
                    // 通道翻转即上报（含掉线）：服务端网页的初始化状态靠它实时刷新。
                    reportAdbStateIfChanged()
                } catch (t: Throwable) {
                    android.util.Log.w("DC:Service", "adb self-heal tick failed", t)
                }
                kotlinx.coroutines.delay(20_000)
            }
        }
    }

    /**
     * 保持唤醒巡检：常规 20s 一轮（降亮判定 + 状态重申自愈）；降亮期间加速到
     * 2s 一轮（快路径查系统 lastUserActivityTime——任何 App 里用户碰屏都会前移，
     * 不依赖无障碍事件，触摸后 ~2s 内恢复亮档）。
     */
    private var keepAwakeTickerJob: kotlinx.coroutines.Job? = null
    private fun startKeepAwakeTicker() {
        if (keepAwakeTickerJob?.isActive == true) return
        keepAwakeTickerJob = scope.launch {
            while (isActive) {
                try {
                    val scriptRunning = scriptRuntime.hasRunningScripts()
                    if (keepAwakeManager.isDimmed()) {
                        // 降亮中：2s 快巡检（用户触摸立即恢复）。
                        keepAwakeManager.fastTick(scriptRunning)
                        kotlinx.coroutines.delay(2_000)
                    } else {
                        keepAwakeManager.tick(scriptRunning)
                        kotlinx.coroutines.delay(20_000)
                    }
                } catch (t: Throwable) {
                    android.util.Log.w("DC:Service", "keep-awake tick failed", t)
                    kotlinx.coroutines.delay(20_000)
                }
            }
        }
    }

    /**
     * 网络变化回调：切换/掉网后旧 WS socket 多半已死，等 OkHttp 自己察觉
     * （pingInterval 20s 或 TCP 超时）才重连太慢——切网瞬间用户能感觉到「点了
     * 没反应」的盲区。onLost→onAvailable 这一对用 lost 标志门控，避免注册时的
     * 初始 onAvailable 也触发无谓重拨。
     */
    @Volatile
    private var networkLostSinceConnect = false
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onLost(network: android.net.Network) {
                networkLostSinceConnect = true
            }
            override fun onAvailable(network: android.net.Network) {
                if (!networkLostSinceConnect) return  // 初始注册或正常保活，别瞎拨。
                networkLostSinceConnect = false
                wsClient?.forceReconnect()
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (t: Throwable) {
            android.util.Log.w("DC:Service", "registerDefaultNetworkCallback failed", t)
        }
    }
    private fun unregisterNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val cb = networkCallback
        networkCallback = null
        if (cm != null && cb != null) {
            try { cm.unregisterNetworkCallback(cb) } catch (_: Throwable) {}
        }
    }
    /** 无障碍脚本运行时（script_* 命令 + boot 续跑）。服务级生命周期：跨连接保留，
     *  与 installJobs 同形态；unpair 时全停（服务端对账是期望状态的权威源）。 */
    private val scriptRuntime by lazy {
        dev.devicecontrol.app.scripts.ScriptRuntimeManager(
            this,
            (applicationContext as ControlApplication).coreGraph,
            scope,
            okHttpClient,
            serverUrlProvider = { credentialStore.load()?.serverUrl },
            onRunningChanged = { running -> refreshControlBubble(scriptsRunning = running) },
            emitEvent = { kind, data -> wsClient?.emitEvent(kind, data) ?: false },
        )
    }

    /**
     * 统一悬浮气泡（`ControlBubbleOverlay`）：取代 0.3.23 并存的「保持唤醒灰把手」
     * +「急停红绿圆圈」。点气泡=用户活动（降亮恢复）+ 弹出操作面板。
     *
     * 装配点：服务启动时接回调；状态（保持唤醒/降亮/急停/脚本运行）任一变化都调
     * [refreshControlBubble] 推给气泡——气泡自己决定显隐与颜色。
     */
    private val controlBubble by lazy {
        dev.devicecontrol.app.ui.ControlBubbleOverlayHolder.get(applicationContext).apply {
            onToggleKeepAwake = { next -> keepAwakeManager.setEnabled(next) }
            onRestoreBrightness = { restoreBrightnessOverride() }
            onToggleRemoteControl = {
                scope.launch {
                    runCatching {
                        if (scriptRuntime.isStopLatched()) {
                            scriptRuntime.resumeAutomation()
                        } else {
                            scriptRuntime.stopAll(activateLatch = true)
                        }
                    }.onFailure { android.util.Log.e("DC:Service", "bubble stop/resume failed", it) }
                    refreshControlBubble()
                }
            }
            onUserActivity = { keepAwakeManager.onUserTouch() }
        }
    }

    private fun refreshControlBubble(scriptsRunning: Boolean? = null) {
        val acc = dev.devicecontrol.core.accessibility.DeviceControlAccessibilityService.instance
        controlBubble.onHostChanged(acc)
        controlBubble.refresh(
            keepAwakeOn = keepAwakeManager.isEnabled(),
            isDimmed = keepAwakeManager.isDimmed(),
            latched = scriptRuntime.isStopLatched(),
            running = scriptsRunning ?: scriptRuntime.hasRunningScripts(),
        )
    }

    /** 脱困出口：降亮卡在 0.25 且系统亮度滑条无效时，强制撤掉窗口亮度覆盖。 */
    fun restoreBrightnessOverride() {
        keepAwakeManager.noteActivity()
        refreshControlBubble()
    }

    private fun startConnection() {
        val credential = credentialStore.load() ?: run {
            android.util.Log.w("DC:Service", "startConnection: no credential → Idle")
            ConnectionStateHolder.set(ConnectionState.Idle)
            return
        }
        android.util.Log.i("DC:Service", "startConnection: launch connectLoop device=${credential.deviceId} serverUrl=${credential.serverUrl}")
        // 丢弃上一条连接循环：不 cancel 的话旧 loop 会和新 loop 并行跑
        // （两个 socket、两份 register，服务端看到「连接成功」的假象但
        // 响应全被旧 loop 抢走——正是「服务端已连接、app 却一直重连」的一景）。
        connectJob?.cancel()
        stateMirrorJob?.cancel()
        val app = applicationContext as ControlApplication
        val handlers = CommandHandlers(
            app.coreGraph,
            this,
            installJobs = installJobs,
            apkInstaller = apkInstaller,
            installScope = scope,
            onInstallProgress = { job ->
                val client = wsClient
                if (client != null) {
                    kotlinx.serialization.json.buildJsonObject {
                        put("job_id", kotlinx.serialization.json.JsonPrimitive(job.jobId))
                        put("stage", kotlinx.serialization.json.JsonPrimitive(job.stage))
                        put("progress", kotlinx.serialization.json.JsonPrimitive(job.progress))
                        if (job.error != null) put("error", kotlinx.serialization.json.JsonPrimitive(job.error))
                        put("route", kotlinx.serialization.json.JsonPrimitive(job.route))
                    }.let { client.emitEvent("install_progress", it) }
                }
            },
            scripts = scriptRuntime,
            adbController = adbController,
            adbBinaryRef = adbBinary,
            screenRecordJobs = screenRecordJobs,
            screenRecorder = screenRecorder,
            onRecordProgress = { job ->
                val client = wsClient
                if (client != null) {
                    kotlinx.serialization.json.buildJsonObject {
                        put("job_id", kotlinx.serialization.json.JsonPrimitive(job.jobId))
                        put("stage", kotlinx.serialization.json.JsonPrimitive(job.stage))
                        put("progress", kotlinx.serialization.json.JsonPrimitive(job.progress))
                        put("segments", kotlinx.serialization.json.JsonPrimitive(job.segments.size))
                        if (job.error != null) put("error", kotlinx.serialization.json.JsonPrimitive(job.error))
                    }.let { client.emitEvent("screen_record_progress", it) }
                }
            },
            startInstallerActivity = { file ->
                // invoke_installer 降级路径：复用 UpdateClient 的 FileProvider + ACTION_VIEW
                // 装配（跨进程读私有文件必须经 FileProvider）。后台服务上下文启动
                // installer 需要 NEW_TASK flag；返回是否成功吊起。
                runCatching {
                    val uri = androidx.core.content.FileProvider.getUriForFile(
                        this@ControlForegroundService,
                        "${packageName}.fileprovider",
                        file,
                    )
                    val install = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(install)
                    true
                }.onFailure { t ->
                    android.util.Log.e("DC:Service", "cannot start installer", t)
                }.getOrDefault(false)
            },
            // install_apk 读 APK 目标包名（供 confirmer 匹配 PACKAGE_ADDED 与状态回报）。
            resolveArchivePackage = { file ->
                runCatching {
                    @Suppress("DEPRECATION")
                    packageManager.getPackageArchiveInfo(file.absolutePath, 0)?.packageName
                }.getOrNull()
            },
            // installer 路径自动确认器的 arm/disarm。是否真的 arm 由 ApkInstaller 按
            // confirm（调用方参数 × 全局开关）决定。
            armInstallConfirm = { jobId, pkg, confirm ->
                installerConfirmer.arm(jobId, pkg, confirm)
            },
            disarmInstallConfirm = { jobId -> installerConfirmer.disarm(jobId) },
        )
        val dispatcher = CommandDispatcher(
            handlers.dispatch,
            OverlayCommandIndicator(),
            isCommandBlocked = { cmd -> scriptRuntime.isControlBlockedByLatch(cmd) },
            // 每条远程命令 = 一次操作：空闲降亮立即恢复正常亮度（保持唤醒开着的场景）。
            onCommandActivity = { keepAwakeManager.noteActivity() },
        )
        // 启动时若本地急停闸门仍激活，气泡必须出现（否则用户无法在手机上恢复）。
        refreshControlBubble()
        val client = WsClient(okHttpClient, dispatcher).apply {
            onCredentialWiped = { credentialStore.clear() }
            // 上报给服务端网页：register 帧带 device_info（版本/系统/机型/无障碍/
            // adb 通道/上次错误），心跳里探测无障碍开关变化发 device_status 事件，
            // adb 自愈循环探测通道翻转也发 device_status（见 reportAdbStateIfChanged）。
            deviceInfoProvider = { lastError ->
                dev.devicecontrol.app.net.DeviceInfo.build(
                    this@ControlForegroundService,
                    lastError,
                    adbState = adbController.state,
                )
            }
            accessibilityStateProvider = { dev.devicecontrol.app.net.DeviceInfo.accessibilityEnabled(this@ControlForegroundService) }
            capabilitiesProvider = {
                dev.devicecontrol.app.protocol.Capabilities.forApiLevel(
                    Build.VERSION.SDK_INT,
                    adbController.isReady,
                )
            }
        }
        wsClient = client
        // adb 自愈循环：服务活着就保持 adb 通道（tcpip 5555 主路径 + mDNS 备份）。
        startAdbSelfHeal()
        // Mirror the WsClient's state into the holder so the Activity (and the
        // foreground notification) can render it.
        stateMirrorJob = scope.launch {
            client.state.collect { state ->
                ConnectionStateHolder.set(state)
                updateNotificationForState(state)
                // 重连 register 成功即补报本地急停闸门：离线期间的事件可能已丢，
                // 不补报的话服务端 desired=running 的对账会试图重新拉起脚本。
                if (state is ConnectionState.Connected) {
                    scriptRuntime.reportLatchIfActive()
                    refreshControlBubble()
                    // 重连后补一次 adb connect（服务端 register 已按当前就绪态声明
                    // caps；这里只保证通道尽快就绪并同步翻转）。连上立刻做授权/解锁
                    // 维护，不等自愈循环下一 tick。
                    scope.launch {
                        if (adbConnectMutex.withLock { adbBinary.connect() }) {
                            adbPostConnectMaintenance()
                        }
                        reportAdbStateIfChanged()
                    }
                }
            }
        }
        connectJob = scope.launch { client.connectLoop(credential) }
    }



    /**
     * Pairing entry point called from the Activity. Runs the one-shot POST /pair on
     * the IO scope, persists the credential, then starts the connection loop. The
     * result (success / specific failure) is reported via [PairingResult].
     */
    fun pair(serverUrl: String, code: String) {
        scope.launch {
            ConnectionStateHolder.set(ConnectionState.Pairing)
            // 配对请求随带本机信息（版本/系统/机型/无障碍/内网 IP）：服务端在设备记录里
            // 落 device_info，网页在配对完成那一刻就能显示手机信息——不必等 WS register。
            val deviceInfo = runCatching {
                dev.devicecontrol.app.net.DeviceInfo.build(this@ControlForegroundService, null)
            }.getOrNull()
            android.util.Log.i("DC:Service", "pair begin url=$serverUrl deviceInfo=${deviceInfo != null}")
            val result = runCatching { pairingClient.pair(serverUrl, code, deviceInfo) }
            result.onSuccess { pairing ->
                android.util.Log.i("DC:Service", "pair ok device=${pairing.deviceId} serverUrl=${pairing.serverUrl}")
                credentialStore.save(DeviceCredential(
                    serverUrl = pairing.serverUrl,
                    deviceId = pairing.deviceId,
                    token = pairing.token,
                ))
                // Stop any old loop, then start fresh with the new credential.
                wsClient?.stop(userInitiated = true)
                startConnection()
            }.onFailure { t ->
                android.util.Log.e("DC:Service", "pair failed", t)
                val msg = when (t) {
                    is PairingClient.InvalidCodeException -> getString(R.string.pair_invalid_code)
                    is PairingClient.ProtocolMismatchException -> getString(R.string.fatal_version_mismatch)
                    else -> t.message ?: getString(R.string.pair_invalid_code)
                }
                ConnectionStateHolder.set(ConnectionState.Fatal(reason = msg, needsRePair = true))
            }
        }
    }

    /** External stop (from the Activity's "disconnect" button). */
    fun disconnect() {
        wsClient?.stop(userInitiated = true)
    }

    fun unpair() {
        wsClient?.stop(userInitiated = true)
        runCatching { scriptRuntime.stopAll() }
        controlBubble.hide()
        credentialStore.clear()
        // 保持唤醒开关不动：它是用户显式设置且"一直有效"，与配对状态无关。
        ConnectionStateHolder.set(ConnectionState.Idle)
    }

    private fun updateNotificationForState(state: ConnectionState) {
        val text = when (state) {
            is ConnectionState.Connected -> getString(R.string.status_connected) + " · " + state.deviceId
            ConnectionState.Connecting -> getString(R.string.status_connecting)
            ConnectionState.Pairing -> getString(R.string.status_pairing)
            is ConnectionState.Disconnected -> getString(R.string.status_disconnected)
            is ConnectionState.Fatal -> state.reason
            ConnectionState.Idle -> getString(R.string.status_disconnected)
        }
        val nm = getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(FOREGROUND_NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        runCatching { keepAwakeManager.unregisterObservers() }
        installerConfirmer.stop()
        controlBubble.hide()
        wsClient?.stop(userInitiated = false)
        scope.cancel()
        super.onDestroy()
    }

    /**
     * 用户从最近任务里划掉本 App 时，部分 ROM 连 START_STICKY 都不重启。这里挂
     * 一个一秒后的闹钟把服务拉回来：getForegroundService 保证走 startForegroundService
     * 语义（后台态直接 startService 会抛），setAndAllowWhileIdle 不需要精确闹钟
     * 权限、Doze 下也能触发。
     *
     * 只有本地还有凭据（已配对）才挂闹钟：未配对/已解除配对时拉起来也只会转 Idle
     * 并挂着一条多余的前台通知。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (credentialStore.load() == null) return
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val restart = Intent(applicationContext, ControlForegroundService::class.java)
        val pi = PendingIntent.getForegroundService(
            applicationContext,
            4243,
            restart,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1000, pi)
        super.onTaskRemoved(rootIntent)
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentIntent = PendingIntent.getActivity(this, 0, intent, pendingFlags)

        return Notification.Builder(this, ControlApplication.CHANNEL_ID)
            .setContentTitle(getString(R.string.foreground_service_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()
    }

    companion object {
        const val FOREGROUND_NOTIFICATION_ID = 4242

        fun start(context: Context) {
            val intent = Intent(context, ControlForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ControlForegroundService::class.java))
        }
    }
}
