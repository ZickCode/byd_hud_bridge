package com.bydhud.bridge.core

import android.content.Context
import android.content.SharedPreferences

/** 所有持久化配置集中在此，避免分散读写。 */
class Prefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("byd_hud_bridge", Context.MODE_PRIVATE)

    var lastBtMac: String
        get() = sp.getString("last_bt_mac", "") ?: ""
        set(v) = sp.edit().putString("last_bt_mac", v).apply()

    var autoReconnect: Boolean
        get() = sp.getBoolean("auto_reconnect", true)
        set(v) = sp.edit().putBoolean("auto_reconnect", v).apply()

    /** 仪表主题：true=夜航暗色，false=日光亮色 */
    var darkMode: Boolean
        get() = sp.getBoolean("dark_mode", true)
        set(v) = sp.edit().putBoolean("dark_mode", v).apply()

    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", true)
        set(v) = sp.edit().putBoolean("auto_start", v).apply()

    var adbRestoreEnabled: Boolean
        get() = sp.getBoolean("adb_restore", true)
        set(v) = sp.edit().putBoolean("adb_restore", v).apply()

    var sendHz: Int
        get() = sp.getInt("send_hz", 10).coerceIn(1, 100)
        set(v) = sp.edit().putInt("send_hz", v.coerceIn(1, 100)).apply()

    var adbPort: Int
        get() = sp.getInt("adb_port", 5555).coerceIn(1, 65535)
        set(v) = sp.edit().putInt("adb_port", v.coerceIn(1, 65535)).apply()

    /** 部分比亚迪 2606 固件的 adbd 只监听 IPv6 (::1:5555)，IPv4 127.0.0.1 会 ECONNREFUSED */
    var adbHost: String
        get() = sp.getString("adb_host", "::1") ?: "::1"
        set(v) = sp.edit().putString("adb_host", v).apply()

    /** 手工 FID 覆盖：JSON-ish 字符串 "device:fid:decoder"，空表示自动探测 */
    var manualFid: String
        get() = sp.getString("manual_fid", "") ?: ""
        set(v) = sp.edit().putString("manual_fid", v).apply()

    var fidCacheKey: String
        get() = sp.getString("fid_cache_key", "") ?: ""
        set(v) = sp.edit().putString("fid_cache_key", v).apply()

    var fidCache: String
        get() = sp.getString("fid_cache", "") ?: ""
        set(v) = sp.edit().putString("fid_cache", v).apply()

    /** 首页显示的扩展数据字段（逗号分隔的 MetricDef.key） */
    var homeMetrics: String
        get() = sp.getString("home_metrics", "") ?: ""
        set(v) = sp.edit().putString("home_metrics", v).apply()

    /**
     * 蓝牙传输协议：默认 BLE（低功耗蓝牙 GATT），可切换为经典蓝牙 SPP。
     * 只存这两个值，读到其它脏值一律回落到 BLE。
     */
    var btProtocol: String
        get() = if (sp.getString("bt_protocol", BT_BLE) == BT_SPP) BT_SPP else BT_BLE
        set(v) = sp.edit().putString("bt_protocol", if (v == BT_SPP) BT_SPP else BT_BLE).apply()

    companion object {
        const val BT_BLE = "ble"
        const val BT_SPP = "spp"
    }
}
