package dev.devicecontrol.app.storage

import android.content.Context
import android.os.PowerManager

/**
 * Keep-awake switch: user-facing "screen never sleeps" toggle, persisted locally
 * and applied by holding one of two wake locks:
 *
 * - **active** → `SCREEN_BRIGHT_WAKE_LOCK`（正常亮度，操作即时可用）
 * - **idle**   → `SCREEN_DIM_WAKE_LOCK`（屏幕保持常亮但压暗——不灭屏，省电又护屏）
 *
 * 切换由 [tick] 驱动（前台服务的定时器）：无任何操作超过 [IDLE_DIM_MS] 就降级到
 * dim；[noteActivity]（每条远程命令 + 脚本运行）立即切回 bright。灭屏会杀死无障碍
 * 注入，所以「空闲降亮」只降亮度、绝不灭屏——这是与系统自动息屏的本质区别。
 *
 * Deliberately app-local (no protocol/server involvement): the screen-off state
 * kills a11y injection, so an automation device farm just wants this always on,
 * and iOS has its own system-level setting — there is nothing to negotiate with
 * the server. Storage is SharedPreferences (one boolean).
 *
 * WAKE_LOCK is a normal manifest permission — no runtime grant. Both lock types
 * are deprecated in API 33 but still fully functional; they are the only way to
 * control screen brightness app-wide without WRITE_SETTINGS (which would need a
 * one-time user grant and would mutate a global system setting).
 */
class KeepAwakeManager(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    /**
     * 「可见窗口」载体（可选注入）：Android 13+ 上没有可见窗口时睡眠锁被系统
     * 忽略——本 App 不在前台时防息屏靠 overlay 的 FLAG_KEEP_SCREEN_ON。服务装配
     * 时接无障碍 overlay；未接（无障碍未开/测试）则只剩睡眠锁兜底。
     * 另：降亮状态下自动亮度被窗口 screenBrightness 覆盖接管（窗口级覆盖与
     * 系统自动亮度互斥），恢复亮档时窗口移除即交还系统自动亮度。
     */
    @Volatile
    var overlaySink: ((enabled: Boolean, dimmed: Boolean) -> Unit)? = null

    /**
     * 状态变化监听（开关/亮暗档任一变化后回调，主线程不保证——调用方自行调度）。
     * 悬浮气泡靠它同步显隐与颜色；服务装配，null = 未装配。
     */
    @Volatile
    var onStateChanged: ((enabled: Boolean, dimmed: Boolean) -> Unit)? = null

    private fun notifyStateChanged() {
        onStateChanged?.invoke(isEnabled(), dimmed)
    }

    /** bright 锁（正常亮度档）。 */
    private var brightLock: PowerManager.WakeLock? = null

    /** dim 锁（空闲降亮档）。 */
    private var dimLock: PowerManager.WakeLock? = null

    /** 最近一次 vivo 脉冲时间（ON_AFTER_RELEASE 短锁，限频 30s）。 */
    @Volatile
    private var lastVivoPulseAt = 0L

    /** 当前是否处于空闲降亮档。 */
    @Volatile
    private var dimmed = false

    /** 最近一次操作时间（进程启动视为一次操作；单调时钟，不受用户改时间影响）。 */
    @Volatile
    private var lastActivityMs = android.os.SystemClock.elapsedRealtime()

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, false)

    /** 当前是否空闲降亮中（MainActivity 状态行展示用）。 */
    fun isDimmed(): Boolean = dimmed

    /**
     * 当前档位的屏幕锁是否持有（MainActivity 状态行展示用）。
     * 现场排障：若显示「未持有」而开关开着，说明 ROM 把锁清掉了——续期循环
     * 会在下个 tick 自愈，持续未持有则是系统层拒绝（如未进电池白名单/被冻结）。
     */
    fun isScreenLockHeld(): Boolean =
        if (dimmed) dimLock?.isHeld == true else brightLock?.isHeld == true

    /**
     * 把当前状态显式推给 overlay（不管有没有"转换"）：服务启动/进程重启后
     * overlay 单例可能是新对象，必须补一次全量同步。
     */
    fun syncOverlay() {
        overlaySink?.invoke(isEnabled(), dimmed)
    }

    /** Flip the switch and apply it immediately (acquire on enable, release on disable). */
    @Synchronized
    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) {
            // 重新开启视为一次操作：从正常亮度档起步。
            noteActivityLocked()
        } else {
            releaseAllLocked()
        }
        // noteActivityLocked/releaseAllLocked 只在"转换"时通知 overlay；开→开、
        // 关→关也要让 overlay 知道（overlay 单例可能刚被重建）。
        overlaySink?.invoke(isEnabled(), dimmed)
        notifyStateChanged()
    }

    /** Re-acquire from persisted state — call at process/service start. */
    @Synchronized
    fun acquireIfEnabled() {
        if (isEnabled()) {
            noteActivityLocked()
        }
        // 无论开关与否都全量同步 overlay：进程刚起时 overlay 单例还没有状态。
        overlaySink?.invoke(isEnabled(), dimmed)
    }

    /**
     * 一次「操作」：任何远程命令执行、脚本运行。立即恢复正常亮度并刷新空闲计时。
     * 非高频路径（命令级），Synchronized 开销可忽略。
     */
    @Synchronized
    fun noteActivity() {
        if (!isEnabled()) return
        noteActivityLocked()
    }

    // ── 系统亮度观察（2026-11-19 用户反馈：降亮卡死后手动调高亮度也没用）──────
    //
    // 用户拧亮度滑条 = 最明确的「我要亮」信号。降亮期间监听系统亮度设置变化，
    // 变了就立即退出降亮（noteActivity）。旧实现里用户调亮度毫无效果的原因：
    // 降亮是窗口级 screenBrightness 覆盖，优先于系统亮度——覆盖不撤，滑条怎么
    // 拧都白搭。现在拧滑条会直接撤覆盖。

    private var brightnessObserver: android.database.ContentObserver? = null

    /**
     * 注册系统亮度观察（幂等）。须在服务存活期注册、[unregisterObservers] 释放。
     * selfChange=false 也处理（应用自己不改系统亮度，false=true 都收）。
     */
    fun registerBrightnessObserver() {
        if (brightnessObserver != null) return
        val resolver = appContext.contentResolver
        val observer = object : android.database.ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                // 快速滑动亮度条会连发多次 onChange；noteActivity 幂等，无需防抖。
                if (dimmed) noteActivity()
            }
        }
        runCatching {
            resolver.registerContentObserver(
                android.provider.Settings.System.getUriFor(
                    android.provider.Settings.System.SCREEN_BRIGHTNESS,
                ),
                false,
                observer,
            )
            brightnessObserver = observer
        }.onFailure { android.util.Log.w("DC:KeepAwake", "register brightness observer failed", it) }
    }

    fun unregisterObservers() {
        val observer = brightnessObserver ?: return
        brightnessObserver = null
        runCatching { appContext.contentResolver.unregisterContentObserver(observer) }
    }

    /**
     * 快巡检（前台服务 ~2s 一次，降亮期间运行）。
     *
     * 活动判据是 [onUserTouch] 喂的触摸计数——无障碍服务经 `motionEventSources
     * = SOURCE_TOUCHSCREEN` 观察到**所有 App 的真实触摸**（API 26+，不依赖触摸
     * 浏览模式；TYPE_TOUCH_INTERACTION_START 在多数 ROM 上只在触摸浏览下才发，
     * 0.3.15 的触摸信号因此在别的 App 里失效）。降亮期间用户碰屏 → ~2s 内恢复
     * 亮档；无触摸 → 重申降亮态（幂等自愈）。
     */
    @Synchronized
    fun fastTick(anyScriptRunning: Boolean) {
        if (!isEnabled()) return
        if (anyScriptRunning) {
            lastActivityMs = android.os.SystemClock.elapsedRealtime()
            if (dimmed) noteActivityLocked()
            return
        }
        if (!dimmed) return
        // 降亮期间出现过真实触摸 = 用户在操作，恢复亮档。
        val touch = userTouchCount.get()
        if (touch != userTouchSeen) {
            userTouchSeen = touch
            noteActivityLocked()
            renewLocksLocked()
            return
        }
        // 无新触摸：重申降亮态（幂等，窗口已在暗档时是 no-op）+ 锁续期 + 脉冲。
        overlaySink?.invoke(true, true)
        renewLocksLocked()
    }

    /** 用户触摸计数（把手 view 的 onClick 喂——只收把手自己的触摸，见 overlay 注释）。 */
    private val userTouchCount = java.util.concurrent.atomic.AtomicLong(0)
    private var userTouchSeen = 0L

    /** 用户点了触摸把手时调用（零分配，主线程）。 */
    fun onUserTouch() {
        userTouchCount.incrementAndGet()
        // 点把手本身就是明确意图：立即恢复，不等快巡检。
        noteActivity()
    }

    /**
     * 定时巡检（前台服务 ~20s 一次）：空闲超过阈值且无脚本运行 → 降亮；
     * 有脚本运行 → 保持/恢复正常亮度（脚本持续的点击注入需要看清屏幕）。
     * 每轮都做锁续期 + vivo 脉冲（借鉴 adb-guardian，见 renewLocksLocked）。
     */
    @Synchronized
    fun tick(anyScriptRunning: Boolean) {
        if (!isEnabled()) return
        if (anyScriptRunning) {
            // 脚本跑着就是持续操作：刷空闲计时（否则脚本结束后计时早已超阈值，
            // 下个 tick 秒降亮）并恢复亮档。
            lastActivityMs = android.os.SystemClock.elapsedRealtime()
            if (dimmed) noteActivityLocked()
            renewLocksLocked()
            return
        }
        val idle = android.os.SystemClock.elapsedRealtime() - lastActivityMs
        if (!dimmed && idle >= IDLE_DIM_MS) {
            dimLocked()
        } else {
            // 每轮 tick 无条件重申当前状态（亮/暗都推）：overlay 侧的真机实测是
            // updateViewLayout 对 a11y overlay 不重新评估亮度、事件也可能丢——
            // 只重申降亮态的话，恢复亮档后卡死的暗窗口就没人修了（表现为"降亮后
            // 永远不亮，除非关开关"）。无条件重申让亮/暗两态都自愈。
            overlaySink?.invoke(true, dimmed)
        }
        renewLocksLocked()
    }

    @Synchronized
    fun release() {
        releaseAllLocked()
    }

    /** 统一的「操作起点」：刷计时 + 切回 bright 档。须持锁调用。 */
    private fun noteActivityLocked() {
        lastActivityMs = android.os.SystemClock.elapsedRealtime()
        val wasDimmed = dimmed
        if (dimLock?.isHeld == true) {
            runCatching { dimLock?.release() }
        }
        dimLock = null
        dimmed = false
        acquireBrightLocked()
        // 降→亮是真转换要通知；本来就是亮档不刷 overlay（每命令都通知会白写窗口属性）。
        if (wasDimmed) {
            overlaySink?.invoke(true, false)
        }
    }

    /**
     * 锁续期 + vivo 脉冲（借鉴 adb-guardian 的实测配方）。
     *
     * **为什么不能永久持锁**：国产 ROM（尤其 vivo）会静默回收长期持有的屏幕锁，
     * 一旦清掉就再也不回来——表现为"开关开着但屏幕照样息屏"。adb-guardian 用
     * 「90s 超时 + 30s 巡检续期」对抗：锁被系统清掉后下一轮必然重建。我们照搬：
     * 每次 tick/fastTick 都 renewLocksLocked()，锁带 [LOCK_TIMEOUT_MS] 超时。
     *
     * **vivo 脉冲**：vivo 框架对普通 DIM 锁有专属回收逻辑，adb-guardian 在 vivo
     * 上额外每 30s 打一次 `SCREEN_DIM | ON_AFTER_RELEASE` 短脉冲（acquire 后立即
     * release），实测两台 V2055A（Android 13/14）连续无输入 ~750s 保持 ON/DIM。
     * 只对 vivo/iQOO（Build.MANUFACTURER=vivo）生效，其他厂商不打。
     */
    @Synchronized
    private fun renewLocksLocked() {
        if (!isEnabled()) return
        // 当前档位锁续期：未持有则重建（被 ROM 静默回收后的自愈路径）。
        if (dimmed) {
            var lock = dimLock
            if (lock?.isHeld != true) {
                lock = powerManager.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "devicecontrol:keep_awake_dim")
                lock.setReferenceCounted(false)
                dimLock = lock
            }
            runCatching { lock.acquire(LOCK_TIMEOUT_MS) }
        } else {
            var lock = brightLock
            if (lock?.isHeld != true) {
                lock = powerManager.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "devicecontrol:keep_awake")
                lock.setReferenceCounted(false)
                brightLock = lock
            }
            runCatching { lock.acquire(LOCK_TIMEOUT_MS) }
        }
        // vivo 脉冲：限频 30s，只在屏幕交互态打（灭屏时打了也没意义）。
        if ("vivo".equals(android.os.Build.MANUFACTURER, ignoreCase = true)) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastVivoPulseAt >= PULSE_INTERVAL_MS && powerManager.isInteractive) {
                lastVivoPulseAt = now
                runCatching {
                    val pulse = powerManager.newWakeLock(
                        PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                        "devicecontrol:vivo_pulse",
                    )
                    pulse.setReferenceCounted(false)
                    try {
                        pulse.acquire()
                    } finally {
                        if (pulse.isHeld) pulse.release()
                    }
                }
            }
        }
    }

    /** 降级到 dim 档：释放 bright，持有 dim。屏幕不灭、只压暗。 */
    private fun dimLocked() {
        if (brightLock?.isHeld == true) {
            runCatching { brightLock?.release() }
        }
        brightLock = null
        var lock = dimLock
        if (lock?.isHeld != true) {
            lock = powerManager.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "devicecontrol:keep_awake_dim")
            lock.setReferenceCounted(false)
            dimLock = lock
        }
        runCatching { lock.acquire(LOCK_TIMEOUT_MS) }
        dimmed = true
        overlaySink?.invoke(true, true)
    }

    private fun acquireBrightLocked() {
        if (brightLock?.isHeld == true) return
        val lock = powerManager.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
            "devicecontrol:keep_awake",
        )
        // Ref-counting off — one logical owner (the switch state), not stacked holders.
        lock.setReferenceCounted(false)
        // 带超时：配合 renewLocksLocked 的周期续期对抗 ROM 静默回收（见其注释）。
        lock.acquire(LOCK_TIMEOUT_MS)
        brightLock = lock
    }

    private fun releaseAllLocked() {
        runCatching { brightLock?.takeIf { it.isHeld }?.release() }
        runCatching { dimLock?.takeIf { it.isHeld }?.release() }
        brightLock = null
        dimLock = null
        dimmed = false
        overlaySink?.invoke(false, false)
    }

    companion object {
        private const val PREFS_NAME = "keep_awake"
        private const val KEY_ENABLED = "enabled"

        /** 空闲降亮阈值：无任何操作持续这么久后压暗。3 分钟——比常见误触间隔长，
         *  又远短于整夜无操作的时间（真正省电的主体）。 */
        private const val IDLE_DIM_MS = 3 * 60 * 1000L

        /** 屏幕锁超时：90s（adb-guardian 同款）。配合每轮 tick/fastTick 续期，
         *  ROM 静默回收后下一轮必然重建——永久持锁会被 vivo 等清掉且不再回来。 */
        private const val LOCK_TIMEOUT_MS = 90_000L

        /** vivo ON_AFTER_RELEASE 脉冲限频：30s（adb-guardian 同款）。 */
        private const val PULSE_INTERVAL_MS = 30_000L

        /**
         * 进程级单例：MainActivity 与前台服务必须共享同一实例——wakelock 是进程
         * 资源，两个实例会各持一把锁（双锁叠加看不出来但白耗电），且 dimmed 状态
         * 会各说各话。
         */
        @Volatile
        private var sharedInstance: KeepAwakeManager? = null

        fun get(context: Context): KeepAwakeManager =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: KeepAwakeManager(context.applicationContext).also { sharedInstance = it }
            }
    }
}
