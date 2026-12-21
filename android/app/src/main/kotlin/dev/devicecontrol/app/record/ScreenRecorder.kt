package dev.devicecontrol.app.record

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import java.io.File

/**
 * 录屏执行器：adb shell screenrecord → 分段 → pull → 上传 server。
 *
 * 链路（2026-11 节点 adb 链路恢复）：App 自连 adb（127.0.0.1:5555）跑
 * `screenrecord --time-limit 180 --verbose /sdcard/dc_rec_<job>_<seg>.mp4`；
 * screenrecord 到时自动退出（180s 硬上限）→ 上一段收尾，若仍在录制则循环开下一段
 * → stop 后 adb pull 回 App 私有目录 → `adb shell rm` 清设备侧残留 → HTTP POST
 * 上传 server（attachment_store 落桶）→ 每段上报 attachment_id。
 *
 * 上传端点：POST {server}/mcp/device-control/record-upload（multipart，device token
 * 鉴权；服务端把 attachment_id 关联到该设备的 device-control 资源行）。mime
 * video/mp4。3 分钟 1080p 约 100-300MB，OkHttp callTimeout 15 分钟。
 */
class ScreenRecorder(
    private val registry: ScreenRecordJobRegistry,
    private val okHttpClient: OkHttpClient,
    private val serverUrlProvider: () -> String?,
    private val deviceTokenProvider: () -> String?,
) {

    /** 录制会话的活句柄：stop 时被 handler 引用。 */
    inner class Session(val jobId: String) {
        @Volatile var recordingProcess: Process? = null
        @Volatile var stopped: Boolean = false
        @Volatile var segmentIndex: Int = 0
    }

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()

    fun session(jobId: String): Session? = sessions[jobId]

    /**
     * 启动一次录制（在调用方协程里跑，不阻塞 ack）。maxSeconds 是期望总时长；
     * 超过 180s 自动分段，每段完成后立刻 pull+upload（并行推进，stop 不丢已录段）。
     */
    suspend fun run(
        jobId: String,
        maxSeconds: Int,
        adbShell: suspend (String) -> Result<Pair<Int, String>>,
        adbPull: suspend (String, File) -> Result<Unit>,
        adbStream: suspend (String) -> Process?,
    ) {
        val session = Session(jobId).also { sessions[jobId] = it }
        val totalSeconds = maxSeconds.coerceIn(1, 60 * 60)
        val deviceDir = "/sdcard"
        try {
            var recorded = 0
            while (!session.stopped && recorded < totalSeconds) {
                val segSeconds = minOf(ScreenRecordJobRegistry.SEGMENT_SECONDS, totalSeconds - recorded)
                val segName = "dc_rec_${jobId}_seg${session.segmentIndex}.mp4"
                val remotePath = "$deviceDir/$segName"
                registry.update(jobId, ScreenRecordJobRegistry.Stage.RECORDING, progressPct(recorded, totalSeconds))
                val proc = adbStream("screenrecord --time-limit $segSeconds --verbose $remotePath")
                    ?: throw RecordException("adb screenrecord could not start (channel not connected?)")
                session.recordingProcess = proc
                // 等本段自然到时（或被 stop 杀掉）。读一行输出不必要——直接等进程。
                withContext(Dispatchers.IO) {
                    proc.waitFor()
                }
                session.recordingProcess = null
                recorded += segSeconds
                if (session.stopped && segSeconds == ScreenRecordJobRegistry.SEGMENT_SECONDS) {
                    // 被 stop 提前杀掉的最后一段可能不完整——如实保留（部分损坏时
                    // 上传失败会报在 failed 段）。
                }
                // pull → rm → upload
                registry.update(jobId, ScreenRecordJobRegistry.Stage.PULLING, progressPct(recorded, totalSeconds))
                val local = File(ScreenRecordJobRegistry.stagingDir(java.io.File(System.getProperty("java.io.tmpdir") ?: "/tmp")), segName)
                adbPull(remotePath, local).getOrElse { throw RecordException("pull failed: ${it.message}") }
                adbShell("rm -f '$remotePath'")
                registry.update(jobId, ScreenRecordJobRegistry.Stage.UPLOADING, progressPct(recorded, totalSeconds))
                val attachmentId = upload(local)
                registry.appendSegment(
                    jobId,
                    ScreenRecordJobRegistry.Segment(index = session.segmentIndex, attachmentId = attachmentId, sizeBytes = local.length()),
                )
                local.delete()
                session.segmentIndex++
            }
            registry.update(jobId, ScreenRecordJobRegistry.Stage.COMPLETED, 100)
        } catch (t: Throwable) {
            Log.e(TAG, "record job $jobId failed", t)
            registry.update(jobId, ScreenRecordJobRegistry.Stage.FAILED, 100, t.message ?: t.javaClass.simpleName)
        } finally {
            sessions.remove(jobId)
        }
    }

    /** stop：杀掉当前 screenrecord 进程（screenrecord 收 SIGINT 会正常收尾 mp4）。 */
    fun stop(jobId: String): Boolean {
        val session = sessions[jobId] ?: return false
        session.stopped = true
        session.recordingProcess?.let { proc ->
            // screenrecord 收到 SIGTERM/SIGINT 时会把已录内容正常封装收尾。
            runCatching { proc.destroy() }
            // destroy 失败（部分 ROM）再硬杀。
            if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                runCatching { proc.destroyForcibly() }
            }
        }
        return true
    }

    private fun progressPct(done: Int, total: Int): Int =
        if (total <= 0) 0 else ((done.toFloat() / total) * 100).toInt().coerceIn(0, 99)

    /** POST /mcp/device-control/record-upload（multipart）→ attachment_id。 */
    private suspend fun upload(file: File): String = withContext(Dispatchers.IO) {
        val base = serverUrlProvider()?.trimEnd('/') ?: throw RecordException("no server url")
        val token = deviceTokenProvider() ?: throw RecordException("no device token")
        val url = "$base/record-upload"
        val body = okhttp3.MultipartBody.Builder()
            .setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart(
                "file", file.name,
                okhttp3.RequestBody.create("video/mp4".toMediaType(), file),
            )
            .build()
        val request = okhttp3.Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        val client = okHttpClient.newBuilder().callTimeout(java.time.Duration.ofMinutes(15)).build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw RecordException("upload failed: HTTP ${resp.code}")
            val json = resp.body?.string() ?: throw RecordException("upload body empty")
            // {"attachment_id": "..."}
            kotlinx.serialization.json.Json.parseToJsonElement(json)
                .let { el -> (el as? kotlinx.serialization.json.JsonObject)?.get("attachment_id") }
                ?.let { el -> (el as? kotlinx.serialization.json.JsonPrimitive)?.content }
                ?: throw RecordException("upload response missing attachment_id")
        }
    }

    private class RecordException(message: String) : Exception(message)

    companion object {
        private const val TAG = "DC:ScreenRecorder"
    }
}
