package dev.devicecontrol.app.scripts

import java.io.File

/**
 * 本地急停闸门。标记落在私有目录，进程被杀/设备重启后仍有效；只有本地明确恢复
 * 才清除，服务端 `script_start` 和 boot 自启均不能绕过。
 *
 * 只约束脚本自动化，不拦截人工远程控制命令（用户可能仍需用网页操作手机）。
 * 文件存在即视为急停：内容损坏时仍保守阻止启动，避免坏文件意外解除安全闸门。
 */
class ScriptStopLatch(private val file: File) {
    @Synchronized
    fun isActive(): Boolean = file.exists()

    @Synchronized
    fun activatedAtMs(): Long = runCatching { file.readText().trim().toLong() }.getOrDefault(0L)

    @Synchronized
    fun activate(nowMs: Long = System.currentTimeMillis()) {
        check(file.parentFile?.mkdirs() == true || file.parentFile?.isDirectory == true) {
            "cannot create local emergency-stop directory"
        }
        file.writeText(nowMs.toString())
    }

    @Synchronized
    fun clear() {
        check(!file.exists() || file.delete()) { "cannot clear local emergency-stop latch" }
    }
}
