// 非敏感的本地同步偏好：安卓本地生成的 deviceId（§2 配对用，要求跨重配稳定）、
// 上次配对的 PC 地址（便于设置页预填）。这些不是凭证，放普通 SharedPreferences；
// 令牌与地址的“凭证副本”由 PcTokenStore（Keystore 加密）保存。
package com.printmonitor.sync

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

class SyncLocalSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 安卓本地生成的 UUID（§2）；首次访问时生成并持久化，卸载应用才会变化。 */
    val deviceId: String
        get() = synchronized(lock) {
            val existing = prefs.getString(KEY_DEVICE_ID, null)
            if (!existing.isNullOrBlank()) return existing
            val generated = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
            generated
        }

    /** 上次配对/尝试配对的 PC 地址（设置页输入框预填）。 */
    fun lastHost(): String = prefs.getString(KEY_PC_HOST, "").orEmpty()

    fun lastPort(): Int = prefs.getInt(KEY_PC_PORT, SyncProtocol.DEFAULT_PORT)
        .takeIf { it in 1..65535 } ?: SyncProtocol.DEFAULT_PORT

    fun saveLastTarget(host: String, port: Int) {
        prefs.edit()
            .putString(KEY_PC_HOST, host.trim())
            .putInt(KEY_PC_PORT, port)
            .apply()
    }

    private companion object {
        val lock = Any()
        const val PREFS_NAME = "printmonitor_sync"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_PC_HOST = "pc_host"
        const val KEY_PC_PORT = "pc_port"
    }
}
