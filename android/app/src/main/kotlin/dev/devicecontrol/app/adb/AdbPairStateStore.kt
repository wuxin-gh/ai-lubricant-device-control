package dev.devicecontrol.app.adb

import android.content.Context

/**
 * adb 配对态的本地持久化：`adb pair` 成功 = adbkey 已落 keysDir，手机记住了我们
 * 的公钥，重启也有效。这里只存一个布尔（真实凭据在文件系统，不落明文）。
 */
object AdbPairStateStore {
    private const val PREFS = "adb_pair_state"
    private const val KEY_PAIRED = "paired"

    fun setPaired(context: Context, paired: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PAIRED, paired).apply()
    }

    fun isPaired(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_PAIRED, false)
}
