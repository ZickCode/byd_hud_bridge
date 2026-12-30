package com.bydhud.esp32sim

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.min

/** 手机端 ESP32 模拟器：以 SPP 服务端接收车机座舱发来的实时车况并模拟 HUD 显示。 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // 夜航仪表 token（与车机端一致）
    private val bg = 0xFF0A0F14.toInt()
    private val panel = 0xFF111A22.toInt()
    private val alt = 0xFF17232D.toInt()
    private val line = 0xFF24333F.toInt()
    private val accent = 0xFFFFB53D.toInt()
    private val fg = 0xFFEDF3F7.toInt()
    private val muted = 0xFF9FB2C2.toInt()
    private val ok = 0xFF3FD1AE.toInt()
    private val warn = 0xFFFFCE7A.toInt()
    private val bad = 0xFFFF6A5E.toInt()

    private lateinit var linkDot: View
    private lateinit var linkText: TextView
    private lateinit var speedView: TextView
    private lateinit var unitView: TextView
    private lateinit var unitSpacer: View
    private lateinit var sourceView: TextView
    private lateinit var gearView: TextView
    private lateinit var socView: TextView
    private lateinit var rangeView: TextView
    private lateinit var diagView: TextView
    private lateinit var listenButton: TextView
    private var baseSpeedPx = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.statusBarColor = bg
        window.navigationBarColor = bg
        requestPermissionsCompat()
        buildUi()
        // 不自动启动前台服务：由「开启接听」按钮控制，避免 App 一打开就常驻后台
        scope.launch {
            while (isActive) {
                render(SimStore.state.value)
                delay(100L)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun dp(v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics
    ).toInt()

    /** 单位 "km/h" 的完整宽度（含左右 padding），用于给数字左侧垫等宽占位。 */
    private fun unitWidthPx(): Int =
        (unitView.paint.measureText("km/h") + dp(14f)).toInt().coerceAtLeast(dp(48f))

    private fun lin(ctx: Context, vertical: Boolean, gravity: Int = Gravity.TOP) =
        LinearLayout(ctx).apply {
            orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            this.gravity = gravity
        }

    private fun txt(ctx: Context, value: String, sizeSp: Float, color: Int,
                    bold: Boolean = false, gravity: Int = Gravity.START, mono: Boolean = false) =
        TextView(ctx).apply {
            this.text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(color)
            if (mono) typeface = Typeface.MONOSPACE else if (bold) setTypeface(Typeface.DEFAULT_BOLD)
            this.gravity = gravity
        }

    private fun spaced(parent: LinearLayout, child: View, gapDp: Float = 8f) {
        if (parent.childCount > 0) {
            parent.addView(Space(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(gapDp), 1)
            })
        }
        parent.addView(child)
    }

    private fun hair() = View(this).apply {
        setBackgroundColor(line)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f))
    }

    private fun btn(label: String, primary: Boolean = false, action: () -> Unit) =
        TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(if (primary) bg else fg)
            gravity = Gravity.CENTER
            val p = dp(10f)
            setPadding(dp(14f), p, dp(14f), p)
            background = GradientDrawable().apply {
                setColor(if (primary) accent else alt)
                setStroke(dp(1f), if (primary) accent else line)
                cornerRadius = dp(2f).toFloat()
            }
            setOnClickListener { runCatching(action) }
        }

    private fun buildUi() {
        val p = dp(14f)
        val root = lin(this, true).apply {
            setBackgroundColor(bg)
            setPadding(p, p, p, p)
        }

        val band = lin(this, false, Gravity.CENTER_VERTICAL)
        band.addView(txt(this, "ESP32 模拟器", 16f, fg, true))
        band.addView(Space(this).apply { layoutParams = LinearLayout.LayoutParams(dp(20f), 1) })
        linkDot = View(this).apply {
            background = GradientDrawable().apply { setColor(muted); cornerRadius = dp(4f).toFloat() }
            layoutParams = LinearLayout.LayoutParams(dp(8f), dp(8f))
        }
        linkText = txt(this, "初始化中", 12f, muted)
        spaced(band, linkDot, 0f)
        spaced(band, linkText, 6f)
        band.addView(Space(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1).apply { weight = 1f } })
        listenButton = btn("开启接听", primary = true) { toggleListening() }
        spaced(band, listenButton, 6f)
        spaced(band, btn("允许被发现") { makeDiscoverable() }, 6f)
        spaced(band, btn("重启监听") {
            if (SimService.instance == null) startListening() else SimService.instance?.restartListener()
        }, 6f)
        spaced(band, btn("清空统计") { SimService.instance?.resetStats() }, 6f)
        root.addView(band)
        root.addView(Space(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(10f)) })
        root.addView(hair())
        root.addView(txt(this, "点「允许被发现」后，在车机 App「设备」→「扫描设备」中连接本手机", 12f, muted)
            .apply { setPadding(0, dp(8f), 0, dp(8f)) })

        val body = lin(this, false)
        val speedPane = lin(this, true, Gravity.CENTER).apply { setBackgroundColor(panel) }
        val readout = lin(this, false, Gravity.BOTTOM)
        speedView = TextView(this).apply {
            text = "--"
            typeface = Typeface.MONOSPACE
            setIncludeFontPadding(false)
            gravity = Gravity.CENTER_VERTICAL
        }
        unitView = txt(this, "km/h", 26f, muted, gravity = Gravity.CENTER_VERTICAL).apply {
            setIncludeFontPadding(false)
            setPadding(dp(8f), 0, 0, dp(6f))
        }
        // 数字相对面板居中、单位在数字右侧：
        // 左侧垫一个与单位等宽的 Space，[Space][数字][单位] 整体居中时，
        // 数字自身的中心正好落在面板中心（旧实现是整体居中，数字被单位挤偏左）。
        unitSpacer = Space(this).apply {
            layoutParams = LinearLayout.LayoutParams(unitWidthPx(), 1)
        }
        readout.addView(unitSpacer)
        readout.addView(speedView)
        readout.addView(unitView)
        speedPane.addView(readout)
        sourceView = txt(this, "", 12f, muted, gravity = Gravity.CENTER)
        speedPane.addView(sourceView.apply { setPadding(0, dp(18f), 0, 0) })
        body.addView(speedPane, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.45f))

        val right = lin(this, true).apply { setBackgroundColor(panel) }

        gearView = metricRow(right, "挡位")
        right.addView(hair())
        socView = metricRow(right, "剩余电量")
        right.addView(hair())
        rangeView = metricRow(right, "剩余里程")
        right.addView(hair())
        diagView = txt(this, "", 12f, muted, mono = true).apply {
            setLineSpacing(dp(4f).toFloat(), 1f)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
        }
        right.addView(diagView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f
        ))
        body.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            .apply { setMargins(dp(1f), 0, 0, 0) })

        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            .apply { setMargins(0, dp(10f), 0, 0) })
        setContentView(root)
        speedPane.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (baseSpeedPx == 0f && speedPane.width > 0 && speedPane.height > 0) {
                    // 一位小数后最长 5 个字符（如 "188.8"），等宽字体约 0.6em/字符；
                    // 左右各留一个单位宽度（左侧占位 + 右侧单位）
                    val usableW = (speedPane.width - dp(48f) - 2 * unitWidthPx()).coerceAtLeast(120)
                    val usableH = (speedPane.height - dp(48f)).coerceAtLeast(80)
                    baseSpeedPx = min(usableW / 3.0f, usableH * 0.52f)
                        .coerceIn(dp(56f).toFloat(), dp(168f).toFloat())
                    speedPane.viewTreeObserver.removeOnPreDrawListener(this)
                }
                return true
            }
        })
    }

    private fun metricRow(parent: LinearLayout, label: String): TextView {
        val row = lin(this, false, Gravity.CENTER_VERTICAL).apply {
            setBackgroundColor(panel)
            // 左右 12dp，上下 6dp：把尽可能多的行高留给数字
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
        }
        row.addView(txt(this, label, 12f, muted).apply {
            maxWidth = dp(96f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(Space(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1).apply { weight = 1f } })
        val value = txt(this, "--", 40f, muted, gravity = Gravity.CENTER_VERTICAL or Gravity.END, mono = true).apply {
            // 关键修复：旧实现数值是 wrap_content 高度，父行按 weight 分到的高度只有 ~30dp，
            // 而 40sp 数字需要 ~48dp，TextView 被压扁后父容器 clipToPadding 把上下裁掉，
            // 看起来就是"数值被挡住"。改为 MATCH_PARENT 高度 + 自动字号（API 26+），
            // 行高不够时字号自动缩小，保证始终完整显示。
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { minWidth = dp(64f) }
            includeFontPadding = false
            setAutoSizeTextTypeUniformWithConfiguration(14, 40, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        row.addView(value)
        parent.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return value
    }

    private fun render(s: SimState) {
        val label = if (SimService.instance != null) "关闭接听" else "开启接听"
        if (listenButton.text.toString() != label) listenButton.text = label
        val color = when (s.link) {
            LinkState.CONNECTED -> ok
            LinkState.LISTENING -> warn
            LinkState.STOPPED -> muted
            LinkState.OFF, LinkState.NO_PERMISSION, LinkState.ERROR -> bad
        }
        linkDot.setBackgroundColor(color)
        linkText.setTextColor(color)
        linkText.text = s.link.label + if (s.detail.isNotBlank() && s.link != LinkState.CONNECTED) " · ${s.detail}" else ""

        // 300ms 无有效帧即清空 HUD，防止显示过期车速
        val fresh = s.telemetry.valid && s.lastFrameMs > 0 && System.currentTimeMillis() - s.lastFrameMs <= 300L
        if (baseSpeedPx > 0f) {
            if (fresh) {
                val v = s.telemetry.speedKmh
                speedView.text = String.format("%.1f", v)
                speedView.setTextSize(TypedValue.COMPLEX_UNIT_PX, baseSpeedPx)
                speedView.setTextColor(accent)
                speedView.typeface = Typeface.MONOSPACE
                unitView.visibility = View.VISIBLE
                unitSpacer.visibility = View.VISIBLE
                sourceView.text = (if (s.telemetry.fromTest) "测试通道" else "车机实时数据") +
                    "  ·  seq ${s.telemetry.seq}"
            } else {
                speedView.text = "--"
                speedView.setTextSize(TypedValue.COMPLEX_UNIT_PX, (baseSpeedPx * 0.9f))
                speedView.setTextColor(muted)
                speedView.typeface = Typeface.MONOSPACE
                unitView.visibility = View.GONE
                unitSpacer.visibility = View.GONE
                sourceView.text = if (s.link == LinkState.CONNECTED) "等待有效帧…" else "等待车机连接"
            }
        }
        if (fresh) {
            gearView.text = s.telemetry.gearText()
            socView.text = if (s.telemetry.soc <= 100) "${s.telemetry.soc}" else "--"
            rangeView.text = if (s.telemetry.rangeKm <= 1500) "${s.telemetry.rangeKm}" else "--"
            gearView.setTextColor(fg); socView.setTextColor(fg); rangeView.setTextColor(fg)
        } else {
            gearView.text = "--"; socView.text = "--"; rangeView.text = "--"
            gearView.setTextColor(muted); socView.setTextColor(muted); rangeView.setTextColor(muted)
        }

        val hz = if (fresh) s.measuredHz else 0f
        val age = if (s.lastFrameMs > 0) System.currentTimeMillis() - s.lastFrameMs else -1
        diagView.text = buildString {
            append("实测频率  ").append(String.format("%.1f Hz", hz)).append('\n')
            append("有效帧    ").append(s.validFrames).append('\n')
            append("无效帧    ").append(s.invalidFrames).append('\n')
            append("CRC 错误  ").append(s.crcErrors).append('\n')
            append("丢帧      ").append(s.lostFrames).append('\n')
            append("连接信息  ").append(s.detail.ifBlank { "未连接" }).append('\n')
            append("最后接收  ").append(if (age < 0) "--" else "${age}ms 前")
        }
    }

    /** 开启/关闭 SPP 监听。关闭时 stopService 会同时移除前台通知，不再常驻后台。 */
    private fun toggleListening() {
        if (SimService.instance != null) {
            stopService(Intent(this, SimService::class.java))
        } else {
            startListening()
        }
    }

    private fun startListening() {
        runCatching {
            ContextCompat.startForegroundService(this, Intent(this, SimService::class.java))
        }.onFailure {
            Toast.makeText(this, "启动监听失败：${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun makeDiscoverable() {
        // 先确保监听已开启，否则车机连不上
        if (SimService.instance == null) startListening()
        // 只请求系统"允许被发现"对话框；不再修改手机蓝牙名称，
        // 车机端会按手机的实际蓝牙名称显示。
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, "无法请求被发现：${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestPermissionsCompat() {
        val perms = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS)
        } else if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            arrayOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
        }
        val missing = perms.filter { checkCallingOrSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) runCatching { requestPermissions(missing.toTypedArray(), 1001) }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        SimService.instance?.restartListener()
    }
}
