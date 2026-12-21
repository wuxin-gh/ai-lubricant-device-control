package dev.devicecontrol.app.record

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * screen_record_* 的任务注册表（与 install.InstallJobRegistry 同构）。
 *
 * screen_record_start 是异步命令：handler 立即 ack（{job_id}），录制/分段/pull/
 * 上传在后台协程里推进，每一步经 [progressFlow] 发 screen_record_progress 事件
 * 上报服务端。服务端用 screen_record_status 命令查表（[get]），保留最近
 * [MAX_JOBS] 条，满了淘汰最老的。
 *
 * 产物：每段一个 attachment（mp4）。screenrecord 硬上限 180s/段，自动分段；
 * 多段有序返回，不做拼接（设备端无 ffmpeg，服务端拼接延后）。
 */
class ScreenRecordJobRegistry {

    /** 录制阶段。COMPLETED 是真终态（全部段上传成功）；STOPPING 后要么 COMPLETED 要么 FAILED。 */
    enum class Stage { STARTED, RECORDING, STOPPING, PULLING, UPLOADING, COMPLETED, FAILED }

    data class Segment(
        val index: Int,
        val attachmentId: String,
        val sizeBytes: Long,
    )

    data class Job(
        val jobId: String,
        /** 上报用的阶段小写串：started/recording/stopping/pulling/uploading/completed/failed。 */
        val stage: String,
        val progress: Int,
        val error: String? = null,
        /** 已完成上传的段（有序）。 */
        val segments: List<Segment> = emptyList(),
        val createdAt: Long = System.currentTimeMillis(),
    )

    private val jobs = ConcurrentHashMap<String, Job>()

    /** 进度流：handler 订阅它把每一步转成 screen_record_progress 事件帧发出。 */
    private val _progress = MutableStateFlow<Job?>(null)
    val progressFlow: StateFlow<Job?> = _progress.asStateFlow()

    fun create(jobId: String) {
        jobs[jobId] = Job(jobId = jobId, stage = "started", progress = 0)
    }

    fun update(jobId: String, stage: Stage, progress: Int? = null, error: String? = null, segments: List<Segment>? = null) {
        val current = jobs[jobId] ?: return
        val next = current.copy(
            stage = stage.name.lowercase(),
            progress = progress ?: current.progress,
            error = error,
            segments = segments ?: current.segments,
        )
        jobs[jobId] = next
        _progress.value = next
        maybeEvict()
    }

    fun appendSegment(jobId: String, segment: Segment) {
        val current = jobs[jobId] ?: return
        update(jobId, Stage.UPLOADING, segments = current.segments + segment)
    }

    /** screen_record_status 命令查询；未知 job 返回 null（调用方报 not_found 语义）。 */
    fun get(jobId: String): Job? = jobs[jobId]

    private fun maybeEvict() {
        if (jobs.size <= MAX_JOBS) return
        jobs.values.filter { it.stage != "recording" }.minByOrNull { it.createdAt }?.let {
            jobs.remove(it.jobId)
        }
    }

    companion object {
        private const val TAG = "DC:RecordJobs"
        const val MAX_JOBS = 16
        /** screenrecord 单段硬上限（秒）。180 是 adb shell screenrecord 的文档值。 */
        const val SEGMENT_SECONDS = 180
        /** 产物在设备上的暂存目录（App 私有 cache，pull 目的地）。 */
        fun stagingDir(cacheDir: File): File = File(cacheDir, "recordings").apply { mkdirs() }
    }
}
