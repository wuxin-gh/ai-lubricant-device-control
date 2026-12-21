package dev.devicecontrol.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import dev.devicecontrol.app.storage.CredentialStore
import dev.devicecontrol.core.accessibility.DeviceControlAccessibilityService

/**
 * The app entry point. Two responsibilities, both must happen before anything tries
 * to use the connection or the accessibility service:
 *
 *  1. Create the one [CoreGraph] and wire the accessibility service's static
 *     [DeviceControlAccessibilityService.nodeCacheProvider] hook to it. That hook is
 *     read exactly once, in the service's `onServiceConnected()` (core source
 *     `DeviceControlAccessibilityService.kt:327-335`), so it must be set here in
 *     `onCreate()` — before the system can bind the service. The same
 *     [AccessibilityNodeCacheImpl] instance is shared between [CoreGraph.actionExecutor]
 *     and the service; two instances would mean the cache never invalidates and
 *     node_id lookups would silently target stale trees (tap the wrong element).
 *
 *  2. Create the notification channel the foreground service posts to.
 *
 * No default server address is ever written here (PLAN.md §1): the address comes
 * solely from the user's pairing flow, persisted in [CredentialStore].
 */
class ControlApplication : Application() {
    lateinit var coreGraph: CoreGraph
        private set

    override fun onCreate() {
        super.onCreate()
        coreGraph = CoreGraph(this)
        // The accessibility service reads this hook once when it connects. Set it
        // now so the cache is ready before any call can arrive.
        DeviceControlAccessibilityService.nodeCacheProvider = { coreGraph.nodeCache }
        // 保持唤醒窗口宿主：无障碍服务连接时按 app 开关状态挂 FLAG_KEEP_SCREEN_ON
        // 全屏透明 overlay（Android 13+ 后台 App 的睡眠锁会被系统忽略，防息屏靠
        // 这个窗口）；服务销毁时移除。连接瞬间从 KeepAwakeManager 单例拉真实状态
        // （开关/降亮档），服务重绑后窗口自动补挂。
        DeviceControlAccessibilityService.keepAwakeOverlayHost = { service, connected, _ ->
            val holder = dev.devicecontrol.app.ui.KeepAwakeOverlayHolder.get(this)
            holder.onHostChanged(service, connected, false)
            // 统一气泡同宿主生命周期：服务重绑后窗口随之失效，这里补挂/摘除。
            // 脚本态（急停/运行中）由前台服务经 refreshControlBubble 推送——
            // ScriptRuntimeManager 归服务所有，Application 层不碰。
            val bubble = dev.devicecontrol.app.ui.ControlBubbleOverlayHolder.get(this)
            bubble.onHostChanged(if (connected) service else null)
            if (connected) {
                val manager = dev.devicecontrol.app.storage.KeepAwakeManager.get(this)
                holder.apply(manager.isEnabled(), manager.isDimmed())
                bubble.refreshKeepAwake(manager.isEnabled(), manager.isDimmed())
            }
        }
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // IMPORTANCE_LOW: the "being remotely controlled" notice is a persistent
        // privacy indicator, not an attention-grabbing alert. It must stay visible
        // while control is active, but it shouldn't beep on every frame.
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.foreground_service_text)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "device_control_connection"
    }
}
