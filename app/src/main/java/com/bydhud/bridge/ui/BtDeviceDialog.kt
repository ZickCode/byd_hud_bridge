package com.bydhud.bridge.ui

import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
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
import com.bydhud.bridge.bt.SppManager
import com.bydhud.bridge.core.BtStatus
import com.bydhud.bridge.core.RuntimeState
import com.bydhud.bridge.core.ThemeManager

/** 蓝牙设备管理：权限状态、已配对/扫描设备列表、连接状态、自动重连开关。 */
class BtDeviceDialog(
    private val context: Context,
    private val spp: SppManager
) {
    private var dialog: AlertDialog? = null
    private val mainHandler = Handler(Looper.getMainLooper())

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
        val found = ArrayList<BluetoothDevice>()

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
            val err = spp.startDiscovery(
                onFound = { dev ->
                    if (found.none { it.address == dev.address }) {
                        found.add(dev)
                        refreshList(list, found)
                    }
                },
                onState = { scanStatus.text = it }
            )
            if (err.isNotEmpty()) scanStatus.text = err
        }, 8f)
        Ui.addSpaced(actions, Ui.button(context, "刷新列表") {
            refreshList(list, found)
            scanStatus.text = if (spp.hasPermissions()) "已刷新已配对设备" else "缺少蓝牙权限，无法读取已配对设备"
        }, 8f)
        Ui.addSpaced(actions, Ui.button(context, "立即重连") {
            spp.reconnectNow()
            scanStatus.text = "正在尝试连接上次设备…"
        }, 8f)
        Ui.addSpaced(actions, Ui.button(context, "断开") {
            spp.disconnect()
            autoSwitch.isChecked = false
            scanStatus.text = "已断开"
        }, 8f)
        root.addView(actions)
        root.addView(scanStatus)

        root.addView(Ui.text(context, "已配对设备 / 扫描结果", 14f, Ui.TEXT, true)
            .apply { setPadding(0, Ui.dp(context, 8f), 0, Ui.dp(context, 4f)) })
        root.addView(list)
        refreshList(list, found)

        val diagView = Ui.text(context, "", 10f, Ui.MUTED, mono = true)
        diagView.setPadding(0, Ui.dp(context, 8f), 0, 0)
        root.addView(diagView)

        val scroll = ScrollView(context).apply { addView(root) }
        dialog = Ui.showDialog(
            AlertDialog.Builder(context, ThemeManager.dialogTheme())
                .setTitle("蓝牙设备管理（经典蓝牙 SPP）")
                .setView(scroll)
                .setPositiveButton("关闭", null)
        )

        var lastGranted = spp.hasPermissions()
        val refresh = object : Runnable {
            override fun run() {
                val bt = RuntimeState.state.value.bt
                val granted = spp.hasPermissions()
                val connected = spp.status == BtStatus.CONNECTED
                header.text = "当前连接：${if (!granted) BtStatus.NO_PERMISSION.label else bt.label}"
                header.setTextColor(if (connected) Ui.OK else Ui.ACCENT)

                sub.text = when {
                    connected -> "已连接 ${spp.deviceName.ifBlank { "--" }} · ${spp.mac}"
                    App.prefs.lastBtMac.isNotBlank() -> "上次设备 ${App.prefs.lastBtMac}"
                    else -> "尚未绑定设备"
                }
                permHint.text = when {
                    !granted -> "尚未授予「附近设备」权限 —— 点「授予蓝牙权限」，在系统弹窗中选允许（车机若没有弹窗，可到系统设置 → 应用 → BYD HUD Bridge → 权限里开启）"
                    !spp.adapterPresent() -> "系统蓝牙服务不可用，请检查车机蓝牙设置"
                    !spp.isEnabled() -> "系统蓝牙未开启（或系统未向本应用开放蓝牙状态）；若车机蓝牙其实已开，请把下方诊断行发我"
                    else -> ""
                }
                diagView.text = spp.diagnostic()
                if (granted != lastGranted) {
                    lastGranted = granted
                    refreshList(list, found)
                    if (granted) scanStatus.text = "权限已授予，已刷新已配对设备"
                }
                mainHandler.postDelayed(this, 1000L)
            }
        }
        mainHandler.post(refresh)
        dialog?.setOnDismissListener { mainHandler.removeCallbacks(refresh) }
    }

    private fun refreshList(container: LinearLayout, discovered: List<BluetoothDevice>) {
        container.removeAllViews()
        if (!spp.hasPermissions()) {
            container.addView(Ui.text(context, "缺少蓝牙权限：无法读取已配对设备 / 无法扫描", 13f, Ui.WARN))
            return
        }
        val bonded = spp.bondedDevices()
        val bondedAddrs = bonded.mapNotNull { runCatching { it.address }.getOrNull() }.toSet()
        val all = (bonded + discovered).distinctBy { runCatching { it.address }.getOrNull() ?: it.hashCode().toString() }
        if (all.isEmpty()) {
            container.addView(
                Ui.text(
                    context,
                    "暂无设备。请先在「系统蓝牙设置」里与手机配对；或手机端模拟器点「允许被发现」后点上方「扫描设备」。",
                    13f, Ui.MUTED
                )
            )
            return
        }
        for (dev in all) {
            val name = runCatching { dev.name }.getOrNull() ?: runCatching { dev.address }.getOrNull() ?: "未知设备"
            val addr = runCatching { dev.address }.getOrNull() ?: ""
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
            info.addView(Ui.text(
                context,
                addr + " · " + (if (bondedAddrs.contains(addr)) "已配对" else "扫描发现"),
                11f, Ui.MUTED
            ))
            row.addView(info)
            row.addView(Ui.button(context, "连接") {
                if (!spp.hasPermissions()) {
                    (context as? MainActivity)?.requestBtPermissions()
                    return@button
                }
                Toast.makeText(context, "正在连接 $name…", Toast.LENGTH_SHORT).show()
                spp.connectAsync(dev) { ok ->
                    val msg = if (ok) "已连接 $name" else "连接失败：" + spp.lastError.ifBlank { "请确认手机端模拟器正在监听且已配对" }
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    refreshList(container, discovered)
                }
            })
            container.addView(row)
        }
    }
}
