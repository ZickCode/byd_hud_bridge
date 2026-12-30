package com.bydhud.bridge.adb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.bydhud.bridge.App
import com.bydhud.bridge.core.Logs

/** 接收 shell 守护进程投递的 Binder（ServiceManager.addService 被固件拒绝时的后备通道）。 */
class HelperBinderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != HelperProtocol.BROADCAST_ACTION) return
        val token = intent.getStringExtra("token") ?: return
        if (token != AppHolder.client.token) return
        // 先比对 token 再触碰 Binder，避免恶意桩造成 ANR
        val b = runCatching { intent.extras?.getBinder("binder") }.getOrNull() ?: return
        AppHolder.client.attachFromBroadcast(b, token)
        Logs.d("Helper", "binder broadcast received")
    }

    object AppHolder {
        lateinit var client: HelperClient
    }
}
