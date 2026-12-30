package com.bydhud.esp32sim

/**
 * 与车机端 BYD-HUD-Bridge / ESP32 固件完全一致的 16 字节 SPP 帧解析。
 * 处理 SPP 字节流粘包/半包：滑动查找 AA 55，校验帧尾 55 AA 与 CRC-16/CCITT-FALSE。
 */
data class Telemetry(
    val valid: Boolean = false,
    val speedKmh: Float = 0f,
    val gear: Int = 255,
    val soc: Int = 255,
    val rangeKm: Int = 0,
    val fromTest: Boolean = false,
    val adbRecovering: Boolean = false,
    val seq: Int = 0,
    val receivedMs: Long = 0L
) {
    fun gearText(): String = when (gear) {
        0 -> "P"; 1 -> "R"; 2 -> "N"; 3 -> "D"; else -> "--"
    }
}

class FrameParser {
    @Volatile var validFrames = 0L
    @Volatile var invalidFrames = 0L
    @Volatile var crcErrors = 0L
    @Volatile var lostFrames = 0L
    @Volatile var measuredHz = 0f
    @Volatile var lastFrameMs = 0L

    private var lastSeq = -1
    private val window = ArrayDeque<Long>()
    private var buf = ByteArray(4096)
    private var len = 0

    @Synchronized
    fun resetStats() {
        validFrames = 0; invalidFrames = 0; crcErrors = 0; lostFrames = 0
        measuredHz = 0f; lastFrameMs = 0L; lastSeq = -1
        window.clear(); len = 0
    }

    /**
     * feed() 由 SPP 读线程调用、resetStats() 由 UI 线程调用，两者会并发访问
     * window/lastSeq，必须加锁（旧实现会 ConcurrentModificationException）。
     */
    @Synchronized
    fun feed(chunk: ByteArray): List<Telemetry> {
        if (chunk.isEmpty()) return emptyList()
        if (len + chunk.size > buf.size) {
            buf = buf.copyOf(kotlin.math.max(buf.size * 2, len + chunk.size))
        }
        System.arraycopy(chunk, 0, buf, len, chunk.size)
        len += chunk.size

        val out = ArrayList<Telemetry>()
        var pos = 0
        val head0 = 0xAA.toByte()
        val head1 = 0x55.toByte()
        val tail0 = 0x55.toByte()
        val tail1 = 0xAA.toByte()

        while (pos + 1 < len) {
            if (buf[pos] == head0 && buf[pos + 1] == head1) {
                if (pos + 16 > len) break // 半帧，等待后续字节
                if (buf[pos + 14] == tail0 && buf[pos + 15] == tail1) {
                    if (crcOk(buf, pos)) {
                        out.add(decode(buf, pos))
                        pos += 16
                        continue
                    } else {
                        crcErrors++
                    }
                }
            }
            pos++ // 滑动一字节重新同步
        }
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, len - pos)
            len -= pos
        }
        return out
    }

    private fun decode(b: ByteArray, p: Int): Telemetry {
        val now = System.currentTimeMillis()
        val seq = b[p + 2].toInt() and 0xFF
        val flags = b[p + 3].toInt() and 0xFF
        val valid = (flags and 0x01) != 0
        val speed = ((b[p + 4].toInt() and 0xFF) or ((b[p + 5].toInt() and 0xFF) shl 8)) / 10f
        val gear = b[p + 6].toInt() and 0xFF
        val soc = b[p + 7].toInt() and 0xFF
        val range = ((b[p + 8].toInt() and 0xFF) or ((b[p + 9].toInt() and 0xFF) shl 8))

        if (lastSeq >= 0) {
            val expected = (lastSeq + 1) and 0xFF
            if (seq != expected) lostFrames += ((seq - expected) and 0xFF).toLong()
        }
        lastSeq = seq
        lastFrameMs = now
        if (valid) validFrames++ else invalidFrames++

        window.addLast(now)
        while (window.isNotEmpty() && now - window.first() > 1000L) window.removeFirst()
        measuredHz = window.size.toFloat()

        return Telemetry(
            valid = valid,
            speedKmh = speed,
            gear = gear,
            soc = soc,
            rangeKm = range,
            fromTest = (flags and 0x02) != 0,
            adbRecovering = (flags and 0x04) != 0,
            seq = seq,
            receivedMs = now
        )
    }

    private fun crcOk(b: ByteArray, p: Int): Boolean {
        var crc = 0xFFFF
        for (i in 0 until 12) {
            crc = crc xor ((b[p + i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x1021) else (crc shl 1)
                crc = crc and 0xFFFF
            }
        }
        val got = (b[p + 12].toInt() and 0xFF) or ((b[p + 13].toInt() and 0xFF) shl 8)
        return crc == got
    }
}
