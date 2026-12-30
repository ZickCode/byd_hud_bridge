package com.bydhud.bridge.adb

import android.content.Context
import com.bydhud.bridge.core.Logs
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 通过设备内 ADB，用 app_process 以 shell UID 拉起独立 Helper 守护进程，
 * 并负责版本校验与重建。
 *
 * 设计要点（v1.7.2 起）：
 *  - 服务名/锁文件都带版本后缀（当前 bydhud_helper_v4），旧版本残留进程不会阻塞新进程注册，
 *    因此这里不再在启动前“大扫除”杀进程（旧实现会把自己刚拉起的守护进程一起杀掉，形成重启死循环）。
 *  - 守护进程日志用追加重定向，保留历次启动痕迹，便于判断进程是否真的起来。
 *  - ensure 只由后台线程调用（见 CarVehicleSource 的退避调度），不再阻塞采样循环。
 */
class HelperBootstrap(
    private val adb: AdbLocalClient,
    private val client: HelperClient
) {
    private val mutex = Mutex()

    suspend fun ensure(context: Context): Boolean = mutex.withLock {
        client.find(context)
        if (client.ping() == HelperProtocol.VERSION) return@withLock true

        // 清掉旧版本守护进程：包括同服务名但协议版本不同的残留进程。
        // 否则新进程会因锁文件 ALREADY_RUNNING 直接 exitProcess(0)，App 永远连在旧 daemon 上。
        runCatching {
            adb.shell(
                "for n in ${HelperProtocol.SERVICE_NAME} bydhud_helper_v4 bydhud_helper_v3 bydhud_helper bydhud_helper_v2; do " +
                    "for p in \$(pidof \$n 2>/dev/null); do kill -9 \$p 2>/dev/null; done; done; " +
                    "rm -f ${HelperProtocol.DAEMON_LOCK}; true",
                1500
            )
        }

        // 第一次：setsid 脱离 adb shell 会话
        spawn(context, useSetsid = true)
        if (awaitReady(context, 7000)) return@withLock true

        // 第二次：setsid 不存在/被固件限制时退回 nohup
        spawn(context, useSetsid = false)
        if (awaitReady(context, 7000)) return@withLock true

        Logs.w("Helper", "daemon not ready; log tail=${daemonLog().takeLast(300)}")
        false
    }

    private suspend fun awaitReady(context: Context, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(250)
            client.find(context)
            if (client.ping() == HelperProtocol.VERSION) {
                Logs.i("Helper", "daemon ready, version=${HelperProtocol.VERSION}")
                return true
            }
        }
        return false
    }

    private fun spawn(context: Context, useSetsid: Boolean) {
        val apk = context.applicationInfo.sourceDir
        val uid = android.os.Process.myUid()
        val name = HelperProtocol.SERVICE_NAME
        val log = HelperProtocol.DAEMON_LOG
        val token = client.token.replace("'", "")
        val launcher = if (useSetsid) "setsid " else "nohup "
        // CLASSPATH 指向自身 APK；stdout/stderr 追加落盘，保留上一次启动的错误栈
        val cmd = "CLASSPATH='$apk' ${launcher}app_process /system/bin --nice-name=$name " +
            "com.bydhud.bridge.bsp.BydHelperDaemon $uid '$token' " +
            ">>$log 2>&1 </dev/null &"
        val r = adb.shell(cmd, 1500)
        Logs.d("Helper", "spawn(${if (useSetsid) "setsid" else "nohup"}) ok=${r.ok} err=${r.error} out=${r.output.take(200)}")
    }

    fun daemonLog(): String = runCatching {
        adb.shell("cat ${HelperProtocol.DAEMON_LOG} 2>/dev/null", 2000).output.takeLast(8000)
    }.getOrDefault("")
}
