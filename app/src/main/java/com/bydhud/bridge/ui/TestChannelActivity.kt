package com.bydhud.bridge.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Space
import android.widget.Switch
import android.widget.TextView
import com.bydhud.bridge.App
import com.bydhud.bridge.core.AppState
import com.bydhud.bridge.core.BtStatus
import com.bydhud.bridge.core.RuntimeState
import com.bydhud.bridge.core.ThemeManager
import com.bydhud.bridge.core.collectStateThrottled
import com.bydhud.bridge.service.TelemetryService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** 独立测试通道页：模拟车况发给 ESP32，并集中显示蓝牙链路诊断。 */
class TestChannelActivity : Activity() {
    private var switchingTheme = false
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateJob: Job? = null
    private val handler = Handler(Looper.getMainLooper())
    private val sweepPoll = object : Runnable {
        override fun run() {
            val src = TelemetryService.instance?.testSource
            if (src != null && src.autoSweep) {
                speedSeek.progress = src.speedKmh.toInt().coerceIn(0, 180)
                speedValue.text = "${speedSeek.progress} km/h"
            }
            handler.postDelayed(this, 120L)
        }
    }

    private lateinit var speedSeek: SeekBar
    private lateinit var speedValue: TextView
    private lateinit var socValue: TextView
    private lateinit var rangeValue: TextView
    private lateinit var sweepSwitch: Switch
    private lateinit var hzButton: TextView
    private lateinit var btText: TextView
    private lateinit var statsText: TextView
    private val gearButtons = mutableListOf<android.widget.Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        switchingTheme = false
        ThemeManager.applyWindow(this)
        TelemetryService.start(this)
        buildUi()
        handler.post(sweepPoll)
    }

    override fun onStart() {
        super.onStart()
        RuntimeState.uiVisible = true
        stateJob?.cancel()
        stateJob = uiScope.collectStateThrottled { render(it) }
        // 从测试页回到前台时重新进入测试通道
        if (!switchingTheme) TelemetryService.testChannelActive = true
    }

    override fun onStop() {
        super.onStop()
        RuntimeState.uiVisible = false
        stateJob?.cancel()
        stateJob = null
        // 关键：不能只在 onDestroy 里复位。按 Home 键、切到导航、被系统回收都只走 onStop，
        // 旧实现会一直停留在测试通道，把模拟车速发给 HUD。
        if (!switchingTheme) TelemetryService.testChannelActive = false
    }

    override fun onDestroy() {
        handler.removeCallbacks(sweepPoll)
        uiScope.cancel()
        if (!switchingTheme) TelemetryService.testChannelActive = false
        super.onDestroy()
    }

    private fun buildUi() {
        val ctx: android.content.Context = this
        val pad = Ui.dp(ctx, 14f)
        val root = Ui.linear(ctx, true).apply {
            setBackgroundColor(Ui.BG)
            setPadding(pad, pad, pad, pad)
        }

        // 顶部条：返回 + 标题 + 频率切换 + 设备/诊断
        val top = Ui.linear(ctx, false, Gravity.CENTER_VERTICAL)
        top.addView(Ui.button(ctx, "← 返回车况") { finish() })
        top.addView(Space(ctx).apply { layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 14f), 1) })
        top.addView(Ui.text(ctx, "测试通道", 17f, Ui.ACCENT, true))
        top.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1).apply { weight = 1f }
        })
        Ui.addSpaced(top, Ui.button(ctx, "设备管理") {
            TelemetryService.instance?.btLink?.let { BtDeviceDialog(ctx, it).show() }
        }, 6f)
        Ui.addSpaced(top, Ui.button(ctx, "诊断") { DiagnosticsDialog(ctx).show() }, 6f)
        Ui.addSpaced(top, Ui.button(ctx, "${ThemeManager.label}模式") {
            switchingTheme = true
            ThemeManager.toggle()
            recreate()
        }, 6f)
        hzButton = Ui.text(ctx, "", 13f, Ui.ACCENT, true, Gravity.CENTER).apply {
            setPadding(Ui.dp(ctx, 14f), Ui.dp(ctx, 10f), Ui.dp(ctx, 14f), Ui.dp(ctx, 10f))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Ui.CARD_ALT)
                setStroke(Ui.dp(ctx, 1f), Ui.LINE)
                cornerRadius = Ui.dp(ctx, 2f).toFloat()
            }
            setOnClickListener {
                App.prefs.sendHz = when (App.prefs.sendHz) { 10 -> 20; 20 -> 50; 50 -> 100; else -> 10 }
            }
        }
        Ui.addSpaced(top, hzButton, 6f)
        root.addView(top)
        root.addView(Space(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, Ui.dp(ctx, 10f)) })
        root.addView(Ui.hairline(ctx))

        val body = Ui.linear(ctx, false).apply {
            setPadding(0, Ui.dp(ctx, 12f), 0, 0)
        }
        val src = TelemetryService.instance?.testSource

        // 左栏：模拟车况控制
        val controls = Ui.linear(ctx, true).apply {
            setBackgroundColor(Ui.PANEL)
            setPadding(Ui.dp(ctx, 18f), Ui.dp(ctx, 16f), Ui.dp(ctx, 18f), Ui.dp(ctx, 16f))
        }
        controls.addView(Ui.text(ctx, "模拟车况（帧格式与车机一致）", 14f, Ui.TEXT, true))
        controls.addView(Space(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, Ui.dp(ctx, 8f)) })

        speedValue = Ui.text(ctx, "", 15f, Ui.ACCENT, true)
        speedSeek = makeSeek(ctx, (src?.speedKmh ?: 60f).toInt(), 180) { v ->
            src?.speedKmh = v.toFloat()
            src?.autoSweep = false
            sweepSwitch.isChecked = false
            speedValue.text = "$v km/h"
        }
        controls.addView(sliderRow(ctx, "车速", speedSeek, speedValue))

        socValue = Ui.text(ctx, "", 15f, Ui.TEXT, true)
        val socSeek = makeSeek(ctx, (src?.socPct ?: 78f).toInt(), 100) { v ->
            src?.socPct = v.toFloat()
            socValue.text = "$v %"
        }
        controls.addView(sliderRow(ctx, "剩余电量", socSeek, socValue))

        rangeValue = Ui.text(ctx, "", 15f, Ui.TEXT, true)
        val rangeSeek = makeSeek(ctx, (src?.rangeKm ?: 320f).toInt(), 800) { v ->
            src?.rangeKm = v.toFloat()
            rangeValue.text = "$v km"
        }
        controls.addView(sliderRow(ctx, "剩余里程", rangeSeek, rangeValue))

        speedValue.text = "${(src?.speedKmh ?: 60f).toInt()} km/h"
        socValue.text = "${(src?.socPct ?: 78f).toInt()} %"
        rangeValue.text = "${(src?.rangeKm ?: 320f).toInt()} km"

        controls.addView(Space(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, Ui.dp(ctx, 8f)) })
        controls.addView(Ui.hairline(ctx))
        val gearRow = Ui.linear(ctx, false, Gravity.CENTER_VERTICAL).apply {
            setPadding(0, Ui.dp(ctx, 10f), 0, 0)
        }
        gearRow.addView(Ui.text(ctx, "挡位", 12f, Ui.MUTED, true))
        gearRow.addView(Space(ctx).apply { layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 10f), 1) })
        gearButtons.clear()
        listOf("P" to 0, "R" to 1, "N" to 2, "D" to 3).forEach { (name, idx) ->
            val b = Ui.button(ctx, name) {
                src?.gear = idx
                src?.autoSweep = false
                sweepSwitch.isChecked = false
                highlightGear(idx)
            }
            gearButtons.add(b)
            Ui.addSpaced(gearRow, b, 8f)
        }
        highlightGear(src?.gear ?: 3)
        sweepSwitch = Switch(ctx).apply {
            text = "自动扫频 0→120→0"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Ui.TEXT)
            isChecked = src?.autoSweep == true
            setOnCheckedChangeListener { _, checked -> src?.autoSweep = checked }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        gearRow.addView(sweepSwitch)
        controls.addView(gearRow)

        // 右栏：链路诊断
        val diag = Ui.linear(ctx, true).apply {
            setBackgroundColor(Ui.PANEL)
            setPadding(Ui.dp(ctx, 18f), Ui.dp(ctx, 16f), Ui.dp(ctx, 18f), Ui.dp(ctx, 16f))
        }
        diag.addView(Ui.text(ctx, "蓝牙链路", 14f, Ui.TEXT, true))
        diag.addView(Space(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, Ui.dp(ctx, 8f)) })
        btText = Ui.text(ctx, "检测中...", 13f, Ui.MUTED)
        diag.addView(btText)
        diag.addView(Space(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, Ui.dp(ctx, 10f)) })
        diag.addView(Ui.hairline(ctx))
        statsText = Ui.text(ctx, "", 13f, Ui.TEXT, mono = true).apply {
            setPadding(0, Ui.dp(ctx, 12f), 0, 0)
        }
        diag.addView(statsText)
        diag.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(1, 0).apply { weight = 1f }
        })
        diag.addView(Ui.text(
            ctx,
            "先在「设备管理」连接 ESP32，再拖动滑块或开启扫频。离开本页会自动切回车机通道。",
            12f, Ui.MUTED
        ))

        body.addView(controls, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.35f))
        body.addView(Space(ctx).apply { layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 10f), 1) })
        body.addView(diag, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(body, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
    }

    private fun sliderRow(
        ctx: android.content.Context, label: String, seek: SeekBar, value: TextView
    ): LinearLayout = Ui.linear(ctx, true).apply {
        setPadding(0, Ui.dp(ctx, 8f), 0, 0)
        addView(Ui.linear(ctx, false, Gravity.CENTER_VERTICAL).apply {
            addView(Ui.text(ctx, label, 12f, Ui.MUTED, true))
            addView(Space(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1).apply { weight = 1f } })
            addView(value)
        })
        addView(seek.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
    }

    private fun makeSeek(ctx: android.content.Context, initial: Int, max: Int, onChange: (Int) -> Unit): SeekBar =
        SeekBar(ctx).apply {
            this.max = max
            progress = initial
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) onChange(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }

    private fun highlightGear(idx: Int) {
        gearButtons.forEachIndexed { i, b ->
            b.setBackgroundColor(if (i == idx) Ui.ACCENT else Ui.CARD_ALT)
            b.setTextColor(if (i == idx) Ui.BG else Ui.TEXT)
        }
    }

    private fun render(state: AppState) {
        hzButton.text = "${state.sendHz} Hz"
        val btOk = state.bt == BtStatus.CONNECTED
        btText.text = when {
            btOk -> "已连接 · ${state.btDeviceName.ifBlank { state.btMac }}"
            else -> state.bt.label
        }
        btText.setTextColor(if (btOk) Ui.OK else Ui.WARN)
        statsText.text = "实测频率    ${String.format("%.1f", state.actualHz)} Hz\n" +
            "目标频率    ${state.sendHz} Hz\n" +
            "累计帧数    ${state.framesSent}\n" +
            "写失败      ${state.writeErrors}\n" +
            "蓝牙状态    ${state.bt.label}"
    }
}
