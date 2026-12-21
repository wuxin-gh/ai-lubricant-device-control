package dev.devicecontrol.app.scripts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * 桥接 API 的权限域白名单。manifest.permissions 里没有的域，脚本调用即抛
 * （消息 `permission denied by script manifest: <domain>`）。
 */
object ScriptPermissions {
    const val SCREEN = "screen"
    const val ACTION = "action"
    const val APP = "app"
    const val EVENTS = "events"
    const val NET = "net"
    const val LOG = "log"

    val ALL: Set<String> = setOf(SCREEN, ACTION, APP, EVENTS, NET, LOG)
}

/**
 * 脚本清单（manifest.json，部署时随源码落盘、版本目录内自包含）。
 *
 * 服务端是唯一权威源：deploy 下发 manifest + 源码，设备只做校验和落盘。
 * 字段缺省值即运行时缺省值，validate() 是唯一防线——部署路径（deploy 命令）
 * 和启动路径（start 命令）都必须先过它。
 */
@Serializable
data class ScriptManifest(
    /** 脚本 id，必须与 deploy 命令的 script_id 一致（防清单/参数漂移）。 */
    val id: String,
    val name: String = "",
    /** 清单内 version 仅作展示；权威版本号以 deploy 命令参数为准。 */
    val version: String = "",
    val entry: String = DEFAULT_ENTRY,
    /** 总执行预算毫秒，0 = 不限时（假死仍由 watchdog 兜底）。 */
    @SerialName("timeout_ms") val timeoutMs: Long = 0,
    /** 建议内存限额。Rhino 无硬内存上限，此字段当前仅透传展示；见引擎实现注释。 */
    @SerialName("memory_limit_bytes") val memoryLimitBytes: Long = 0,
    /** 心跳间隔：watchdog 按 2×heartbeat_ms 判假死。 */
    @SerialName("heartbeat_ms") val heartbeatMs: Long = DEFAULT_HEARTBEAT_MS,
    /** 设备重启后的本地续跑标记（服务端对账仍是权威）。 */
    val autostart: Boolean = false,
    /** 桥接 API 白名单域：screen/action/app/events/net/log，缺一个禁一个。 */
    val permissions: List<String> = emptyList(),
) {
    fun hasPermission(domain: String): Boolean = domain in permissions

    /**
     * 校验失败抛 [IllegalArgumentException]（映射 wire `bad_args`）。
     * [expectId] 非空时要求清单 id 与其一致——deploy 用，防止 manifest 与外层参数漂移。
     */
    fun validate(expectId: String? = null) {
        require(isSafeName(id)) { "manifest.id must match [A-Za-z0-9._-]{1,64} (not '.'/'..'): '$id'" }
        if (expectId != null) {
            require(id == expectId) { "manifest.id '${id}' does not match script_id '$expectId'" }
        }
        require(isSafeName(entry)) { "manifest.entry must be a plain file name (not '.'/'..'): '$entry'" }
        require(timeoutMs >= 0 && timeoutMs <= MAX_TIMEOUT_MS) {
            "manifest.timeout_ms out of range [0, $MAX_TIMEOUT_MS]: $timeoutMs"
        }
        require(memoryLimitBytes >= 0) { "manifest.memory_limit_bytes must be >= 0" }
        require(heartbeatMs in MIN_HEARTBEAT_MS..MAX_HEARTBEAT_MS) {
            "manifest.heartbeat_ms out of range [$MIN_HEARTBEAT_MS, $MAX_HEARTBEAT_MS]: $heartbeatMs"
        }
        val unknown = permissions - ScriptPermissions.ALL
        require(unknown.isEmpty()) { "unknown permissions: $unknown (allowed: ${ScriptPermissions.ALL})" }
    }

    companion object {
        const val DEFAULT_ENTRY = "entry.js"
        const val DEFAULT_HEARTBEAT_MS = 5_000L
        const val MIN_HEARTBEAT_MS = 500L
        const val MAX_HEARTBEAT_MS = 600_000L
        const val MAX_TIMEOUT_MS = 24L * 60 * 60 * 1000

        /**
         * 目录/文件名安全判定：白名单字符 + 显式拒绝 `.`/`..`（regex 单独会放行
         * `..`——它是纯点号，正好绕过路径穿越防线）。id、version、entry 全用它。
         */
        fun isSafeName(value: String): Boolean =
            value != "." && value != ".." && SAFE_NAME.matches(value)

        private val SAFE_NAME = Regex("[A-Za-z0-9._-]{1,64}")

        /** 源码/下载体积上限：脚本不是 APK，2MiB 足够且防 abuse。 */
        const val MAX_SOURCE_BYTES = 2 * 1024 * 1024

        private val json = Json { ignoreUnknownKeys = true }

        /** 解析失败（类型不符/缺 id）抛 [kotlinx.serialization.SerializationException]（IllegalArgumentException 子类）。 */
        fun parse(obj: JsonObject): ScriptManifest = json.decodeFromJsonElement(serializer(), obj)
    }
}
