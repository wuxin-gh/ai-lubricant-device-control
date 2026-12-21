package dev.devicecontrol.app.scripts

import android.content.Context
import android.util.Log
import dev.devicecontrol.app.CoreGraph
import dev.devicecontrol.app.command.CommandException
import dev.devicecontrol.app.command.ErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 无障碍脚本运行时（App 侧唯一入口，7 个 `script_*` 命令都打到这里）。
 *
 * 架构约束（与服务端契约）：
 *  - **App 是哑执行器**：部署/启停/对账全部由服务端驱动；本类不猜服务端意图，
 *    只把"期望状态（desired）"和"实际状态（status）"如实持久化并上报；
 *  - **单实例**：同一 script_id 同时最多一个运行线程（幂等 start）；
 *  - **失败只检测不重试**：崩溃/超时/假死一律记录终态 + 上报，重启策略归服务端
 *    对账层（对齐节点自愈守护的分工）;
 *  - **boot 续跑**：设备重启后按本地 state（desired=RUNNING 且 manifest.autostart）
 *    拉起，服务端恢复连接后对账再校正。
 *
 * 线程模型：每脚本一个 daemon 线程跑 Rhino；watchdog 在服务 scope 的协程里巡检；
 * 状态读写有锁/原子保护，实例表用 [ConcurrentHashMap]。
 */
class ScriptRuntimeManager(
    context: Context,
    private val graph: CoreGraph,
    private val scope: CoroutineScope,
    okHttpClient: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    /** app 当前配对的服务端地址（CredentialStore.serverUrl 原样）；未配对返回 null。
     *  由 service 注入（service 持有 credentialStore），core 不引入新全局。 */
    private val serverUrlProvider: () -> String? = { null },
    /** 有脚本在跑 / 全部停下（含自退）时回调；悬浮停止按钮据它显隐。 */
    private val onRunningChanged: ((running: Boolean) -> Unit)? = null,
    /** 上行事件（本地急停状态）；WS 未连接时返回 false，事件静默丢弃。 */
    private val emitEvent: ((kind: String, data: JsonObject) -> Boolean)? = null,
) {
    val store = ScriptStore(File(context.filesDir, SCRIPTS_DIR))

    private val downloader = ScriptDownloader(okHttpClient)
    private val ops: ScriptDeviceOps = CoreGraphDeviceOps(graph, context)
    private val socketFactory: ScriptSocketFactory = OkHttpSocketFactory(okHttpClient)

    private val instances = ConcurrentHashMap<String, RunningScript>()
    private val logs = ConcurrentHashMap<String, ScriptLogRing>()
    private val autostartDone = AtomicBoolean(false)

    /** 本地急停闸门：落盘持久化，离线/重启均拒绝自动化启动，直到本地显式恢复。 */
    private val stopLatch = ScriptStopLatch(File(context.filesDir, "$SCRIPTS_DIR/.stop_latch"))

    /**
     * 无障碍服务当前是否可用（三元判定：系统开关开 + 本服务在启用列表 + 实例在）。
     * status 出参 a11y_ready 与桥接 dc.accessibilityReady() 共用。
     */
    fun isAccessibilityReady(): Boolean = ops.accessibilityReady()

    // ── 命令面：deploy / start / stop / status / list / log / remove ──────────

    /** `script_deploy`：下载或内联 → 校验 → 原子落盘。部署不影响正在运行的实例。 */
    suspend fun deploy(
        scriptId: String,
        version: String,
        manifestJson: JsonObject,
        url: String?,
        sourceB64: String?,
        sha256: String?,
    ): JsonObject {
        val manifest = ScriptManifest.parse(manifestJson)
        manifest.validate(expectId = scriptId)
        require(ScriptManifest.isSafeName(version)) {
            "version must match [A-Za-z0-9._-]{1,64}: '$version'"
        }
        val bytes = withContext(Dispatchers.IO) {
            if (url != null) {
                downloader.download(url, sha256)
            } else {
                ScriptSource.decodeBase64(sourceB64 ?: throw IllegalArgumentException("either 'url' or 'source_b64' is required"))
            }
        }
        ScriptSource.requireSizeOk(bytes)
        ScriptSource.verifySha256(bytes, sha256)
        val installed = store.install(scriptId, version, manifest, String(bytes, Charsets.UTF_8))
        logs.getOrPut(scriptId) { ScriptLogRing() }.append("deploy version=${installed.version}")
        return buildJsonObject {
            put("script_id", scriptId)
            put("version", version)
            put("installed", true)
        }
    }

    /** `script_start`：幂等。版本缺省 = current_version。 */
    fun start(
        scriptId: String,
        version: String?,
        args: JsonObject?,
    ): JsonObject {
        val live = instances[scriptId]?.takeIf { !it.finished }
        when (startDisposition(live?.version, version)) {
            "IDEMPOTENT" -> return statusObject(scriptId) // 同版本已在跑：幂等返回现状
            "RESTART" -> {
                // 已在跑但请求的是新版本：旧实例退出后用新代码重启（服务端系统脚本
                // 更新后 deploy 换 current_version，幂等返回会让新代码永远跑不上）。
                logs.getOrPut(scriptId) { ScriptLogRing() }
                    .append("start: version ${live!!.version} -> $version, restarting")
                live.requestKill(ScriptAbortReason.STOPPED)
                live.thread.join(STOP_JOIN_MS)
                if (live.thread.isAlive) {
                    // 旧实例杀不掉：绝不能再起一个——两个脚本同时驱动 UI 会互相打架。
                    throw CommandException(
                        ErrorCode.NOT_READY,
                        "previous version still running, cannot switch to version $version",
                    )
                }
            }
            else -> Unit // FRESH：无活实例，走正常拉起
        }
        // 本地急停闸门优先于一切启动来源（服务端对账/手工 start）：离线也生效。
        if (stopLatch.isActive()) {
            emitEvent?.invoke(EVENT_LOCAL_STOP, buildJsonObject {
                put("mode", "stop_all")
                put("reason", "rejected_start")
                put("script_id", scriptId)
            })
            throw CommandException(
                ErrorCode.NOT_READY,
                "local emergency stop active; resume automation from the phone overlay first",
            )
        }
        val resolvedVersion = version ?: store.state(scriptId).currentVersion
            ?: throw CommandException(ErrorCode.NOT_FOUND, "script not deployed: $scriptId")
        val manifest = store.loadManifest(scriptId, resolvedVersion)
            ?: throw CommandException(ErrorCode.NOT_FOUND, "script not deployed: $scriptId@$resolvedVersion")
        val source = store.readSource(scriptId, resolvedVersion)
            ?: throw CommandException(ErrorCode.NOT_FOUND, "script source missing: $scriptId@$resolvedVersion")
        manifest.validate(expectId = scriptId)

        store.setDesired(scriptId, ScriptDesired.RUNNING)
        val rs = RunningScript(scriptId, resolvedVersion, manifest, source, args ?: JsonObject(emptyMap()))
        instances[scriptId] = rs
        logs.getOrPut(scriptId) { ScriptLogRing() }
        rs.thread.start()
        rs.watchdog = startWatchdog(rs)
        onRunningChanged?.invoke(true)
        return statusObject(scriptId)
    }

    /** `script_stop`：置 desired=STOPPED、强杀、等线程退出（最多 [STOP_JOIN_MS]）。 */
    fun stop(scriptId: String): JsonObject {
        store.setDesired(scriptId, ScriptDesired.STOPPED)
        instances[scriptId]?.takeIf { !it.finished }?.let { rs ->
            rs.requestKill(ScriptAbortReason.STOPPED)
            rs.thread.join(STOP_JOIN_MS)
            if (rs.thread.isAlive) {
                logs.getOrPut(scriptId) { ScriptLogRing() }
                    .append("stop: script thread still alive after ${STOP_JOIN_MS}ms")
            }
        }
        notifyRunningChanged()
        return statusObject(scriptId)
    }

    /** 还有活着的运行实例吗（STARTING/RUNNING 且未 finished）。 */
    private fun hasRunning(): Boolean = instances.values.any { !it.finished }

    private fun notifyRunningChanged() {
        onRunningChanged?.invoke(hasRunning())
    }

    /** 供 service 判断悬浮按钮显隐（重连后按实时状态刷新）。 */
    fun hasRunningScripts(): Boolean = hasRunning()

    /** 本地急停闸门是否激活（悬浮按钮渲染 / 服务端拒绝启动的本地依据）。 */
    fun isStopLatched(): Boolean = stopLatch.isActive()

    /**
     * 急停闸门对设备命令的门控：闸门激活时拦截一切会驱动手机的 mutating 命令，
     * 只放行读取类与脚本管理类（stop/status/list/log/remove/deploy 仍可用），
     * 否则用户点了「停止控制」还能被远程点击/输入，等于没停。
     */
    fun isControlBlockedByLatch(cmd: String): Boolean {
        if (!stopLatch.isActive()) return false
        return cmd !in LATCH_ALLOWED_COMMANDS
    }

    /** `script_status`（单个）/`script_list`（全部）：统一 `{"scripts":[...]}`。 */
    fun statuses(scriptId: String? = null): JsonObject {
        val ids = scriptId?.let { listOf(it) }
            ?: (store.listScriptIds() + instances.keys).distinct().sorted()
        return buildJsonObject {
            putJsonArray("scripts") {
                for (id in ids) add(statusObject(id))
            }
        }
    }

    /** `script_log`：内存环形缓冲尾部。 */
    fun log(
        scriptId: String,
        tailBytes: Int?,
        tailLines: Int?,
    ): JsonObject {
        val ring = logs[scriptId]
        return buildJsonObject {
            put("script_id", scriptId)
            put("log", ring?.snapshot(tailBytes ?: ScriptLogRing.DEFAULT_TAIL_BYTES, tailLines) ?: "")
        }
    }

    /** `script_remove`：先停（desired=STOPPED），再删落盘与日志。 */
    fun remove(scriptId: String): JsonObject {
        stop(scriptId)
        store.remove(scriptId)
        logs.remove(scriptId)
        return buildJsonObject {
            put("script_id", scriptId)
            put("removed", true)
        }
    }

    // ── boot 续跑 / 全停 ─────────────────────────────────────────────────────

    /**
     * 设备重启后本地续跑（每进程一次）：desired=RUNNING 且 manifest.autostart 的
     * 脚本直接拉起；失败静默记录（服务端对账层随后校正）。autostart=false 的脚本
     * 不本地拉起——它们由服务端连接后显式 start。
     */
    fun autostartInstalled() {
        if (!autostartDone.compareAndSet(false, true)) return
        if (stopLatch.isActive()) {
            Log.i(TAG, "autostart skipped: local emergency stop latch active")
            return
        }
        for (id in store.listScriptIds()) {
            runCatching {
                val state = store.state(id)
                if (ScriptDesired.fromWire(state.desired) != ScriptDesired.RUNNING) return@runCatching
                val version = state.currentVersion ?: return@runCatching
                val manifest = store.loadManifest(id, version) ?: return@runCatching
                if (!manifest.autostart) return@runCatching
                if (instances.containsKey(id)) return@runCatching
                start(id, version, JsonObject(emptyMap()))
                logs[id]?.append("autostart (boot continuity; server reconcile is authoritative)")
            }.onFailure { t ->
                Log.w(TAG, "autostart failed: $id", t)
                logs.getOrPut(id) { ScriptLogRing() }.append("autostart failed: ${t.message}")
            }
        }
    }

    /**
     * 解除配对/悬浮按钮等场景：停掉所有实例并落 desired=STOPPED。返回停掉的数量。
     * [activateLatch]=true 表示用户主动急停：同时置持久化闸门并上报服务端，
     * 使对账无法把脚本重新拉起（离线时闸门本地生效，重连后 [reportLatchIfActive] 补报）。
     */
    fun stopAll(activateLatch: Boolean = false): Int {
        if (activateLatch) {
            runCatching { stopLatch.activate() }
                .onFailure { Log.e(TAG, "activate local stop latch failed", it) }
        }
        val ids = instances.keys.toList()
        for (id in ids) {
            runCatching { stop(id) }
        }
        notifyRunningChanged()
        if (activateLatch) {
            emitEvent?.invoke(EVENT_LOCAL_STOP, buildJsonObject {
                put("mode", "stop_all")
                put("reason", "user_stop")
                put("stopped", ids.size)
            })
        }
        return ids.size
    }


    /** 本地恢复自动化：清闸门并上行 resume（服务端据此把部署行 desired 改回 running）。 */
    fun resumeAutomation() {
        runCatching { stopLatch.clear() }
            .onFailure { Log.e(TAG, "clear local stop latch failed", it) }
        emitEvent?.invoke(EVENT_LOCAL_STOP, buildJsonObject {
            put("mode", "resume")
            put("source", "overlay")
        })
        notifyRunningChanged()
    }

    /** WS 重连后补报闸门状态：离线期间的急停事件可能已丢，重连必须让服务端收敛。 */
    fun reportLatchIfActive() {
        if (!stopLatch.isActive()) return
        emitEvent?.invoke(EVENT_LOCAL_STOP, buildJsonObject {
            put("mode", "stop_all")
            put("reason", "latch_reconnect")
        })
    }

    // ── 运行实例 ─────────────────────────────────────────────────────────────

    private inner class RunningScript(
        val scriptId: String,
        val version: String,
        val manifest: ScriptManifest,
        val source: String,
        val args: JsonObject,
    ) {
        val startedAtMs = clock()
        val killReason = AtomicReference<ScriptAbortReason?>(null)
        val progressAt = AtomicLong(startedAtMs)
        @Volatile var status: ScriptRunStatus = ScriptRunStatus.STARTING
        @Volatile var error: String? = null
        @Volatile var finished = false
        @Volatile var watchdog: Job? = null
        @Volatile var bridge: ScriptBridge? = null

        /** 强杀原因：显式 killReason（stop/watchdog）优先，其次超时预算。 */
        fun abortReason(): ScriptAbortReason? {
            killReason.get()?.let { return it }
            return if (ScriptWatchdogPolicy.isPastDeadline(startedAtMs, clock(), manifest.timeoutMs)) {
                ScriptAbortReason.TIMEOUT
            } else {
                null
            }
        }

        /** 请求强杀：置原因 → 关 socket/事件 → interrupt（检查线程阻塞在切片内）。 */
        fun requestKill(reason: ScriptAbortReason?) {
            if (reason != null) killReason.compareAndSet(null, reason)
            runCatching { bridge?.close() }
            thread.interrupt()
        }

        val thread: Thread = Thread({ runScript(this) }, "dc-script-$scriptId").apply { isDaemon = true }
    }

    private fun runScript(rs: RunningScript) {
        val ring = logs.getOrPut(rs.scriptId) { ScriptLogRing() }
        ring.append("start version=${rs.version}")
        val bridge = ScriptBridge(
            scriptId = rs.scriptId,
            manifest = rs.manifest,
            argsJson = rs.args,
            ops = ops,
            socketFactory = socketFactory,
            logSink = { message ->
                ring.append(message)
                Log.i(TAG, "${rs.scriptId}: $message")
            },
            abortReason = { rs.abortReason() },
            clock = clock,
            serverUrlProvider = serverUrlProvider,
            controlBlocked = { stopLatch.isActive() },
        )
        rs.bridge = bridge
        rs.status = ScriptRunStatus.RUNNING
        try {
            val engine = RhinoScriptEngine(
                abortReason = { rs.abortReason() },
                installGlobals = bridge::install,
            )
            engine.evaluate(rs.source, "${rs.scriptId}-${rs.version}.js")
            finish(rs, ScriptRunStatus.EXITED, null)
        } catch (aborted: ScriptAbortedError) {
            finish(rs, statusFor(aborted.reason), null)
        } catch (t: Throwable) {
            // Rhino 可能把 Error 包进 WrappedException；沿因果链找强杀标记。
            val aborted = generateSequence(t) { it.cause }.filterIsInstance<ScriptAbortedError>().firstOrNull()
            when {
                aborted != null -> finish(rs, statusFor(aborted.reason), null)
                rs.killReason.get() != null -> finish(rs, statusFor(rs.killReason.get()!!), null)
                else -> finish(rs, ScriptRunStatus.CRASHED, t.message ?: t.toString())
            }
        } finally {
            runCatching { bridge.close() }
        }
    }

    /** 终态收口：每实例恰好一次（幂等由 finished 保证）。 */
    private fun finish(
        rs: RunningScript,
        status: ScriptRunStatus,
        error: String?,
    ) {
        synchronized(rs) {
            if (rs.finished) return
            rs.finished = true
            rs.status = status
            rs.error = error
        }
        rs.watchdog?.cancel()
        val endedAt = clock()
        runCatching { store.recordOutcome(rs.scriptId, status, error, rs.startedAtMs, endedAt) }
        logs[rs.scriptId]?.append(
            "end status=${status.wire}" + (error?.let { " error=$it" } ?: ""),
        )
        instances.remove(rs.scriptId, rs)
        // 最后一个实例退出（自然结束/崩溃/急停）后刷新悬浮按钮显隐。
        notifyRunningChanged()
    }

    private fun startWatchdog(rs: RunningScript): Job = scope.launch {
        val interval = ScriptWatchdogPolicy.watchdogIntervalMs(rs.manifest.heartbeatMs)
        while (isActive && !rs.finished) {
            delay(interval)
            if (rs.finished) break
            val now = clock()
            val pastDeadline = ScriptWatchdogPolicy.isPastDeadline(rs.startedAtMs, now, rs.manifest.timeoutMs)
            val lastProgress = rs.bridge?.lastProgressAtMs() ?: rs.startedAtMs
            val hung = !pastDeadline && ScriptWatchdogPolicy.isHung(lastProgress, now, rs.manifest.heartbeatMs)
            if (pastDeadline || hung) {
                val reason = if (pastDeadline) ScriptAbortReason.TIMEOUT else ScriptAbortReason.HUNG
                logs[rs.scriptId]?.append("watchdog: killing script (${reason.name.lowercase()})")
                rs.requestKill(reason)
                delay(WATCHDOG_GRACE_MS)
                if (!rs.finished) rs.requestKill(reason) // 第二轮：桥接已关、线程已 interrupt
                break
            }
        }
    }

    private fun statusFor(reason: ScriptAbortReason): ScriptRunStatus =
        when (reason) {
            ScriptAbortReason.STOPPED -> ScriptRunStatus.KILLED
            ScriptAbortReason.TIMEOUT -> ScriptRunStatus.TIMEOUT
            ScriptAbortReason.HUNG -> ScriptRunStatus.HUNG
        }

    // ── status payload ───────────────────────────────────────────────────────

    private fun statusObject(scriptId: String): JsonObject {
        val state = store.state(scriptId)
        val installed = state.currentVersion
        val manifest = installed?.let { store.loadManifest(scriptId, it) }
        val live = instances[scriptId]?.takeIf { !it.finished }
        val status = live?.status
            ?: ScriptRunStatus.fromWire(state.lastStatus)
            ?: ScriptRunStatus.NOT_DEPLOYED
        return buildJsonObject {
            put("script_id", scriptId)
            manifest?.let { put("name", it.name) }
            put("desired", state.desired)
            put("installed_version", installed)
            put("running_version", live?.version)
            put("status", status.wire)
            put("a11y_ready", isAccessibilityReady())
            (live?.error ?: state.lastError)?.let { put("error", it) }
            put("started_at_ms", live?.startedAtMs ?: state.startedAtMs)
            put("ended_at_ms", if (live != null) 0L else state.endedAtMs)
            manifest?.let {
                put("heartbeat_ms", it.heartbeatMs)
                put("autostart", it.autostart)
                put("timeout_ms", it.timeoutMs)
            }
        }
    }

    companion object {
        /** 上行事件 kind：设备侧本地急停（服务端据 mode 同步部署行 desired）。 */
        const val EVENT_LOCAL_STOP = "script_local_stop"

        /** 急停期间仍可执行的命令：只读观察 + 脚本管理（stop 必须永远可用）。 */
        private val LATCH_ALLOWED_COMMANDS = setOf(
            "get_screen_state",
            "list_apps",
            "get_foreground_app",
            "script_status",
            "script_list",
            "script_log",
            "script_stop",
            "script_remove",
            "script_deploy",
        )

        private const val TAG = "DC:Scripts"
        private const val SCRIPTS_DIR = "scripts"
        private const val STOP_JOIN_MS = 3_000L
        private const val WATCHDOG_GRACE_MS = 1_000L

        /**
         * start 幂等判定（纯函数，可单测）：活实例 + 请求版本 →
         * `RESTART`（换版本重启）/ `IDEMPOTENT`（同版本返回现状）/ `FRESH`（无活实例）。
         * version=null 表示"用 current_version"——与活实例同版本即幂等。
         */
        internal fun startDisposition(liveVersion: String?, requested: String?): String =
            when {
                liveVersion == null -> "FRESH"
                requested == null || requested == liveVersion -> "IDEMPOTENT"
                else -> "RESTART"
            }
    }
}
