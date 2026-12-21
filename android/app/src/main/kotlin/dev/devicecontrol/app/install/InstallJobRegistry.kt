package dev.devicecontrol.app.install

import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * install_apk 的任务注册表。
 *
 * install_apk 是异步命令：handler 立即 ack（{job_id, route, stage}），下载/校验/安装
 * 在后台协程里推进，每一步经 [progressFlow] 发 install_progress 事件上报服务端。
 * 服务端用 install_status 命令查表（[get]），所以任务要保留一段时间——保留最近
 * [MAX_JOBS] 条，满了淘汰最老的。
 *
 * route 语义（spec §8.9）：
 *  - "adb" —— 自连 adb 通道就绪，`adb install` 静默安装；adbd 是 shell uid，多数
 *    ROM 不弹确认框（MIUI/HyperOS 另弹安全中心，见 InstallerConfirmer）。
 *  - "installer" —— 设备侧下载后 ACTION_VIEW 吊系统安装器（需确认；confirm=true
 *    时由设备端 InstallerConfirmer 代点）。
 *  - 路由由 handler 按 `route=auto|adb|installer` 解析；auto 时 adb 失败会降级到
 *    installer，运行中 route 随 install_progress 变更，以最新为准。
 */
class InstallJobRegistry {

    /**
     * 安装阶段（单调不回退，见 [update]）。
     *
     * [AWAITING_CONFIRM] = 已交给系统安装器、在设备屏幕上等确认（或自动确认中）；
     * [SUCCEEDED] 只在拿到证据（adb `Success`，或观察到期望包的 PACKAGE_ADDED/
     * PACKAGE_REPLACED）时才可以写入——这不是谎报，是有证据的终态。
     */
    enum class Stage { STARTED, DOWNLOADING, VERIFYING, INSTALLING, AWAITING_CONFIRM, SUCCEEDED, FAILED }

    data class Job(
        val jobId: String,
        /** 上报用的阶段小写串：started/downloading/verifying/installing/awaiting_confirm/succeeded/failed。 */
        val stage: String,
        val progress: Int,
        val error: String? = null,
        val route: String = "installer",
        /** 目标包名（来自 getPackageArchiveInfo）；解析失败为 null。 */
        val packageName: String? = null,
        /** 是否自动确认安装弹窗（调用方 install_app 的 confirm 参数 × App 全局开关）。 */
        val confirm: Boolean = true,
        /** succeeded 的证据：adb / package_added / package_replaced / installer_ui_done。 */
        val evidence: String? = null,
        /** 失败/需人工的具体归因：needs_user_action / blocked_by_policy / installer_not_found / timeout / ... */
        val reason: String? = null,
        /** confirmer arm 的时刻（ms）。 */
        val armedAt: Long? = null,
        /** 创建时间：容量淘汰按它挑最老的。 */
        val createdAt: Long = System.currentTimeMillis(),
        /** 进入终态（succeeded/failed）的时刻；非终态为 null。 */
        val terminalAt: Long? = null,
    ) {
        val isTerminal: Boolean get() = stage == "succeeded" || stage == "failed"
    }

    private val jobs = ConcurrentHashMap<String, Job>()

    /**
     * 进度流：handler 订阅它把每一步转成 install_progress 事件帧发出。
     * SharedFlow（而非 StateFlow）：多 job 并发时各 job 的事件都必须能被看到，
     * StateFlow 只保留最后一个值，会让并发 job 的 collector 漏事件。
     */
    private val _progress = MutableSharedFlow<Job>(extraBufferCapacity = 64)
    val progressFlow: SharedFlow<Job> = _progress.asSharedFlow()

    fun create(jobId: String, route: String, confirm: Boolean = true, packageName: String? = null) {
        jobs[jobId] = Job(
            jobId = jobId,
            stage = "started",
            progress = 0,
            route = route,
            confirm = confirm,
            packageName = packageName,
        )
    }

    /**
     * 合并一次阶段推进。两条守卫保证状态机不被乱序事件带回头：
     *  1. **终态 latch**：一旦 succeeded/failed，任何后续更新忽略（含并发 adb/confirmer
     *     的迟到事件）。
     *  2. **阶段单调**：低阶阶段不能覆盖高阶（防 install_progress 与服务端 ack 的竞态，
     *     以及 adb→installer 降级时 route 改动被旧事件回写）。
     * [route]/[packageName]/[evidence]/[reason]/[armedAt] 非空即更新（route 允许在
     * 同阶段内变更：adb 失败降级到 installer）。
     */
    fun update(
        jobId: String,
        stage: Stage,
        progress: Int? = null,
        error: String? = null,
        route: String? = null,
        packageName: String? = null,
        evidence: String? = null,
        reason: String? = null,
        armedAt: Long? = null,
    ) {
        val current = jobs[jobId] ?: return
        if (current.isTerminal) return
        val newStage = stage.name.lowercase()
        val curRank = STAGE_RANK[current.stage] ?: 0
        val newRank = STAGE_RANK[newStage] ?: 0
        if (newRank < curRank) return
        val terminalNow = newStage == "succeeded" || newStage == "failed"
        val next = current.copy(
            stage = newStage,
            progress = progress ?: current.progress,
            error = error ?: current.error,
            route = route ?: current.route,
            packageName = packageName ?: current.packageName,
            evidence = evidence ?: current.evidence,
            reason = reason ?: current.reason,
            armedAt = armedAt ?: current.armedAt,
            terminalAt = if (terminalNow) current.terminalAt ?: System.currentTimeMillis() else current.terminalAt,
        )
        jobs[jobId] = next
        _progress.tryEmit(next)
        maybeEvict()
    }

    /** 便捷：把一次失败连同归因写入。 */
    fun fail(jobId: String, error: String, reason: String? = null) {
        update(jobId, Stage.FAILED, 100, error = error, reason = reason)
    }

    /** install_status 命令查询；未知 job 返回 null（调用方报 not_found 语义）。 */
    fun get(jobId: String): Job? = jobs[jobId]

    /** 超过容量时淘汰最老的终结任务（非终结任务不淘汰——它们还在推进）。 */
    private fun maybeEvict() {
        if (jobs.size <= MAX_JOBS) return
        jobs.values
            .filter { it.isTerminal }
            .minByOrNull { it.createdAt }
            ?.let { jobs.remove(it.jobId) }
    }

    companion object {
        private const val TAG = "DC:InstallJobs"
        const val MAX_JOBS = 32

        /** 阶段次序。succeeded/failed 同阶（互斥终态，由 terminal latch 保证只取其一）。 */
        private val STAGE_RANK = mapOf(
            "started" to 0,
            "downloading" to 1,
            "verifying" to 2,
            "installing" to 3,
            "awaiting_confirm" to 4,
            "succeeded" to 5,
            "failed" to 5,
        )
    }
}

/**
 * 安装任务执行器：下载 → 校验 sha256 → 路由（adb 静默 / 系统安装器）。
 *
 * 路由由 [run] 的 [route] 决定（handler 已按 auto/adb/installer 解析）：
 *  - adb 路：`AdbBinary.install`。成功即 SUCCEEDED(evidence=adb)；失败时
 *    route=auto 降级到 installer，route=adb 直接 FAILED。
 *  - installer 路：arm 确认器 → FileProvider + ACTION_VIEW 交接系统安装器 →
 *    AWAITING_CONFIRM。终态由 InstallerConfirmer 驱动（PACKAGE_ADDED / 超时归因），
 *    本类不再改终态。
 *
 * 下载文件必须落在 FileProvider 已声明的 `cache/apk/` 下（`res/xml/file_paths.xml`），
 * 否则 `FileProvider.getUriForFile` 会抛「Failed to find configured root」。交接成功后
 * 不能立刻删文件——安装器是另一个进程，异步读取；旧文件按时间清（[STALE_APK_MS]）。
 */
class ApkInstaller(
    private val registry: InstallJobRegistry,
    private val okHttpClient: okhttp3.OkHttpClient,
) {

    /** 解析结果为 adb 安装结果（route=adb 或 auto 的优先级）。null = 通道不可用，跳过 adb。 */
    fun interface AdbInstaller {
        suspend fun install(apk: File): dev.devicecontrol.app.adb.AdbBinary.AdbInstallResult
    }

    /**
     * 执行一次安装（在调用方给的协程里跑，不阻塞 ack）。
     *
     * @param jobId 服务端生成（或 App 生成）的任务 id，随进度事件原样回带。
     * @param apkUrl APK 下载直链（http/https）。
     * @param sha256 期望 sha256（hex，可空 = 不校验；有值则必须匹配，不匹配中止）。
     * @param cacheDir App 私有缓存目录（下载到其下 `apk/` 子目录）。
     * @param route 初始路由："adb"（仅 adb，失败即 FAILED）/ "installer"（仅系统安装器）/
     *        "auto"（adb 可用则 adb，失败降级 installer）。
     * @param confirm 是否为 installer 路径自动确认安装弹窗。
     * @param adbInstall adb 安装器；null = adb 通道不可用（跳过 adb 路）。
     * @param resolveArchivePackage 读 APK 的目标包名（getPackageArchiveInfo），用于
     *        confirmer 匹配 PACKAGE_ADDED 与状态回报；返回 null 表示解析失败。
     * @param armConfirmer 解析出目标包、确定走 installer 后、吊起安装器前调用
     *        （jobId, expectedPackage, confirm）。arm 后再交接，避免安装器先弹框后 arm。
     * @param disarmConfirmer 交接失败/任务终结时解除 arm。
     * @param startInstallerActivity 吊起系统安装器（FileProvider + ACTION_VIEW），
     *        失败时返回 false。
     */
    suspend fun run(
        jobId: String,
        apkUrl: String,
        sha256: String,
        cacheDir: File,
        route: String = "installer",
        confirm: Boolean = true,
        adbInstall: AdbInstaller? = null,
        resolveArchivePackage: (File) -> String? = { null },
        armConfirmer: (jobId: String, expectedPackage: String?, confirm: Boolean) -> Unit = { _, _, _ -> },
        disarmConfirmer: (jobId: String) -> Unit = {},
        startInstallerActivity: suspend (File) -> Boolean,
    ) {
        val dir = File(cacheDir, "apk").apply { mkdirs() }
        cleanupStale(dir)
        val apk = File(dir, "install-$jobId.apk")
        var handedOff = false
        try {
            // 1. 下载
            registry.update(jobId, InstallJobRegistry.Stage.DOWNLOADING, 5)
            val client = okHttpClient.newBuilder().callTimeout(java.time.Duration.ofMinutes(15)).build()
            client.newCall(okhttp3.Request.Builder().url(apkUrl).build()).execute().use { resp ->
                if (!resp.isSuccessful) throw InstallException("download failed: HTTP ${resp.code}")
                val body = resp.body ?: throw InstallException("download failed: empty body")
                apk.outputStream().use { out -> body.byteStream().copyTo(out) }
            }
            if (apk.length() == 0L) throw InstallException("downloaded file is empty")
            registry.update(jobId, InstallJobRegistry.Stage.DOWNLOADING, 60)

            // 2. 校验
            if (sha256.isNotBlank()) {
                registry.update(jobId, InstallJobRegistry.Stage.VERIFYING, 70)
                val actual = apk.inputStream().use { input ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        digest.update(buf, 0, n)
                    }
                    digest.digest().joinToString("") { "%02x".format(it) }
                }
                if (!actual.equals(sha256.lowercase(), ignoreCase = true)) {
                    throw InstallException("sha256 mismatch: expected $sha256, got $actual")
                }
            }

            // 3. 读目标包名（供 confirmer 匹配 PACKAGE_ADDED 与状态回报）。
            val expectedPackage = runCatching { resolveArchivePackage(apk) }.getOrNull()
            if (expectedPackage != null) {
                registry.update(jobId, InstallJobRegistry.Stage.VERIFYING, 72, packageName = expectedPackage)
            }

            // 4. adb 静默路径。
            if (route != "installer" && adbInstall != null) {
                registry.update(jobId, InstallJobRegistry.Stage.INSTALLING, 80, route = "adb")
                val result = try {
                    adbInstall.install(apk)
                } catch (t: Throwable) {
                    dev.devicecontrol.app.adb.AdbBinary.AdbInstallResult(
                        success = false,
                        output = t.message ?: t.javaClass.simpleName,
                        failureKind = "other",
                    )
                }
                if (result.success) {
                    registry.update(
                        jobId, InstallJobRegistry.Stage.SUCCEEDED, 100,
                        route = "adb", evidence = "adb",
                    )
                    apk.delete()
                    return
                }
                if (route == "adb") {
                    registry.fail(
                        jobId,
                        "adb install failed (${result.failureKind}): ${result.output.take(400)}",
                        reason = "adb_failed",
                    )
                    return
                }
                // route=auto：adb 失败，降级到系统安装器。
                registry.update(
                    jobId, InstallJobRegistry.Stage.INSTALLING, 85,
                    route = "installer",
                    error = "adb failed (${result.failureKind}); falling back to system installer",
                )
            } else if (route == "adb") {
                // handler 已保证 route=adb 时通道就绪；走到这里说明装配缺失。
                registry.fail(jobId, "adb route requested but adb channel unavailable", reason = "adb_unavailable")
                return
            }

            // 5. 交给系统安装器（FileProvider + ACTION_VIEW），由用户或 confirmer 确认。
            if (confirm) {
                armConfirmer(jobId, expectedPackage, true)
            }
            registry.update(jobId, InstallJobRegistry.Stage.AWAITING_CONFIRM, 90, route = "installer")
            if (!startInstallerActivity(apk)) {
                disarmConfirmer(jobId)
                registry.fail(jobId, "could not start system installer", reason = "installer_not_found")
                return
            }
            handedOff = true
            // 交接完成不是安装成功：保持 awaiting_confirm，终态由 confirmer 的证据驱动。
            registry.update(
                jobId, InstallJobRegistry.Stage.AWAITING_CONFIRM, 95,
                error = if (confirm) "handed off; auto-confirm armed" else "handed off; user confirmation pending",
            )
        } catch (t: Throwable) {
            Log.e(TAG, "install job $jobId failed", t)
            disarmConfirmer(jobId)
            registry.fail(jobId, t.message ?: t.javaClass.simpleName)
        } finally {
            // 交接成功后保留文件（安装器异步读取）；失败路径清掉残留。
            if (!handedOff) apk.delete()
        }
    }

    /**
     * 清掉上次交接遗留的安装包（安装器可能有几分钟的读取窗口，留 [STALE_APK_MS]）。
     * 只在目录里删本类命名的 `install-*.apk`，不碰更新检查器用的固定文件名。
     */
    private fun cleanupStale(dir: File) {
        val cutoff = System.currentTimeMillis() - STALE_APK_MS
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("install-") && f.lastModified() < cutoff) {
                f.delete()
            }
        }
    }

    private class InstallException(message: String) : Exception(message)

    companion object {
        private const val TAG = "DC:ApkInstaller"
        /** 交接后的安装包保留窗口：超过即视为旧包，下次安装前清掉。 */
        private const val STALE_APK_MS = 60L * 60 * 1000
    }
}