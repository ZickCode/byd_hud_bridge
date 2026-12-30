package com.bydhud.bridge.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.os.SystemClock
import com.bydhud.bridge.App
import com.bydhud.bridge.adb.AdbRecovery
import com.bydhud.bridge.core.Logs

/**
 * 仅用于 2606 固件重启后自动点掉系统「允许在此网络上无线调试」弹窗：
 *  - 只在开机后 3 分钟内生效
 *  - 只处理系统设置/系统 UI 包
 *  - 只点击包含 ALLOW/允许/确定 的按钮，不读取或上传任何屏幕内容
 */
class AdbRestoreAccessibilityService : AccessibilityService() {
    // 用 elapsedRealtime：不受系统校时影响；窗口过期后服务会把自己从系统设置里移除
    private val activateUntilMs = SystemClock.elapsedRealtime() + 3 * 60 * 1000L
    private var lastClickMs = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !App.prefs.adbRestoreEnabled) return
        if (SystemClock.elapsedRealtime() > activateUntilMs) {
            // 窗口过期：立刻撤除自己，避免常驻接收全局窗口事件（导航期间尤其明显）
            AdbRecovery.disableAccessibility(this)
            return
        }
        val pkg = event.packageName?.toString() ?: return
        if (pkg != "com.android.settings" && pkg != "com.android.systemui" && pkg != "com.google.android.settings.intelligence") return
        if (SystemClock.elapsedRealtime() - lastClickMs < 1500L) return

        val root = rootInActiveWindow ?: return
        val windowText = collectText(root, 0).lowercase()
        val isWirelessDialog = windowText.contains("wireless debugging") ||
            windowText.contains("无线调试") ||
            windowText.contains("allow adb") ||
            windowText.contains("允许调试")
        if (!isWirelessDialog) return

        val button = findAllowButton(root, 0) ?: return
        val clicked = runCatching {
            button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        if (clicked) {
            lastClickMs = SystemClock.elapsedRealtime()
            Logs.i("AdbRestore", "auto-clicked wireless debugging ALLOW on $pkg")
            // 点完成就撤除，不做常驻服务
            AdbRecovery.disableAccessibility(this)
        }
    }

    private fun collectText(node: AccessibilityNodeInfo?, depth: Int): String {
        if (node == null || depth > 12) return ""
        val sb = StringBuilder(node.text?.toString() ?: "")
        for (i in 0 until node.childCount) {
            sb.append(' ').append(collectText(node.getChild(i), depth + 1))
            if (sb.length > 2000) break
        }
        return sb.toString()
    }

    private fun findAllowButton(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 12) return null
        val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").lowercase()
        val isAllow = text.contains("allow") || text.contains("允许") || text.contains("ok") || text.contains("确定")
        val isAlways = text.contains("always") || text.contains("始终")
        if (isAllow && node.isClickable && node.isEnabled) {
            // 优先点“始终允许”，避免每次重连再弹窗
            if (isAlways) return node
        }
        for (i in 0 until node.childCount) {
            findAllowButton(node.getChild(i), depth + 1)?.let { return it }
        }
        return if (isAllow && node.isClickable && node.isEnabled) node else null
    }

    override fun onInterrupt() = Unit
}
