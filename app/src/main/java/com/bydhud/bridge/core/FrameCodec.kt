package com.bydhud.bridge.core

import java.util.concurrent.atomic.AtomicInteger
import kotlin.experimental.and

/**
 * 经典蓝牙 SPP 固定 16 字节二进制帧（与 ESP32 固件严格对应）：
 *
 *  0..1  AA 55                 帧头
 *  2     seq (u8)              帧序号，循环 0..255
 *  3     flags (u8)            bit0=数据有效; bit1=TEST来源; bit2=ADB恢复中; bit7=保留
 *  4..5  speed (u16 LE)        车速，单位 0.1 km/h（0..3000）
 *  6     gear (u8)             0=P,1=R,2=N,3=D,255=未知
 *  7     soc (u8)              电量百分比 0..100
 *  8..9  range (u16 LE)        续航，单位 1 km（0..1500）
 *  10..11 reserved (u16)=0
 *  12..13 crc16 (u16 LE)       CCITT-FALSE over bytes[0..11]
 *  14..15 55 AA                帧尾
 */
object FrameCodec {
    const val LENGTH = 16
    const val HEAD0 = 0xAA.toByte()
    const val HEAD1 = 0x55.toByte()
    const val TAIL0 = 0x55.toByte()
    const val TAIL1 = 0xAA.toByte()

    const val FLAG_VALID = 0x01
    const val FLAG_TEST = 0x02
    const val FLAG_ADB_RECOVERING = 0x04

    private val seq = AtomicInteger(0)

    /**
     * 直接写 16 字节缓冲：旧实现每帧 ByteArrayOutputStream + 两次 toByteArray()，
     * 100Hz 下每秒 300 个临时对象；现在每帧只分配最终返回的那个数组。
     * 返回的数组会被 SppManager 放进发送队列，必须每次新建，不能复用。
     */
    fun encode(data: VehicleData, adbRecovering: Boolean = false): ByteArray {
        val out = ByteArray(LENGTH)
        out[0] = HEAD0
        out[1] = HEAD1
        out[2] = (seq.getAndIncrement() and 0xFF).toByte()

        var flags = 0
        if (data.valid) flags = flags or FLAG_VALID
        if (data.source == VehicleData.Source.TEST) flags = flags or FLAG_TEST
        if (adbRecovering) flags = flags or FLAG_ADB_RECOVERING
        out[3] = flags.toByte()

        val speed = if (data.valid) (data.speedKmh.coerceIn(0f, 300f) * 10f).toInt().coerceIn(0, 3000) else 0
        val gear = if (data.valid && data.gear in 0..3) data.gear else 255
        val soc = if (data.valid) (data.socPct.coerceIn(0f, 100f) + 0.5f).toInt() else 255
        val range = if (data.valid) data.rangeKm.coerceIn(0f, 1500f).toInt() else 0

        out[4] = (speed and 0xFF).toByte()
        out[5] = ((speed ushr 8) and 0xFF).toByte()
        out[6] = gear.toByte()
        out[7] = soc.toByte()
        out[8] = (range and 0xFF).toByte()
        out[9] = ((range ushr 8) and 0xFF).toByte()
        out[10] = 0
        out[11] = 0

        val crc = crc16Ccitt(out, 12)
        out[12] = (crc and 0xFF).toByte()
        out[13] = ((crc ushr 8) and 0xFF).toByte()
        out[14] = TAIL0
        out[15] = TAIL1
        return out
    }

    /** CRC-16/CCITT-FALSE, poly=0x1021, init=0xFFFF */
    fun crc16Ccitt(bytes: ByteArray, length: Int): Int {
        var crc = 0xFFFF
        for (i in 0 until length) {
            crc = crc xor ((bytes[i].toInt() and 0xFF) shl 8)
            for (b in 0 until 8) {
                crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x1021) else (crc shl 1)
                crc = crc and 0xFFFF
            }
        }
        return crc
    }

    fun decode(frame: ByteArray): VehicleData? {
        if (frame.size != LENGTH) return null
        if (frame[0] != HEAD0 || frame[1] != HEAD1 || frame[14] != TAIL0 || frame[15] != TAIL1) return null
        val crc = (frame[12].toInt() and 0xFF) or ((frame[13].toInt() and 0xFF) shl 8)
        if (crc16Ccitt(frame, 12) != crc) return null
        val flags = frame[3].toInt() and 0xFF
        val valid = (flags and FLAG_VALID) != 0
        if (!valid) return VehicleData.invalid()
        val speed = ((frame[4].toInt() and 0xFF) or ((frame[5].toInt() and 0xFF) shl 8)) / 10f
        val gear = frame[6].toInt() and 0xFF
        val soc = (frame[7].toInt() and 0xFF).toFloat()
        val range = ((frame[8].toInt() and 0xFF) or ((frame[9].toInt() and 0xFF) shl 8)).toFloat()
        val source = if ((flags and FLAG_TEST) != 0) VehicleData.Source.TEST else VehicleData.Source.CAR
        return VehicleData(speed, gear, soc, range, true, System.currentTimeMillis(), source)
    }
}
