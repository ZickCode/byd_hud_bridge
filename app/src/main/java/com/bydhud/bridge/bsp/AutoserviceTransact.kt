package com.bydhud.bridge.bsp

import android.os.IBinder
import android.os.Parcel

/**
 * 比亚迪 autoservice 系统 Binder 的私有事务协议（在 shell UID 守护进程内调用）：
 *   Parcel 先 writeInterfaceToken(autoservice 的 interfaceDescriptor)，
 *   再依次写 device(Int), fid(Int)
 *   transaction 5  = 读整数 (getInt)
 *   transaction 7  = 读浮点按位 (getFloat bit pattern)
 *   transaction 9  = 读 Buffer
 *   返回 Parcel 至少 4 字节为状态码，至少 8 字节为返回值。
 * 状态码 >= 0 表示成功，负数为 BYD 错误码（如 -10013 表示该 FID 不支持此交易码）。
 */
object AutoserviceTransact {
    private const val DEFAULT_NAME = "autoservice"

    @Volatile
    private var cached: IBinder? = null

    /** interfaceDescriptor 缓存：空 iface 时旧实现每次 read() 都多一次 Binder 往返 */
    @Volatile
    private var descBinder: IBinder? = null
    @Volatile
    private var descCache: String = ""

    @Volatile
    var resolvedName: String = DEFAULT_NAME
        private set

    private fun getService(name: String): IBinder? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        sm.getMethod("getService", String::class.java)
            .invoke(null, name) as? IBinder
    }.getOrNull()

    /** ServiceManager 里名字含 auto 的服务（少数固件 autoservice 改名或用别名注册）。 */
    fun candidates(): List<String> = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val all = sm.getMethod("listServices").invoke(null) as? Array<*> ?: return emptyList()
        all.mapNotNull { it?.toString() }.filter { it.contains("auto", true) }.distinct()
    }.getOrDefault(emptyList())

    fun service(): IBinder? {
        cached?.let { if (it.isBinderAlive) return it }
        val order = LinkedHashSet<String>().apply {
            add(resolvedName)
            add(DEFAULT_NAME)
            addAll(candidates())
        }
        for (name in order) {
            val b = getService(name) ?: continue
            if (!b.isBinderAlive) continue
            cached = b
            resolvedName = name
            log("autoservice resolved via name=$name")
            return b
        }
        cached = null
        return null
    }

    fun listServices(): List<String> = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val arr = sm.getMethod("listServices").invoke(null) as? Array<*>
        arr?.mapNotNull { it?.toString() } ?: emptyList()
    }.getOrDefault(emptyList())

    fun serviceDescriptor(name: String): String = runCatching {
        getService(name)?.interfaceDescriptor ?: ""
    }.getOrDefault("")

    /** (descriptor, found, 候选名列表)，供 FID 目录的 META 诊断行输出。 */
    fun diagnose(): Triple<String, Boolean, List<String>> {
        val svc = service() ?: return Triple("", false, candidates())
        val desc = runCatching { svc.interfaceDescriptor }.getOrNull() ?: ""
        return Triple(desc, true, candidates())
    }

    fun read(iface: String, device: Int, fid: Int, txCode: Int): Pair<Int, Int> {
        val svc = service() ?: return -1 to 0
        val token = iface.ifBlank {
            if (descBinder !== svc) {
                descCache = runCatching { svc.interfaceDescriptor }.getOrNull() ?: ""
                descBinder = svc
            }
            descCache
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            // 关键：autoservice 原生实现按 readInterfaceToken/readString16 读取接口名，
            // 必须用 writeInterfaceToken（string16 + strictMode 标记），writeString 会整体错位。
            data.writeInterfaceToken(token)
            data.writeInt(device)
            data.writeInt(fid)
            if (!svc.transact(txCode, data, reply, 0)) return -2 to 0
            val avail = reply.dataAvail()
            if (avail < 4) return -999 to 0
            val status = reply.readInt()
            val value = if (avail >= 8) reply.readInt() else 0
            status to value
        } catch (e: Exception) {
            log("autoservice read error: ${e.javaClass.simpleName}: ${e.message}")
            -3 to 0
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    @Volatile
    private var logSink: ((String) -> Unit)? = null
    fun setLogSink(sink: (String) -> Unit) { logSink = sink }
    private fun log(s: String) { runCatching { logSink?.invoke(s) } }

    fun logLine(s: String) { log(s) }
}
