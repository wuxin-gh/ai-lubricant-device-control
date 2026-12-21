package dev.devicecontrol.app.scripts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * 脚本存储（服务端是权威源，这里只是运行副本的落盘点）。
 *
 * 目录布局（`filesDir/scripts/` 下）：
 * ```
 * <script_id>/state.json                     # 期望状态 + 最近一次运行结果
 * <script_id>/versions/<version>/manifest.json
 * <script_id>/versions/<version>/<entry>     # 入口源码
 * ```
 *
 * 部署原子性：先写 `staging/`（写前清残留），校验通过后一次性 rename 到
 * `versions/<version>`；rename 失败清 staging 抛 [IOException]，绝不留下半套
 * 版本目录。旧版本目录**保留**（回滚 = activateVersion 指回旧版本）。
 *
 * 与 [dev.devicecontrol.app.storage.CredentialStore] 同款安全习惯：state.json
 * 走 tmp+rename 原子写。
 */
class ScriptStore(
    /** 存储根目录；生产传 `File(context.filesDir, "scripts")`，测试传临时目录。 */
    private val root: File,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    /** 一次成功部署的落盘结果。 */
    data class InstalledScript(
        val scriptId: String,
        val version: String,
        val manifest: ScriptManifest,
        val source: String,
    )

    @Serializable
    data class PersistedState(
        @SerialName("script_id") val scriptId: String,
        @SerialName("current_version") val currentVersion: String? = null,
        val desired: String = ScriptDesired.STOPPED.wire,
        @SerialName("last_status") val lastStatus: String? = null,
        @SerialName("last_error") val lastError: String? = null,
        @SerialName("started_at_ms") val startedAtMs: Long = 0,
        @SerialName("ended_at_ms") val endedAtMs: Long = 0,
    )

    // ── deploy ───────────────────────────────────────────────────────────────

    /**
     * 安装一个版本（原子）。[manifest] 必须先 validate([scriptId])——本方法不做
     * 语义校验，只做目录安全与原子落盘。同名版本重装 = 整目录替换（幂等重部署）。
     */
    @Synchronized
    fun install(
        scriptId: String,
        version: String,
        manifest: ScriptManifest,
        source: String,
    ): InstalledScript {
        require(ScriptManifest.isSafeName(scriptId)) { "script_id must be a safe name: '$scriptId'" }
        require(ScriptManifest.isSafeName(version)) { "version must be a safe name: '$version'" }
        val scriptDir = scriptDir(scriptId)
        val versionsDir = File(scriptDir, VERSIONS_DIR).apply { mkdirs() }
        val staging = File(scriptDir, STAGING_DIR).apply { deleteRecursively(); mkdirs() }

        try {
            File(staging, MANIFEST_FILE)
                .writeText(json.encodeToString(ScriptManifest.serializer(), manifest), Charsets.UTF_8)
            File(staging, manifest.entry).writeText(source, Charsets.UTF_8)

            val target = File(versionsDir, version)
            if (target.exists() && !target.deleteRecursively()) {
                throw IOException("cannot replace existing version dir: ${target.path}")
            }
            if (!staging.renameTo(target)) {
                throw IOException("atomic rename failed: ${staging.path} -> ${target.path}")
            }
        } finally {
            staging.deleteRecursively()
        }

        updateState(scriptId) { it.copy(currentVersion = version, lastStatus = null, lastError = null) }
        return InstalledScript(scriptId, version, manifest, source)
    }

    // ── read ─────────────────────────────────────────────────────────────────

    /** 当前激活版本的部署内容；未部署返回 null。 */
    fun resolve(scriptId: String): InstalledScript? {
        val state = state(scriptId)
        val version = state.currentVersion ?: return null
        val manifest = loadManifest(scriptId, version) ?: return null
        val source = readSource(scriptId, version) ?: return null
        return InstalledScript(scriptId, version, manifest, source)
    }

    fun loadManifest(
        scriptId: String,
        version: String,
    ): ScriptManifest? {
        val file = versionDir(scriptId, version, MANIFEST_FILE) ?: return null
        return runCatching {
            ScriptManifest.parse(json.parseToJsonElement(file.readText(Charsets.UTF_8)) as kotlinx.serialization.json.JsonObject)
        }.getOrNull()
    }

    fun readSource(
        scriptId: String,
        version: String,
    ): String? {
        val manifest = loadManifest(scriptId, version) ?: return null
        val file = versionDir(scriptId, version, manifest.entry) ?: return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    /** 已落盘版本列表（字典序）。 */
    fun installedVersions(scriptId: String): List<String> =
        File(scriptDir(scriptId), VERSIONS_DIR)
            .takeIf { it.isDirectory }
            ?.listFiles()
            ?.filter { it.isDirectory && ScriptManifest.isSafeName(it.name) }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    /**
     * 回滚点：把 current_version 指到指定版本（版本目录必须在盘上）。
     * 部署新版本不删旧目录，回滚就是一次指针切换。
     */
    @Synchronized
    fun activateVersion(
        scriptId: String,
        version: String,
    ) {
        require(versionDir(scriptId, version, MANIFEST_FILE)?.isFile == true) {
            "version not installed: $scriptId@$version"
        }
        updateState(scriptId) { it.copy(currentVersion = version) }
    }

    // ── state ────────────────────────────────────────────────────────────────

    fun state(scriptId: String): PersistedState {
        val file = File(scriptDir(scriptId), STATE_FILE)
        if (!file.isFile) return PersistedState(scriptId = scriptId)
        return runCatching {
            json.decodeFromString(PersistedState.serializer(), file.readText(Charsets.UTF_8))
        }.getOrDefault(PersistedState(scriptId = scriptId))
    }

    @Synchronized
    fun setDesired(
        scriptId: String,
        desired: ScriptDesired,
    ) {
        updateState(scriptId) { it.copy(desired = desired.wire) }
    }

    @Synchronized
    fun recordOutcome(
        scriptId: String,
        status: ScriptRunStatus,
        error: String?,
        startedAtMs: Long,
        endedAtMs: Long,
    ) {
        updateState(scriptId) {
            it.copy(
                lastStatus = status.wire,
                lastError = error,
                startedAtMs = startedAtMs,
                endedAtMs = endedAtMs,
            )
        }
    }

    // ── lifecycle ────────────────────────────────────────────────────────────

    /** 已有落盘痕迹（state.json 或 versions 目录）的脚本 id 列表。 */
    fun listScriptIds(): List<String> =
        root.takeIf { it.isDirectory }
            ?.listFiles()
            ?.filter { it.isDirectory && ScriptManifest.isSafeName(it.name) }
            ?.filter { File(it, STATE_FILE).isFile || File(it, VERSIONS_DIR).isDirectory }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    /** 删除整个脚本（调用方必须先确保运行实例已停）。 */
    @Synchronized
    fun remove(scriptId: String) {
        scriptDir(scriptId).deleteRecursively()
    }

    // ── internals ────────────────────────────────────────────────────────────

    private fun scriptDir(scriptId: String) = File(root, scriptId)

    private fun versionDir(
        scriptId: String,
        version: String,
        child: String,
    ): File? {
        if (!ScriptManifest.isSafeName(scriptId) || !ScriptManifest.isSafeName(version)) return null
        val file = File(File(scriptDir(scriptId), VERSIONS_DIR), "$version/$child")
        return file.takeIf { it.isFile }
    }

    private fun updateState(
        scriptId: String,
        patch: (PersistedState) -> PersistedState,
    ) {
        val dir = scriptDir(scriptId).apply { mkdirs() }
        val file = File(dir, STATE_FILE)
        val next = patch(state(scriptId))
        val tmp = File(dir, "$STATE_FILE.tmp")
        tmp.writeText(json.encodeToString(PersistedState.serializer(), next), Charsets.UTF_8)
        // File.renameTo 在 Windows 上当目标已存在时会失败（state.json 是反复覆写的
        // 热文件）——用 NIO move 显式 REPLACE_EXISTING；ATOMIC_MOVE 尽力而为。
        val tmpPath = tmp.toPath()
        val targetPath = file.toPath()
        val moved = runCatching {
            java.nio.file.Files.move(
                tmpPath,
                targetPath,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        }.recoverCatching {
            java.nio.file.Files.move(tmpPath, targetPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        if (moved.isFailure) {
            tmp.delete()
            error("Could not atomically save script state: ${file.path}")
        }
    }

    companion object {
        private const val VERSIONS_DIR = "versions"
        private const val STAGING_DIR = "staging"
        private const val STATE_FILE = "state.json"
        private const val MANIFEST_FILE = "manifest.json"
    }
}
