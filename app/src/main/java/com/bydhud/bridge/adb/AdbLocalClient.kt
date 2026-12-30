package com.bydhud.bridge.adb

import android.content.Context
import com.bydhud.bridge.App
import com.bydhud.bridge.core.Logs
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

data class ShellResult(val ok: Boolean, val output: String, val error: String = "")

enum class AuthResult { AUTHORIZED, PENDING, UNREACHABLE, ERROR }

/**
 * 设备内 loopback ADB 客户端：直连 127.0.0.1:5555 与 adbd 走完整二进制协议。
 * 自带持久化的 RSA 密钥，首次连接时车机屏幕会弹「允许调试」对话框，
 * 点允许并勾选始终允许后，后续开机均自动通过 AUTH SIGNATURE，无需 root、无需额外 adb 二进制。
 */
class AdbLocalClient(initialPort: Int = 5555) {
    private data class Packet(val cmd: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    @Volatile
    var host: String = App.prefs.adbHost
        private set

    @Volatile
    var port: Int = initialPort
        private set

    @Volatile
    private var cachedKey: KeyPair? = null

    /** 自动寻找 adbd 当前 (地址, 端口)：覆盖 IPv6 ::1、IPv4 127.0.0.1 及随机端口。 */
    fun autoDetectEndpoint(): Boolean {
        val found = AdbPortFinder.findAdbd() ?: return false
        if (found.first != host || found.second != port) {
            Logs.i("AdbClient", "adbd endpoint changed $host:$port -> ${found.first}:${found.second}")
            host = found.first
            port = found.second
            App.prefs.adbHost = host
            App.prefs.adbPort = port
        }
        return true
    }

    fun autoDetectPort(): Int? = if (autoDetectEndpoint()) port else null

    /** 轻量授权检查：已授权时毫秒级返回；未授权不会投递公钥（避免和授权会话抢弹窗）。 */
    fun isShellAuthorized(timeoutMs: Int = 2500): Boolean {
        val r = shell("id", timeoutMs, allowPublicKey = false)
        return r.ok && r.output.contains("uid=2000(shell)")
    }

    /** 轻量端口探测：null=adbd 在监听，否则返回失败原因（不触发授权弹窗）。 */
    fun quickProbe(): String? = try {
        Socket().use { s ->
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 800)
        }
        null
    } catch (e: java.net.ConnectException) {
        "$host:$port 未监听（adbd 未开启或端口已变）"
    } catch (e: Exception) {
        "连接 $host:$port 失败：${e.javaClass.simpleName}"
    }

    /**
     * 保持一条连接专门等待/触发授权：先发签名；签名不被接受时投递公钥以弹出
     * 车机屏幕上的「允许调试」对话框，并一直等到用户点允许（adbd 回 CNXN）或超时。
     * 同一时刻只允许一个授权会话，避免反复重连把弹窗顶掉导致用户永远点不到。
     */
    fun authorizeSession(
        waitMs: Long,
        sendPublicKey: Boolean = true,
        onStage: (String) -> Unit
    ): AuthResult {
        if (!authLock.tryLock()) return AuthResult.PENDING
        val sock = Socket()
        try {
            try {
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(host, port), 1500)
            } catch (e: Exception) {
                return AuthResult.UNREACHABLE
            }
            sock.soTimeout = 1000
            val out = sock.getOutputStream()
            val inp = sock.getInputStream()
            val key = loadOrCreateKey()
            writePacket(out, CMD_CNXN, VERSION, MAX_DATA, BANNER.toByteArray(Charsets.UTF_8))
            onStage("已连接 adbd，等待授权握手")
            val deadline = System.currentTimeMillis() + waitMs
            var sigSent = 0
            var pubSent = 0
            var lastSigMs = 0L
            var lastPubMs = 0L
            while (System.currentTimeMillis() < deadline) {
                val p = readPacket(inp) ?: continue
                when (p.cmd) {
                    CMD_CNXN -> {
                        onStage("ADB 已授权")
                        return AuthResult.AUTHORIZED
                    }
                    CMD_AUTH -> if (p.arg0 == AUTH_TOKEN) {
                        val now = System.currentTimeMillis()
                        // 已被拒绝过时放慢重签节奏，避免高频空转
                        val sigGap = if (sigSent == 0) 0L else 2000L
                        if (now - lastSigMs >= sigGap) {
                            writePacket(out, CMD_AUTH, AUTH_SIGNATURE, 0, signToken(key, p.payload))
                            sigSent++
                            lastSigMs = now
                        }
                        if (sendPublicKey && sigSent >= 1 && pubSent < 5 &&
                            (pubSent == 0 || now - lastPubMs >= 15_000L)
                        ) {
                            writePacket(out, CMD_AUTH, AUTH_PUBLIC_KEY, 0, publicKeyPayload(key))
                            pubSent++
                            lastPubMs = now
                            onStage(
                                if (pubSent == 1) "已投递公钥：请在车机屏幕点「允许调试」并勾选始终允许"
                                else "等待车机屏幕点「允许调试」（第 $pubSent 次提醒）"
                            )
                        }
                    }
                }
            }
            return AuthResult.PENDING
        } catch (e: Exception) {
            Logs.d("AdbClient", "authorizeSession: ${e.javaClass.simpleName}: ${e.message}")
            return AuthResult.ERROR
        } finally {
            runCatching { sock.close() }
            authLock.unlock()
        }
    }

    /**
     * 主动握手诊断，明确区分「端口未开」「等待授权弹窗」「已授权」。
     * 会主动投递公钥以触发车机屏幕上的「允许调试」对话框，最长等待 timeoutMs。
     */
    fun diagnose(timeoutMs: Int = 25000): String =
        when (authorizeSession(timeoutMs.toLong()) { }) {
            AuthResult.AUTHORIZED -> "AUTH 已通过：$host:$port 的 shell 已授权"
            AuthResult.PENDING ->
                "已投递公钥：请留意车机屏幕「允许调试」弹窗，勾「始终允许」并点允许；自动授权会话仍在进行或已超时"
            AuthResult.UNREACHABLE ->
                "$host:$port 拒绝连接：adbd 未在该端口监听，请在开发者选项关闭再重新打开「无线调试」"
            AuthResult.ERROR -> "ADB 诊断失败：$host:$port 握手异常或被断开，将自动重试"
        }

    fun shell(command: String, timeoutMs: Int = 4000, allowPublicKey: Boolean = true): ShellResult = runCatching {
        Socket().use { sock ->
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(host, port), minOf(timeoutMs, 2500))
            sock.soTimeout = timeoutMs
            val out = sock.getOutputStream()
            val inp = sock.getInputStream()
            val key = loadOrCreateKey()

            // 1) CNXN 握手
            writePacket(out, CMD_CNXN, VERSION, MAX_DATA, BANNER.toByteArray(Charsets.UTF_8))

            var connected = false
            var sentSignature = 0
            var sentPublicKey = 0
            var lastPublicKeyMs = 0L
            var authHint = "ADB 未授权"
            val deadline = System.currentTimeMillis() + timeoutMs + 2500L
            while (System.currentTimeMillis() < deadline) {
                val p = readPacket(inp) ?: continue
                when (p.cmd) {
                    CMD_CNXN -> { connected = true; break }
                    CMD_AUTH -> {
                        when (p.arg0) {
                            AUTH_TOKEN -> {
                                val sig = signToken(key, p.payload)
                                writePacket(out, CMD_AUTH, AUTH_SIGNATURE, 0, sig)
                                sentSignature++
                                authHint = "AUTH_REQUIRED: 请在车机屏幕点击允许调试并勾选始终允许"
                            }
                            AUTH_SIGNATURE -> Unit
                            AUTH_PUBLIC_KEY -> Unit
                        }
                        // 已发过签名但仍收到 TOKEN：说明公钥尚未登记，投递公钥触发授权弹窗
                        // 仅投递最多 2 次，避免反复投递把弹窗刷掉或让用户点到旧窗口
                        if (allowPublicKey && p.arg0 == AUTH_TOKEN && sentSignature >= 1 && sentPublicKey < 2 &&
                            System.currentTimeMillis() - lastPublicKeyMs > (if (sentPublicKey == 0) 0L else 12000L)
                        ) {
                            writePacket(out, CMD_AUTH, AUTH_PUBLIC_KEY, 0, publicKeyPayload(key))
                            sentPublicKey++
                            lastPublicKeyMs = System.currentTimeMillis()
                        }
                    }
                    else -> Unit
                }
            }
            if (!connected) return ShellResult(false, "", authHint)

            // 2) OPEN shell 通道
            val localId = 1
            writePacket(out, CMD_OPEN, localId, 0, "shell:$command\u0000".toByteArray(Charsets.UTF_8))
            var remoteId = -1
            val buf = ByteArrayOutputStream()
            val readDeadline = System.currentTimeMillis() + timeoutMs + 1500L
            while (System.currentTimeMillis() < readDeadline) {
                val p = readPacket(inp) ?: continue
                when (p.cmd) {
                    // OKAY: arg0=adbd 侧通道 id（我们的 remote id），arg1=我们 OPEN 时的 local id
                    CMD_OKAY -> if (remoteId < 0) remoteId = p.arg0
                    // adbd 用 A_WRTE (0x45545257) 发送 shell 输出，不是 "DATA"
                    CMD_WRTE -> {
                        buf.write(p.payload)
                        // 必须回 OKAY 做流控，否则 adbd 不会继续发送后续数据
                        writePacket(out, CMD_OKAY, localId, if (remoteId >= 0) remoteId else p.arg0)
                    }
                    CMD_CLSE -> break
                }
            }
            ShellResult(true, buf.toString("UTF-8").trim())
        }
    }.getOrElse { e ->
        Logs.d("AdbClient", "shell '$command': ${e.javaClass.simpleName}: ${e.message}")
        ShellResult(false, "", e.message ?: "unknown error")
    }

    /** ADB 的 data_check 是 payload 各字节简单累加和（不是 CRC32）。 */
    private fun checksum(payload: ByteArray): Int =
        payload.fold(0) { acc, b -> acc + (b.toInt() and 0xff) }

    private fun writePacket(out: OutputStream, cmd: Int, arg0: Int, arg1: Int, payload: ByteArray = ByteArray(0)) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(arg0).putInt(arg1).putInt(payload.size)
            .putInt(checksum(payload)).putInt(cmd.inv())
        out.write(header.array())
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    private fun readPacket(inp: InputStream): Packet? = try {
        val header = ByteArray(24)
        readFully(inp, header)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int
        val arg0 = bb.int
        val arg1 = bb.int
        val len = bb.int
        val crc = bb.int
        val magic = bb.int
        if (magic != cmd.inv() || len < 0 || len > MAX_DATA * 2) {
            throw IOException("bad adb packet magic=$magic len=$len")
        }
        val payload = ByteArray(len)
        if (len > 0) readFully(inp, payload)
        if (len > 0 && checksum(payload) != crc) {
            throw IOException("adb crc mismatch")
        }
        Packet(cmd, arg0, arg1, payload)
    } catch (_: SocketTimeoutException) {
        null
    }

    private fun readFully(inp: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw IOException("EOF from adbd")
            off += n
        }
    }

    private fun loadOrCreateKey(): KeyPair {
        cachedKey?.let { return it }
        val sp = App.context().getSharedPreferences("byd_hud_bridge", Context.MODE_PRIVATE)
        val privB64 = sp.getString("adb_private_key", "")
        val pubB64 = sp.getString("adb_public_key", "")
        val kp = if (!privB64.isNullOrBlank() && !pubB64.isNullOrBlank()) {
            runCatching {
                val priv = KeyFactory.getInstance("RSA").generatePrivate(
                    PKCS8EncodedKeySpec(Base64.getDecoder().decode(privB64))
                )
                val pub = KeyFactory.getInstance("RSA").generatePublic(
                    java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode(pubB64))
                )
                KeyPair(pub, priv)
            }.getOrElse { generateAndSave(sp) }
        } else generateAndSave(sp)
        cachedKey = kp
        return kp
    }

    private fun generateAndSave(sp: android.content.SharedPreferences): KeyPair {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        sp.edit()
            .putString("adb_private_key", Base64.getEncoder().encodeToString(kp.private.encoded))
            .putString("adb_public_key", Base64.getEncoder().encodeToString(kp.public.encoded))
            .apply()
        return kp
    }

    private fun signToken(key: KeyPair, token: ByteArray): ByteArray =
        Signature.getInstance("SHA1withRSA").run {
            initSign(key.private)
            update(token)
            sign()
        }

    /**
     * 生成 adbd 能解析的公钥载荷：base64(Android RSAPublicKey 结构体 524 字节) + " user@host\0"。
     * 注意不能直接用 X.509 SubjectPublicKeyInfo（key.public.encoded），adbd 的
     * android_pubkey_decode 只认 4+4+256+256+4 的 RSAPublicKey 布局，否则解析失败且不会弹授权框。
     * 布局：modulus_size_words(LE) | n0inv(LE) | modulus(LE 256B) | rr=R^2 mod n (LE 256B) | exponent(LE)
     */
    private fun publicKeyPayload(key: KeyPair): ByteArray {
        val rsa = key.public as? java.security.interfaces.RSAPublicKey
            ?: return (Base64.getEncoder().encodeToString(key.public.encoded) + " bydhud@localhost\u0000").toByteArray(Charsets.UTF_8)
        val n = rsa.modulus
        val e = rsa.publicExponent
        val nBytes = littleEndian256(n)
        val rrBytes = littleEndian256(java.math.BigInteger.ONE.shiftLeft(4096).mod(n))
        val n0 = n.and(java.math.BigInteger.valueOf(0xFFFFFFFFL)).toLong()
        val buf = ByteBuffer.allocate(ANDROID_PUBKEY_ENCODED_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(64)                       // modulus_size_words = 2048 / 32
        buf.putInt(computeN0Inv(n0))         // -1 / n[0] mod 2^32
        buf.put(nBytes)
        buf.put(rrBytes)
        buf.putInt(e.toInt())
        val payload = Base64.getEncoder().encodeToString(buf.array())
        return "$payload bydhud@localhost\u0000".toByteArray(Charsets.UTF_8)
    }

    private fun littleEndian256(value: java.math.BigInteger): ByteArray {
        var be = value.toByteArray()
        if (be.size > 256) be = be.copyOfRange(be.size - 256, be.size)
        val out = ByteArray(256)
        for (j in be.indices) out[j] = be[be.size - 1 - j]
        return out
    }

    /** n0inv = -(n0^-1) mod 2^32，用牛顿迭代求逆（Long 低 32 位自动按模 2^32 截断）。 */
    private fun computeN0Inv(n0: Long): Int {
        var inv = 1L
        repeat(5) {
            inv = (inv * (2L - n0 * inv)) and 0xFFFFFFFFL
        }
        return ((-inv) and 0xFFFFFFFFL).toInt()
    }

    /** App 的 ADB 公钥指纹（MD5），可与车机授权弹窗上的指纹核对。 */
    fun keyFingerprint(): String = runCatching {
        val blob = publicKeyPayload(loadOrCreateKey()).toString(Charsets.UTF_8).substringBefore(' ')
        val raw = Base64.getDecoder().decode(blob)
        val md5 = java.security.MessageDigest.getInstance("MD5").digest(raw)
        md5.joinToString(":") { String.format("%02X", it) }
    }.getOrDefault("")

    companion object {
        /** 同一时刻只跑一个授权会话，避免多连接互相顶掉车机上的授权弹窗。 */
        private val authLock = java.util.concurrent.locks.ReentrantLock()
        /** ADB CNXN banner：必须以 host:: 开头；不声明 features，保持 legacy shell 协议。 */
        private const val ANDROID_PUBKEY_ENCODED_SIZE = 524
        private const val BANNER = "host::\u0000"
        private const val CMD_CNXN = 0x4e584e43
        private const val CMD_AUTH = 0x48545541
        private const val CMD_OPEN = 0x4e45504f
        private const val CMD_OKAY = 0x59414b4f
        private const val CMD_CLSE = 0x45534c43
        private const val CMD_WRTE = 0x45545257
        private const val VERSION = 0x01000000
        private const val MAX_DATA = 262144
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_PUBLIC_KEY = 3
    }
}
