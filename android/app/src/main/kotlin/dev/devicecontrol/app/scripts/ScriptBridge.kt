package dev.devicecontrol.app.scripts

import dev.devicecontrol.core.accessibility.AccessibilityEventTap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 脚本桥接层：脚本世界里**只有**这个 `dc` 全局对象暴露的 API，别的什么都没有。
 *
 * 职责三条：
 *  1. **权限门**：manifest.permissions 里没有的域，调用即抛（消息带域名）；
 *  2. **进展心跳**：每个桥接调用刷新 progress 戳——watchdog 的"假死"判定只认
 *     这个戳；睡眠/轮询按 [SLICE_MS] 切片，每片都 touch + 查 abort，所以合法的
 *     长等待不会被误杀，只有不经桥接的纯计算死循环才会；
 *  3. **强杀路径**：checkAbort 命中即抛 [ScriptAbortedError] 展开脚本栈。
 *
 * API 形态刻意保持「基本类型进、字符串（JSON）出」：与引擎解耦——换 QuickJS 时
 * 接口签名不动，脚本侧也不感知。
 *
 * 脚本面（`dc.*`）：
 * ```
 * dc.log(msg)                    dc.now() → double        dc.sleep(ms)
 * dc.args() → string(JSON)       dc.serverUrl() → string(ws origin|"")
 * dc.screen.state() → string(JSON)
 * dc.screen.screenshot() → string(JSON)|null
 * dc.action.tap(x,y)             dc.action.tapNode(nodeId)
 * dc.action.swipe(x1,y1,x2,y2[,durationMs])
 * dc.action.typeText(text)       dc.action.setText(nodeId,text)
 * dc.action.pressKey(key)        dc.action.back()          dc.action.home()
 * dc.app.open(pkg)               dc.app.foreground() → string(JSON)
 * dc.events.poll(timeoutMs) → string(JSON array)|null
 * dc.net.wsConnect(url[,headersJson]) → int
 * dc.net.wsSend(id,text) → bool  dc.net.wsPoll(id,timeoutMs) → string|null
 * dc.net.wsClose(id)
 * ```
 * `events.poll` 超时返回 `null`；`wsPoll` 超时 `null`、有消息 `{"msg":...}`、
 * 对端关闭且无消息 `{"closed":true,"code":N}`。
 */
class ScriptBridge(
    val scriptId: String,
    private val manifest: ScriptManifest,
    private val argsJson: JsonObject,
    private val ops: ScriptDeviceOps,
    private val socketFactory: ScriptSocketFactory,
    private val logSink: (String) -> Unit,
    private val abortReason: () -> ScriptAbortReason?,
    private val clock: () -> Long = System::currentTimeMillis,
    /** app 当前配对的服务端地址（CredentialStore.serverUrl 原样）；未配对返回 null。 */
    private val serverUrlProvider: () -> String? = { null },
    /** 控制是否被急停闸门拦住（急停时 true）。与无障碍就绪合并进 accessibilityReady。 */
    private val controlBlocked: () -> Boolean = { false },
) : AccessibilityEventTap.Listener {
    private val json = Json

    /** 最近一次桥接调用进展（epoch ms）。watchdog 的唯一活信号。 */
    private val progressAt = AtomicLong(clock())

    fun lastProgressAtMs(): Long = progressAt.get()

    // ── events ───────────────────────────────────────────────────────────────

    private val eventQueue = ArrayDeque<AccessibilityEventTap.AccessibilityEventData>()
    private val listenerId = "script:$scriptId"

    override fun onEvent(event: AccessibilityEventTap.AccessibilityEventData) {
        // 无障碍服务线程调用：只入队，永不阻塞。超限丢最旧（事件是采样不是流水账）。
        synchronized(eventQueue) {
            if (eventQueue.size >= EVENT_QUEUE_CAP) eventQueue.removeFirst()
            eventQueue.addLast(event)
        }
    }

    // ── sockets ──────────────────────────────────────────────────────────────

    private class SocketHandle {
        val queue = ArrayDeque<String>()
        var socket: ScriptSocket? = null
        @Volatile var closed = false
        @Volatile var closeCode: Int = 0

        @Synchronized
        fun onMessage(text: String) {
            if (closed) return
            if (queue.size >= EVENT_QUEUE_CAP) queue.removeFirst()
            queue.addLast(text)
        }

        @Synchronized
        fun onClosed(
            code: Int,
            @Suppress("UNUSED_PARAMETER") reason: String?,
        ) {
            closed = true
            closeCode = code
        }

        @Synchronized
        fun poll(): String? = if (queue.isEmpty()) null else queue.removeFirst()
    }

    private val sockets = ConcurrentHashMap<Int, SocketHandle>()
    private val nextSocketId = AtomicInteger(1)
    @Volatile private var closed = false

    // ── lifecycle ────────────────────────────────────────────────────────────

    /** 引擎装好全局对象时调用；同时订阅无障碍事件（有 events 权限才订阅）。 */
    fun install(
        cx: Context,
        scope: Scriptable,
    ) {
        if (manifest.hasPermission(ScriptPermissions.EVENTS)) {
            AccessibilityEventTap.addListener(listenerId, this)
        }
        installGlobals(cx, scope)
    }

    /** 停止订阅、关闭全部 socket。脚本结束后由运行时兜底调用。 */
    fun close() {
        closed = true
        AccessibilityEventTap.removeListener(listenerId)
        for (handle in sockets.values) {
            runCatching { handle.socket?.close() }
        }
        sockets.clear()
        synchronized(eventQueue) { eventQueue.clear() }
    }

    // ── bridge internals ─────────────────────────────────────────────────────

    private fun touch() {
        progressAt.set(clock())
    }

    private fun checkAbort() {
        abortReason()?.let { throw ScriptAbortedError(it) }
    }

    private fun requirePermission(domain: String) {
        if (!manifest.hasPermission(domain)) {
            throw IllegalStateException("permission denied by script manifest: $domain")
        }
    }

    /** 阻塞等待的统一切片循环：每片 sleep → touch → checkAbort，超时/条件满足即返回。 */
    private fun awaitSliced(
        timeoutMs: Long,
        ready: () -> Boolean,
    ): Boolean {
        val deadline = clock() + timeoutMs.coerceAtLeast(0)
        while (true) {
            if (ready()) return true
            if (clock() >= deadline) return false
            Thread.sleep(SLICE_MS)
            touch()
            checkAbort()
        }
    }

    // ── globals installation ─────────────────────────────────────────────────

    private fun fn(body: (Array<Any?>) -> Any?): BaseFunction =
        object : BaseFunction() {
            override fun call(
                cx: Context,
                scope: Scriptable,
                thisObj: Scriptable,
                args: Array<Any?>,
            ): Any? {
                touch()
                checkAbort()
                try {
                    return body(args)
                } catch (aborted: ScriptAbortedError) {
                    throw aborted // 强杀不经脚本 catch，直接展开
                } catch (e: org.mozilla.javascript.RhinoException) {
                    throw e // 已是脚本可捕获的异常
                } catch (t: Throwable) {
                    // 宿主异常 → 脚本可 catch 的 Error（否则 JS try/catch 抓不到，
                    // 一个权限拒绝会把整个脚本炸掉而不是给脚本自己处理的机会）。
                    throw org.mozilla.javascript.ScriptRuntime.constructError(
                        "Error",
                        t.message ?: t.toString(),
                    )
                }
            }
        }

    private fun namespace(
        cx: Context,
        scope: Scriptable,
        members: Map<String, (Array<Any?>) -> Any?>,
    ): Scriptable {
        val obj = cx.newObject(scope)
        for ((name, body) in members) {
            ScriptableObject.putProperty(obj, name, fn(body))
        }
        return obj
    }

    private fun argString(
        args: Array<Any?>,
        index: Int,
        name: String,
    ): String {
        val value = args.getOrNull(index)
            ?: throw IllegalArgumentException("dc: missing argument '$name'")
        return Context.toString(value)
    }

    private fun argNumber(
        args: Array<Any?>,
        index: Int,
        name: String,
        fallback: Double? = null,
    ): Double {
        val value = args.getOrNull(index) ?: return fallback ?: throw IllegalArgumentException("dc: missing argument '$name'")
        return Context.toNumber(value)
    }

    private fun installGlobals(
        cx: Context,
        scope: Scriptable,
    ) {
        val dc = cx.newObject(scope)

        ScriptableObject.putProperty(
            dc,
            "log",
            fn { args ->
                requirePermission(ScriptPermissions.LOG)
                logSink(argString(args, 0, "msg"))
                null
            },
        )
        ScriptableObject.putProperty(dc, "now", fn { clock().toDouble() })
        // 服务端地址：运行时引导信息，与 args 同级、不走 manifest 权限门。
        // 返回纯 ws origin（如 ws://host:port），未配对返回空串。
        ScriptableObject.putProperty(
            dc,
            "serverUrl",
            fn { ScriptServerUrl.toWsOrigin(serverUrlProvider()) },
        )
        // 控制可用性（运行时引导信息，不走 manifest 权限门，同 serverUrl）：
        // 无障碍就绪 && 未急停——任一不满足脚本都应跳过本轮操作。
        ScriptableObject.putProperty(
            dc,
            "accessibilityReady",
            fn { ops.accessibilityReady() && !controlBlocked() },
        )
        ScriptableObject.putProperty(
            dc,
            "sleep",
            fn { args ->
                val ms = argNumber(args, 0, "ms").toLong().coerceIn(0, MAX_SLEEP_MS)
                awaitSliced(ms) { false }
                null
            },
        )
        ScriptableObject.putProperty(dc, "args", fn { argsJson.toString() })

        ScriptableObject.putProperty(
            dc,
            "screen",
            namespace(
                cx,
                scope,
                mapOf(
                    "state" to { _ ->
                        requirePermission(ScriptPermissions.SCREEN)
                        ops.readScreenJson()
                    },
                    "screenshot" to { _ ->
                        requirePermission(ScriptPermissions.SCREEN)
                        ops.screenshotJson()
                    },
                ),
            ),
        )

        ScriptableObject.putProperty(
            dc,
            "action",
            namespace(
                cx,
                scope,
                mapOf(
                    "tap" to { args ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.tap(argNumber(args, 0, "x").toFloat(), argNumber(args, 1, "y").toFloat())
                        null
                    },
                    "tapNode" to { args ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.tapNode(argString(args, 0, "nodeId"))
                        null
                    },
                    "swipe" to { args ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.swipe(
                            argNumber(args, 0, "x1").toFloat(),
                            argNumber(args, 1, "y1").toFloat(),
                            argNumber(args, 2, "x2").toFloat(),
                            argNumber(args, 3, "y2").toFloat(),
                            argNumber(args, 4, "durationMs", DEFAULT_SWIPE_MS).toLong().coerceAtLeast(1),
                        )
                        null
                    },
                    "typeText" to { args ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.typeText(argString(args, 0, "text"))
                        null
                    },
                    "setText" to { args ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.setText(argString(args, 0, "nodeId"), argString(args, 1, "text"))
                        null
                    },
                    "pressKey" to { args ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.pressKey(argString(args, 0, "key"))
                        null
                    },
                    // 尽力唤起系统键盘，返回真实结果（平台无强制弹出 API）。
                    "showKeyboard" to { args ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.showKeyboard()
                    },
                    // 剪贴板粘贴输入：text 必填，nodeId 可选（缺省=当前聚焦 editable）。
                    "paste" to { args ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.paste(
                            argString(args, 0, "text"),
                            (args.getOrNull(1) as? CharSequence)?.toString()?.takeIf { it.isNotBlank() },
                        )
                    },
                    "back" to { _ ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.back()
                        null
                    },
                    "home" to { _ ->
                        requirePermission(ScriptPermissions.ACTION)
                        ops.home()
                        null
                    },
                ),
            ),
        )

        ScriptableObject.putProperty(
            dc,
            "app",
            namespace(
                cx,
                scope,
                mapOf(
                    "open" to { args ->
                        requirePermission(ScriptPermissions.APP)
                        ops.openApp(argString(args, 0, "pkg"))
                        null
                    },
                    "foreground" to { _ ->
                        requirePermission(ScriptPermissions.APP)
                        ops.foregroundJson()
                    },
                ),
            ),
        )

        ScriptableObject.putProperty(
            dc,
            "events",
            namespace(
                cx,
                scope,
                mapOf(
                    "poll" to { args ->
                        requirePermission(ScriptPermissions.EVENTS)
                        val timeoutMs = argNumber(args, 0, "timeoutMs", 0.0).toLong()
                        var drained: String? = null
                        awaitSliced(timeoutMs) {
                            drained = takeEvents()
                            drained != null
                        }
                        drained
                    },
                ),
            ),
        )

        ScriptableObject.putProperty(
            dc,
            "net",
            namespace(
                cx,
                scope,
                mapOf(
                    "wsConnect" to { args ->
                        requirePermission(ScriptPermissions.NET)
                        connectSocket(argString(args, 0, "url"), optionalHeaders(args))
                    },
                    "wsSend" to { args ->
                        requirePermission(ScriptPermissions.NET)
                        val handle = handle(argNumber(args, 0, "id").toInt())
                        handle.socket?.send(argString(args, 1, "text")) ?: false
                    },
                    "wsPoll" to { args ->
                        requirePermission(ScriptPermissions.NET)
                        val handle = handle(argNumber(args, 0, "id").toInt())
                        val timeoutMs = argNumber(args, 1, "timeoutMs", 0.0).toLong()
                        var result: String? = null
                        awaitSliced(timeoutMs) {
                            val message = handle.poll()
                            if (message != null) {
                                result = buildJsonObject { put("msg", message) }.toString()
                                true
                            } else if (handle.closed) {
                                result = buildJsonObject {
                                    put("closed", true)
                                    put("code", handle.closeCode)
                                }.toString()
                                true
                            } else {
                                false
                            }
                        }
                        result
                    },
                    "wsClose" to { args ->
                        requirePermission(ScriptPermissions.NET)
                        val id = argNumber(args, 0, "id").toInt()
                        sockets.remove(id)?.socket?.close()
                        null
                    },
                ),
            ),
        )

        ScriptableObject.defineProperty(scope, "dc", dc, ScriptableObject.DONTENUM)
    }

    private fun optionalHeaders(args: Array<Any?>): Map<String, String> {
        val raw = args.getOrNull(1) ?: return emptyMap()
        val obj = when (raw) {
            is String -> if (raw.isBlank()) null else json.parseToJsonElement(raw) as? JsonObject
            is JsonObject -> raw
            else -> null
        } ?: return emptyMap()
        return obj.entries
            .mapNotNull { (k, v) -> if (v is JsonNull) null else k to v.toString().trim('"') }
            .toMap()
    }

    private fun connectSocket(
        url: String,
        headers: Map<String, String>,
    ): Int {
        val id = nextSocketId.getAndIncrement()
        val handle = SocketHandle()
        handle.socket = socketFactory.connect(
            url,
            headers,
            object : ScriptSocketListener {
                override fun onMessage(text: String) {
                    handle.onMessage(text)
                }

                override fun onClosed(
                    code: Int,
                    reason: String?,
                ) {
                    handle.onClosed(code, reason)
                }
            },
        )
        sockets[id] = handle
        return id
    }

    private fun handle(id: Int): SocketHandle =
        sockets[id] ?: throw IllegalArgumentException("dc: unknown socket id: $id")

    /** 取一批事件（最多 [MAX_EVENT_BATCH]），没有返回 null（poll 超时语义）。 */
    private fun takeEvents(): String? {
        val drained = synchronized(eventQueue) {
            buildList {
                while (size < MAX_EVENT_BATCH && eventQueue.isNotEmpty()) add(eventQueue.removeFirst())
            }
        }
        if (drained.isEmpty()) return null
        return buildJsonArray {
            for (event in drained) {
                add(
                    buildJsonObject {
                        put("type", event.eventType)
                        event.packageName?.let { put("pkg", it) }
                        event.className?.let { put("cls", it) }
                        putJsonArray("texts") {
                            for (text in event.texts) add(JsonPrimitive(text))
                        }
                        event.contentDescription?.let { put("desc", it) }
                        put("at", event.atMs)
                    },
                )
            }
        }.toString()
    }

    companion object {
        private const val SLICE_MS = 100L
        private const val EVENT_QUEUE_CAP = 128
        private const val MAX_EVENT_BATCH = 50
        private const val MAX_SLEEP_MS = 24L * 60 * 60 * 1000
        private const val DEFAULT_SWIPE_MS = 300.0
    }
}
