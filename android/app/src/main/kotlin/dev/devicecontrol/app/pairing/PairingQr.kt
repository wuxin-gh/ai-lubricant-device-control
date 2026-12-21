package dev.devicecontrol.app.pairing

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * 扫码配对二维码的载荷（`ailubricant://pair?v=1&server=...&code=...` 解析结果）。
 *
 * [server] 是纯服务端地址（去尾斜杠，保留 http/https scheme）；[code] 已按服务端
 * `NormalizeCode` 同口径归一化（大写 + 仅 `[A-Z0-9]`，即 `ABCD-EFGH` → `ABCDEFGH`）。
 */
data class PairingQrPayload(val server: String, val code: String)

/**
 * 解析网页端生成的配对二维码。
 *
 * 格式（与网页端约定）：
 * ```
 * ailubricant://pair?v=1&server=<urlencoded 服务端地址>&code=<配对码>
 * ```
 *
 * 解析规则（宽松读、严格拒）：
 *  - scheme/host 必须精确是 `ailubricant://pair`（大小写不敏感，允许 `pair/` 尾斜杠）；
 *  - `v` 缺省或等于 `1`；显式给了别的版本 → 拒绝（未来格式不装作看得懂）；
 *  - `server` 必须是 http/https 绝对地址（配对请求要拼 `/mcp/device-control/pair`）；
 *  - `code` 归一化后必须正好 8 位（与 App 配对表单的 8 格一致），否则拒绝。
 *
 * 任何不满足 → 返回 null；调用方只提示「二维码无效」，不改动表单（手动输入路径不受影响）。
 * 纯 Kotlin（不依赖 android.net.Uri），JVM 单测可直接覆盖。
 */
object PairingQr {
    const val SCHEME = "ailubricant"
    const val HOST = "pair"
    const val VERSION = "1"
    const val URI_PREFIX = "$SCHEME://$HOST"
    const val CODE_LENGTH = 8

    private val PREFIX_RE = Regex("^${Regex.escape(URI_PREFIX)}/?\\?", RegexOption.IGNORE_CASE)

    fun parse(raw: String): PairingQrPayload? {
        val text = raw.trim()
        if (!PREFIX_RE.containsMatchIn(text)) return null
        val query = text.substringAfter('?', "")
        if (query.isBlank()) return null

        val params = HashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isBlank()) continue
            val key = decode(part.substringBefore('=')).lowercase()
            val value = decode(part.substringAfter('=', ""))
            if (key.isNotEmpty()) params[key] = value
        }

        val version = params["v"]?.trim()
        if (version != null && version != VERSION) return null

        val server = params["server"]?.trim()?.trimEnd('/').orEmpty()
        if (!isHttpUrl(server)) return null

        val code = normalizeCode(params["code"].orEmpty())
        if (code.length != CODE_LENGTH) return null

        return PairingQrPayload(server = server, code = code)
    }

    /**
     * 与服务端 `NormalizeCode` 同口径：大写、只留 `[A-Z0-9]`。
     * 服务端字母表刻意排除易混的 I/O/0/1，这里不额外校验字母表——由服务端 403 兜底。
     */
    fun normalizeCode(raw: String): String =
        raw.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    private fun isHttpUrl(value: String): Boolean =
        (value.startsWith("http://") || value.startsWith("https://")) &&
            value.length > "https://".length

    /** 查询串是 form-urlencoded（`%XX` 与 `+`），用 URLDecoder 还原；坏转义按原文处理。 */
    private fun decode(value: String): String =
        try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            value
        }
}
