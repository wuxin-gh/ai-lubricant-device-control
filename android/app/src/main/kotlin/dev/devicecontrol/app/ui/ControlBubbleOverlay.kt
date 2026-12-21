package dev.devicecontrol.app.ui

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 统一的悬浮气泡（取代 0.3.23 并存的「保持唤醒灰色把手」+「急停红绿小圆圈」）。
 *
 * 交互（用户定的口径：**点开是操作面板，不是点一下变个样子**）：
 * - **点击气泡** → 弹出一列操作按钮（面板），每个按钮做一件事就收起；
 * - 点气泡本身同时记一次「用户活动」（降亮中碰一下就恢复亮度）——原把手的职责；
 * - 再次点击气泡（或点面板外部）→ 收起面板。
 *
 * 面板按钮：
 *  1. **保持唤醒：开/关**（切换 KeepAwakeManager，立即释放亮度覆盖）
 *  2. **恢复亮度**（只把亮度拉回亮档，不停用保持唤醒；降亮卡死时的专用出口）
 *  3. **停止远程控制 / 恢复远程控制**（急停闸门；无脚本运行时隐藏）
 *  4. **打开控制 App**（MainActivity）
 *
 * 一个面板 + 一个气泡 = 两个窗口，均 TYPE_ACCESSIBILITY_OVERLAY（无需悬浮窗授权）。
 * 气泡颜色反映状态：红=急停中、橙=降亮中、蓝=正常。面板不可聚焦（不抢输入法），
 * 但可触摸（按钮要能点）。
 */
class ControlBubbleOverlay private constructor(
    private val context: Context,
) {
    private val handler = Handler(Looper.getMainLooper())

    private var host: AccessibilityService? = null
    private var bubble: TextView? = null
    private var panel: LinearLayout? = null

    // ── 状态真相源（由 app 侧装配注入）────────────────────────────────────────

    /** 保持唤醒当前是否开启。 */
    @Volatile private var keepAwakeEnabled = false

    /** 当前是否空闲降亮。 */
    @Volatile private var dimmed = false

    /** 急停闸门是否激活；以及是否有脚本在跑（决定「停止控制」按钮是否出现）。 */
    @Volatile private var stopLatched = false
    @Volatile private var scriptsRunning = false

    /** 是否挂在屏幕上（开关/脚本态变化时更新颜色）。 */
    @Volatile private var shown = false

    /** 接线：切换保持唤醒。 */
    var onToggleKeepAwake: ((Boolean) -> Unit)? = null

    /** 接线：只恢复亮度（不停用保持唤醒）。 */
    var onRestoreBrightness: (() -> Unit)? = null

    /** 接线：停止/恢复远程脚本（急停闸门）。 */
    var onToggleRemoteControl: (() -> Unit)? = null

    /** 气泡被点击 = 用户活动（降亮中恢复亮度）。 */
    var onUserActivity: (() -> Unit)? = null

    // ── 显隐 ─────────────────────────────────────────────────────────────────

    /**
     * 显示气泡。保持唤醒开关开启、或急停闸门激活、或有脚本在跑时都应在屏上
     * （急停按钮必须在急停期间留屏，否则用户无法在手机上恢复）。
     */
    fun show() = handler.post {
        if (bubble != null) {
            render()
        } else {
            val service = host
            val wm = wm()
            if (service != null && wm != null) {
                val v = TextView(service).apply {
                    textSize = 18f
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    setOnClickListener { onBubbleClick() }
                }
                runCatching { wm.addView(v, bubbleParams()) }
                    .onSuccess { bubble = v; shown = true; render() }
                    .onFailure { Log.w(TAG, "add bubble failed", it) }
            }
        }
    }

    fun hide() = handler.post {
        hidePanelLocked()
        val v = bubble ?: return@post
        bubble = null
        shown = false
        val wm = wm() ?: return@post
        runCatching { wm.removeView(v) }.onFailure { Log.w(TAG, "remove bubble failed", it) }
    }

    /** 宿主（无障碍服务）重建：窗口随旧服务销毁而失效，重挂。 */
    fun onHostChanged(service: AccessibilityService?) {
        handler.post {
            hidePanelLocked()
            bubble = null
            shown = false
            host = service
            if (service != null && shouldShow()) show()
        }
    }

    /** 状态刷新（保持唤醒/降亮/急停/脚本态任一变化后调用）。 */
    fun refresh(
        keepAwakeOn: Boolean,
        isDimmed: Boolean,
        latched: Boolean,
        running: Boolean,
    ) {
        handler.post {
            keepAwakeEnabled = keepAwakeOn
            dimmed = isDimmed
            stopLatched = latched
            scriptsRunning = running
            if (shouldShow()) {
                if (bubble == null) show() else render()
            } else {
                hide()
            }
            // 面板还开着时同步按钮文案/可见性。
            if (panel != null) rebuildPanel()
        }
    }

    /** 只同步保持唤醒态（Application 层无障碍宿主重绑时用；脚本态由服务推）。 */
    fun refreshKeepAwake(keepAwakeOn: Boolean, isDimmed: Boolean) {
        handler.post {
            keepAwakeEnabled = keepAwakeOn
            dimmed = isDimmed
            if (shouldShow()) {
                if (bubble == null) show() else render()
            } else {
                hide()
            }
            if (panel != null) rebuildPanel()
        }
    }

    private fun shouldShow(): Boolean = keepAwakeEnabled || stopLatched || scriptsRunning

    private fun wm(): WindowManager? =
        host?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    // ── 渲染 ─────────────────────────────────────────────────────────────────

    private fun render() {
        val v = bubble ?: return
        v.text = when {
            stopLatched -> "▶"
            scriptsRunning -> "⏹"
            dimmed -> "☾"
            else -> "●"
        }
        v.contentDescription = when {
            stopLatched -> "远程控制已停止，点击打开操作面板"
            scriptsRunning -> "脚本运行中，点击打开操作面板"
            dimmed -> "屏幕已调暗，点击打开操作面板"
            else -> "设备控制运行中，点击打开操作面板"
        }
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(
                when {
                    stopLatched -> 0xD52E7D32.toInt()   // 绿：已停止（点 ▶ 恢复）
                    scriptsRunning -> 0xD5D32F2F.toInt() // 红：运行中（点 ⏹ 停止）
                    dimmed -> 0xD5E07A1F.toInt()         // 橙：降亮中
                    else -> 0xD5216FBF.toInt()           // 蓝：正常
                },
            )
        }
        v.alpha = 0.9f
    }

    // ── 面板 ─────────────────────────────────────────────────────────────────

    private fun onBubbleClick() {
        onUserActivity?.invoke()
        if (panel != null) hidePanelLocked() else showPanel()
    }

    private fun showPanel() {
        val service = host ?: return
        val wm = wm() ?: return
        val column = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 18f * context.resources.displayMetrics.density
                setColor(0xF2202020.toInt())
            }
            val p = (10 * context.resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }
        runCatching { wm.addView(column, panelParams()) }
            .onFailure { Log.w(TAG, "add panel failed", it); return }
        panel = column
        rebuildPanel()
    }

    private fun rebuildPanel() {
        val column = panel ?: return
        column.removeAllViews()
        // 1) 保持唤醒开关
        column.addView(button(
            if (keepAwakeEnabled) "关闭保持唤醒" else "开启保持唤醒",
            highlighted = false,
        ) {
            onToggleKeepAwake?.invoke(!keepAwakeEnabled)
            hidePanelLocked()
        })
        // 2) 恢复亮度（仅降亮中才需要）
        if (dimmed) {
            column.addView(button("恢复亮度", highlighted = true) {
                onRestoreBrightness?.invoke()
                hidePanelLocked()
            })
        }
        // 3) 停止/恢复远程控制（有脚本在跑或已急停时出现）
        if (scriptsRunning || stopLatched) {
            column.addView(button(
                if (stopLatched) "恢复远程控制" else "停止远程控制",
                highlighted = stopLatched,
            ) {
                onToggleRemoteControl?.invoke()
                hidePanelLocked()
            })
        }
        // 4) 回到控制 App
        column.addView(button("打开控制 App", highlighted = false) {
            runCatching {
                val pkg = context.packageName
                context.startActivity(
                    context.packageManager.getLaunchIntentForPackage(pkg)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ?: Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_LAUNCHER)
                            .setPackage(pkg)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure { Log.w(TAG, "open app failed", it) }
            hidePanelLocked()
        })
    }

    private fun button(text: String, highlighted: Boolean, onClick: () -> Unit): TextView =
        TextView(context).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { onClick() }
            if (highlighted) {
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(0x33FFFFFF)
                }
            }
        }

    private fun hidePanelLocked() {
        val p = panel ?: return
        panel = null
        val w = wm() ?: return
        runCatching { w.removeView(p) }.onFailure { Log.w(TAG, "remove panel failed", it) }
    }

    // ── 布局参数 ──────────────────────────────────────────────────────────────

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private fun bubbleParams() =
        WindowManager.LayoutParams(
            dp(BUBBLE_SIZE_DP),
            dp(BUBBLE_SIZE_DP),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = dp(BUBBLE_MARGIN_DP)
        }

    private fun panelParams() =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // 贴在气泡左侧：气泡在右边缘中垂线，面板往左展开。
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = dp(BUBBLE_SIZE_DP + BUBBLE_MARGIN_DP * 2 + 8)
        }

    object Holder {
        @Volatile
        private var instance: ControlBubbleOverlay? = null

        fun get(context: Context): ControlBubbleOverlay =
            instance ?: synchronized(this) {
                instance ?: ControlBubbleOverlay(context.applicationContext).also { instance = it }
            }
    }

    private companion object {
        const val TAG = "DC:ControlBubble"
        const val BUBBLE_SIZE_DP = 48
        const val BUBBLE_MARGIN_DP = 6
    }
}

/** 短别名，与 KeepAwakeOverlayHolder 同形态。 */
object ControlBubbleOverlayHolder {
    fun get(context: Context): ControlBubbleOverlay = ControlBubbleOverlay.Holder.get(context)
}
