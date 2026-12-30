package com.bydhud.bridge.adb

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import com.bydhud.bridge.core.Logs

data class FidChunk(val total: Int, val nextIndex: Int, val lines: List<String>)

data class AutoReadSpec(val iface: String, val device: Int, val fid: Int, val txCode: Int)

/** 连接并调用 shell 守护进程暴露的白名单 Binder 接口。 */
class HelperClient(val token: String) {
    @Volatile
    private var binder: IBinder? = null
    private val lock = Any()

    fun attachFromBroadcast(b: IBinder, receivedToken: String): Boolean {
        if (receivedToken != token) return false
        val desc = runCatching { b.interfaceDescriptor }.getOrNull()
        if (desc != DESCRIPTOR) {
            Logs.w("Helper", "reject binder with descriptor=$desc")
            return false
        }
        synchronized(lock) { binder = b }
        Logs.i("Helper", "attached helper binder from broadcast")
        return true
    }

    @Suppress("UNUSED_PARAMETER")
    fun find(context: Context): IBinder? {
        synchronized(lock) {
            val b = binder
            if (b != null && b.isBinderAlive) {
                // 关键：不能无条件返回缓存 binder。旧版本 daemon 还活着时它永远返回旧版本，
                // HelperBootstrap 会一直判定"启动失败"，而新 daemon 又因锁文件 ALREADY_RUNNING 自杀，
                // 结果 App 永远连在旧 daemon 上（OTA 后新代码不生效）。
                val ver = pingBinder(b)
                if (ver == HelperProtocol.VERSION) return b
                Logs.w("Helper", "cached helper binder ver=$ver want=${HelperProtocol.VERSION}, dropping")
                binder = null
            }
        }
        // 方式一：ServiceManager 反射（多数 DiLink 固件可用）
        val found = runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            sm.getMethod("getService", String::class.java).invoke(null, HelperProtocol.SERVICE_NAME) as? IBinder
        }.getOrElse { e ->
            Logs.d("Helper", "ServiceManager lookup unavailable: ${e.javaClass.simpleName}")
            null
        }
        if (found != null && found.isBinderAlive) {
            // 守护进程注册在带版本后缀的服务名下（当前 bydhud_helper_v4）；
            // 用 TX_PING 再确认一次协议版本（描述符仅作信息记录：个别固件 INTERFACE_TRANSACTION 会抛异常）
            val desc = runCatching { found.interfaceDescriptor }.getOrNull()
            val ver = pingBinder(found)
            if (ver == HelperProtocol.VERSION) {
                synchronized(lock) { binder = found }
                Logs.i("Helper", "attached helper binder via ServiceManager (ver=$ver desc=$desc)")
                return found
            }
            Logs.w("Helper", "skip helper binder: ver=$ver want=${HelperProtocol.VERSION} desc=$desc")
        }
        // 方式二：等待守护进程显式广播投递（HelperBinderReceiver 会回调 attachFromBroadcast）
        return null
    }

    fun ping(): Int? = transact(HelperProtocol.TX_PING, null) { reply ->
        reply.readInt()
    }

    private fun pingBinder(b: IBinder): Int? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            if (!b.transact(HelperProtocol.TX_PING, data, reply, 0)) null
            else if (reply.dataAvail() >= 4) reply.readInt() else null
        } catch (e: Exception) {
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    fun dumpFids(startIndex: Int, maxLines: Int = 400): FidChunk? =
        transact(
            HelperProtocol.TX_DUMP_FIDS,
            { data ->
                data.writeInt(startIndex)
                data.writeInt(maxLines)
            }
        ) { reply ->
            val total = reply.readInt()
            val next = reply.readInt()
            val text = reply.readString() ?: ""
            FidChunk(total, next, text.lineSequence().filter { it.isNotBlank() }.toList())
        }

    fun readAuto(iface: String, device: Int, fid: Int, txCode: Int): Pair<Int, Int>? =
        readBatch(listOf(AutoReadSpec(iface, device, fid, txCode)))?.firstOrNull()

    fun readBatch(specs: List<AutoReadSpec>): List<Pair<Int, Int>>? {
        if (specs.isEmpty()) return emptyList()
        return transact(
            HelperProtocol.TX_READ_BATCH,
            { data ->
                data.writeInt(specs.size)
                specs.forEach { s ->
                    data.writeString(s.iface)
                    data.writeInt(s.device)
                    data.writeInt(s.fid)
                    data.writeInt(s.txCode)
                }
            }
        ) { reply ->
            val count = reply.readInt()
            if (count < 0 || count > 256) emptyList()
            else (0 until count).map { reply.readInt() to reply.readInt() }
        }
    }

    /**
     * 统一的 Binder 事务封装。
     *
     * 关键顺序：writeInterfaceToken → write(data) → transact → read(reply)。
     * 之前参数是在 `b.transact(...)` 之后才写进 data 的，事务早已发出，守护进程每次都
     * 读到空 Parcel：TX_DUMP_FIDS 的 maxLines 被钳成 1（只返回目录第一行），
     * TX_READ_BATCH 的 count 被读成 0（App 判定“Helper 返回长度异常”）。
     */
    private fun <T> transact(code: Int, write: ((Parcel) -> Unit)?, read: (Parcel) -> T): T? {
        val b = synchronized(lock) { binder }
        if (b == null || !b.isBinderAlive) return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            write?.invoke(data)
            if (!b.transact(code, data, reply, 0)) null else read(reply)
        } catch (e: RemoteException) {
            Logs.d("Helper", "transact $code failed: ${e.message}")
            null
        } catch (e: Exception) {
            Logs.w("Helper", "transact $code error: ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    companion object {
        const val DESCRIPTOR = "com.bydhud.bridge.bsp.IHelper"
    }
}
