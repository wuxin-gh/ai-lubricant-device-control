package dev.devicecontrol.app.ui

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager

/**
 * 保持唤醒的「可见窗口」载体（TYPE_ACCESSIBILITY_OVERLAY，无需悬浮窗授权）。
 *
 * 为什么需要它：`SCREEN_BRIGHT_WAKE_LOCK` / `SCREEN_DIM_WAKE_LOCK` 在 **Android 13+
 * 对没有可见窗口的 App 直接失效**（targetSdk 33+ 行为变更）——本 App 处于后台、
 * 别的 App 在前台时，睡眠锁被系统忽略，屏幕照常息屏。而 `FLAG_KEEP_SCREEN_ON`
 * 挂在屏幕上可见的窗口上时永远生效，无障碍 overlay 恰好是「任意前台 App 下都可见」
 * 的特权窗口（不必 SYSTEM_ALERT_WINDOW 授权）。
 *
 * 全屏透明 + NOT_TOUCHABLE：不挡任何触摸、不抢焦点。降亮走窗口级
 * `screenBrightness` 覆盖（夜间模式 App 同款手法）——不改系统亮度设置、不需要
 * WRITE_SETTINGS，只在窗口可见期间压暗物理屏。
 *
 * 窗口挂在无障碍服务的 context 上，服务重绑/进程重启后窗口随之消失，由
 * [onHostChanged] 在新服务连接时补挂；状态真相源始终是 [KeepAwakeOverlayHolder]
 * 持有的 (enabled, dimmed)，宿主变化只是重建窗口。
 *
 * 触摸把手已移除（0.3.24）：原右边缘灰条与急停小圆圈并存（用户反馈两个悬浮物），
 * 「触碰恢复亮度」入口并入 [ControlBubbleOverlay]（点击气泡 = 用户活动 + 弹出
 * 操作面板）。
 */
class KeepAwakeOverlay private constructor(
    private val context: Context,
) {
    private val handler = Handler(Looper.getMainLooper())

    /** 当前窗口宿主（哪个无障碍服务实例加的 view 必须由它 remove）。 */
    private var host: AccessibilityService? = null
    private var view: View? = null

    /** 状态真相源：开关 + 降亮档。宿主重绑时按它重建窗口。 */
    @Volatile
    private var enabled = false

    @Volatile
    private var dimmed = false

    /** 当前窗口实际生效的亮度档（null = 无窗口）。用于幂等快路径判断。 */
    private var appliedDim: Boolean? = null

    /**
     * 无障碍服务生命周期入口：连接 (enabled=true) 时按状态补挂窗口；销毁
     * (enabled=false) 时移除。**必须由服务实例自身（或其主线程）调用**。
     */
    fun onHostChanged(service: AccessibilityService?, show: Boolean, showDimmed: Boolean) {
        handler.post {
            if (!show) {
                // 旧宿主销毁：先移除它加的窗口（跨实例 remove 会崩），再记新状态。
                removeViewLocked()
                if (service == null || service === host) {
                    // 真销毁（非重绑）：开关态不变，等新宿主连上再补挂。
                    if (service == null) host = null
                }
                return@post
            }
            // 新宿主连接：记下宿主并按状态重建/更新窗口。
            removeViewLocked()
            host = service
            if (!enabled) return@post // 开关没开：只记宿主，不挂窗口
            addView(service ?: return@post, dimmed)
        }
    }

    /** KeepAwakeManager 状态变化入口：开/关、亮/暗切换都走这里。 */
    fun apply(targetEnabled: Boolean, targetDimmed: Boolean) {
        handler.post {
            enabled = targetEnabled
            dimmed = targetDimmed
            if (!enabled) {
                releaseBrightnessThenRemove()
                return@post
            }
            val service = host ?: return@post // 无障碍没连：窗口没有宿主，等服务连上补挂
            // 窗口已存在且亮度档一致：无事可做（tick 每 20s 无条件重申，这里是
            // 幂等快路径，避免无谓重建窗口）。
            if (view != null && appliedDim == dimmed) return@post
            // 亮度切换**必须移除重建**，不能用 updateViewLayout：真机实测部分 ROM
            // 对 TYPE_ACCESSIBILITY_OVERLAY 的 updateViewLayout 不重新评估
            // screenBrightness（窗口留着、亮度卡死在旧值），表现为"降亮后永远
            // 不再变亮，除非关开关"。关开关走的是移除路径所以能恢复——把恢复
            // 也改成同一条路。重建窗口一帧完成，视觉上无闪断（KEEP_SCREEN_ON
            // 在新旧窗口间无缝衔接）。
            removeViewLocked()
            addView(service, dimmed)
        }
    }

    /**
     * 关闭/退出降亮时的亮度恢复（2026-11-19 用户反馈：关掉开关屏幕还是暗的，
     * 手动调高系统亮度也没用——窗口级覆盖压着）。
     *
     * **不能只 remove，也不能 updateViewLayout**：真机实测部分 ROM 对
     * TYPE_ACCESSIBILITY_OVERLAY 的 screenBrightness 覆盖只在**加窗口**时评估，
     * 改属性/移除都不重估 → 旧值 0.25 卡在显示管线上（这正是用户反馈的现象）。
     * 所以：先用**亮档重建**窗口（addView = 完整重评估路径，覆盖交还系统
     * BRIGHTNESS_OVERRIDE_NONE），短暂停留让系统完成重估，再彻底移除
     * （保持唤醒已关 = 允许息屏）。期间又打开开关就保留窗口。
     */
    private fun releaseBrightnessThenRemove() {
        val service = host
        if (service == null) {
            removeViewLocked()
            return
        }
        removeViewLocked()
        addView(service, withDim = false)
        handler.postDelayed({
            // 期间用户又打开了开关：窗口已是正确的亮档 + KEEP_SCREEN_ON，保留。
            if (!enabled) removeViewLocked()
        }, BRIGHT_RELEASE_LINGER_MS)
    }

    private fun addView(service: AccessibilityService, withDim: Boolean) {
        if (view != null) return
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = View(service).apply { setBackgroundColor(Color.TRANSPARENT) }
        runCatching { wm.addView(v, buildParams(withDim)) }
            .onFailure { Log.w(TAG, "add keep-awake overlay failed", it) }
            .onSuccess {
                view = v
                appliedDim = withDim
            }
    }

    private fun Int.dpToPx(): Int = (this * context.resources.displayMetrics.density).toInt()

    private fun removeViewLocked() {
        val v = view ?: return
        val service = host
        view = null
        appliedDim = null
        if (service == null) return
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        runCatching { wm.removeView(v) }
            .onFailure { Log.w(TAG, "remove keep-awake overlay failed", it) }
    }

    private fun buildParams(dim: Boolean): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            screenBrightness = brightnessFor(dim)
        }

    /** dim 档的窗口亮度覆盖；正常档交还用户系统亮度（BRIGHTNESS_OVERRIDE_NONE）。 */
    private fun brightnessFor(dim: Boolean): Float =
        if (dim) DIM_BRIGHTNESS else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

    /** App 级单例：窗口状态跨无障碍服务重绑存活。 */
    object Holder {
        @Volatile
        private var instance: KeepAwakeOverlay? = null

        fun get(context: Context): KeepAwakeOverlay =
            instance ?: synchronized(this) {
                instance ?: KeepAwakeOverlay(context.applicationContext).also { instance = it }
            }
    }

    private companion object {
        const val TAG = "DC:KeepAwakeOverlay"

        /**
         * 空闲降亮的窗口亮度：0.25（用户定的档：省电优先、仍可辨内容）。
         * 0.05 初版太暗看不清，0.45 中间档偏亮，最终定 25%。
         */
        const val DIM_BRIGHTNESS = 0.25f

        /** 亮度覆盖释放后的窗口停留时长：一帧多一点的余量，让系统完成重估。 */
        const val BRIGHT_RELEASE_LINGER_MS = 150L
    }
}

/** 供 Application/Service 两侧取同一实例的短别名（避免泛化到错误的 context）。 */
object KeepAwakeOverlayHolder {
    fun get(context: Context): KeepAwakeOverlay = KeepAwakeOverlay.Holder.get(context)
}
