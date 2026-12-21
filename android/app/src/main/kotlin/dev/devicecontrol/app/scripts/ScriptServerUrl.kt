package dev.devicecontrol.app.scripts

/**
 * 把 app 已配对记录的服务端地址（CredentialStore.serverUrl）规范成脚本可见的
 * **ws origin**（`ws://host:port` / `wss://host:port`，纯 origin 不带路径）。
 *
 * 规则（与 [dev.devicecontrol.app.net.WsClient] 的 wsUrl() 同口径）：
 *  - `http://` → `ws://`；`https://` → `wss://`；已是 `ws://`/`wss://` 原样；
 *  - 裸地址（无 scheme）按 `ws://` 处理——与配对时用户只填 host:port 的用法一致；
 *  - 去掉尾斜杠；剥掉旧版凭据可能残留的 `/mcp/device-control` 路径后缀；
 *  - 空/空白/未知 scheme（含 `://` 但不在白名单）→ 空串（脚本侧可判空跳过）；
 *  - 未配对（provider 返回 null）→ 空串。
 */
object ScriptServerUrl {
    /** 旧版凭据曾存带路径的地址，WsClient 会剥掉这个固定后缀；这里保持一致。 */
    private const val LEGACY_SUFFIX = "/mcp/device-control"

    fun toWsOrigin(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val withoutPath = trimmed.removeSuffix(LEGACY_SUFFIX).trimEnd('/')
        if (withoutPath.isEmpty()) return ""
        return when {
            withoutPath.startsWith("https://") -> "wss://" + withoutPath.removePrefix("https://")
            withoutPath.startsWith("http://") -> "ws://" + withoutPath.removePrefix("http://")
            withoutPath.startsWith("wss://") -> withoutPath
            withoutPath.startsWith("ws://") -> withoutPath
            // 未知 scheme：不猜，交给脚本判空。
            "://" in withoutPath -> ""
            // 裸地址（host:port）：与 WsClient 缺省 ws:// 一致。
            else -> "ws://$withoutPath"
        }
    }
}
