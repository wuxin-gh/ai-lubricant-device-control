package dev.devicecontrol.core.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.InputMethod
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import kotlin.coroutines.resume

/**
 * The accessibility service that backs every screen read and every action.
 *
 * Vendored from ARC-MCP's `McpAccessibilityService` (MIT, see NOTICE). One structural
 * change: upstream resolved its [AccessibilityNodeCache] through a Hilt `@EntryPoint`,
 * which would drag a DI runtime into this library. `core/` brings no DI graph
 * (PLAN.md §2), so the cache arrives through [nodeCacheProvider] — a plain static hook
 * the app sets before enabling the service. Unset, cache invalidation degrades to a
 * no-op exactly as upstream did when Hilt was unavailable.
 *
 * The app must still declare this service in its own manifest with
 * `BIND_ACCESSIBILITY_SERVICE` and an `accessibility_service_config.xml`; the config
 * stays in the app because it names the app's own settings Activity.
 */
@Suppress("TooManyFunctions")
class DeviceControlAccessibilityService : AccessibilityService() {
    private var serviceScope: CoroutineScope? = null

    private var nodeCache: AccessibilityNodeCache? = null

    private var cacheInvalidationDebouncer: CacheInvalidationDebouncer? = null

    private var commandIndicatorView: View? = null

    @Volatile
    private var currentPackageName: String? = null

    @Volatile
    private var currentActivityName: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()

        instance = this
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        serviceScope = scope
        nodeCache = resolveNodeCache()
        cacheInvalidationDebouncer =
            CacheInvalidationDebouncer(
                scope = scope,
                debounceMillis = CACHE_INVALIDATION_DEBOUNCE_MS,
                onSettled = { invalidateCache(nodeCache) },
            )

        configureServiceInfo()

        // 保持唤醒 overlay：连接即按 app 当前开关状态应用（无障碍服务重连/进程
        // 重启后窗口会随服务重建而消失，这里补挂）。enabled 由 app 的 hook 决定，
        // core 只管"连上了，app 你看着挂"。
        keepAwakeOverlayHost?.invoke(this, true, false)

        Log.i(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        // 保持唤醒的触摸信号（尽力而为通道）：TOUCH_INTERACTION_START 在开启触摸
        // 浏览的 ROM 上派发；普通 ROM 上收不到——触摸恢复主要靠「回到控制 App」
        // 兜底 + 远程命令/脚本活动（系统级路径，永远有效）。
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            keepAwakeActivityListener?.invoke()
        }

        // 脚本运行时的事件出口：把结构性窗口事件压成值快照扇出给订阅者（主线程，
        // 回调只允许入队）。零订阅时 publish 立即返回，对现有路径零开销。
        AccessibilityEventTap.publish(event)

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                event.packageName?.toString()?.let { packageName ->
                    currentPackageName = packageName
                }
                event.className?.toString()?.let { className ->
                    currentActivityName = className
                }
                Log.d(
                    TAG,
                    "Window state changed: package=$currentPackageName, " +
                        "activity=$currentActivityName",
                )
            }

            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                // Soft-keyboard show/hide and other window add/remove/bounds changes arrive here.
                Log.d(TAG, "Windows changed (e.g. soft-keyboard show/hide)")
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                Log.d(TAG, "Window content changed: package=${event.packageName}")
            }

            else -> {
                // Ignored event types
            }
        }

        // A structural window change (keyboard show/hide, rotation, activity/dialog transition)
        // shifts element bounds. Because cached node ids are derived from bounds, and which
        // elements are present/actionable also changes, the cached id->node entries become stale.
        // Schedule a debounced invalidation so the cache is dropped once — and only once — AFTER
        // the transition settles, so the next node lookup resolves against the live tree.
        scheduleCacheInvalidationIfNeeded(event.eventType, cacheInvalidationDebouncer)
    }

    // onMotionEvent 已移除（0.3.18 回归）：motionEventSources=SOURCE_TOUCHSCREEN
    // 会让系统把触摸事件**拦截投递**给服务而非观察（下层 App 收不到），真机实测
    // 直接导致整机触摸失灵。触摸恢复信号退回 TYPE_TOUCH_INTERACTION_START
    // （部分 ROM 有效）+ 回到控制 App 兜底 + 2s 快巡检观察窗口焦点变化，绝不
    // 碰触摸传递链。

    override fun onInterrupt() {
        Log.w(TAG, "Accessibility service interrupted")
    }

    override fun onDestroy() {
        Log.i(TAG, "Accessibility service destroying")

        // Stop any pending debounced invalidation before tearing down the scope it runs on.
        cacheInvalidationDebouncer?.cancel()
        cacheInvalidationDebouncer = null

        // Flush the node cache — all AccessibilityNodeInfo references become invalid.
        nodeCache?.clear()
        nodeCache = null

        serviceScope?.cancel()
        serviceScope = null
        currentPackageName = null
        currentActivityName = null
        inputMethodInstance = null
        removeCommandIndicator()
        // overlay 窗口必须先移除再置空 hook：窗口挂在 service context 上，service
        // 销毁时留着会导致 WindowManager 泄漏（addView 后未 removeView）。
        keepAwakeOverlayHost?.invoke(this, false, false)
        instance = null

        super.onDestroy()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "Low memory condition reported")
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val levelName =
            when (level) {
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
                ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
                ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
                ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
                ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
                ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
                else -> "UNKNOWN($level)"
            }
        Log.w(TAG, "Trim memory: level=$levelName")
    }

    /**
     * Returns the root [AccessibilityNodeInfo] of the currently active window,
     * or null if no window is available.
     */
    fun getRootNode(): AccessibilityNodeInfo? = rootInActiveWindow

    /**
     * Returns all on-screen windows via [AccessibilityService.getWindows].
     * Requires [AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS].
     *
     * @return List of [AccessibilityWindowInfo], or empty list if unavailable.
     */
    fun getAccessibilityWindows(): List<AccessibilityWindowInfo> =
        try {
            windows ?: emptyList()
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            Log.w(TAG, "getWindows() failed: ${e.message}")
            emptyList()
        }

    /**
     * Returns the package name of the currently focused application,
     * or null if unknown.
     */
    fun getCurrentPackageName(): String? = currentPackageName

    /**
     * Live foreground package: cached value first, then the active window's root
     * node, then the focused/application window from [getWindows].
     *
     * Why the fallback matters: [currentPackageName] is only refreshed by
     * TYPE_WINDOW_STATE_CHANGED. If the target app is *already* in front when a
     * script starts (or the service was just rebound), no event fires and the
     * cache stays null — scripts then think the app never came to the foreground
     * and retry forever. The live fallbacks answer from the current window tree
     * instead of waiting for an event.
     */
    fun getLiveForegroundPackage(): String? {
        currentPackageName?.let { return it }
        runCatching { rootInActiveWindow?.packageName?.toString() }
            .getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        return try {
            val focused = windows?.firstOrNull {
                it.isFocused || it.type == AccessibilityWindowInfo.TYPE_APPLICATION
            }
            focused?.root?.packageName?.toString()?.takeIf { it.isNotBlank() }
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            Log.w(TAG, "live foreground probe failed: ${e.message}")
            null
        }
    }

    /**
     * Returns the class name (activity name) of the currently focused window,
     * or null if unknown.
     */
    fun getCurrentActivityName(): String? = currentActivityName

    /**
     * Returns true if the service is connected and ready to process requests.
     * Does NOT check for an active window — multi-window support handles
     * window availability at tree-parsing time.
     */
    fun isReady(): Boolean = instance != null

    /**
     * Returns the [CoroutineScope] for this service, or null if not connected.
     */
    fun getServiceScope(): CoroutineScope? = serviceScope

    /**
     * Returns the current screen dimensions, density, and orientation.
     *
     * @return [ScreenInfo] with width, height, densityDpi, and orientation.
     */
    fun getScreenInfo(): ScreenInfo {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = windowManager.currentWindowMetrics
        val bounds = metrics.bounds
        val width = bounds.width()
        val height = bounds.height()

        val displayMetrics = resources.displayMetrics
        val densityDpi = displayMetrics.densityDpi

        val orientation =
            when (resources.configuration.orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> ScreenInfo.ORIENTATION_LANDSCAPE
                else -> ScreenInfo.ORIENTATION_PORTRAIT
            }

        return ScreenInfo(
            width = width,
            height = height,
            densityDpi = densityDpi,
            orientation = orientation,
        )
    }

    override fun onCreateInputMethod(): InputMethod {
        val method = CoreInputMethod(this)
        inputMethodInstance = method
        return method
    }

    private fun showCommandIndicatorInternal(command: String) {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val textView = (commandIndicatorView as? TextView) ?: createCommandIndicatorView()
        textView.text = "Remote control · ${formatCommandName(command)}"
        if (commandIndicatorView == null) {
            runCatching {
                windowManager.addView(textView, createCommandIndicatorLayoutParams())
                commandIndicatorView = textView
            }.onFailure { Log.w(TAG, "Could not show command indicator", it) }
        }
    }

    private fun removeCommandIndicator() {
        val view = commandIndicatorView ?: return
        commandIndicatorView = null
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        runCatching { windowManager.removeView(view) }
            .onFailure { Log.w(TAG, "Could not remove command indicator", it) }
    }

    private fun createCommandIndicatorView(): TextView {
        val horizontalPadding = INDICATOR_HORIZONTAL_PADDING_DP.dpToPx()
        val verticalPadding = INDICATOR_VERTICAL_PADDING_DP.dpToPx()
        return TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = INDICATOR_TEXT_SIZE_SP
            setPadding(horizontalPadding, verticalPadding, horizontalPadding, verticalPadding)
            background =
                GradientDrawable().apply {
                    setColor(INDICATOR_BACKGROUND_COLOR)
                    cornerRadius = INDICATOR_CORNER_RADIUS_DP.dpToPx().toFloat()
                }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    private fun createCommandIndicatorLayoutParams(): WindowManager.LayoutParams =
        WindowManager
            .LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = INDICATOR_TOP_MARGIN_DP.dpToPx()
            }

    private fun Int.dpToPx(): Int = (this * resources.displayMetrics.density).toInt()

    private fun configureServiceInfo() {
        serviceInfo =
            serviceInfo?.apply {
                eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_TOUCH_INTERACTION_START
                feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                notificationTimeout = NOTIFICATION_TIMEOUT_MS
                // motionEventSources 已移除：注册 SOURCE_TOUCHSCREEN 会让系统拦截
                // 触摸投递给服务（消费而非观察），真机导致整机触摸失灵。绝不注册。
            }
        if (serviceInfo == null) {
            Log.w(TAG, "serviceInfo is null, cannot configure accessibility service settings")
        }
    }

    /**
     * Resolves the [AccessibilityNodeCache] through the app-supplied [nodeCacheProvider].
     * Returns null (and logs) when no provider was installed or it throws, in which case cache
     * invalidation becomes a no-op rather than taking down the service — the same degradation
     * upstream accepted when its Hilt entry point was unavailable.
     */
    private fun resolveNodeCache(): AccessibilityNodeCache? =
        try {
            nodeCacheProvider?.invoke()
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            Log.w(TAG, "Could not resolve node cache", e)
            null
        }

    /**
     * Takes a screenshot using AccessibilityService.takeScreenshot() API.
     * Does NOT require user consent.
     *
     * @param timeoutMs Maximum time to wait for screenshot capture.
     * @return Bitmap of the screenshot, or null if capture failed or timed out.
     */
    suspend fun takeScreenshotBitmap(timeoutMs: Long = SCREENSHOT_TIMEOUT_MS): Bitmap? =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                val executor = Executor { it.run() }
                val callback =
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val bitmap =
                                Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace,
                                )
                            screenshot.hardwareBuffer.close()
                            if (continuation.isActive) {
                                continuation.resume(bitmap)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.e(TAG, "Screenshot failed with error code: $errorCode")
                            if (continuation.isActive) {
                                continuation.resume(null)
                            }
                        }
                    }

                takeScreenshot(Display.DEFAULT_DISPLAY, executor, callback)
            }
        }

    /**
     * Returns true if screenshot capability is available. Always true on minSdk 33+.
     */
    @Suppress("FunctionOnlyReturningConstant")
    fun canTakeScreenshot(): Boolean = true

    /**
     * Drops the framework's accessibility node cache when the platform exposes the API.
     *
     * [AccessibilityService.clearCache] was added in API 33. The core library also supports
     * API 31/32, where calling it through bytecode causes a [NoSuchMethodError] before a screen
     * can be read. Those releases do not offer an equivalent public cache-flush API; the reader
     * still refreshes every root before parsing, so skipping this optional optimization is safe.
     */
    fun clearFrameworkNodeCache() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clearCache()
        }
    }

    class CoreInputMethod(
        service: AccessibilityService,
    ) : InputMethod(service)

    companion object {
        private const val TAG = "DC:AccessibilityService"
        private const val NOTIFICATION_TIMEOUT_MS = 100L
        private const val SCREENSHOT_TIMEOUT_MS = 5000L
        private const val INDICATOR_HORIZONTAL_PADDING_DP = 16
        private const val INDICATOR_VERTICAL_PADDING_DP = 8
        private const val INDICATOR_CORNER_RADIUS_DP = 18
        private const val INDICATOR_TOP_MARGIN_DP = 12
        private const val INDICATOR_TEXT_SIZE_SP = 13f
        private const val INDICATOR_BACKGROUND_COLOR = 0xE6212121.toInt()

        /**
         * Length of the QUIET GAP (no further window-structure events) that must elapse before the
         * node cache is invalidated. The debounce timer resets on every event during a transition,
         * so this value is the silence required *after the last event*, not the total transition
         * duration. 250ms is an empirically chosen heuristic — long enough that a settling
         * keyboard/rotation has stopped emitting events, short enough to keep the post-transition
         * cache fresh quickly. Single tunable constant; validate/adjust against real-device traces.
         */
        private const val CACHE_INVALIDATION_DEBOUNCE_MS = 250L

        /**
         * Supplies the [AccessibilityNodeCache] this service should invalidate on settled window
         * transitions. Replaces upstream's Hilt entry point so `core/` needs no DI runtime; the app
         * sets it (typically to a process-wide [AccessibilityNodeCacheImpl] shared with
         * [ActionExecutorImpl]) BEFORE the user enables the service. The cache is read once, in
         * [onServiceConnected]; setting it later has no effect until the service reconnects.
         */
        @Volatile
        var nodeCacheProvider: (() -> AccessibilityNodeCache?)? = null

        /**
         * 保持唤醒 overlay 的接线钩子（app 层装配，静态同 [nodeCacheProvider]）：
         * 服务连接时以 (service, true, false) 调用——app 决定是否挂 FLAG_KEEP_SCREEN_ON
         * 窗口；销毁时以 (service, false, false) 调用移除。core 层不知道 app 的开关
         * 状态，只提供窗口宿主生命周期。
         */
        @Volatile
        var keepAwakeOverlayHost: ((service: AccessibilityService, connected: Boolean, dimmed: Boolean) -> Unit)? = null

        /**
         * 「屏幕有活动」信号（无障碍服务收到任何事件时触发，主线程高频路径，
         * 实现必须零分配——只做计数）。app 层接 KeepAwakeManager.onAnyAccessibility
         * Event：降亮期间屏幕上有任何动态（用户在别的 App 操作、动画、脚本注入）
         * 都会在 ~2s 内恢复亮档。null = 未装配，零开销跳过。
         */
        @Volatile
        var keepAwakeActivityListener: (() -> Unit)? = null

        /**
         * Singleton instance of the accessibility service.
         * Set when the service connects, cleared when it is destroyed.
         * Access from other components to interact with the accessibility tree.
         */
        @Volatile
        var instance: DeviceControlAccessibilityService? = null
            private set

        @Volatile
        var inputMethodInstance: CoreInputMethod? = null
            private set

        fun showCommandIndicator(command: String) {
            if (instance == null) return
            Handler(Looper.getMainLooper()).post {
                instance?.showCommandIndicatorInternal(command)
            }
        }

        fun hideCommandIndicator() {
            val service = instance ?: return
            Handler(Looper.getMainLooper()).post {
                if (instance === service) {
                    service.removeCommandIndicator()
                }
            }
        }
    }
}

internal fun formatCommandName(command: String): String = command.replace('_', ' ').replaceFirstChar { it.uppercase() }

/**
 * Returns true if [eventType] is a structural window change after which cached node bounds may be
 * stale and the node cache should be invalidated: [AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED]
 * (rotation, activity/dialog transition) and [AccessibilityEvent.TYPE_WINDOWS_CHANGED]
 * (soft-keyboard show/hide, window add/remove).
 *
 * Deliberately EXCLUDES [AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED], which fires far too
 * frequently (e.g. live text, progress bars) to drive cache invalidation without thrashing.
 *
 * Top-level and `internal` so the decision can be unit-tested without instantiating the service.
 */
internal fun triggersCacheInvalidation(eventType: Int): Boolean =
    eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
        eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED

/**
 * Schedules a debounced cache invalidation iff [eventType] is a structural window change (see
 * [triggersCacheInvalidation]). No-op when [debouncer] is null (service not fully connected).
 *
 * Top-level and `internal` so the event-to-schedule wiring can be unit-tested without
 * instantiating the service.
 */
internal fun scheduleCacheInvalidationIfNeeded(
    eventType: Int,
    debouncer: CacheInvalidationDebouncer?,
) {
    if (triggersCacheInvalidation(eventType)) {
        debouncer?.schedule()
    }
}

/**
 * Clears [cache] if present. The whole-cache drop is the invalidation applied after a settled
 * window transition; a null [cache] (no provider installed) is a safe no-op.
 *
 * Top-level and `internal` so the invalidation behavior can be unit-tested without instantiating
 * the service.
 */
internal fun invalidateCache(cache: AccessibilityNodeCache?) {
    cache?.clear()
}
