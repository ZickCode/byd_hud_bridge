package com.bydhud.bridge.core

import android.app.Activity
import android.os.Build
import com.bydhud.bridge.App

/** 夜航 / 日光双主题调色板：语义色独立校准，不是简单反色。 */
data class Palette(
    val bg: Int,
    val panel: Int,
    val alt: Int,
    val line: Int,
    val accent: Int,
    val onAccent: Int,
    val text: Int,
    val muted: Int,
    val ok: Int,
    val warn: Int,
    val bad: Int,
    val tickIdle: Int,
    val tickMajor: Int,
    val bgBottom: Int,
    val heroTop: Int,
    val heroBottom: Int,
    val cardTop: Int,
    val cardBottom: Int
)

object ThemeManager {
    private val DARK = Palette(
        bg = 0xFF0E141C.toInt(),
        panel = 0xFF151E28.toInt(),
        alt = 0xFF1C2835.toInt(),
        line = 0xFF2A3949.toInt(),
        accent = 0xFFFFB53D.toInt(),
        onAccent = 0xFF1A1408.toInt(),
        text = 0xFFEDF3F7.toInt(),
        muted = 0xFF9FB2C2.toInt(),
        ok = 0xFF3FD1AE.toInt(),
        warn = 0xFFFFCE7A.toInt(),
        bad = 0xFFFF7A6E.toInt(),
        tickIdle = 0xFF2A3949.toInt(),
        tickMajor = 0xFF9FB2C2.toInt(),
        bgBottom = 0xFF0A1017.toInt(),
        heroTop = 0xFF1C2A3A.toInt(),
        heroBottom = 0xFF101923.toInt(),
        cardTop = 0xFF18222E.toInt(),
        cardBottom = 0xFF121B25.toInt()
    )

    private val LIGHT = Palette(
        bg = 0xFFF1F4F7.toInt(),
        panel = 0xFFFAFBFD.toInt(),
        alt = 0xFFE6ECF2.toInt(),
        line = 0xFFC5D0DC.toInt(),
        accent = 0xFFA85800.toInt(),
        onAccent = 0xFFFFF9F0.toInt(),
        text = 0xFF1A2430.toInt(),
        muted = 0xFF526475.toInt(),
        ok = 0xFF127A5A.toInt(),
        warn = 0xFF8A5600.toInt(),
        bad = 0xFFB8332A.toInt(),
        tickIdle = 0xFFC5D0DC.toInt(),
        tickMajor = 0xFF526475.toInt(),
        bgBottom = 0xFFE5ECF3.toInt(),
        heroTop = 0xFFFFFFFF.toInt(),
        heroBottom = 0xFFF2F7FC.toInt(),
        cardTop = 0xFFFFFFFF.toInt(),
        cardBottom = 0xFFF5F9FD.toInt()
    )

    val isDark: Boolean get() = App.prefs.darkMode
    fun palette(): Palette = if (isDark) DARK else LIGHT
    val label: String get() = if (isDark) "夜航" else "日光"
    fun toggle() {
        App.prefs.darkMode = !isDark
    }
    fun dialogTheme(): Int =
        if (isDark) com.bydhud.bridge.R.style.Theme_BydHudBridge_Dark
        else com.bydhud.bridge.R.style.Theme_BydHudBridge_Light

    fun applyWindow(activity: Activity) {
        val p = palette()
        activity.window.statusBarColor = p.bg
        activity.window.navigationBarColor = p.bg
        if (Build.VERSION.SDK_INT >= 23) {
            @Suppress("DEPRECATION")
            var flags = activity.window.decorView.systemUiVisibility
            flags = if (isDark) flags and android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            else flags or android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            activity.window.decorView.systemUiVisibility = flags
        }
    }
}
