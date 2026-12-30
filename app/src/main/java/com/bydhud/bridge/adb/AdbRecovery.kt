package com.bydhud.bridge.adb

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import com.bydhud.bridge.App
import com.bydhud.bridge.core.Logs

/**
 * 2606 固件每次重启会关闭 ADB。本模块尽最大努力自动恢复：
 *  1) 已通过 `pm grant ... WRITE_SECURE_SETTINGS` 预授权时，尝试直接打开 adb_enabled / adb_wifi_enabled；
 *  2) 若弹出无线调试授权框，由 AdbRestoreAccessibilityService 自动点 ALLOW；
 *  3) 若该 2606 分支彻底封锁无线调试，则如实降级为“暂无信息”，等待用户手动开启。
 */
object AdbRecovery {
    private var lastTryMs = 0L
    private const val RETRY_INTERVAL_MS = 15000L

    fun hasSecureSettingsPermission(context: Context = App.context()): Boolean =
        context.checkCallingOrSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == android.content.pm.PackageManager.PERMISSION_GRANTED

    fun tryRestore(context: Context = App.context(), force: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!force && now - lastTryMs < RETRY_INTERVAL_MS) return "冷却中"
        lastTryMs = now
        if (!App.prefs.adbRestoreEnabled) {
            disableAccessibility(context)
            return "自动恢复已关闭"
        }

        val wifiOn = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.activeNetwork != null
        }.getOrDefault(false)
        if (!wifiOn) return "无网络连接，Android 不允许开启无线调试"

        if (!hasSecureSettingsPermission(context)) {
            return "缺少 WRITE_SECURE_SETTINGS，需趁 ADB 在线时执行一次 pm grant"
        }

        return runCatching {
            // 关键：值已是 1 时绝不重复写，否则会触发 SettingsObserver 重启 adbd，把刚点完的授权弹窗打断
            val adb = runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0)
            }.getOrDefault(0)
            if (adb != 1) Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, 1)

            val wifi = runCatching {
                Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0)
            }.getOrDefault(0)
            if (wifi != 1) {
                runCatching {
                    Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
                }.onFailure { Logs.w("AdbRecovery", "adb_wifi_enabled unsupported: ${it.message}") }
            }

            val dev = runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0)
            }.getOrDefault(0)
            if (dev != 1) Settings.Global.putInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1)

            enableAccessibility(context)
            "adb_enabled=1, adb_wifi_enabled=1（未重复写设置）"
        }.getOrElse { e ->
            Logs.w("AdbRecovery", "restore failed: ${e.javaClass.simpleName}: ${e.message}")
            "恢复失败：${e.message}"
        }
    }

    /**
     * 把本 App 的无障碍服务从系统设置里移除。
     * 旧实现只加不减：服务被永久写进 ENABLED_ACCESSIBILITY_SERVICES，
     * 常驻接收全局窗口事件，导航期间每帧重绘都会唤醒本进程。
     */
    fun disableAccessibility(context: Context = App.context()) {
        runCatching {
            val expected = ComponentName(context, com.bydhud.bridge.service.AdbRestoreAccessibilityService::class.java).flattenToString()
            val current = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
            if (!current.contains(expected)) return
            val next = current.split(':').filter { it.isNotBlank() && it != expected }.joinToString(":")
            Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next)
            if (next.isBlank()) {
                Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }
            Logs.i("AdbRecovery", "accessibility auto-restore disabled")
        }.onFailure { Logs.w("AdbRecovery", "disable accessibility failed: ${it.message}") }
    }

    private fun enableAccessibility(context: Context) {
        val expected = ComponentName(context, com.bydhud.bridge.service.AdbRestoreAccessibilityService::class.java).flattenToString()
        val current = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        if (current.contains(expected)) return
        val next = if (current.isBlank()) expected else "$current:$expected"
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next)
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    }

    fun statusText(context: Context = App.context()): String {
        val adbEnabled = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) }.getOrDefault(0)
        val wifiAdb = runCatching { Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) }.getOrDefault(0)
        val grant = if (hasSecureSettingsPermission(context)) "已授予" else "未授予"
        return "adb_enabled=$adbEnabled, adb_wifi_enabled=$wifiAdb, WRITE_SECURE_SETTINGS=$grant"
    }
}
