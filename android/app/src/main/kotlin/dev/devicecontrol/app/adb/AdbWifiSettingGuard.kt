package dev.devicecontrol.app.adb

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/**
 * 无线调试开关守护（借鉴 adb-guardian 的 `adb_wifi_enabled` 方案）。
 *
 * 背景：自连 adb 通道有两条路——classic tcpip 5555（节点 USB 侧 `adb tcpip 5555`
 * 开启，重启后需节点重开）和无线调试 mDNS（Android 11+，由系统「无线调试」开关
 * 控制）。后者是重启后**无 USB 介入**的兜底路径，但开关本身可能被系统关掉：
 * ROM 重启后默认关闭、网络变更弹「不允许此网络」确认、用户误碰。开关一关，
 * mDNS 路径死透，自愈循环再努力也连不上。
 *
 * 解法：一次性经我们自己的 adb shell 执行 `pm grant`，
 * 拿到 `WRITE_SECURE_SETTINGS`（manifest 已声明，development 保护级别允许 adb
 * 授予）后，App 就能直接写回 `Settings.Global.adb_wifi_enabled=1`——开关被关
 * 后 20s 内自动恢复，不需要人工去开发者选项。
 *
 * 边界（对齐 adb-guardian 的诚实原则）：
 * - 只碰 `adb_wifi_enabled` 这一个键，不读配对码/密钥/账号，不开放明文端口；
 * - `pm grant` 需要 adb 通道当时活着（鸡生蛋问题），所以授权是「通道可用时补一次」，
 *   通道从未建立过的设备依然要靠首次 USB/tcpip 打通；
 * - 写回失败（SecurityException / 系统拒绝）只记日志，不假装成功。
 */
object AdbWifiSettingGuard {
    private const val TAG = "DC:AdbWifiGuard"

    /** AOSP 的无线调试开关（Global 设置键，adb-guardian 实测可用）。 */
    private const val WIFI_DEBUG_SETTING = "adb_wifi_enabled"

    private const val PERMISSION = android.Manifest.permission.WRITE_SECURE_SETTINGS

    /** 是否已持有 WRITE_SECURE_SETTINGS（pm grant 或系统预置）。 */
    fun hasGrant(context: Context): Boolean =
        context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** 无线调试开关当前值；读不到按关闭处理（读 Settings.Global 无需权限）。 */
    fun isWirelessDebugEnabled(context: Context): Boolean = runCatching {
        android.provider.Settings.Global.getInt(context.contentResolver, WIFI_DEBUG_SETTING, 0) == 1
    }.getOrDefault(false)

    /**
     * 通道可用时补一次一次性授权（幂等：已授权直接返回 true，不发命令）。
     * 只在自愈循环里调用——shell 未就绪时静默跳过，下一轮再试。
     */
    suspend fun ensureGranted(context: Context, controller: AdbController): Boolean {
        if (hasGrant(context)) return true
        if (!controller.isReady) return false
        val pkg = context.packageName
        val result = controller.shell("pm grant $pkg $PERMISSION").getOrElse { t ->
            Log.w(TAG, "pm grant failed: ${t.message}")
            return false
        }
        val (exitCode, output) = result
        // pm grant 成功无输出；失败会打 stderr（如 targetSdk 不允许/未知权限）。
        val granted = hasGrant(context)
        if (granted) {
            Log.i(TAG, "WRITE_SECURE_SETTINGS granted via adb shell")
        } else {
            Log.w(TAG, "pm grant exit=$exitCode output=${output.take(200)} granted=false")
        }
        return granted
    }

    /**
     * 受限设置解锁 + 无障碍自启（2026-11-19：模拟器实测卡点）。
     *
     * Android 13+ 把「adb 侧载安装」的 App 默认锁进 ACCESS_RESTRICTED_SETTINGS——
     * 无障碍开关灰色/点击即拒，模拟器实测正是这样：adb 通道通了、无障碍开不了。
     * 解法：通道就绪时用自己的 shell 依次做三件事（全部幂等）：
     *  1. `appops set pkg ACCESS_RESTRICTED_SETTINGS allow` 解除锁；
     *  2. `settings put secure enabled_accessibility_services` 把自己**追加**进
     *     已启用列表（不覆盖系统里已有的其他无障碍服务）；
     *  3. `settings put secure accessibility_enabled 1` 打总开关。
     * 第 2/3 步等效于用户在设置里开开关；App 持有的 WRITE_SECURE_SETTINGS 本就
     * 允许写这两个键，锁的根源只在 appops。
     *
     * 边界：**只在「刚解锁受限」那一刻**自动开无障碍——解锁后用户再主动关掉
     * （网页开关/设置里关）一律尊重，不反复强开；ROM 无此 op（`appops get`
     * 报 No operations）视为不受限，直接返回 false，不做任何动作。
     */
    suspend fun ensureAccessibilityEnabled(context: Context, controller: AdbController): Boolean {
        if (!controller.isReady) return false
        if (dev.devicecontrol.app.net.DeviceInfo.accessibilityEnabled(context)) return true
        val pkg = context.packageName
        val component = "$pkg/dev.devicecontrol.core.accessibility.DeviceControlAccessibilityService"

        // 1) 解锁受限设置（op 不存在 = 该 ROM 没这个门，视为已解锁）。
        val (getExit, getOut) = controller.shell("appops get $pkg ACCESS_RESTRICTED_SETTINGS")
            .getOrElse { t ->
                Log.w(TAG, "appops get failed: ${t.message}")
                return false
            }
        val mode = getOut.trim().lowercase()
        val restricted = getExit == 0 && !mode.contains("no operations") &&
            mode.contains("access_restricted_settings")
        val locked = restricted && !mode.contains("allow")
        if (locked) {
            val setResult = controller.shell("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
            val (setExit, setOut) = setResult.getOrElse { t ->
                Log.w(TAG, "appops set failed: ${t.message}")
                return false
            }
            if (setExit != 0) {
                Log.w(TAG, "appops set exit=$setExit output=${setOut.take(200)}")
                return false
            }
            Log.i(TAG, "ACCESS_RESTRICTED_SETTINGS unlocked via adb shell")
        }
        // 没锁着还关着 = 用户自己关的（网页开关/设置里关），尊重之，不反复强开。
        // 只在「刚解锁」这一刻替用户把开关打上——这正是「装上就被锁死」的救援场景。
        if (!locked) return false

        // 2) 追加进已启用无障碍服务列表（不覆盖其他服务）。
        val (svcExit, svcOut) = controller.shell("settings get secure enabled_accessibility_services")
            .getOrElse { t ->
                Log.w(TAG, "settings get failed: ${t.message}")
                return false
            }
        val existing = svcOut.trim().trim('"')
        if (svcExit != 0) return false
        if (!existing.contains(component)) {
            val merged = if (existing.isNullOrEmpty() || existing == "null") component
            else "$existing:$component"
            val put = controller.shell("settings put secure enabled_accessibility_services \"$merged\"")
            val (putExit, putOut) = put.getOrElse { t ->
                Log.w(TAG, "settings put services failed: ${t.message}")
                return false
            }
            if (putExit != 0) {
                Log.w(TAG, "settings put services exit=$putExit output=${putOut.take(200)}")
                return false
            }
        }

        // 3) 总开关。
        val (enExit, enOut) = controller.shell("settings put secure accessibility_enabled 1")
            .getOrElse { t ->
                Log.w(TAG, "settings put enabled failed: ${t.message}")
                return false
            }
        if (enExit != 0) {
            Log.w(TAG, "settings put enabled exit=$enExit output=${enOut.take(200)}")
            return false
        }
        Log.i(TAG, "accessibility service auto-enabled via adb shell")
        return true
    }

    /**
     * 开关守护：已授权且无线调试被关时写回 1。返回是否做了恢复动作。
     * 写入失败只记日志返回 false。
     */
    fun ensureWirelessDebugEnabled(context: Context): Boolean {
        if (!hasGrant(context)) return false
        if (isWirelessDebugEnabled(context)) return false
        return runCatching {
            val ok = android.provider.Settings.Global.putInt(
                context.contentResolver, WIFI_DEBUG_SETTING, 1,
            )
            if (ok) {
                Log.i(TAG, "adb_wifi_enabled restored to 1 (was off)")
            } else {
                Log.w(TAG, "adb_wifi_enabled write rejected by system")
            }
            ok
        }.onFailure { t ->
            Log.w(TAG, "adb_wifi_enabled write failed: ${t.message}")
        }.getOrDefault(false)
    }
}
