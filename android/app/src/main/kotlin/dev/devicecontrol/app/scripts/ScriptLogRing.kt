package dev.devicecontrol.app.scripts

import java.text.SimpleDateFormat
import java.util.Date

/**
 * 每脚本的内存日志环形缓冲（`script_log` 命令的数据源）。
 *
 * 按字节封顶（默认 256KiB）：超限时从头部逐行丢弃。只在内存里——服务重启即清空，
 * 不落盘（脚本日志是排障辅助，不是审计记录；持久化历史归服务端 runs 模型）。
 * 所有方法 synchronized：脚本线程写、WS 命令线程读。
 */
class ScriptLogRing(
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val lines = ArrayDeque<String>()
    private var totalBytes = 0

    /** 当前缓冲字节数。 */
    @get:Synchronized
    val byteCount: Int
        get() = totalBytes

    /** 追加一行（自动加时间戳前缀与换行）。 */
    @Synchronized
    fun append(message: String) {
        appendAt(nowMs(), message)
    }

    /** 测试与时间注入路径。 */
    @Synchronized
    fun appendAt(
        atMs: Long,
        message: String,
    ) {
        val line = "[${TIME_FORMAT.format(Date(atMs))}] $message\n"
        val size = line.toByteArray(Charsets.UTF_8).size
        // 单行超上限也照收，但立即触发裁剪——结果等于只留这一行。
        lines.addLast(line)
        totalBytes += size
        trim()
    }

    /** 取尾部快照。两个上限同时生效：字节数 [maxBytes]，行数 [maxLines]（null 不限）。 */
    @Synchronized
    fun snapshot(
        maxBytes: Int = DEFAULT_TAIL_BYTES,
        maxLines: Int? = null,
    ): String {
        val out = ArrayDeque<String>()
        var used = 0
        var count = 0
        for (line in lines.reversed()) {
            if (maxLines != null && count >= maxLines) break
            val size = line.toByteArray(Charsets.UTF_8).size
            if (used + size > maxBytes && out.isNotEmpty()) break
            out.addFirst(line)
            used += size
            count++
        }
        return out.joinToString("")
    }

    @Synchronized
    fun clear() {
        lines.clear()
        totalBytes = 0
    }

    private fun trim() {
        while (totalBytes > maxBytes && lines.size > 1) {
            val dropped = lines.removeFirst()
            totalBytes -= dropped.toByteArray(Charsets.UTF_8).size
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 256 * 1024
        const val DEFAULT_TAIL_BYTES = 16 * 1024

        private val TIME_FORMAT = SimpleDateFormat("HH:mm:ss.SSS")
    }
}
