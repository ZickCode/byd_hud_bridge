package com.bydhud.bridge.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.Toast
import com.bydhud.bridge.App
import com.bydhud.bridge.bt.BtDeviceInfo
import com.bydhud.bridge.bt.BtLinkManager
import com.bydhud.bridge.core.BtStatus
import com.bydhud.bridge.core.Prefs
import com.bydhud.bridge.core.RuntimeState
import com.bydhud.bridge.core.ThemeManager

/**
 * 蓝牙设备管理：权限状态、已配对/扫描设备列表、连接状态、自动重连开关。
 * 根据设置中的协议（BLE / 经典蓝牙 SPP）自动切换扫描与连接方式。
 */
class BtDeviceDialog(
    private val context: Context,
    private val link: BtLinkManager
) {
    private var dialog: AlertDialog? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun isBle(): Boolean = link.protocol != Prefs.BT_SPP

    fun show() {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 16f), Ui.dp(context, 12f), Ui.dp(context, 16f), Ui.dp(context, 12f))
        }

        val header = Ui.text(context, "", 15f, Ui.ACCENT, true)
        root.addView(header)
        val sub = Ui.text(context, "", 12f, Ui.MUTED)
        root.addView(sub)
        val permHint = Ui.text(context, "", 12f, Ui.WARN)
        permHint.setPadding(0, Ui.dp(context, 6f), 0, Ui.dp(context, 4f))
        root.addView(permHint)

        val scanStatus = Ui.text(context, "", 12f, Ui.MUTED)
        val found = ArrayList<BtDeviceInfo>()

        // 权限与系统蓝牙入口：首次安装若错过了授权弹窗/被系统自动拒绝，可从这里重试
        val permRow = Ui.linear(context, false, Gravity.CENTER_VERTICAL)
        Ui.addSpaced(permRow, Ui.button(context, "授予蓝牙权限", accent = true) {
            (context as? MainActivity)?.requestBtPermissions()
            scanStatus.text = "已请求权限：请在系统弹窗中选「允许」；若无弹窗请到「系统蓝牙设置」检查权限"
        }, 8f)
        Ui.addSpaced(permRow, Ui.button(context, "系统蓝牙设置") {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }, 8f)
        root.addView(permRow)

        root.addView(Ui.text(context, if (isBle()) {
            "当前协议：BLE · 给 ESP32 上电后点「扫描设备」，选择列表里的 ${com.bydhud.bridge.bt.BleManager.DEVICE_NAME} 连接（BLE 无需系统配对）。可在「设置」里切换协议。"
        } else {
            "当前协议：经典蓝牙 SPP · 需先在系统蓝牙设置里与 ESP32 配对，再扫描并连接。可在「设置」里切换协议。"
        }, 11f, Ui.MUTED).apply { setPadding(0, Ui.dp(context, 4f), 0, Ui.dp(context, 4f)) })

        val autoSwitch = Switch(context).apply {
            isChecked = App.prefs.autoReconnect
            text = "开机自动连接上一次设备"
            setTextColor(Ui.TEXT)
            setOnCheckedChangeListener { _, checked -> App.prefs.autoReconnect = checked }
        }
        root.addView(autoSwitch)

        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val actions = Ui.linear(context, false, Gravity.CENTER_VERTICAL)
        Ui.addSpaced(actions, Ui.button(context, "扫描设备") {
            val err = link.startScan(
                onFound = { dev ->
                    if (found.none { it.address.equals(dev.address, ignoreCase = true) }) {
                        found.add(dev)
                    } else {
                        val idx = found.indexOfFirst { it.address.equals(dev.address, ignoreCase = true) }
                        if (idx >= 0 && (dev.rssi ?: Int.MIN_VALUE) > (found[idx].rssi ?: Int.MIN_VALUE)) {
                            found[idx] = found[idx].copy(rssi = dev.rssi)
                        }
                    }
                    refreshList(list, found)
                },
                onState = { scanStatus.text = it }
            )
            if (err.isNotEmpty()) scanStatus.text = err
        }, 8f)
        Ui.addSpaced(actions, Ui.button(context, "刷新列表") {
            refreshList(list, found)
            scanStatus.text = if (link.hasPermissions()) "已刷新设备列表" else "缺少蓝牙权限，无法读取设备"
        }, 8f)
        Ui.addSpaced(actions, Ui.button(context, "立即重连") {
            link.reconnectNow()
            scanStatus.text = "正在尝试连接上次设备…"
        }, 8f)
        Ui.addSpaced(actions, Ui.button(context, "断开") {
            link.disconnect()
            autoSwitch.isChecked = false
            scanStatus.text = "已断开"
        }, 8f)
        root.addView(actions)
        root.addView(scanStatus)

        root.addView(Ui.text(context, if (isBle()) "扫描结果" else "已配对设备 / 扫描结果", 14f, Ui.TEXT, true)
            .apply { setPadding(0, Ui.dp(context, 8f), 0, Ui.dp(context, 4f)) })
        root.addView(list)
        refreshList(list, found)

        val diagView = Ui.text(context, "", 10f, Ui.MUTED, mono = true)
        diagView.setPadding(0, Ui.dp(context, 8f), 0, 0)
        root.addView(diagView)

        val scroll = ScrollView(context).apply { addView(root) }
        dialog = Ui.showDialog(
            AlertDialog.Builder(context, ThemeManager.dialogTheme())
                .setTitle("蓝牙设备管理（${BtLinkManager.protocolLabel(link.protocol)}）")
                .setView(scroll)
                .setPositiveButton("关闭", null)
        )

        var lastGranted = link.hasPermissions()
        var lastProtocol = link.protocol
        val refresh = object : Runnable {
            override fun run() {
                val active = link.active
                val bt = RuntimeState.state.value.bt
                val granted = link.hasPermissions()
                val connected = active.status == BtStatus.CONNECTED
                header.text = "当前连接：${if (!granted) BtStatus.NO_PERMISSION.label else bt.label}"
                header.setTextColor(if (connected) Ui.OK else Ui.ACCENT)

                sub.text = when {
                    connected -> "已连接 ${active.deviceName.ifBlank { "--" }} · ${active.mac}"
                    App.prefs.lastBtMac.isNotBlank() -> "上次设备 ${App.prefs.lastBtMac}"
                    else -> "尚未绑定设备"
                }
                permHint.text = when {
                    !granted -> "尚未授予「附近设备」权限 —— 点「授予蓝牙权限」，在系统弹窗中选允许（车机若没有弹窗，可到系统设置 → 应用 → BYD HUD Bridge → 权限里开启）"
                    !active.adapterPresent() -> "系统蓝牙服务不可用，请检查车机蓝牙设置"
                    !active.isEnabled() -> "系统蓝牙未开启（或系统未向本应用开放蓝牙状态）；若车机蓝牙其实已开，请把下方诊断行发我"
                    else -> ""
                }
                diagView.text = link.diagnostic()
                if (granted != lastGranted || link.protocol != lastProtocol) {
                    lastGranted = granted
                    lastProtocol = link.protocol
                    refreshList(list, found)
                    if (granted) scanStatus.text = "权限已授予，已刷新设备列表"
                }
                mainHandler.postDelayed(this, 1000L)
            }
        }
        mainHandler.post(refresh)
        dialog?.setOnDismissListener {
            mainHandler.removeCallbacks(refresh)
            link.stopScan()
        }
    }

    private fun refreshList(container: LinearLayout, discovered: List<BtDeviceInfo>) {
        container.removeAllViews()
        if (!link.hasPermissions()) {
            container.addView(Ui.text(context, "缺少蓝牙权限：无法读取设备 / 无法扫描", 13f, Ui.WARN))
            return
        }
        val bonded = link.bondedDevices()
        val bondedAddrs = bonded.map { it.address.uppercase() }.toSet()
        // 排序：带本应用服务 UUID 的优先 → 已配对 → 名字含 BYD 的 → 信号强的在前
        val all = (bonded + discovered)
            .distinctBy { it.address.uppercase() }
            .sortedWith(
                compareByDescending<BtDeviceInfo> { it.hasServiceUuid }
                    .thenByDescending { it.bonded || it.address.uppercase() in bondedAddrs }
                    .thenByDescending { it.name.contains("BYD", ignoreCase = true) }
                    .thenByDescending { it.rssi ?: Int.MIN_VALUE }
            )
        if (all.isEmpty()) {
            container.addView(
                Ui.text(
                    context,
                    if (isBle()) {
                        "暂无设备。请确认 ESP32 已上电并在广播（设备名 ${com.bydhud.bridge.bt.BleManager.DEVICE_NAME}），然后点上方「扫描设备」。"
                    } else {
                        "暂无设备。请先在「系统蓝牙设置」里与手机配对；或手机端模拟器点「允许被发现」后点上方「扫描设备」。"
                    },
                    13f, Ui.MUTED
                )
            )
            return
        }
        for (dev in all) {
            val name = dev.name
            val addr = dev.address
            val row = Ui.linear(context, false, Gravity.CENTER_VERTICAL).apply {
                setBackgroundColor(Ui.CARD_ALT)
                val p = Ui.dp(context, 10f)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, Ui.dp(context, 6f)) }
            }
            val info = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(Ui.text(context, name, 14f, Ui.TEXT, true))
            val tag = when {
                addr.uppercase() in bondedAddrs -> "已配对"
                dev.hasServiceUuid -> "扫描发现 · 本应用服务"
                else -> "扫描发现"
            }
            val rssiText = dev.rssi?.let { " · 信号 ${it}dBm" } ?: ""
            info.addView(Ui.text(context, "$addr · $tag$rssiText", 11f, Ui.MUTED))
            row.addView(info)
            row.addView(Ui.button(context, "连接") {
                if (!link.hasPermissions()) {
                    (context as? MainActivity)?.requestBtPermissions()
                    return@button
                }
                Toast.makeText(context, "正在连接 $name…", Toast.LENGTH_SHORT).show()
                link.connectAddress(addr) { ok ->
                    val msg = if (ok) {
                        "已连接 $name"
                    } else {
                        "连接失败：" + link.lastError.ifBlank {
                            if (isBle()) "请确认 ESP32 正在广播 BLE 且未被其他设备连接" else "请确认手机端模拟器正在监听且已配对"
                        }
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    refreshList(container, discovered)
                }
            })
            container.addView(row)
        }
    }
}
