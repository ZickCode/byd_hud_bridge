package com.bydhud.bridge.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * 车速主读数：大号等宽数字 + 右侧小一号单位，基线对齐。
 * 刻意不做圆形仪表盘——驾驶时只需要一眼读到数字。
 *
 * v1.7.10 起改为 Canvas 直接绘制：不再依赖 TextView 的测量/字号回调，
 * 避免部分车机固件上大字号 TextView 只显示单位不显示数字（例如车速为 0 时空白）的问题。
 * v1.8.1 起支持 padding，便于放进圆角主面板与档位徽标共存。
 */
class SpeedReadoutView @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null
) : View(ctx, attrs) {
    private val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT
        textAlign = Paint.Align.LEFT
    }

    private var speedKmh = 0f
    private var valid = false

    fun setSpeed(value: Float, fresh: Boolean) {
        val v = if (value.isNaN() || value.isInfinite()) 0f else value.coerceIn(0f, 300f)
        if (v == speedKmh && fresh == valid) return
        speedKmh = v
        valid = fresh
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pal = Ui.palette()
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padL = paddingLeft.toFloat() + Ui.dp(context, 8f)
        val padR = paddingRight.toFloat() + Ui.dp(context, 8f)
        val padT = paddingTop.toFloat() + Ui.dp(context, 8f)
        val padB = paddingBottom.toFloat() + Ui.dp(context, 8f)
        val availW = (w - padL - padR).coerceAtLeast(1f)
        val availH = (h - padT - padB).coerceAtLeast(1f)
        val centerX = padL + availW / 2f
        val centerY = padT + availH / 2f

        if (!valid) {
            val text = "暂无信息"
            unitPaint.typeface = Typeface.DEFAULT
            unitPaint.textAlign = Paint.Align.CENTER
            unitPaint.color = pal.muted
            unitPaint.textSize = min(availW / 5.2f, availH * 0.18f)
                .coerceIn(Ui.dp(context, 18f).toFloat(), Ui.dp(context, 40f).toFloat())
            val fm = unitPaint.fontMetrics
            val baseline = centerY - (fm.ascent + fm.descent) / 2f
            canvas.drawText(text, centerX, baseline, unitPaint)
            return
        }

        // 车速保留一位小数：帧协议本身就是 0.1 km/h 分辨率
        val text = String.format(Locale.US, "%.1f", speedKmh)
        val unit = "km/h"
        val gap = Ui.dp(context, 8f).toFloat()

        // 以 100px 为基准量一次宽度/高度，再按可用空间等比缩放
        numPaint.textSize = 100f
        unitPaint.textSize = 100f * UNIT_RATIO
        val numW100 = numPaint.measureText(text)
        val unitW100 = unitPaint.measureText(unit)
        val totalW100 = numW100 + gap + unitW100
        val fm100 = numPaint.fontMetrics
        val height100 = max(fm100.descent - fm100.ascent, 1f)

        val byWidth = availW * 100f / max(totalW100, 1f)
        val byHeight = availH * 100f / height100
        val numSize = min(byWidth, byHeight)
            .coerceIn(Ui.dp(context, 40f).toFloat(), Ui.dp(context, 172f).toFloat())

        numPaint.textSize = numSize
        unitPaint.textSize = numSize * UNIT_RATIO
        numPaint.color = pal.accent
        unitPaint.color = pal.muted
        numPaint.textAlign = Paint.Align.LEFT
        unitPaint.textAlign = Paint.Align.LEFT

        val numW = numPaint.measureText(text)

        // 数字自身相对视图中心居中，单位固定画在数字右侧。
        // 旧实现把 [数字+单位] 当一个整体居中，数字会被单位挤偏左。
        val numStartX = centerX - numW / 2f

        val fm = numPaint.fontMetrics
        val baseline = centerY - (fm.ascent + fm.descent) / 2f

        canvas.drawText(text, numStartX, baseline, numPaint)
        canvas.drawText(unit, numStartX + numW + gap, baseline, unitPaint)
    }

    companion object {
        private const val UNIT_RATIO = 0.25f
    }
}
