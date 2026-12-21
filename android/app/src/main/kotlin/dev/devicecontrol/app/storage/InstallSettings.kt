package dev.devicecontrol.app.storage

import android.content.Context

/**
 * 安装相关的本机设置（SharedPreferences）。
 *
 * 目前只有一个全局开关：是否允许设备端自动点击系统安装器确认框。调用方 install_app
 * 的 `confirm` 参数与这里的全局开关**相与**——全局关掉时，任何 job 都不会自动点，
 * 只吊起安装器等人工。默认开。
 */
object InstallSettings {
    private const val PREFS = "install_settings"
    private const val KEY_AUTO_CONFIRM = "auto_confirm_install"

    fun setAutoConfirm(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_CONFIRM, enabled).apply()
    }

    fun isAutoConfirmEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CONFIRM, true)
}