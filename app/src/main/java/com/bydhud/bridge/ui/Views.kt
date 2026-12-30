package com.bydhud.bridge.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import com.bydhud.bridge.core.Palette
import com.bydhud.bridge.core.ThemeManager

/** 夜航 / 日光双主题 token：单一琥珀焦点 + 细刻线分区，随主题切换实时换档。 */
object Ui {
    fun dp(ctx: Context, v: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics
    ).toInt()

    fun palette(): Palette = ThemeManager.palette()
    val BG get() = palette().bg
    val PANEL get() = palette().panel
    val CARD get() = palette().panel
    val CARD_ALT get() = palette().alt
    val LINE get() = palette().line
    val ACCENT get() = palette().accent
    val TEXT get() = palette().text
    val MUTED get() = palette().muted
    val OK get() = palette().ok
    val WARN get() = palette().warn
    val BAD get() = palette().bad
    val BG_BOTTOM get() = palette().bgBottom
    val HERO_TOP get() = palette().heroTop
    val HERO_BOTTOM get() = palette().heroBottom
    val CARD_TOP get() = palette().cardTop
    val CARD_BOTTOM get() = palette().cardBottom
    val ON_ACCENT get() = palette().onAccent

    /** 圆角渐变面板：用于主交互卡片、胶囊按钮与状态条。 */
    fun rounded(
        ctx: Context,
        radiusDp: Float,
        top: Int,
        bottom: Int = top,
        stroke: Int = Color.TRANSPARENT,
        strokeDp: Float = 0f
    ): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom)
    ).apply {
        cornerRadius = dp(ctx, radiusDp).toFloat()
        if (strokeDp > 0f) setStroke(dp(ctx, strokeDp).coerceAtLeast(1), stroke)
    }

    /** 页面背景：顶部到底部的低对比渐变，避免大面积纯色发平。 */
    fun pageBackground(ctx: Context): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(BG, BG_BOTTOM))

    /** 顶部胶囊按钮：带按压缩放/变淡反馈。 */
    fun pillButton(ctx: Context, label: String, accent: Boolean = false, action: () -> Unit): TextView =
        text(ctx, label, 12f, if (accent) ON_ACCENT else TEXT, bold = accent, gravity = Gravity.CENTER).apply {
            setPadding(dp(ctx, 12f), dp(ctx, 8f), dp(ctx, 12f), dp(ctx, 8f))
            background = if (accent) {
                rounded(ctx, 13f, ACCENT, ACCENT, stroke = ACCENT, strokeDp = 1f)
            } else {
                rounded(ctx, 13f, CARD_TOP, CARD_BOTTOM, stroke = LINE, strokeDp = 1f)
            }
            isClickable = true
            isFocusable = true
            setOnTouchListener { v, e ->
                when (e.action) {
                    android.view.MotionEvent.ACTION_DOWN -> v.alpha = 0.72f
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL -> v.alpha = 1f
                }
                false
            }
            setOnClickListener { runCatching(action) }
        }

    /** 状态胶囊：圆角表面 + 圆点 + 文本。返回容器与文本视图。 */
    fun statusPill(ctx: Context): Pair<LinearLayout, TextView> {
        val box = linear(ctx, false, Gravity.CENTER_VERTICAL).apply {
            background = rounded(ctx, 20f, CARD_TOP, CARD_BOTTOM, stroke = LINE, strokeDp = 1f)
            setPadding(dp(ctx, 10f), dp(ctx, 6f), dp(ctx, 13f), dp(ctx, 6f))
        }
        return box to text(ctx, "", 11.5f, MUTED)
    }

    fun dotView(ctx: Context, color: Int, sizeDp: Float = 8f): android.view.View =
        android.view.View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, sizeDp), dp(ctx, sizeDp))
        }

    fun setDotColor(view: android.view.View, color: Int) {
        (view.background as? GradientDrawable)?.let {
            it.setColor(color)
            view.invalidate()
        }
    }

    fun linear(ctx: Context, vertical: Boolean = true, gravity: Int = Gravity.TOP): LinearLayout =
        LinearLayout(ctx).apply {
            orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            this.gravity = gravity
        }

    fun addSpaced(parent: LinearLayout, child: android.view.View, gapDp: Float = 10f) {
        if (parent.childCount > 0) {
            val sp = Space(parent.context)
            sp.layoutParams = LinearLayout.LayoutParams(dp(parent.context, gapDp), 1)
            parent.addView(sp)
        }
        parent.addView(child)
    }

    fun text(
        ctx: Context, value: String, sizeSp: Float = 14f, color: Int = TEXT,
        bold: Boolean = false, gravity: Int = Gravity.START, mono: Boolean = false
    ): TextView = TextView(ctx).apply {
        this.text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (mono) typeface = Typeface.MONOSPACE
        else if (bold) setTypeface(Typeface.DEFAULT_BOLD)
        this.gravity = gravity
    }

    fun hairline(ctx: Context, vertical: Boolean = false, color: Int = LINE): android.view.View =
        android.view.View(ctx).apply {
            setBackgroundColor(color)
            layoutParams = if (vertical) {
                LinearLayout.LayoutParams(dp(ctx, 1f), ViewGroup.LayoutParams.MATCH_PARENT)
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1f))
            }
        }

    fun card(ctx: Context, padDp: Float = 14f): LinearLayout =
        linear(ctx, true).apply {
            setBackgroundColor(CARD)
            val p = dp(ctx, padDp)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(ctx, 8f)) }
        }

    fun button(ctx: Context, label: String, accent: Boolean = false, action: () -> Unit): Button =
        Button(ctx).apply {
            this.text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(if (accent) BG else TEXT)
            setPadding(dp(ctx, 12f), dp(ctx, 10f), dp(ctx, 12f), dp(ctx, 10f))
            background = GradientDrawable().apply {
                setColor(if (accent) ACCENT else CARD_ALT)
                setStroke(dp(ctx, 1f), if (accent) ACCENT else LINE)
                cornerRadius = dp(ctx, 2f).toFloat()
            }
            setOnClickListener { runCatching(action) }
        }

    fun edit(ctx: Context, hint: String, value: String = ""): EditText =
        EditText(ctx).apply {
            this.hint = hint
            setText(value)
            setTextColor(TEXT)
            setHintTextColor(MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            inputType = InputType.TYPE_CLASS_TEXT
            setBackgroundColor(CARD_ALT)
            setPadding(dp(ctx, 10f), dp(ctx, 8f), dp(ctx, 10f), dp(ctx, 8f))
        }

    fun chip(ctx: Context, value: String = "--"): TextView =
        text(ctx, value, 11f, TEXT, true, Gravity.CENTER).apply {
            background = GradientDrawable().apply {
                setColor(CARD_ALT)
                setStroke(dp(ctx, 1f), LINE)
                cornerRadius = dp(ctx, 2f).toFloat()
            }
            val p = dp(ctx, 5f)
            setPadding(p * 2, p, p * 2, p)
        }

    fun statusColor(ok: Boolean, warn: Boolean = false): Int =
        if (ok) OK else if (warn) WARN else BAD

    /** 横屏弹窗：限制为屏幕宽度的 82% 且最大 1000dp，高度不超过 86%。 */
    fun showDialog(builder: AlertDialog.Builder): AlertDialog {
        val dialog = builder.show()
        val dm = dialog.context.resources.displayMetrics
        val w = (dm.widthPixels * 0.82f).toInt().coerceAtMost(dp(dialog.context, 1000f))
        val h = (dm.heightPixels * 0.86f).toInt()
        runCatching { dialog.window?.setLayout(w, h) }
        return dialog
    }
}

/** 右侧行式指标：标签与等宽大数字同一行，底部一条细刻线。 */
class MetricView(ctx: Context, private val label: String, private val unit: String) : LinearLayout(ctx) {
    private val valueView: TextView

    init {
        orientation = VERTICAL
        setBackgroundColor(Ui.PANEL)
        val p = Ui.dp(ctx, 12f)
        setPadding(p, p, p, p)
        val row = Ui.linear(ctx, false, Gravity.CENTER_VERTICAL)
        row.addView(Ui.text(ctx, label, 12f, Ui.MUTED, false))
        row.addView(Space(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1).apply { weight = 1f }
        })
        valueView = Ui.text(ctx, "暂无信息", 42f, Ui.MUTED, false, Gravity.END, mono = true)
        row.addView(valueView)
        if (unit.isNotBlank()) {
            row.addView(Ui.text(ctx, unit, 12f, Ui.MUTED, false, Gravity.END).apply {
                setPadding(Ui.dp(ctx, 6f), Ui.dp(ctx, 8f), 0, 0)
            })
        }
        addView(row)
    }

    private var lastValue: String? = null
    private var lastValid: Boolean? = null

    fun set(value: String, valid: Boolean) {
        if (value == lastValue && valid == lastValid) return
        lastValue = value
        lastValid = valid
        valueView.text = if (valid) value else "暂无信息"
        valueView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP, if (valid) 42f else 24f
        )
        valueView.setTextColor(if (valid) Ui.TEXT else Ui.MUTED)
    }
}


/** 电量/进度迷你条：圆角轨道 + 圆角填充，随主题取色。 */
class MiniBarView(ctx: Context) : android.view.View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var progress = 0f
    private var valid = false

    fun setProgress(v: Float, ok: Boolean) {
        val p = if (ok) v.coerceIn(0f, 1f) else 0f
        if (p == progress && ok == valid) return
        progress = p
        valid = ok
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f
        paint.color = Ui.LINE
        canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)
        if (!valid || progress <= 0f) return
        val fw = (w * progress).coerceAtLeast(h)
        paint.color = Ui.ACCENT
        canvas.drawRoundRect(0f, 0f, fw, h, r, r, paint)
    }
}
