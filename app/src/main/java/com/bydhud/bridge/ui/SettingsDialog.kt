package com.bydhud.bridge.ui

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import com.bydhud.bridge.App
import com.bydhud.bridge.core.Logs
import com.bydhud.bridge.core.MetricDef
import com.bydhud.bridge.core.MetricLibrary
import com.bydhud.bridge.core.Prefs
import com.bydhud.bridge.core.RuntimeState
import com.bydhud.bridge.core.ThemeManager
import com.bydhud.bridge.service.TelemetryService
import java.util.concurrent.Executors

/**
 * 设置页：列出所有可从 ADB / autoservice 读取的车辆数据，
 * 勾选的项以卡片显示在首页右侧，并实时展示当前值 / 不可用原因。
 */
class SettingsDialog(private val context: Context) {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "settings-metrics").apply { isDaemon = true } }
    private var dialog: AlertDialog? = null
    private val valueViews = HashMap<String, TextView>()
    private val checkViews = HashMap<String, CheckBox>()
    private var headerView: TextView? = null
    private val selected = LinkedHashSet(MetricLibrary.parseSelection(App.prefs.homeMetrics))

    fun show() {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 16f), Ui.dp(context, 10f), Ui.dp(context, 16f), Ui.dp(context, 10f))
        }

        // ── 蓝牙协议切换（默认 BLE）──
        root.addView(Ui.text(context, "蓝牙协议", 14f, Ui.ACCENT, true).apply {
            setPadding(0, Ui.dp(context, 2f), 0, Ui.dp(context, 2f))
        })
        val link = TelemetryService.instance?.btLink
        val protoNow = link?.protocol ?: App.prefs.btProtocol
        val group = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
        val rbBle = RadioButton(context).apply {
            id = android.view.View.generateViewId()
            text = "BLE（默认）"
            setTextColor(Ui.TEXT)
            textSize = 13f
            isChecked = protoNow != Prefs.BT_SPP
        }
        val rbSpp = RadioButton(context).apply {
            id = android.view.View.generateViewId()
            text = "经典蓝牙 SPP"
            setTextColor(Ui.TEXT)
            textSize = 13f
            isChecked = protoNow == Prefs.BT_SPP
        }
        group.addView(rbBle)
        group.addView(rbSpp)
        root.addView(group)
        val protoStatus = Ui.text(context, protocolHint(protoNow), 11f, Ui.MUTED)
        root.addView(protoStatus)
        group.setOnCheckedChangeListener { _, checkedId ->
            val next = if (checkedId == rbSpp.id) Prefs.BT_SPP else Prefs.BT_BLE
            val svcLink = TelemetryService.instance?.btLink
            if (svcLink != null) svcLink.setProtocol(next) else App.prefs.btProtocol = next
            protoStatus.text = protocolHint(next)
            Logs.i("Settings", "bt protocol -> $next")
        }
        root.addView(Ui.hairline(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 1f)
            ).apply { setMargins(0, Ui.dp(context, 8f), 0, Ui.dp(context, 2f)) }
        })

        headerView = Ui.text(context, "正在识别可读取字段...", 12f, Ui.MUTED)
        root.addView(headerView)

        val actions = Ui.linear(context, false, Gravity.CENTER_VERTICAL)
        Ui.addSpaced(actions, Ui.button(context, "刷新数值") { refresh(force = false) }, 8f)
        Ui.addSpaced(actions, Ui.button(context, "重新识别全部", accent = true) { refresh(force = true) }, 8f)
        root.addView(actions)
        root.addView(Ui.text(
            context,
            "勾选后以卡片显示在首页右侧；未勾选的字段仅在列表中查看当前值。未出现在列表中的字段说明当前固件不提供。",
            11f, Ui.MUTED
        ).apply { setPadding(0, Ui.dp(context, 6f), 0, Ui.dp(context, 6f)) })

        for (category in MetricLibrary.categories) {
            root.addView(Ui.text(context, category, 14f, Ui.ACCENT, true).apply {
                setPadding(0, Ui.dp(context, 10f), 0, Ui.dp(context, 2f))
            })
            for (def in MetricLibrary.ALL.filter { it.category == category }) {
                root.addView(buildRow(def))
            }
        }

        dialog = Ui.showDialog(
            AlertDialog.Builder(context, ThemeManager.dialogTheme())
                .setTitle("设置")
                .setView(ScrollView(context).apply { addView(root) })
                .setPositiveButton("关闭", null)
        )
        dialog?.setOnDismissListener { executor.shutdown() }
        refresh(force = false)
    }

    private fun protocolHint(proto: String): String {
        val cur = if (proto == Prefs.BT_SPP) "经典蓝牙 SPP" else "BLE（低功耗蓝牙）"
        val peer = if (proto == Prefs.BT_SPP) {
            "ESP32 需运行经典蓝牙 SPP 固件（设备名 BYD-HUD-SPP）。"
        } else {
            "ESP32 需运行 BLE 固件（设备名 ${com.bydhud.bridge.bt.BleManager.DEVICE_NAME}，" +
                "服务 6E400001-…，写特征 6E400002-…）。"
        }
        return "当前：$cur · 切换后立即按新协议重连上次设备，无需重装 App。$peer"
    }

    private fun buildRow(def: MetricDef): LinearLayout {
        val row = Ui.linear(context, false, Gravity.CENTER_VERTICAL).apply {
            setPadding(0, Ui.dp(context, 3f), 0, Ui.dp(context, 3f))
        }
        val cb = CheckBox(context).apply {
            isChecked = selected.contains(def.key)
            setOnCheckedChangeListener { _, checked ->
                if (checked) selected.add(def.key) else selected.remove(def.key)
                App.prefs.homeMetrics = selected.joinToString(",")
                RuntimeState.update { it.copy(selectedMetrics = selected.toList()) }
            }
        }
        checkViews[def.key] = cb
        row.addView(cb, LinearLayout.LayoutParams(Ui.dp(context, 40f), ViewGroup.LayoutParams.WRAP_CONTENT))

        row.addView(Ui.text(context, "${def.label}${if (def.unit.isNotBlank()) "（${def.unit}）" else ""}", 13f, Ui.TEXT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val value = Ui.text(context, "读取中…", 12f, Ui.MUTED, false, Gravity.END, mono = true)
        value.minWidth = Ui.dp(context, 150f)
        valueViews[def.key] = value
        row.addView(value)
        return row
    }

    private fun refresh(force: Boolean) {
        val svc = TelemetryService.instance
        val cat = svc?.fidCatalog
        if (cat == null) {
            headerView?.text = "服务未就绪，请先打开主界面让后台服务启动"
            return
        }
        headerView?.text = if (force) "正在重新识别全部字段..." else "正在读取当前数值..."
        executor.execute {
            val mapping = runCatching {
                if (force || fidCatalogResolvedMissing(cat)) cat.resolveMetrics(force) else cat.resolveMetrics(false)
            }.getOrNull() ?: emptyMap()
            val notes = runCatching { cat.metricNotes() }.getOrDefault(emptyMap())
            val values = runCatching { cat.readMetrics(MetricLibrary.ALL.map { it.key }) }.getOrDefault(emptyMap())
            Handler(Looper.getMainLooper()).post {
                if (dialog?.isShowing != true) return@post
                for (def in MetricLibrary.ALL) {
                    val v = values[def.key]
                    val tv = valueViews[def.key] ?: continue
                    when {
                        v != null -> {
                            tv.text = def.format(v) + if (def.unit.isNotBlank()) " ${def.unit}" else ""
                            tv.setTextColor(Ui.TEXT)
                        }
                        mapping.containsKey(def.key) -> {
                            tv.text = "暂无数据"
                            tv.setTextColor(Ui.MUTED)
                        }
                        else -> {
                            tv.text = "不可用 · ${notes[def.key] ?: "未识别"}"
                            tv.setTextColor(Ui.WARN)
                        }
                    }
                }
                val okCount = mapping.size
                headerView?.text = "共 ${MetricLibrary.ALL.size} 项字段 · 当前固件可读 $okCount 项 · 已勾选 ${selected.size} 项显示在首页"
            }
        }
    }

    private fun fidCatalogResolvedMissing(cat: com.bydhud.bridge.adb.FidCatalog): Boolean =
        runCatching { cat.metricMappings().size < MetricLibrary.ALL.size }.getOrDefault(true)
}
