package dev.devicecontrol.core.accessibility

import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * 无障碍事件出口（脚本运行时的端上触发器）。
 *
 * [DeviceControlAccessibilityService.onAccessibilityEvent] 在每次事件到达时调用
 * [publish]，把事件压成不持有任何框架对象的值快照（[AccessibilityEventData]），
 * 再扇出给订阅者。订阅方（app 的脚本运行时）必须在回调里**只做入队**：
 * publish 跑在无障碍服务的主线程上，任何阻塞都会拖慢整个节点树维护。
 *
 * 只发布 accessibility_service_config.xml 实际声明接收的三类结构性事件
 * （窗口状态/内容/窗口集合变化）——更细的 VIEW_* 事件系统根本不会送到本服务，
 * 声明了也收不到。
 *
 * 与 [DeviceControlAccessibilityService.nodeCacheProvider] 同形态的静态挂点：
 * core 不持有任何 DI 图，订阅管理全部走这里。
 */
object AccessibilityEventTap {
    /** 事件类型白名单：与 accessibility_service_config.xml 的 accessibilityEventTypes 对齐。 */
    private val INTERESTING_TYPES = setOf(
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
        AccessibilityEvent.TYPE_WINDOWS_CHANGED,
    )

    /**
     * 一次事件的纯值快照。刻意不携带 [android.view.accessibility.AccessibilityNodeInfo]
     * 或事件对象本身：那些引用只在服务主线程有效，跨线程传递既不安全也违反框架契约。
     */
    data class AccessibilityEventData(
        val eventType: Int,
        val packageName: String?,
        val className: String?,
        val texts: List<String>,
        val contentDescription: String?,
        val atMs: Long,
    )

    /** 订阅者回调，运行在无障碍服务线程（主线程）。实现必须非阻塞。 */
    fun interface Listener {
        fun onEvent(event: AccessibilityEventData)
    }

    private val listeners = ConcurrentHashMap<String, Listener>()

    fun addListener(id: String, listener: Listener) {
        listeners[id] = listener
    }

    fun removeListener(id: String) {
        listeners.remove(id)
    }

    /** 当前是否有订阅者——服务侧据此跳过快照构建，零订阅时零开销。 */
    val hasListeners: Boolean
        get() = listeners.isNotEmpty()

    /**
     * 由 [DeviceControlAccessibilityService] 调用。异常按订阅者隔离：一个脚本的
     * 回调炸了不能影响其他订阅者和无障碍服务本身。
     */
    fun publish(event: AccessibilityEvent) {
        if (listeners.isEmpty()) return
        if (event.eventType !in INTERESTING_TYPES) return
        val data = try {
            AccessibilityEventData(
                eventType = event.eventType,
                packageName = event.packageName?.toString(),
                className = event.className?.toString(),
                texts = event.text?.mapNotNull { it?.toString() } ?: emptyList(),
                contentDescription = event.contentDescription?.toString(),
                atMs = System.currentTimeMillis(),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "cannot snapshot accessibility event", t)
            return
        }
        for ((id, listener) in listeners) {
            try {
                listener.onEvent(data)
            } catch (t: Throwable) {
                Log.w(TAG, "event listener '$id' failed", t)
            }
        }
    }

    private const val TAG = "DC:EventTap"
}
