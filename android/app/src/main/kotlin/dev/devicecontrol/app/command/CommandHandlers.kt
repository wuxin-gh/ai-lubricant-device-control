package dev.devicecontrol.app.command

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import dev.devicecontrol.app.CoreGraph
import dev.devicecontrol.core.CoreException
import dev.devicecontrol.core.accessibility.AccessibilityNodeData
import dev.devicecontrol.core.accessibility.BoundsData
import dev.devicecontrol.core.accessibility.DeviceControlAccessibilityService
import dev.devicecontrol.core.accessibility.ScrollDirection
import dev.devicecontrol.core.screencapture.ScreenshotData
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filter
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The command handlers wired into [CommandDispatcher].
 *
 * Each handler is a suspend lambda `suspend (JsonObject) -> JsonElement` returning the
 * `data` for an `ok=true` response. Handlers throw on failure — generally
 * [CommandException] with an explicit wire code, or let a [CoreException] / generic
 * JVM exception bubble — and [CommandDispatcher.mapException] turns the thrown
 * exception into an `ok=false` frame. Keeping the dispatch table as pure business
 * logic and putting error framing in the protocol layer means a handler author
 * never has to think about the wire envelope.
 *
 * Plan.md §1: no default server address, no hard-coded packages. All state flows
 * through [CoreGraph]; handlers never reach for endpoints or bundle identifiers.
 */
class CommandHandlers(
    private val graph: CoreGraph,
    private val context: Context,
    /** install_apk 任务注册表。null 时 install 命令 unsupported。 */
    private val installJobs: dev.devicecontrol.app.install.InstallJobRegistry? = null,
    /** install_apk 的执行器（下载/校验/交给系统安装器，异步跑）。null 时 install 命令 unsupported。 */
    private val apkInstaller: dev.devicecontrol.app.install.ApkInstaller? = null,
    /** install_apk 需要的 coroutine scope（服务级，长于单次 call 的预算）。 */
    private val installScope: kotlinx.coroutines.CoroutineScope? = null,
    /** install_progress 事件出口：把 Job 帧转成 event 帧发给服务端。 */
    private val onInstallProgress: (suspend (dev.devicecontrol.app.install.InstallJobRegistry.Job) -> Unit)? = null,
    /** 吊起系统安装器（FileProvider + ACTION_VIEW）：返回 false = 吊起失败。 */
    private val startInstallerActivity: (suspend (java.io.File) -> Boolean)? = null,
    /** 解析 APK 目标包名（getPackageArchiveInfo）；install_apk 用。 */
    private val resolveArchivePackage: ((java.io.File) -> String?)? = null,
    /** installer 路径自动确认的 arm/disarm（jobId, 期望包, confirm）。 */
    private val armInstallConfirm: ((String, String?, Boolean) -> Unit)? = null,
    private val disarmInstallConfirm: ((String) -> Unit)? = null,
    /** 无障碍脚本运行时。null = 旧装配点未接线，script_* 命令全部 unsupported。 */
    private val scripts: dev.devicecontrol.app.scripts.ScriptRuntimeManager? = null,
    /** 自连 adb 通道控制器。null 或未就绪 = adb 独占命令回 not_ready。 */
    private val adbController: dev.devicecontrol.app.adb.AdbController? = null,
    /** 自连 adb 二进制句柄（pull / 长命令流式 shell）。null = 录屏 unsupported。 */
    private val adbBinaryRef: dev.devicecontrol.app.adb.AdbBinary? = null,
    /** 录屏任务注册表。null = screen_record_* unsupported。 */
    private val screenRecordJobs: dev.devicecontrol.app.record.ScreenRecordJobRegistry? = null,
    /** 录屏执行器。null = screen_record_start unsupported。 */
    private val screenRecorder: dev.devicecontrol.app.record.ScreenRecorder? = null,
    /** 录屏进度出口：把 Job 帧转 screen_record_progress 事件发服务端。 */
    private val onRecordProgress: (suspend (dev.devicecontrol.app.record.ScreenRecordJobRegistry.Job) -> Unit)? = null,
) {
    /** The flat `cmd → handler` table the dispatcher walks. */
    val dispatch: Map<String, suspend (JsonObject) -> JsonElement> =
        listOf(
            "get_screen_state" to ::getScreenState,
            "tap" to ::tap,
            "long_press" to ::longPress,
            "double_tap" to ::doubleTap,
            "swipe" to ::swipe,
            "scroll" to ::scroll,
            "scroll_to_node" to ::scrollToNode,
            "type_text" to ::typeText,
            "set_text" to ::setText,
            "press_key" to ::pressKey,
            "dismiss_keyboard" to ::dismissKeyboard,
            "press_back" to ::pressBack,
            "press_home" to ::pressHome,
            "press_recents" to ::pressRecents,
            "open_app" to ::openApp,
            "list_apps" to ::listApps,
            "get_foreground_app" to ::getForegroundApp,
            "open_url" to ::openUrl,
            // 应用安装/卸载：设备侧系统 UI（安装器 / ACTION_DELETE），需用户确认，
            // 不经过 adb。旧的自连 adb 独占命令（shell/set_device_setting/
            // grant_permission/push_file）已删除，dispatch 与 capabilities 同步移除。
            "install_apk" to ::installApk,
            "install_status" to ::installStatus,
            "uninstall_app" to ::uninstallApp,
            // adb 独占命令（2026-11 节点 adb 链路恢复）：自连 adb（127.0.0.1:5555）
            // 就绪才声明；未就绪回 not_ready（可重试）。白名单两道闸见 shell handler。
            "shell" to ::shell,
            "set_device_setting" to ::setDeviceSetting,
            "grant_permission" to ::grantPermission,
            "push_file" to ::pushFile,
            // 录屏（adb shell screenrecord）：异步 job，screen_record_status 轮询，
            // 产物经 record-upload 端点落 server attachment_store。
            "screen_record_start" to ::screenRecordStart,
            "screen_record_stop" to ::screenRecordStop,
            "screen_record_status" to ::screenRecordStatus,
            // 无障碍脚本运行时（script_*）：App 哑执行器，服务端驱动部署/启停/对账。
            "script_deploy" to ::scriptDeploy,
            "script_start" to ::scriptStart,
            "script_stop" to ::scriptStop,
            "script_status" to ::scriptStatus,
            "script_list" to ::scriptList,
            "script_log" to ::scriptLog,
            "script_remove" to ::scriptRemove,
        ).associate { it.first to it.second }

    // ── get_screen_state ──────────────────────────────────────────────────────────
    // §8.1 + §8.2 + §8.3 + §8.7. include_screenshot defaults false; cursor defaults null.
    // max_nodes is accepted but v0 lets the device pick its own bound — we use cursor
    // pagination (§8.7), so max_nodes is advisory and currently ignored.

    private suspend fun getScreenState(args: JsonObject): JsonElement {
        val includeScreenshot = args["include_screenshot"]?.jsonPrimitive?.booleanOrNull ?: false
        val cursor = args["cursor"]?.let { if (it is JsonNull) null else it.jsonPrimitive.contentOrNull }

        val screen = graph.screenReader.readFresh()
        val rendered = graph.screenReader.render(screen, cursor)

        return buildJsonObject {
            putJsonObject("screen") {
                put("w", rendered.screenInfo.width)
                put("h", rendered.screenInfo.height)
                put("density", rendered.screenInfo.densityDpi)
                put("orientation", rendered.screenInfo.orientation)
            }
            put("tree", rendered.tsv)
            if (rendered.cursor != null) {
                put("next_cursor", rendered.cursor)
            }
            if (includeScreenshot) {
                val shot = graph.screenCapture.captureScreenshot().getOrElse {
                    // Screenshot is best-effort; a failed capture must not fail the whole
                    // read. The tree + screen are still useful on their own.
                    return@buildJsonObject
                }
                put("screenshot", shot.toJson())
            }
        }
    }

    // ── tap / long_press / double_tap ────────────────────────────────────────────
    // §8.4: node_id preferred over coords when present.

    private suspend fun tap(args: JsonObject): JsonElement {
        val windows = graph.screenReader.readFreshWindows()
        val nodeId = args["node_id"]?.jsonPrimitive?.contentOrNull
        if (nodeId != null) {
            graph.actionExecutor.clickNode(nodeId, windows).getOrThrow()
        } else {
            val x = requireFloat(args, "x")
            val y = requireFloat(args, "y")
            graph.actionExecutor.tap(x, y).getOrThrow()
        }
        return buildJsonObject {}
    }

    private suspend fun longPress(args: JsonObject): JsonElement {
        val windows = graph.screenReader.readFreshWindows()
        val nodeId = args["node_id"]?.jsonPrimitive?.contentOrNull
        if (nodeId != null) {
            graph.actionExecutor.longClickNode(nodeId, windows).getOrThrow()
        } else {
            val x = requireFloat(args, "x")
            val y = requireFloat(args, "y")
            val duration = args["duration_ms"]?.jsonPrimitive?.longOrNull ?: 500L
            graph.actionExecutor.longPress(x, y, duration).getOrThrow()
        }
        return buildJsonObject {}
    }

    private suspend fun doubleTap(args: JsonObject): JsonElement {
        val windows = graph.screenReader.readFreshWindows()
        val nodeId = args["node_id"]?.jsonPrimitive?.contentOrNull
        if (nodeId != null) {
            // Core only has coordinate-based doubleTap — resolve node to bounds center first.
            val node = graph.elementFinder.findNodeById(windows, nodeId)
                ?: throw CommandException(ErrorCode.STALE_NODE, "node_id not found: $nodeId")
            val (cx, cy) = node.bounds.center()
            graph.actionExecutor.doubleTap(cx, cy).getOrThrow()
        } else {
            val x = requireFloat(args, "x")
            val y = requireFloat(args, "y")
            graph.actionExecutor.doubleTap(x, y).getOrThrow()
        }
        return buildJsonObject {}
    }

    // ── swipe ────────────────────────────────────────────────────────────────────

    private suspend fun swipe(args: JsonObject): JsonElement {
        val x1 = requireFloat(args, "x1")
        val y1 = requireFloat(args, "y1")
        val x2 = requireFloat(args, "x2")
        val y2 = requireFloat(args, "y2")
        val duration = args["duration_ms"]?.jsonPrimitive?.longOrNull ?: 300L
        graph.actionExecutor.swipe(x1, y1, x2, y2, duration).getOrThrow()
        return buildJsonObject {}
    }

    // ── scroll ───────────────────────────────────────────────────────────────────

    private suspend fun scroll(args: JsonObject): JsonElement {
        val direction = parseDirection(args["direction"])
        val nodeId = args["node_id"]?.jsonPrimitive?.contentOrNull
        if (nodeId != null) {
            val windows = graph.screenReader.readFreshWindows()
            graph.actionExecutor.scrollNode(nodeId, direction, windows).getOrThrow()
        } else {
            graph.actionExecutor.scroll(direction).getOrThrow()
        }
        return buildJsonObject {}
    }

    // ── scroll_to_node ───────────────────────────────────────────────────────────
    // §8.5: ARC-MCP recovery — up to 5 scroll attempts, 300 ms settle each, until the
    // target node is visible. core has no single method for this; composed here.

    private suspend fun scrollToNode(args: JsonObject): JsonElement {
        val nodeId = args["node_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: node_id")

        val initWindows = graph.screenReader.readFreshWindows()
        val node = graph.elementFinder.findNodeById(initWindows, nodeId)
            ?: throw CommandException(ErrorCode.STALE_NODE, "node_id not found: $nodeId")

        // Already on-screen? No-op (§8.5).
        if (node.visible) return buildJsonObject {}

        var currentWindows = initWindows
        repeat(MAX_SCROLL_ATTEMPTS) { attempt ->
            // Re-derive the scrollable ancestor from the CURRENT tree every attempt: node ids
            // are derived from bounds, so a scroll shifts them and an id resolved against the
            // pre-scroll tree can point at the wrong (or a stale) node. Also do NOT drop the
            // Result — a genuine scroll failure (service gone, node no longer scrollable) must
            // surface as ok=false, not silently continue into the "return ok" tail.
            val scrollable = findNearestScrollableAncestor(nodeId, currentWindows)
                ?: throw CommandException(
                    ErrorCode.STALE_NODE,
                    "node_id $nodeId has no scrollable ancestor (attempt ${attempt + 1})",
                )
            graph.actionExecutor.scrollNode(scrollable, ScrollDirection.DOWN, currentWindows)
                .getOrThrow()
            delay(SETTLE_MS)
            currentWindows = graph.screenReader.readFreshWindows()
            val current = graph.elementFinder.findNodeById(currentWindows, nodeId)
                ?: throw CommandException(
                    ErrorCode.STALE_NODE,
                    "node_id $nodeId vanished during scroll (attempt ${attempt + 1})",
                )
            if (current.visible) return buildJsonObject {}
        }
        // Still off-screen after 5 attempts: §8.5 says the caller gives up. We return ok
        // rather than erroring — the command did what it could; the caller re-reads and
        // decides. (An error here would be indistinguishable from "couldn't scroll at all".)
        return buildJsonObject {}
    }

    // ── text input ────────────────────────────────────────────────────────────────

    private suspend fun typeText(args: JsonObject): JsonElement {
        val text = args["text"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: text")
        requireAccessibilityIme("type_text")
        // commitText's Boolean means "IC was available and the call was dispatched", not
        // "the field accepted it" — but false (IC died between isReady() and here, a
        // TOCTOU race) must not surface as ok=true with zero text.
        if (!graph.typeInputController.commitText(text, newCursorPosition = 1)) {
            throw CommandException(
                ErrorCode.NOT_READY,
                "input connection unavailable; focus an editable field first",
            )
        }
        return buildJsonObject {}
    }

    private suspend fun setText(args: JsonObject): JsonElement {
        val nodeId = args["node_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: node_id")
        val text = args["text"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: text")
        val windows = graph.screenReader.readFreshWindows()
        graph.actionExecutor.setTextOnNode(nodeId, text, windows).getOrThrow()
        return buildJsonObject {}
    }

    // ── press_key ─────────────────────────────────────────────────────────────────
    // §8.6 enumeration. back/home have dedicated commands (press_back/press_home) but
    // are also accepted here for convenience. Keys that affect the focused editor
    // (enter, delete, tab, ...) route through the IME input connection so they land on
    // the current field, not anywhere arbitrary.
    //
    // Known gap (not fixed here): `enter` is sent as a synthetic KEYCODE_ENTER. Fields
    // whose `imeOptions` is actionSearch/Done/Go/Send fire their editor action only via
    // `InputConnection.performEditorAction(actionId)`, which core does not expose yet;
    // for those this is a no-op. Surfacing it needs a core `getEditorInfo` + `perform
    // EditorAction` pair — left for when the spec picks the press_key→enter semantics.

    private suspend fun pressKey(args: JsonObject): JsonElement {
        val key = args["key"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: key")
        when (key.lowercase()) {
            "back" -> graph.actionExecutor.pressBack().getOrThrow()
            "home" -> graph.actionExecutor.pressHome().getOrThrow()
            else -> {
                val keyCode = parseKeyCode(key)
                    ?: throw CommandException(ErrorCode.UNSUPPORTED, "unknown key: $key")
                requireAccessibilityIme("press_key '$key'")
                val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
                val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
                // sendKeyEvent's Boolean means IC was available; false (IC died between
                // isReady() and here) must surface, not be swallowed into ok=true.
                if (!graph.typeInputController.sendKeyEvent(down)) {
                    throw CommandException(ErrorCode.NOT_READY, "input connection unavailable")
                }
                if (!graph.typeInputController.sendKeyEvent(up)) {
                    throw CommandException(ErrorCode.NOT_READY, "input connection unavailable")
                }
            }
        }
        return buildJsonObject {}
    }

    private suspend fun dismissKeyboard(@Suppress("UNUSED_PARAMETER") args: JsonObject): JsonElement {
        graph.actionExecutor.dismissKeyboard().getOrThrow()
        return buildJsonObject {}
    }

    private suspend fun pressBack(@Suppress("UNUSED_PARAMETER") args: JsonObject): JsonElement {
        graph.actionExecutor.pressBack().getOrThrow()
        return buildJsonObject {}
    }

    private suspend fun pressHome(@Suppress("UNUSED_PARAMETER") args: JsonObject): JsonElement {
        graph.actionExecutor.pressHome().getOrThrow()
        return buildJsonObject {}
    }

    private suspend fun pressRecents(@Suppress("UNUSED_PARAMETER") args: JsonObject): JsonElement {
        graph.actionExecutor.pressRecents().getOrThrow()
        return buildJsonObject {}
    }

    // ── 应用安装 / 卸载 ──────────────────────────────────────────────────────────
    //
    // 安装（2026-11 恢复 adb 静默）：install_apk 支持两条路，由 route 参数决定：
    //   · "adb"       —— 仅自连 adb 静默安装（`adb install -r`，shell uid 不弹框）；
    //   · "installer" —— 仅设备侧下载 → FileProvider → ACTION_VIEW 系统安装器；
    //   · "auto"(默认) —— adb 就绪则先 adb，失败降级 installer。
    // installer 路若 confirm=true（默认）由设备端 InstallerConfirmer 代点确认框；
    // 安装成功仅在 (a) adb Success 或 (b) 观察到期望包 PACKAGE_ADDED/REPLACED 或
    // 成功页「完成」时才报 succeeded（有证据，不谎报）。装完只点「完成」，不点「打开」。
    // 卸载一律走设备侧 ACTION_DELETE（不执行 pm uninstall），返回 pending_user_confirmation。
    //
    // install_apk 仍是异步命令：ack 立即返回 {job_id, route, stage}，下载/校验/安装
    // 在 installScope 的后台协程里跑，每步经 onInstallProgress 发 install_progress 事件。

    private suspend fun installApk(args: JsonObject): JsonElement {
        val jobs = installJobs
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "install jobs not wired in this build")
        val installer = apkInstaller
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "installer not wired in this build")
        val scope = installScope
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "install scope not wired in this build")
        val startInstaller = startInstallerActivity
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "installer handoff not wired in this build")
        val url = args["apk_url"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: apk_url")
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw CommandException(ErrorCode.BAD_ARGS, "apk_url must be http/https: $url")
        }
        val sha = args["sha256"]?.jsonPrimitive?.contentOrNull ?: ""
        // 旧客户端可能仍带 fallback；已无意义（路由改由 route 决定），静默忽略。
        val requestedRoute = (args["route"]?.jsonPrimitive?.contentOrNull ?: "auto").lowercase()
        if (requestedRoute !in setOf("auto", "adb", "installer")) {
            throw CommandException(ErrorCode.BAD_ARGS, "route must be auto|adb|installer: $requestedRoute")
        }
        val confirm = args["confirm"]?.jsonPrimitive?.booleanOrNull ?: true
        // job_id：服务端注入的（MCP 路径）原样用；没有就 App 生成（网页直发路径）。
        val jobId = args["job_id"]?.jsonPrimitive?.contentOrNull
            ?: "ins_" + java.util.UUID.randomUUID().toString().replace("-", "").take(20)

        // 解析初始路由：adb 就绪且允许 adb → adb，否则 installer。route=adb 但通道未就绪
        // 直接 not_ready（调用方据 retryable 决定重试或改 route）。
        val adbReady = adbController?.isReady == true && adbBinaryRef != null
        val initialRoute = when (requestedRoute) {
            "adb" -> {
                if (!adbReady) {
                    throw CommandException(
                        ErrorCode.NOT_READY,
                        "route=adb requested but adb channel is not connected",
                    )
                }
                "adb"
            }
            "installer" -> "installer"
            else -> if (adbReady) "adb" else "installer"
        }
        // 自动确认是「调用方要」与「App 全局开关」相与。
        val effectiveConfirm = confirm && dev.devicecontrol.app.storage.InstallSettings.isAutoConfirmEnabled(context)

        jobs.create(jobId, initialRoute, effectiveConfirm)
        val onProgress = onInstallProgress
        if (onProgress != null) {
            scope.launch {
                // 只转本 job 的事件；终结帧发出后自行取消，避免 collector 泄漏。
                jobs.progressFlow.filter { it.jobId == jobId }.collect { job ->
                    onProgress(job)
                    if (job.isTerminal) cancel()
                }
            }
        }
        // adb 安装器：只有确定走 adb（初始或 auto）时提供。
        val adbBinary = adbBinaryRef
        val adbInstall = if (requestedRoute != "installer" && adbBinary != null) {
            dev.devicecontrol.app.install.ApkInstaller.AdbInstaller { apk ->
                adbBinary.install(apk).getOrElse { t ->
                    dev.devicecontrol.app.adb.AdbBinary.AdbInstallResult(
                        success = false,
                        output = t.message ?: t.javaClass.simpleName,
                        failureKind = "channel",
                    )
                }
            }
        } else {
            null
        }
        scope.launch {
            installer.run(
                jobId = jobId,
                apkUrl = url,
                sha256 = sha,
                cacheDir = context.cacheDir,
                route = requestedRoute,          // auto/adb/installer：ApkInstaller 据此决定降级
                confirm = effectiveConfirm,
                adbInstall = adbInstall,
                resolveArchivePackage = resolveArchivePackage ?: { null },
                armConfirmer = { id, pkg, c -> armInstallConfirm?.invoke(id, pkg, c) },
                disarmConfirmer = { id -> disarmInstallConfirm?.invoke(id) },
                startInstallerActivity = startInstaller,
            )
        }
        return buildJsonObject {
            put("job_id", jobId)
            put("route", initialRoute)
            put("stage", "started")
            put("confirm", effectiveConfirm)
            // user_confirmation_required 仅对 installer 路且未自动确认时才有意义。
            put("user_confirmation_required", initialRoute == "installer" && !effectiveConfirm)
            put(
                "message",
                if (initialRoute == "adb") "download accepted; silent install via adb in progress"
                else "download accepted; will hand the APK to the system installer" +
                    (if (effectiveConfirm) " (auto-confirm armed)" else " (user confirmation pending)"),
            )
        }
    }

    // ── adb 独占命令（spec §8.9，2026-11 恢复）────────────────────────────────
    // 自连 adb 通道（AdbBinary，主路径 127.0.0.1:5555）就绪才可用：shell 白名单
    // 两道闸、语义化 settings、运行时权限授予、静默卸载、push 文件。

    /** shell 白名单（spec §8.9）：与 mcp_builtin/device_control/protocol.py SHELL_WHITELIST 同步。 */
    private val SHELL_WHITELIST = setOf("pm", "settings", "input", "wm", "svc", "dumpsys")

    /** `settings put` 的语义化 key → (namespace, settings key, 校验范围)。 */
    private val DEVICE_SETTING_KEYS = mapOf(
        "screen_off_timeout" to Triple("system", "screen_off_timeout", 1L..Int.MAX_VALUE.toLong()),
        "stay_on_while_plugged_in" to Triple("global", "stay_on_while_plugged_in", 0L..7L),
        "screen_brightness" to Triple("system", "screen_brightness", 0L..255L),
        "volume_music" to Triple("system", "volume_music", 0L..15L),
        "volume_ring" to Triple("system", "volume_ring", 0L..15L),
    )

    private fun requireAdb(name: String): dev.devicecontrol.app.adb.AdbController {
        val ctl = adbController
            ?: throw CommandException(ErrorCode.NOT_READY, "adb channel not wired in this build")
        if (!ctl.isReady) {
            throw CommandException(
                ErrorCode.NOT_READY,
                "adb channel not connected; waiting for tcpip(127.0.0.1:5555) or wireless debugging ($name)",
            )
        }
        return ctl
    }

    private suspend fun shell(args: JsonObject): JsonElement {
        val command = args["command"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: command")
        val head = command.trim().split(Regex("\\s+")).firstOrNull()?.lowercase() ?: ""
        // 两道闸的第二道（schema description 是第一道）：白名单外的命令一律拒绝，
        // 绝不透传给 adb shell。
        if (head !in SHELL_WHITELIST) {
            throw CommandException(
                ErrorCode.PERMISSION_DENIED,
                "command not in whitelist (${SHELL_WHITELIST.joinToString("/")}): $head",
            )
        }
        val ctl = requireAdb("shell")
        val result = ctl.shell(command.trim())
        val (exitCode, output) = result.getOrElse {
            throw CommandException(ErrorCode.DEVICE_ERROR, "adb shell failed: ${it.message}")
        }
        return buildJsonObject {
            put("exit_code", exitCode)
            put("output", output.take(64 * 1024))
        }
    }

    private suspend fun setDeviceSetting(args: JsonObject): JsonElement {
        val key = args["key"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: key")
        val value = args["value"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: value")
        val (namespace, settingsKey, range) = DEVICE_SETTING_KEYS[key]
            ?: throw CommandException(
                ErrorCode.BAD_ARGS,
                "unsupported setting key: $key (known: ${DEVICE_SETTING_KEYS.keys.joinToString("/")})",
            )
        val numeric = value.toLongOrNull()
            ?: throw CommandException(ErrorCode.BAD_ARGS, "value must be numeric: $value")
        if (numeric !in range) {
            throw CommandException(ErrorCode.BAD_ARGS, "value $numeric out of range for $key")
        }
        val ctl = requireAdb("set_device_setting")
        val result = ctl.shell("settings put $namespace $settingsKey $numeric")
        result.getOrElse {
            throw CommandException(ErrorCode.DEVICE_ERROR, "adb shell failed: ${it.message}")
        }
        return buildJsonObject { put("applied", true) }
    }

    private suspend fun grantPermission(args: JsonObject): JsonElement {
        val pkg = args["package"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: package")
        val permission = args["permission"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: permission")
        val ctl = requireAdb("grant_permission")
        val result = ctl.shell("pm grant $pkg $permission")
        val (_, output) = result.getOrElse {
            throw CommandException(ErrorCode.DEVICE_ERROR, "adb shell failed: ${it.message}")
        }
        if (output.contains("not a changeable permission type", ignoreCase = true)) {
            throw CommandException(ErrorCode.BAD_ARGS, "not a runtime permission: $permission")
        }
        return buildJsonObject { put("granted", true) }
    }

    private suspend fun pushFile(args: JsonObject): JsonElement {
        val url = args["url"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: url")
        val remotePath = args["remote_path"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: remote_path")
        if (!remotePath.startsWith("/")) {
            throw CommandException(ErrorCode.BAD_ARGS, "remote_path must be absolute: $remotePath")
        }
        val ctl = requireAdb("push_file")
        // push 走「下载到 cache → base64 中转 shell 写目标」的近似（文本安全；
        // 二进制由 base64 中转）。远程路径必须可写，否则 shell 返回非 0。
        val cacheDir = context.cacheDir
        val tmp = java.io.File(cacheDir, "push-${System.currentTimeMillis()}")
        try {
            val client = okhttp3.OkHttpClient.Builder()
                .callTimeout(java.time.Duration.ofMinutes(15))
                .build()
            client.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) throw CommandException(ErrorCode.BAD_ARGS, "download failed: HTTP ${resp.code}")
                resp.body?.byteStream()?.use { input -> tmp.outputStream().use { out -> input.copyTo(out) } }
                    ?: throw CommandException(ErrorCode.DEVICE_ERROR, "download body empty")
            }
            val b64 = android.util.Base64.encodeToString(tmp.readBytes(), android.util.Base64.NO_WRAP)
            val result = ctl.shell("echo '$b64' | base64 -d > '$remotePath'")
            val (exitCode, output) = result.getOrElse {
                throw CommandException(ErrorCode.DEVICE_ERROR, "adb shell failed: ${it.message}")
            }
            if (exitCode != 0) {
                throw CommandException(ErrorCode.DEVICE_ERROR, "write failed: ${output.take(200)}")
            }
        } finally {
            tmp.delete()
        }
        return buildJsonObject { put("pushed", true) }
    }

    // ── 录屏（screen_record_*，走 adb shell screenrecord）──────────────────────

    private suspend fun screenRecordStart(args: JsonObject): JsonElement {
        val jobs = screenRecordJobs
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "screen record jobs not wired in this build")
        val runner = screenRecorder
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "screen recorder not wired in this build")
        val scope = installScope
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "record scope not wired in this build")
        val ctl = requireAdb("screen_record_start")
        val maxSeconds = args["max_seconds"]?.jsonPrimitive?.intOrNull ?: 180
        if (maxSeconds !in 1..3600) {
            throw CommandException(ErrorCode.BAD_ARGS, "max_seconds out of range 1..3600: $maxSeconds")
        }
        val jobId = args["job_id"]?.jsonPrimitive?.contentOrNull
            ?: "rec_" + java.util.UUID.randomUUID().toString().replace("-", "").take(20)
        jobs.create(jobId)
        val onProgress = onRecordProgress
        if (onProgress != null) {
            scope.launch {
                jobs.progressFlow.collect { job ->
                    if (job != null && job.jobId == jobId) {
                        onProgress(job)
                    }
                }
            }
        }
        // adbPull / adbStream 由 AdbBinary 提供的字段桥进 runner（handler 只认
        // controller 的 shell 钩子 + 注入的 pull/stream）。
        val adbBinary = adbBinaryRef
        scope.launch {
            runner.run(
                jobId = jobId,
                maxSeconds = maxSeconds,
                adbShell = { cmd -> ctl.shell(cmd) },
                adbPull = { remote, local -> adbBinary?.pull(remote, local)
                    ?: Result.failure(IllegalStateException("adb pull not wired")) },
                adbStream = { cmd -> adbBinary?.shellStreaming(cmd) },
            )
        }
        return buildJsonObject {
            put("job_id", jobId)
            put("route", "adb_screenrecord")
            put("segment_seconds", dev.devicecontrol.app.record.ScreenRecordJobRegistry.SEGMENT_SECONDS)
        }
    }

    private suspend fun screenRecordStop(args: JsonObject): JsonElement {
        val jobs = screenRecordJobs
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "screen record jobs not wired in this build")
        val runner = screenRecorder
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "screen recorder not wired in this build")
        val jobId = args["job_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: job_id")
        val job = jobs.get(jobId) ?: throw CommandException(ErrorCode.NOT_FOUND, "unknown record job: $jobId")
        if (job.stage !in setOf("started", "recording")) {
            throw CommandException(ErrorCode.DEVICE_ERROR, "job not recording (stage=${job.stage})")
        }
        jobs.update(jobId, dev.devicecontrol.app.record.ScreenRecordJobRegistry.Stage.STOPPING)
        val stopped = runner.stop(jobId)
        return buildJsonObject {
            put("job_id", jobId)
            put("stopped", stopped)
        }
    }

    private suspend fun screenRecordStatus(args: JsonObject): JsonElement {
        val jobs = screenRecordJobs
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "screen record jobs not wired in this build")
        val jobId = args["job_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: job_id")
        val job = jobs.get(jobId)
            ?: throw CommandException(ErrorCode.NOT_FOUND, "unknown record job: $jobId")
        return buildJsonObject {
            put("job_id", job.jobId)
            put("stage", job.stage)
            put("progress", job.progress)
            put("segments", job.segments.size)
            putJsonArray("attachments") {
                job.segments.forEach { seg ->
                    add(kotlinx.serialization.json.buildJsonObject {
                        put("index", seg.index)
                        put("attachment_id", seg.attachmentId)
                        put("size_bytes", seg.sizeBytes)
                    })
                }
            }
            if (job.error != null) put("error", job.error)
        }
    }

    private suspend fun installStatus(args: JsonObject): JsonElement {
        val jobs = installJobs
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "install jobs not wired in this build")
        val jobId = args["job_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: job_id")
        val job = jobs.get(jobId)
            ?: throw CommandException(ErrorCode.NOT_FOUND, "unknown install job: $jobId")
        return buildJsonObject {
            put("job_id", job.jobId)
            put("stage", job.stage)
            put("progress", job.progress)
            put("route", job.route)
            if (job.error != null) put("error", job.error)
            if (job.packageName != null) put("package", job.packageName)
            put("confirm", job.confirm)
            if (job.evidence != null) put("evidence", job.evidence)
            if (job.reason != null) put("reason", job.reason)
            // 只有 installer 路且未自动确认、还在等确认时才需要用户动手。
            put(
                "user_confirmation_required",
                job.route == "installer" && !job.confirm &&
                    job.stage in setOf("installing", "awaiting_confirm"),
            )
        }
    }

    /**
     * 卸载：弹设备侧系统卸载确认（`ACTION_DELETE`），不执行 `pm uninstall`。
     *
     * 不需要（也不尝试）检测卸载结果——确认框由系统管理，调用方应把本条命令的
     * `pending_user_confirmation` 当作「已弹窗，等用户操作」，之后用 `list_apps`
     * 或 `get_foreground_app` 复核。包不存在时直接 `not_found`（不弹无意义的确认框）。
     */
    private suspend fun uninstallApp(args: JsonObject): JsonElement {
        val pkg = args["package"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: package")
        // 包名只允许合法字符：拼进 package: Uri 前收敛，避免 intent 注入。
        if (!pkg.matches(PACKAGE_NAME_RE)) {
            throw CommandException(ErrorCode.BAD_ARGS, "invalid package name: $pkg")
        }
        val installed = try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
        if (!installed) {
            throw CommandException(ErrorCode.NOT_FOUND, "package not installed: $pkg")
        }

        val delete = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val started = runCatching { context.startActivity(delete) }.isSuccess
        if (!started) {
            // 少数 ROM 没有处理 ACTION_DELETE 的应用商店/设置页：退回应用详情页，
            // 用户在那里同样能卸载（仍需系统确认）。
            val details = Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$pkg"),
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            val fallbackStarted = runCatching { context.startActivity(details) }.isSuccess
            if (!fallbackStarted) {
                throw CommandException(
                    ErrorCode.DEVICE_ERROR,
                    "no system uninstaller/app-details screen available for $pkg",
                )
            }
        }
        return buildJsonObject {
            put("uninstalled", false)
            put("pending_user_confirmation", true)
            put("message", "system uninstall confirmation shown; the user must confirm on the device")
        }
    }

    // ── apps ──────────────────────────────────────────────────────────────────────
    // core does NOT implement open_app or list_apps (PLAN.md step 8). Use
    // PackageManager directly; the manifest declares QUERY_ALL_PACKAGES for this.
    //
    // BAL (background activity start, Android 10+): `context` here is the foreground
    // Service, which has no visible Activity, so a raw `startActivity` is silently
    // dropped by the system (logged only in logcat, no exception) — the original bug
    // where the command returned ok but the app never opened. The dispatcher now shows
    // a TYPE_ACCESSIBILITY_OVERLAY indicator for the whole duration of the command,
    // which makes this UID count as foreground for the BAL check (same mechanism
    // upstream ARC-MCP relies on). That overlay is added async on the main looper, so
    // the FIRST startActivity can still lose the attach race, and Chinese ROMs (Huawei
    // 后台弹出界面) gate background launches behind their own switch independent of AOSP.
    // We therefore verify the launch actually took the foreground (reading the a11y
    // service's volatile currentPackageName, updated by TYPE_WINDOW_STATE_CHANGED),
    // retry once (by then the overlay is attached), and if it still did not come up
    // report an actionable error instead of a false success. When the a11y service is
    // not connected (unit tests, or the user has not enabled it) we cannot verify, so
    // we preserve the old best-effort ok rather than inventing a failure.
    private suspend fun openApp(args: JsonObject): JsonElement {
        val pkg = args["package"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: package")
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: throw CommandException(
                ErrorCode.NOT_FOUND,
                "no launchable activity found for package: $pkg",
            )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        if (!verifyForeground(pkg)) {
            // Overlay should be attached by now; give BAL a second chance.
            context.startActivity(intent)
        }
        val a11yReady = DeviceControlAccessibilityService.instance != null
        if (a11yReady && !verifyForeground(pkg)) {
            throw CommandException(
                ErrorCode.DEVICE_ERROR,
                "did not come to the foreground: $pkg — allow this app to " +
                    "display over other apps and (on Chinese ROMs) enable " +
                    "background pop-up / auto-start for it",
            )
        }
        return buildJsonObject {}
    }

    /**
     * Polls the accessibility service's reported foreground package until it equals
     * [pkg], for up to [OPEN_APP_FOREGROUND_TIMEOUT_MS]. Returns false on timeout or
     * when the service is not connected (caller decides whether that is a failure).
     */
    private suspend fun verifyForeground(pkg: String): Boolean {
        val service = DeviceControlAccessibilityService.instance ?: return false
        val deadline = SystemClock.elapsedRealtime() + OPEN_APP_FOREGROUND_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (service.getCurrentPackageName() == pkg) return true
            delay(OPEN_APP_FOREGROUND_POLL_MS)
        }
        return service.getCurrentPackageName() == pkg
    }

    private suspend fun listApps(args: JsonObject): JsonElement {
        val includeSystem = args["include_system"]?.jsonPrimitive?.booleanOrNull ?: false
        val pm = context.packageManager
        val resolved = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            PackageManager.MATCH_ALL,
        )
        val apps = resolved.mapNotNull {
            val pkg = it.activityInfo.packageName
            if (!includeSystem && isSystemPackage(pm, pkg)) null
            else buildJsonObject {
                put("package", pkg)
                put("name", it.loadLabel(pm).toString())
            }
        }
        return buildJsonObject {
            putJsonArray("apps") {
                apps.forEach { add(it) }
            }
        }
    }

    // ── foreground / urls (non-privileged extensions) ─────────────────────────────

    /**
     * The app currently holding the foreground window. The data is already
     * maintained for free by the accessibility service (`TYPE_WINDOW_STATE_CHANGED`
     * updates a volatile field) — this command only surfaces it. Returns
     * `not_ready` when the service is not connected, rather than reporting an
     * empty package as if nothing were foregrounded.
     */
    private suspend fun getForegroundApp(@Suppress("UNUSED_PARAMETER") args: JsonObject): JsonElement {
        val service = DeviceControlAccessibilityService.instance
            ?: throw CommandException(ErrorCode.NOT_READY, "accessibility service not connected")
        val pkg = service.getCurrentPackageName()
            ?: throw CommandException(ErrorCode.NOT_READY, "foreground package not yet observed")
        return buildJsonObject {
            put("package", pkg)
            service.getCurrentActivityName()?.let { put("activity", it) }
        }
    }

    /**
     * Opens a URL in the default handler — the non-privileged half of
     * mobile-mcp's `mobile_open_url`. Goes through the same BAL path as
     * `open_app` (the dispatcher's overlay indicator is what makes a background
     * `startActivity` legal), so it inherits both the retry-once race handling
     * and the Chinese-ROM "background pop-up" caveat.
     *
     * Only http/https are accepted by default, matching the reference tool's
     * policy: `intent://`, `mailto:` and custom schemes can trigger privileged
     * actions in other apps, which is a real attack surface for an
     * agent-driven device. `allow_unsafe_schemes=true` opts out explicitly.
     */
    private suspend fun openUrl(args: JsonObject): JsonElement {
        val url = args["url"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: url")
        val allowUnsafe = args["allow_unsafe_schemes"]?.jsonPrimitive?.booleanOrNull ?: false
        val scheme = url.substringBefore(":", "").lowercase()
        if (!allowUnsafe && scheme != "http" && scheme != "https") {
            throw CommandException(
                ErrorCode.BAD_ARGS,
                "only http/https schemes are accepted (pass allow_unsafe_schemes to override): $url",
            )
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // An implicit VIEW has no guaranteed handler; without one, startActivity
        // throws ActivityNotFoundException — report it as not_found rather than
        // letting it map to an anonymous device_error.
        if (intent.resolveActivity(context.packageManager) == null) {
            throw CommandException(ErrorCode.NOT_FOUND, "no app can handle the url: $url")
        }
        val target = url.substringBefore("/").substringAfter("://")
        runCatching { context.startActivity(intent) }
        if (!verifyForegroundHost(target)) {
            context.startActivity(intent) // overlay attached by now; give BAL a second chance
        }
        return buildJsonObject {}
    }

    /**
     * Foreground check for `open_url`: the foreground host (domain) cannot be
     * compared against a package name, so this only confirms that the a11y
     * service exists and the foreground changed away from our own package. When
     * the service is unavailable it is a no-op — best-effort, like open_app's.
     */
    private suspend fun verifyForegroundHost(host: String): Boolean {
        val service = DeviceControlAccessibilityService.instance ?: return true
        val deadline = SystemClock.elapsedRealtime() + OPEN_APP_FOREGROUND_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val pkg = service.getCurrentPackageName()
            // A browser handling the url is a different package than ours; the
            // exact match is not knowable here, so any foreign foreground counts.
            if (pkg != null && pkg != context.packageName) return true
            delay(OPEN_APP_FOREGROUND_POLL_MS)
        }
        val pkg = service.getCurrentPackageName()
        return pkg != null && pkg != context.packageName
    }

    // ── internals ─────────────────────────────────────────────────────────────────

    /**
     * Fails with the accurate error when the accessibility IME is unusable.
     *
     * Two different situations look the same to [TypeInputController.isReady] but need
     * different codes, because only one of them is fixable by the caller:
     *
     * - Below API 33 `android.accessibilityservice.InputMethod` does not exist, so no
     *   amount of focusing will ever make typing work → `unsupported`. Saying `not_ready`
     *   here would invite an endless focus-and-retry loop.
     * - On API 33+ a false [TypeInputController.isReady] means no editable field has
     *   input started → `not_ready`, which the caller fixes by tapping a field first.
     *
     * These commands are also dropped from the registered capability set below API 33
     * (see [dev.devicecontrol.app.protocol.Capabilities.forApiLevel]), so a conforming
     * server never sends them. This guard covers the non-conforming server and the
     * partially-supported `press_key` keys that stay declared for back/home.
     */
    private fun requireAccessibilityIme(command: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            throw CommandException(
                ErrorCode.UNSUPPORTED,
                "$command needs the accessibility IME, added in Android 13 (API 33); " +
                    "this device runs API ${Build.VERSION.SDK_INT}",
            )
        }
        if (!graph.typeInputController.isReady()) {
            throw CommandException(
                ErrorCode.NOT_READY,
                "input method not available; focus an editable field first",
            )
        }
    }

    /**
     * Finds the nearest scrollable ancestor of [nodeId] by walking the parsed trees.
     * `AccessibilityNodeData` has no parent pointer, so this scans for the node and
     * then walks up by repeatedly finding the parent that contains it. For the
     * common single-window case this is one tree; multi-window scans all roots.
     *
     * Returns the scrollable ancestor's `node_id`, or null if the node itself or none
     * of its ancestors are scrollable.
     */
    private fun findNearestScrollableAncestor(
        nodeId: String,
        windows: List<dev.devicecontrol.core.accessibility.WindowData>,
    ): String? {
        for (window in windows) {
            val found = walkForScrollableAncestor(window.tree, nodeId, null)
            if (found != null) return found
        }
        return null
    }

    /**
     * Recursive walk. Returns the nearest scrollable ancestor of [targetId] found in
     * the subtree rooted at [node], or null. [lastScrollable] is the most recent
     * scrollable ancestor seen on the path down to [targetId].
     */
    private fun walkForScrollableAncestor(
        node: AccessibilityNodeData,
        targetId: String,
        lastScrollable: String?,
    ): String? {
        if (node.id == targetId) return lastScrollable
        val nextScrollable = if (node.scrollable) node.id else lastScrollable
        for (child in node.children) {
            val found = walkForScrollableAncestor(child, targetId, nextScrollable)
            if (found != null) return found
        }
        return null
    }

    private fun parseDirection(value: JsonElement?): ScrollDirection {
        val s = value?.jsonPrimitive?.contentOrNull?.lowercase()
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: direction")
        return when (s) {
            "up" -> ScrollDirection.UP
            "down" -> ScrollDirection.DOWN
            "left" -> ScrollDirection.LEFT
            "right" -> ScrollDirection.RIGHT
            else -> throw CommandException(ErrorCode.BAD_ARGS, "unsupported direction: $s")
        }
    }

    private fun requireFloat(args: JsonObject, name: String): Float {
        val v = args[name]?.jsonPrimitive?.doubleOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing or non-numeric field: $name")
        return v.toFloat()
    }

    private fun BoundsData.center(): Pair<Float, Float> =
        ((left + right) / 2f) to ((top + bottom) / 2f)

    private fun ScreenshotData.toJson(): JsonObject = buildJsonObject {
        put("format", format)
        put("w", width)
        put("h", height)
        put("b64", data)
    }

    private fun parseKeyCode(key: String): Int? = when (key.lowercase()) {
        "enter", "return" -> KeyEvent.KEYCODE_ENTER
        "tab" -> KeyEvent.KEYCODE_TAB
        "delete", "backspace" -> KeyEvent.KEYCODE_DEL
        "escape" -> KeyEvent.KEYCODE_ESCAPE
        "space" -> KeyEvent.KEYCODE_SPACE
        "dpad_up" -> KeyEvent.KEYCODE_DPAD_UP
        "dpad_down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "dpad_left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "dpad_right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "dpad_center" -> KeyEvent.KEYCODE_DPAD_CENTER
        else -> null
    }

    private fun isSystemPackage(pm: PackageManager, pkg: String): Boolean {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    pkg,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, PackageManager.GET_META_DATA)
            }
            val appInfo = info.applicationInfo ?: return false
            (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    // ── 无障碍脚本运行时（script_*）─────────────────────────────────────────────
    // App 哑执行器：部署/启停/对账全部由服务端驱动（服务端是期望状态的权威源），
    // 这里只做参数装配与错误映射。运行时未接线（旧装配点）时统一 unsupported。

    private fun scriptRuntime(): dev.devicecontrol.app.scripts.ScriptRuntimeManager =
        scripts
            ?: throw CommandException(ErrorCode.UNSUPPORTED, "script runtime not wired in this build")

    private suspend fun scriptDeploy(args: JsonObject): JsonElement {
        val scriptId = args["script_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: script_id")
        val version = args["version"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: version")
        val manifest = args["manifest"] as? JsonObject
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required object field: manifest")
        val url = args["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val sourceB64 = args["source_b64"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (url == null && sourceB64 == null) {
            throw CommandException(ErrorCode.BAD_ARGS, "either 'url' or 'source_b64' is required")
        }
        val sha256 = args["sha256"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        return scriptRuntime().deploy(scriptId, version, manifest, url, sourceB64, sha256)
    }

    private suspend fun scriptStart(args: JsonObject): JsonElement {
        val scriptId = args["script_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: script_id")
        val version = args["version"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val startArgs = args["args"] as? JsonObject
        return scriptRuntime().start(scriptId, version, startArgs)
    }

    private suspend fun scriptStop(args: JsonObject): JsonElement {
        val scriptId = args["script_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: script_id")
        return scriptRuntime().stop(scriptId)
    }

    private suspend fun scriptStatus(args: JsonObject): JsonElement {
        val scriptId = args["script_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        return scriptRuntime().statuses(scriptId)
    }

    private suspend fun scriptList(@Suppress("UNUSED_PARAMETER") args: JsonObject): JsonElement =
        scriptRuntime().statuses(null)

    private suspend fun scriptLog(args: JsonObject): JsonElement {
        val scriptId = args["script_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: script_id")
        val tailBytes = args["tail_bytes"]?.jsonPrimitive?.intOrNull
        val tailLines = args["tail_lines"]?.jsonPrimitive?.intOrNull
        return scriptRuntime().log(scriptId, tailBytes, tailLines)
    }

    private suspend fun scriptRemove(args: JsonObject): JsonElement {
        val scriptId = args["script_id"]?.jsonPrimitive?.contentOrNull
            ?: throw CommandException(ErrorCode.BAD_ARGS, "missing required field: script_id")
        return scriptRuntime().remove(scriptId)
    }

    companion object {
        private const val MAX_SCROLL_ATTEMPTS = 5
        private const val SETTLE_MS = 300L

        /** 合法 Android 包名（拼进 `package:` Uri / 系统 Intent 前收敛，防注入）。 */
        private val PACKAGE_NAME_RE = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*")

        /** How long open_app waits for the target to take the foreground, and how often it polls. */
        private const val OPEN_APP_FOREGROUND_TIMEOUT_MS = 1500L
        private const val OPEN_APP_FOREGROUND_POLL_MS = 150L
    }
}

/** Convenience so `Result.getOrThrow()` rethrows core's typed failures verbatim. */
private fun <T> Result<T>.getOrThrow(): T = getOrElse { throw it }
