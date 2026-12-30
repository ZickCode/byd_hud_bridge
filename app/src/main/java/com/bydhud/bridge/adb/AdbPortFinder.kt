package com.bydhud.bridge.adb

import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 自动定位 adbd 的 (地址, 端口)：
 *  - 比亚迪 2606 部分固件 adbd 只监听 IPv6 (::1:5555)，连 IPv4 127.0.0.1 会 ECONNREFUSED；
 *  - Android 11+ 无线调试也可能使用随机端口。
 * 从 /proc/net/tcp[6] 读取 LISTEN 端口，逐个发 ADB CNXN 握手确认对方确实是 adbd。
 */
object AdbPortFinder {
    private const val CMD_CNXN = 0x4e584e43
    private const val CMD_AUTH = 0x48545541
    private const val VERSION = 0x01000000
    private const val MAX_DATA = 262144
    private const val BANNER = "host::\u0000"

    fun listenPorts(): List<Int> {
        val ports = LinkedHashSet<Int>()
        for (path in arrayOf("/proc/net/tcp", "/proc/net/tcp6")) {
            runCatching {
                File(path).readLines().drop(1).forEach { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    // 只取 loopback 上的 LISTEN 端口。旧实现把系统所有监听端口
                    // （53/80/1234...）都加进候选，每个 250ms 连接 + 500ms 读，
                    // 车机端口多时一次探测能拖到几十秒，把授权线程堵死。
                    if (cols.size > 3 && cols[3] == "0A" && isLoopback(cols[1])) {
                        cols[1].substringAfterLast(':').toIntOrNull(16)?.let { ports += it }
                    }
                }
            }
        }
        return ports.toList()
    }

    /** /proc/net/tcp 的 local_address 是十六进制小端：127.0.0.1 = 0100007F，::1 = ...01000000 */
    private fun isLoopback(local: String): Boolean {
        val addr = local.substringBeforeLast(':').lowercase()
        return when (addr.length) {
            8 -> addr == "0100007f" || addr == "00000000"
            32 -> addr == "00000000000000000000000001000000" ||
                addr == "00000000000000000000000000000000"
            else -> false
        }
    }

    fun candidateHosts(): List<String> {
        val hosts = LinkedHashSet<String>(listOf("::1", "127.0.0.1"))
        runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence().forEach { ni ->
                if (ni.isUp && !ni.isLoopback && !ni.isVirtual) {
                    ni.inetAddresses?.asSequence()?.forEach { addr ->
                        if (addr is Inet4Address) addr.hostAddress?.let { hosts += it }
                    }
                }
            }
        }
        // 最多试 4 个地址，避免车机网卡多时把探测拖长
        return hosts.take(4).toList()
    }

    /** 返回首个确认为 adbd 的 (host, port)。优先 ::1:5555。 */
    fun findAdbd(): Pair<String, Int>? {
        val ports = (listOf(5555) + listenPorts()).distinct().take(16)
        for (h in candidateHosts()) {
            for (p in ports) {
                if (isAdbd(h, p)) return h to p
            }
        }
        return null
    }

    fun findAdbdPort(): Int? = findAdbd()?.second

    private fun isAdbd(host: String, port: Int): Boolean = try {
        Socket().use { s ->
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 250)
            s.soTimeout = 500
            val banner = BANNER.toByteArray(Charsets.UTF_8)
            val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(CMD_CNXN).putInt(VERSION).putInt(MAX_DATA)
                .putInt(banner.size)
                .putInt(banner.fold(0) { acc, b -> acc + (b.toInt() and 0xff) })
                .putInt(CMD_CNXN.inv())
            val out = s.getOutputStream()
            out.write(header.array())
            out.write(banner)
            out.flush()
            val buf = ByteArray(24)
            var off = 0
            while (off < buf.size) {
                val n = s.getInputStream().read(buf, off, buf.size - off)
                if (n < 0) return false
                off += n
            }
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = bb.int
            repeat(4) { bb.int } // arg0, arg1, dataLen, dataCrc
            val magic = bb.int
            magic == cmd.inv() && (cmd == CMD_AUTH || cmd == CMD_CNXN)
        }
    } catch (_: Exception) {
        false
    }
}
