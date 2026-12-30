package com.bydhud.bridge.testchannel

import com.bydhud.bridge.core.VehicleData
import android.os.SystemClock

/** 手机测试通道数据源：手动设定或自动扫频，帧格式与车机模式完全一致。 */
class TestSource {
    @Volatile var speedKmh: Float = 60f
    @Volatile var gear: Int = 3
    @Volatile var socPct: Float = 78f
    @Volatile var rangeKm: Float = 320f
    @Volatile var autoSweep: Boolean = false

    private var sweepStartMs = System.currentTimeMillis()

    fun poll(): VehicleData {
        if (autoSweep) {
            // 三角波 0 -> 120 -> 0 km/h，约 4 秒一个周期，用于观察 HUD 刷新与丢帧
            val periodMs = 4000L
            val phase = ((System.currentTimeMillis() - sweepStartMs) % periodMs).toFloat() / periodMs
            speedKmh = if (phase < 0.5f) phase * 2f * 120f else (1f - phase) * 2f * 120f
            gear = if (speedKmh < 1f) 0 else 3
        } else {
            sweepStartMs = System.currentTimeMillis()
        }
        return VehicleData(
            speedKmh = speedKmh,
            gear = gear,
            socPct = socPct,
            rangeKm = rangeKm,
            valid = true,
            timestampMs = SystemClock.elapsedRealtime(),
            source = VehicleData.Source.TEST
        )
    }
}
