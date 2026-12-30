package com.bydhud.bridge.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.bydhud.bridge.App
import com.bydhud.bridge.core.Logs

/** 开机 / 应用更新后自动拉起常驻服务，随后自动连接上一次蓝牙设备。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!App.prefs.autoStart) return
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Logs.i("Boot", "boot event=${intent.action}, starting telemetry")
                TelemetryService.start(context.applicationContext)
            }
        }
    }
}
