package dev.devicecontrol.app.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 自连 adb 通道：jniLibs 里的 libadb.so（termux 构建 + 依赖库随包）经
 * `nativeLibraryDir` 用 [ProcessBuilder] 驱动 `adb connect` / `adb -s … shell`。
 *
 * **为什么走 jniLibs 而不是 assets 解压**：targetSdk 29+ 的 SELinux 策略禁止从
 * app 可写目录 exec（`execute_no_trans`），唯一保证可执行的目录是系统在安装时
 * 解压 native 库的 `applicationInfo.nativeLibraryDir`。所以 adb 二进制以
 * `libadb.so` 的名字混进 jniLibs（AGP 只要求 lib*.so 前缀），配
 * `useLegacyPackaging=true` 强制解压到磁盘。
 *
 * **连接目标（2026-11 节点 adb 链路恢复后的主路径）**：
 *  1. `127.0.0.1:5555`（classic tcpip 模式）——节点经 USB 执行 `adb tcpip 5555`
 *     后，本机 adbd 在 TCP 5555 监听。手机与节点同 WiFi 时本机 loopback 直达，
 *     不依赖 mDNS、不依赖端口漂移。这是**首选**。
 *  2. 无线调试 mDNS（`_adb-tls-connect._tcp`）——Android 11+ 无线调试的端口是
 *     动态的；tcpip 被 ROM 限制时走这里（配对码路径）。
 *  3. 上次成功的端口（mDNS 漂移前的回退）。
 *
 * 首次连接本机 adbd 会弹 RSA 授权框（「允许 USB 调试吗？」）——App 的无障碍
 * 运行时可见并自动点「允许」；节点侧的 USB adb 也有自己的授权，两者各持密钥。
 */
class AdbBinary(
    private val context: Context,
    private val controller: AdbController,
    /** adb 子进程执行器；默认走 nativeLibraryDir/libadb.so。测试注入假实现，避免真起进程。 */
    private val runner: AdbRunner = ProcessAdbRunner(context),
) {
    private val checked = AtomicBoolean(false)

    /** 上次成功连接的端口（mDNS 漂移前的回退）。 */
    @Volatile
    private var lastPort: Int? = null

    companion object {
        private const val TAG = "DC:AdbBinary"
        private const val ADB_TLS_CONNECT_SERVICE = "_adb-tls-connect._tcp"
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val PAIR_TIMEOUT_MS = 20_000L
        private const val SHELL_TIMEOUT_MS = 60_000L
        /** classic tcpip 模式的固定端口（节点 `adb tcpip 5555` 开启）。 */
        const val TCPIP_PORT = 5555

        /** adb install 默认超时：大包 dexopt 慢，给 5 分钟（与 OkHttp 下载超时对齐）。 */
        const val DEFAULT_INSTALL_TIMEOUT_MS = 300_000L

        /**
         * 把 `adb install` 的失败输出归类，供上层路由决策：
         *  - `user_restricted`：MIUI「USB 安装」关闭 / 纯净模式 → 改走系统安装器 + 确认。
         *  - `verification`：包校验失败（签名/字节损坏）→ 重装也无用，如实失败。
         *  - `insufficient_storage` / `parse_failed` / `older_sdk` / `other`。
         */
        fun classifyInstallFailure(output: String): String {
            val o = output.lowercase()
            return when {
                "install_failed_user_restricted" in o -> "user_restricted"
                "install_failed_blocked" in o -> "user_restricted"
                "install_failed_verification" in o -> "verification"
                "install_failed_invalid_apk" in o -> "verification"
                "insufficient_storage" in o -> "insufficient_storage"
                "install_parse_failed" in o -> "parse_failed"
                "install_failed_version_downgrade" in o -> "version_downgrade"
                "install_failed_older_sdk" in o -> "older_sdk"
                "timeout" in o -> "timeout"
                else -> "other"
            }
        }
    }

    // ── 环境自检 ──────────────────────────────────────────────────────────────

    /**
     * 确认 adb 二进制可用（nativeLibraryDir 里真的有 libadb.so 且可执行）。
     * 设备 ABI 不是 arm64-v8a 时 jniLibs 不会带它——返回 false，通道保持未就绪。
     * 幂等。
     */
    suspend fun ensureReady(): Boolean = withContext(Dispatchers.IO) {
        if (checked.get()) return@withContext true
        val dir = nativeLibraryDir() ?: return@withContext false
        val adb = File(dir, "libadb.so")
        val ok = adb.exists() && adb.canExecute()
        if (!ok) {
            Log.w(TAG, "libadb.so missing or not executable in $dir — adb channel unavailable")
        } else {
            Log.i(TAG, "adb binary ready: ${adb.path}")
        }
        checked.set(ok)
        ok
    }

    private fun nativeLibraryDir(): String? =
        runCatching { context.applicationInfo.nativeLibraryDir }.getOrNull()

    // ── 配对（无线调试一次性；tcpip 5555 主路径不需要）───────────────────────

    /**
     * `adb pair ip:port code`。用户在开发者选项「使用配对码配对设备」拿到
     * IP:端口与 6 位码。成功后 adbkey 写入 [keysDir]（`ADB_VENDOR_KEYS` 指向），
     * 手机记住公钥，永久有效。
     */
    suspend fun pair(ipPort: String, code: String): Result<Unit> = withContext(Dispatchers.IO) {
        if (!ensureReady()) {
            return@withContext Result.failure(IllegalStateException("adb binary unavailable on this device"))
        }
        try {
            val result = runAdb(listOf("pair", ipPort, code), PAIR_TIMEOUT_MS)
            val out = result.second
            if (result.first == 0 && out.contains("Successfully paired", ignoreCase = true)) {
                controller.setPaired(true)
                AdbPairStateStore.setPaired(context, true)
                Log.i(TAG, "paired ok via $ipPort")
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException(out.ifBlank { "pair failed (exit ${result.first})" }))
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    // ── 连接 ──────────────────────────────────────────────────────────────────

    /**
     * 建立到本机 adbd 的连接。调用时机：App 连上 WS 后、以及心跳自愈循环发现
     * 掉线时。成功后 [AdbController.isReady] 翻真（shellExecutor 已注入）。
     */
    suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        if (!ensureReady()) {
            controller.setConnected(false)
            return@withContext false
        }
        controller.shellExecutor = { cmd -> shell(cmd) }

        // 主路径：classic tcpip 固定 5555（节点 USB 侧 adb tcpip 5555 开启）。
        tryConnect(TCPIP_PORT)?.let { port ->
            lastPort = port
            controller.setConnected(true, "tcpip")
            Log.i(TAG, "adb connected 127.0.0.1:$port (tcpip)")
            return@withContext true
        }
        // 备路径一：无线调试 mDNS 动态端口。
        val mdnsPort = discoverPort()
        if (mdnsPort != null && tryConnect(mdnsPort) != null) {
            lastPort = mdnsPort
            controller.setConnected(true, "mdns")
            Log.i(TAG, "adb connected 127.0.0.1:$mdnsPort (mdns)")
            return@withContext true
        }
        // 备路径二：上次成功的端口（mDNS 短暂失败时）。
        val last = lastPort
        if (last != null && last != TCPIP_PORT && last != mdnsPort && tryConnect(last) != null) {
            controller.setConnected(true, "last-port")
            Log.i(TAG, "adb connected 127.0.0.1:$last (last-port)")
            return@withContext true
        }
        controller.setConnected(false)
        false
    }

    /**
     * 尝试 `adb connect 127.0.0.1:port` + `shell echo ok` 探活。
     * 成功返回 port，失败返回 null（不抛）。
     */
    private fun tryConnect(port: Int): Int? {
        val (code, out) = try {
            runAdb(listOf("connect", "127.0.0.1:$port"), CONNECT_TIMEOUT_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "adb connect $port threw: ${t.message}")
            return null
        }
        val ok = code == 0 && out.contains("connected", ignoreCase = true) &&
            !out.contains("cannot", ignoreCase = true) && !out.contains("failed", ignoreCase = true)
        if (!ok) {
            Log.d(TAG, "adb connect $port not usable: code=$code out=${out.take(120)}")
            return null
        }
        // 探活：真跑一条命令确认通道可用，防"connect 说 ok 但下一句就断"。
        val alive = try {
            val (probeCode, _) = runAdb(
                listOf("-s", "127.0.0.1:$port", "shell", "echo ok"), 5_000,
            )
            probeCode == 0
        } catch (t: Throwable) {
            Log.w(TAG, "probe failed right after connect on $port", t)
            false
        }
        return if (alive) port else null
    }

    /**
     * mDNS 发现本机 `_adb-tls-connect._tcp` 服务的端口。5s 内没发现返回 null
     * （无线调试没开是最常见原因）。NsdManager 回调桥到协程。
     */
    private suspend fun discoverPort(): Int? {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine { cont ->
                var listener: NsdManager.DiscoveryListener? = null
                val resolved = AtomicBoolean(false)
                listener = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(serviceType: String) {}
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                        if (resolved.compareAndSet(false, true)) cont.resume(null)
                    }
                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    override fun onDiscoveryStopped(serviceType: String) {}
                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        if (resolved.get()) return
                        nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                if (resolved.compareAndSet(false, true)) {
                                    try {
                                        nsdManager.stopServiceDiscovery(listener!!)
                                    } catch (_: Throwable) {
                                    }
                                    cont.resume(info.port)
                                }
                            }
                        })
                    }
                    override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                }
                cont.invokeOnCancellation {
                    try {
                        nsdManager.stopServiceDiscovery(listener)
                    } catch (_: Throwable) {
                    }
                }
                nsdManager.discoverServices(ADB_TLS_CONNECT_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        }
    }

    // ── shell / 传输 ──────────────────────────────────────────────────────────

    /**
     * 跑一条 adb shell 命令。选已连接的目标（127.0.0.1:port）；未连接返回 failure。
     * 输出合并 stdout/stderr（pm/settings 类命令的错误也走 stderr）。
     */
    suspend fun shell(command: String): Result<Pair<Int, String>> = withContext(Dispatchers.IO) {
        val port = lastPort ?: return@withContext Result.failure(
            IllegalStateException("adb channel not connected"),
        )
        try {
            val (code, out) = runAdb(listOf("-s", "127.0.0.1:$port", "shell", command), SHELL_TIMEOUT_MS)
            Result.success(code to out)
        } catch (t: Throwable) {
            // 一次失败可能意味着端口漂移（无线调试被关/重启）：标记掉线，
            // 让自愈循环触发重连。
            controller.setConnected(false)
            Result.failure(t)
        }
    }

    /**
     * 长命令（screenrecord 等）：不设 shell 超时，由调用方控制协程生命周期，
     * 需要时调 [killShell]。返回本地进程句柄。
     */
    suspend fun shellStreaming(command: String): Process? = withContext(Dispatchers.IO) {
        val port = lastPort ?: return@withContext null
        try {
            val exe = "${nativeLibraryDir()}/libadb.so"
            ProcessBuilder(exe, "-s", "127.0.0.1:$port", "shell", command).apply {
                val libDir = nativeLibraryDir() ?: return@withContext null
                environment()["LD_LIBRARY_PATH"] = libDir
                environment()["ADB_VENDOR_KEYS"] = File(filesDir().let { File(it, "adb-keys") }, "adbkey").absolutePath
                environment()["HOME"] = context.filesDir.absolutePath
                environment()["TMPDIR"] = context.cacheDir.absolutePath
                redirectErrorStream(true)
            }.start()
        } catch (t: Throwable) {
            Log.e(TAG, "streaming shell failed", t)
            null
        }
    }

    /** `adb pull <remote> <local>`：把设备上的文件拉回 App 私有目录。 */
    suspend fun pull(remote: String, local: File): Result<Unit> = withContext(Dispatchers.IO) {
        val port = lastPort ?: return@withContext Result.failure(
            IllegalStateException("adb channel not connected"),
        )
        try {
            val (code, out) = runAdb(listOf("-s", "127.0.0.1:$port", "pull", remote, local.absolutePath), 180_000L)
            if (code == 0 && local.exists() && local.length() > 0) {
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException(out.ifBlank { "pull failed (exit $code)" }))
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun filesDir(): File = context.filesDir

    // ── 静默安装（install_apk 的 adb 路径）────────────────────────────────────

    /** `adb install` 的开关：默认仅 `-r`（覆盖安装）。 */
    data class InstallFlags(
        val replace: Boolean = true,
        /** `-d` 允许降级（仅自更新/同签名场景显式开启）。 */
        val allowDowngrade: Boolean = false,
        /** `-g` 安装即授予全部运行时权限（默认关：不该替用户做授权决定）。 */
        val grantPermissions: Boolean = false,
    )

    /**
     * 一次 adb 安装的结果。[success] 为真仅当 exit==0 且输出含 `Success`。
     * [failureKind] 是对失败输出的归类（见 [classifyInstallFailure]），用于上层决定
     * 是否降级到系统安装器。
     */
    data class AdbInstallResult(
        val success: Boolean,
        val output: String,
        val failureKind: String? = null,
    )

    /**
     * 静默安装本地 APK：`adb -s 127.0.0.1:<port> install -r <path>`。
     *
     * 走 adb 原生 sync 推送（大文件分块、可靠），不自己实现 push，也不走
     * `shell pm install -S` 的 stdin 流（shell 默认带 PTY，二进制会被 CRLF 破坏）。
     * adbd 以 shell(2000) uid 运行、持 INSTALL_PACKAGES，所以在 AOSP/多数国际 ROM
     * 上不会弹确认框；MIUI/HyperOS 会另弹安全中心确认，由 InstallerConfirmer 处理。
     *
     * 超时不抛异常而是返回 `failureKind="timeout"`（安装可能仍在设备上推进），
     * 让上层 route=auto 走降级；真正的进程/通道异常才返回 failure。
     */
    suspend fun install(
        apk: File,
        flags: InstallFlags = InstallFlags(),
        timeoutMs: Long = DEFAULT_INSTALL_TIMEOUT_MS,
        onLine: ((String) -> Unit)? = null,
    ): Result<AdbInstallResult> = withContext(Dispatchers.IO) {
        val port = lastPort ?: return@withContext Result.failure(
            IllegalStateException("adb channel not connected"),
        )
        if (!apk.exists() || apk.length() == 0L) {
            return@withContext Result.failure(
                IllegalArgumentException("apk missing or empty: ${apk.path}"),
            )
        }
        val args = buildList {
            add("-s")
            add("127.0.0.1:$port")
            add("install")
            if (flags.replace) add("-r")
            if (flags.allowDowngrade) add("-d")
            if (flags.grantPermissions) add("-g")
            add(apk.absolutePath)
        }
        try {
            val (code, out) = runner.exec(args, timeoutMs, onLine)
            val success = code == 0 && out.contains("Success", ignoreCase = true)
            Result.success(
                AdbInstallResult(success, out, if (success) null else classifyInstallFailure(out)),
            )
        } catch (t: java.util.concurrent.TimeoutException) {
            // 超时：安装可能仍在设备上继续，报 timeout 让上层决定降级/放弃。
            Result.success(AdbInstallResult(false, "timeout after ${timeoutMs}ms", "timeout"))
        } catch (t: Throwable) {
            // 进程都起不来/通道断了：标记掉线，让自愈循环重连。
            controller.setConnected(false)
            Result.failure(t)
        }
    }

    /**
     * 跑 adb 子进程。委托给可注入的 [runner]（生产实现 [ProcessAdbRunner]，测试注入假
     * 实现）。保留该私有壳是为了让 pair/connect/shell 不必关心 runner 的构造。
     */
    private fun runAdb(args: List<String>, timeoutMs: Long): Pair<Int, String> =
        runner.exec(args, timeoutMs, null)
}

/**
 * adb 子进程执行器（可注入）。
 *
 * 生产实现 [ProcessAdbRunner]：环境 LD_LIBRARY_PATH 指 nativeLibraryDir（termux
 * 构建的动态依赖同目录）、ADB_VENDOR_KEYS 指私钥（配对产生的身份）、HOME 指私有
 * 目录（adb 要写 ~/.android）。输出合并捕获（adb 的进度/错误混在两个流）。
 */
fun interface AdbRunner {
    /**
     * 同步跑一次 adb 子进程，返回 (exitCode, stdout+stderr 合并)。
     * 超时抛 [java.util.concurrent.TimeoutException]。[onLine] 非空时逐行回调
     * （install 的 "Performing Streamed Install" 等进度行）。
     */
    fun exec(args: List<String>, timeoutMs: Long, onLine: ((String) -> Unit)?): Pair<Int, String>
}

class ProcessAdbRunner(private val context: Context) : AdbRunner {
    override fun exec(
        args: List<String>,
        timeoutMs: Long,
        onLine: ((String) -> Unit)?,
    ): Pair<Int, String> {
        val libDir = runCatching { context.applicationInfo.nativeLibraryDir }.getOrNull()
            ?: throw IllegalStateException("nativeLibraryDir unavailable")
        val keysDir = File(context.filesDir, "adb-keys").apply { mkdirs() }
        val builder = ProcessBuilder("$libDir/libadb.so", *args.toTypedArray()).apply {
            environment()["LD_LIBRARY_PATH"] = libDir
            environment()["ADB_VENDOR_KEYS"] = File(keysDir, "adbkey").absolutePath
            environment()["HOME"] = context.filesDir.absolutePath
            environment()["TMPDIR"] = context.cacheDir.absolutePath
            redirectErrorStream(true)
        }
        val process = builder.start()
        val output = StringBuilder()
        val reader = process.inputStream.bufferedReader()
        val readerJob = Thread {
            try {
                reader.forEachLine { line ->
                    onLine?.invoke(line)
                    synchronized(output) {
                        if (output.length < 256 * 1024) output.appendLine(line)
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }
        val finished = process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw java.util.concurrent.TimeoutException("adb ${args.firstOrNull()} timed out after ${timeoutMs}ms")
        }
        readerJob.join(1_000)
        val text = synchronized(output) { output.toString() }
        return process.exitValue() to text
    }
}
