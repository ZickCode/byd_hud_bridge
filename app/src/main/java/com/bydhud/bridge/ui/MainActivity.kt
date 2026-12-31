package com.bydhud.bridge.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import com.bydhud.bridge.App
import com.bydhud.bridge.core.AdbStatus
import com.bydhud.bridge.core.AppState
import com.bydhud.bridge.core.BtStatus
import com.bydhud.bridge.core.Logs
import com.bydhud.bridge.core.MetricDef
import com.bydhud.bridge.core.MetricLibrary
import com.bydhud.bridge.core.RuntimeState
import com.bydhud.bridge.core.ThemeManager
import com.bydhud.bridge.core.VehicleData
import com.bydhud.bridge.core.collectStateThrottled
import com.bydhud.bridge.service.TelemetryService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * 车况主界面（横屏 HUD 布局）：
 *  - 顶部：品牌 + ADB / 蓝牙状态胶囊 + 功能入口；
 *  - 左侧主面板：车速大读数（单位随行）+ 右上角挡位徽标 + 底部电量/续航条；
 *  - 右侧：用户在「设置」里勾选的数据，以双列卡片实时呈现。
 */
class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateJob: Job? = null

    private lateinit var adbDot: View
    private lateinit var adbText: TextView
    private lateinit var btDot: View
    private lateinit var btText: TextView
    private lateinit var warningText: TextView
    private lateinit var dial: SpeedReadoutView
    private lateinit var gearBadge: LinearLayout
    private lateinit var gearText: TextView
    private lateinit var socValue: TextView
    private lateinit var rangeValue: TextView
    private lateinit var socBar: MiniBarView
    private lateinit var cardsScroll: ScrollView
    private lateinit var cardsContainer: LinearLayout
    private lateinit var cardsHeader: TextView

    private val cardValues = HashMap<String, TextView>()
    private val cardValidity = HashMap<String, Boolean>()
    private var lastSelectedMetrics: List<String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        ThemeManager.applyWindow(this)
        val ctx: android.content.Context = this
        requestBtPermissions()
        TelemetryService.start(ctx)
        buildUi(ctx)
    }

    override fun onStart() {
        super.onStart()
        RuntimeState.uiVisible = true
        stateJob?.cancel()
        stateJob = uiScope.collectStateThrottled { render(it) }
    }

    override fun onStop() {
        super.onStop()
        RuntimeState.uiVisible = false
        stateJob?.cancel()
        stateJob = null
    }

    override fun onResume() {
        super.onResume()
        // 从测试通道返回主界面时强制回到车机通道
        TelemetryService.testChannelActive = false
    }

    override fun onDestroy() {
        stateJob?.cancel()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun buildUi(ctx: android.content.Context) {
        val root = Ui.linear(ctx, true).apply {
            background = Ui.pageBackground(ctx)
            setPadding(Ui.dp(ctx, 16f), Ui.dp(ctx, 12f), Ui.dp(ctx, 16f), Ui.dp(ctx, 12f))
        }

        // ── 顶部状态带 ──
        val band = Ui.linear(ctx, false, Gravity.CENTER_VERTICAL)

        val mark = View(ctx).apply {
            background = Ui.rounded(ctx, 2f, Ui.ACCENT, Ui.ACCENT)
            layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 4f), Ui.dp(ctx, 20f))
        }
        band.addView(mark)
        band.addView(Ui.text(ctx, "BYD HUD Bridge", 17f, Ui.TEXT, true).apply {
            setPadding(Ui.dp(ctx, 10f), 0, 0, 0)
        })
        band.addView(Ui.text(ctx, "v${com.bydhud.bridge.BuildConfig.VERSION_NAME}", 10f, Ui.MUTED).apply {
            setPadding(Ui.dp(ctx, 6f), Ui.dp(ctx, 5f), 0, 0)
        })

        band.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 20f), 1)
        })

        val adbPill = Ui.statusPill(ctx)
        adbDot = Ui.dotView(ctx, Ui.MUTED, 7f)
        adbText = adbPill.second
        adbPill.first.addView(adbDot)
        adbPill.first.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 7f), 1)
        })
        adbPill.first.addView(adbText)
        band.addView(adbPill.first)

        band.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 10f), 1)
        })

        val btPill = Ui.statusPill(ctx)
        btDot = Ui.dotView(ctx, Ui.MUTED, 7f)
        btText = btPill.second
        btPill.first.addView(btDot)
        btPill.first.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 7f), 1)
        })
        btPill.first.addView(btText)
        band.addView(btPill.first)

        band.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1).apply { weight = 1f }
        })

        Ui.addSpaced(band, Ui.pillButton(ctx, "设置") { SettingsDialog(ctx).show() }, 6f)
        Ui.addSpaced(band, Ui.pillButton(ctx, "设备") {
            TelemetryService.instance?.btLink?.let { BtDeviceDialog(ctx, it).show() }
        }, 6f)
        Ui.addSpaced(band, Ui.pillButton(ctx, "诊断") { DiagnosticsDialog(ctx).show() }, 6f)
        Ui.addSpaced(band, Ui.pillButton(ctx, "主题 · ${ThemeManager.label}") {
            ThemeManager.toggle()
            recreate()
        }, 6f)
        Ui.addSpaced(band, Ui.pillButton(ctx, "测试通道", accent = true) {
            startActivity(Intent(ctx, TestChannelActivity::class.java))
        }, 8f)
        root.addView(band)

        // 告警条：仅在有异常时显示，不占用常态空间
        warningText = Ui.text(ctx, "", 12f, Ui.WARN).apply {
            setPadding(Ui.dp(ctx, 12f), Ui.dp(ctx, 8f), Ui.dp(ctx, 12f), Ui.dp(ctx, 8f))
            val tint = (Ui.WARN and 0x00FFFFFF) or 0x1F000000
            background = Ui.rounded(ctx, 12f, tint, tint, stroke = (Ui.WARN and 0x00FFFFFF) or 0x55000000, strokeDp = 1f)
            visibility = View.GONE
        }
        root.addView(warningText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, Ui.dp(ctx, 10f), 0, 0) })

        // ── 主体：左侧主面板 + 右侧数据卡片 ──
        val body = Ui.linear(ctx, false)
        body.addView(buildHero(ctx), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.42f))
        body.addView(buildCardsColumn(ctx), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            setMargins(Ui.dp(ctx, 12f), 0, 0, 0)
        })

        root.addView(body, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { setMargins(0, Ui.dp(ctx, 12f), 0, 0) })

        setContentView(root)
    }

    /** 左侧主面板：车速 + 单位 + 挡位徽标 + 电量/续航条。 */
    private fun buildHero(ctx: android.content.Context): LinearLayout {
        val hero = Ui.linear(ctx, true).apply {
            background = Ui.rounded(ctx, 24f, Ui.HERO_TOP, Ui.HERO_BOTTOM, stroke = Ui.LINE, strokeDp = 1f)
            clipToOutline = true
            setPadding(Ui.dp(ctx, 14f), Ui.dp(ctx, 12f), Ui.dp(ctx, 14f), Ui.dp(ctx, 14f))
        }

        // 上部舞台：车速居中，车速标签左上，挡位徽标右上
        val stage = FrameLayout(ctx)
        // 左右对称留白 84dp（+ 内部 8dp）：既保持车速居中，又确保三位数大字不会侵入右上角挡位徽标
        dial = SpeedReadoutView(ctx).apply {
            setPadding(Ui.dp(ctx, 84f), 0, Ui.dp(ctx, 84f), 0)
        }
        stage.addView(dial, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))

        val speedTag = Ui.linear(ctx, true).apply {
            setPadding(Ui.dp(ctx, 8f), Ui.dp(ctx, 8f), 0, 0)
        }
        speedTag.addView(Ui.text(ctx, "车速", 13f, Ui.TEXT, true))
        speedTag.addView(Ui.text(ctx, "SPEED", 9f, Ui.MUTED).apply {
            setPadding(0, Ui.dp(ctx, 2f), 0, 0)
        })
        stage.addView(speedTag, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.TOP
        ))

        gearBadge = Ui.linear(ctx, true, Gravity.CENTER).apply {
            background = Ui.rounded(ctx, 20f, Ui.CARD_TOP, Ui.CARD_BOTTOM, stroke = Ui.LINE, strokeDp = 1f)
            setPadding(Ui.dp(ctx, 6f), Ui.dp(ctx, 8f), Ui.dp(ctx, 6f), Ui.dp(ctx, 8f))
            minimumWidth = Ui.dp(ctx, 88f)
        }
        gearBadge.addView(Ui.text(ctx, "挡位", 10f, Ui.MUTED, false, Gravity.CENTER))
        gearText = Ui.text(ctx, "--", 40f, Ui.ACCENT, true, Gravity.CENTER, mono = true).apply {
            setPadding(0, Ui.dp(ctx, 2f), 0, 0)
        }
        gearBadge.addView(gearText)
        stage.addView(gearBadge, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.TOP
        ).apply { setMargins(0, Ui.dp(ctx, 4f), Ui.dp(ctx, 4f), 0) })

        hero.addView(stage, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // 底部条：剩余电量（含进度条）+ 剩余里程
        val strip = Ui.linear(ctx, false, Gravity.CENTER_VERTICAL).apply {
            background = Ui.rounded(ctx, 16f, Ui.CARD_BOTTOM, Ui.CARD_TOP, stroke = Ui.LINE, strokeDp = 1f)
            setPadding(Ui.dp(ctx, 16f), Ui.dp(ctx, 10f), Ui.dp(ctx, 16f), Ui.dp(ctx, 10f))
        }

        val socBox = Ui.linear(ctx, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        socBox.addView(Ui.text(ctx, "剩余电量", 11f, Ui.MUTED))
        val socRow = Ui.linear(ctx, false, Gravity.BOTTOM)
        socValue = Ui.text(ctx, "--", 27f, Ui.TEXT, true, mono = true)
        socRow.addView(socValue)
        socRow.addView(Ui.text(ctx, "%", 12f, Ui.MUTED).apply {
            setPadding(Ui.dp(ctx, 3f), 0, 0, Ui.dp(ctx, 4f))
        })
        socBox.addView(socRow)
        socBar = MiniBarView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(ctx, 5f)
            ).apply { setMargins(0, Ui.dp(ctx, 6f), Ui.dp(ctx, 8f), 0) }
        }
        socBox.addView(socBar)
        strip.addView(socBox)

        strip.addView(android.view.View(ctx).apply {
            setBackgroundColor(Ui.LINE)
            layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 1f), Ui.dp(ctx, 40f)).apply {
                setMargins(Ui.dp(ctx, 16f), 0, Ui.dp(ctx, 16f), 0)
            }
        })

        val rangeBox = Ui.linear(ctx, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        rangeBox.addView(Ui.text(ctx, "剩余里程", 11f, Ui.MUTED))
        val rangeRow = Ui.linear(ctx, false, Gravity.BOTTOM)
        rangeValue = Ui.text(ctx, "--", 27f, Ui.TEXT, true, mono = true)
        rangeRow.addView(rangeValue)
        rangeRow.addView(Ui.text(ctx, "km", 12f, Ui.MUTED).apply {
            setPadding(Ui.dp(ctx, 4f), 0, 0, Ui.dp(ctx, 4f))
        })
        rangeBox.addView(rangeRow)
        strip.addView(rangeBox)

        hero.addView(strip, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, Ui.dp(ctx, 10f), 0, 0) })

        return hero
    }

    /** 右侧：勾选的数据以双列卡片展示，可纵向滚动。 */
    private fun buildCardsColumn(ctx: android.content.Context): LinearLayout {
        val col = Ui.linear(ctx, true)

        val header = Ui.linear(ctx, false, Gravity.CENTER_VERTICAL)
        header.addView(Ui.text(ctx, "数据卡片", 14f, Ui.TEXT, true))
        cardsHeader = Ui.text(ctx, "", 11f, Ui.MUTED).apply {
            setPadding(Ui.dp(ctx, 8f), Ui.dp(ctx, 2f), 0, 0)
        }
        header.addView(cardsHeader)
        header.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1).apply { weight = 1f }
        })
        header.addView(Ui.text(ctx, "管理 ›", 12f, Ui.ACCENT, true, Gravity.END).apply {
            setPadding(Ui.dp(ctx, 8f), Ui.dp(ctx, 4f), Ui.dp(ctx, 2f), Ui.dp(ctx, 4f))
            setOnClickListener { SettingsDialog(ctx).show() }
        })
        col.addView(header)

        cardsScroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        cardsContainer = Ui.linear(ctx, true).apply {
            setPadding(0, Ui.dp(ctx, 2f), 0, Ui.dp(ctx, 2f))
        }
        cardsScroll.addView(cardsContainer, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        col.addView(cardsScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { setMargins(0, Ui.dp(ctx, 8f), 0, 0) })

        return col
    }

    private fun rebuildCards(selected: List<String>) {
        cardsContainer.removeAllViews()
        cardValues.clear()
        cardValidity.clear()
        cardsHeader.text = if (selected.isEmpty()) "" else "${selected.size} 项"

        if (selected.isEmpty()) {
            val empty = Ui.linear(ctx = this, vertical = true, gravity = Gravity.CENTER).apply {
                background = Ui.rounded(this@MainActivity, 18f, Ui.CARD_TOP, Ui.CARD_BOTTOM, stroke = Ui.LINE, strokeDp = 1f)
                setPadding(Ui.dp(this@MainActivity, 20f), Ui.dp(this@MainActivity, 28f),
                    Ui.dp(this@MainActivity, 20f), Ui.dp(this@MainActivity, 28f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, Ui.dp(this@MainActivity, 4f), 0, 0) }
            }
            empty.addView(Ui.text(this, "还没有勾选首页数据", 14f, Ui.TEXT, true, Gravity.CENTER))
            empty.addView(Ui.text(this, "点击右上角「设置」，勾选想在这里看到的车辆字段", 11f, Ui.MUTED, false, Gravity.CENTER).apply {
                setPadding(0, Ui.dp(this@MainActivity, 8f), 0, 0)
            })
            cardsContainer.addView(empty)
            return
        }

        val defs = selected.mapNotNull { MetricLibrary.byKey[it] }
        val gap = Ui.dp(this, 10f)
        var i = 0
        while (i < defs.size) {
            val row = Ui.linear(this, false)
            val rowLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, gap) }
            val first = buildCard(defs[i])
            row.addView(first.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (i + 1 < defs.size) {
                row.addView(Space(this).apply {
                    layoutParams = LinearLayout.LayoutParams(gap, 1)
                })
                val second = buildCard(defs[i + 1])
                row.addView(second.first, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            } else {
                row.addView(Space(this).apply {
                    layoutParams = LinearLayout.LayoutParams(gap, 1)
                })
                row.addView(Space(this), LinearLayout.LayoutParams(0, 1, 1f))
            }
            cardsContainer.addView(row, rowLp)
            i += 2
        }
    }

    /** 单张数据卡片：左侧强调竖条 + 标签 + 大数值与小单位。 */
    private fun buildCard(def: MetricDef): Pair<LinearLayout, TextView> {
        val ctx = this
        val card = Ui.linear(ctx, true).apply {
            background = Ui.rounded(ctx, 16f, Ui.CARD_TOP, Ui.CARD_BOTTOM, stroke = Ui.LINE, strokeDp = 1f)
            setPadding(Ui.dp(ctx, 13f), Ui.dp(ctx, 12f), Ui.dp(ctx, 13f), Ui.dp(ctx, 12f))
            minimumHeight = Ui.dp(ctx, 94f)
        }
        val head = Ui.linear(ctx, false, Gravity.CENTER_VERTICAL)
        head.addView(View(ctx).apply {
            background = Ui.rounded(ctx, 2f, Ui.ACCENT, Ui.ACCENT)
            layoutParams = LinearLayout.LayoutParams(Ui.dp(ctx, 3f), Ui.dp(ctx, 13f))
        })
        head.addView(Ui.text(ctx, def.label, 11.5f, Ui.MUTED).apply {
            setPadding(Ui.dp(ctx, 8f), 0, 0, 0)
        })
        card.addView(head)
        card.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(1, Ui.dp(ctx, 10f))
        })

        val valueRow = Ui.linear(ctx, false, Gravity.BOTTOM)
        val valueView = Ui.text(ctx, "暂无信息", 14f, Ui.MUTED)
        valueRow.addView(valueView)
        if (def.unit.isNotBlank()) {
            valueRow.addView(Ui.text(ctx, def.unit, 11f, Ui.MUTED).apply {
                setPadding(Ui.dp(ctx, 4f), 0, 0, Ui.dp(ctx, 4f))
            })
        }
        card.addView(valueRow)
        cardValues[def.key] = valueView
        return card to valueView
    }

    private var lastAdbColor = -1
    private var lastAdbLabel: String? = null
    private var lastBtColor = -1
    private var lastBtLabel: String? = null
    private var lastWarning: String? = null
    private var lastGear: String? = null
    private var lastSoc: String? = null
    private var lastRange: String? = null

    private fun render(state: AppState) {
        val d = state.vehicle
        val fresh = VehicleData.isFresh(d)
        dial.setSpeed(d.speedKmh, fresh)

        val gear = if (fresh) VehicleData.gearName(d.gear) else "--"
        if (gear != lastGear) {
            lastGear = gear
            gearText.text = gear
            gearText.setTextColor(if (gear == "--") Ui.MUTED else Ui.ACCENT)
            gearText.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (gear == "--") 26f else 40f)
            gearBadge.alpha = if (gear == "--") 0.72f else 1f
        }

        val socText = if (fresh) String.format(java.util.Locale.US, "%.0f", d.socPct) else "--"
        if (socText != lastSoc) {
            lastSoc = socText
            socValue.text = socText
            socValue.setTextColor(if (fresh) Ui.TEXT else Ui.MUTED)
            socValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (fresh) 27f else 20f)
        }
        socBar.setProgress(d.socPct / 100f, fresh && d.socPct > 0f)

        val rangeText = if (fresh) String.format(java.util.Locale.US, "%.0f", d.rangeKm) else "--"
        if (rangeText != lastRange) {
            lastRange = rangeText
            rangeValue.text = rangeText
            rangeValue.setTextColor(if (fresh) Ui.TEXT else Ui.MUTED)
            rangeValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (fresh) 27f else 20f)
        }

        if (state.selectedMetrics != lastSelectedMetrics) {
            lastSelectedMetrics = state.selectedMetrics
            rebuildCards(state.selectedMetrics)
        }
        for ((key, view) in cardValues) {
            val def = MetricLibrary.byKey[key] ?: continue
            val v = if (fresh) state.extras[key] else null
            val text = if (v != null) def.format(v) else "暂无信息"
            if (view.text.toString() != text) view.text = text
            val wasValid = cardValidity[key]
            val nowValid = v != null
            if (wasValid != nowValid) {
                cardValidity[key] = nowValid
                view.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (nowValid) 27f else 13f)
                view.setTextColor(if (nowValid) Ui.TEXT else Ui.MUTED)
                view.typeface = if (nowValid) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }

        val adbOk = state.adb == AdbStatus.OK
        val adbColor = when (state.adb) {
            AdbStatus.OK -> Ui.OK
            AdbStatus.UNKNOWN, AdbStatus.CONNECTING, AdbStatus.FID_PENDING, AdbStatus.STARTING_HELPER -> Ui.WARN
            else -> Ui.BAD
        }
        if (adbColor != lastAdbColor) {
            lastAdbColor = adbColor
            Ui.setDotColor(adbDot, adbColor)
            adbText.setTextColor(adbColor)
        }
        if (state.adb.label != lastAdbLabel) {
            lastAdbLabel = state.adb.label
            adbText.text = state.adb.label
        }

        val btOk = state.bt == BtStatus.CONNECTED
        val btColor = if (btOk) Ui.OK else if (state.bt == BtStatus.CONNECTING) Ui.WARN else Ui.BAD
        val btLabel = state.bt.label + if (btOk && state.btDeviceName.isNotBlank()) " · ${state.btDeviceName}" else ""
        if (btColor != lastBtColor) {
            lastBtColor = btColor
            Ui.setDotColor(btDot, btColor)
            btText.setTextColor(btColor)
        }
        if (btLabel != lastBtLabel) {
            lastBtLabel = btLabel
            btText.text = btLabel
        }

        val warning = when {
            !adbOk -> "${state.adb.label}：车况暂无信息，已停止向 ESP32 发送旧读数${if (state.adbDetail.isNotBlank()) " · ${state.adbDetail}" else ""}"
            state.bt == BtStatus.NO_PERMISSION -> "请授予蓝牙（附近设备）权限后连接 ESP32"
            state.bt == BtStatus.NO_DEVICE -> "尚未绑定 ESP32，点右上角「设备」连接"
            else -> ""
        }
        if (warning != lastWarning) {
            lastWarning = warning
            warningText.text = warning
            warningText.visibility = if (warning.isBlank()) View.GONE else View.VISIBLE
        }
    }

    fun requestBtPermissions() {
        val perms = if (Build.VERSION.SDK_INT >= 31) {
            if (Build.VERSION.SDK_INT >= 33) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
            } else {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else {
            arrayOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN, Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = perms.filter {
            checkCallingOrSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            runCatching { requestPermissions(missing.toTypedArray(), 1001) }
                .onFailure { Logs.w("UI", "requestPermissions: ${it.message}") }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        TelemetryService.instance?.btLink?.reconnectNow()
    }
}
