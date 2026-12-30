package com.bydhud.bridge.core

import android.os.SystemClock

/**
 * 车况快照。valid=false 表示数据源不可用（ADB 掉线 / 信号过期），
 * 界面显示“暂无信息”，且发送端只发 valid=0 的空帧，绝不复用旧数值。
 */
data class VehicleData(
    val speedKmh: Float = 0f,      // 0..300
    val gear: Int = 0,             // 0=P, 1=R, 2=N, 3=D (未知时为 -1)
    val socPct: Float = 0f,        // 0..100
    val rangeKm: Float = 0f,       // 0..1500
    val valid: Boolean = false,
    val timestampMs: Long = 0L,
    val source: Source = Source.CAR
) {
    enum class Source { CAR, TEST }

    companion object {
        fun invalid(source: Source = Source.CAR) = VehicleData(valid = false, source = source)

        fun gearName(g: Int): String = when (g) {
            0 -> "P"
            1 -> "R"
            2 -> "N"
            3 -> "D"
            else -> "--"
        }

        /**
         * 数据新鲜度。maxAgeMs 从 3000 降到 1000：与 CarVehicleSource 的 300ms 失败宽限叠加后，
         * 界面最多只会把约 600ms 前的数据当成"有效"，不会出现"车已经停了还显示旧车速"。
         * 时间基准用 elapsedRealtime，避免 NTP 校时导致 now - timestamp 突变。
         */
        fun isFresh(data: VehicleData, maxAgeMs: Long = 1000L, now: Long = SystemClock.elapsedRealtime()): Boolean {
            return data.valid && data.timestampMs > 0 && (now - data.timestampMs) <= maxAgeMs
        }
    }
}
