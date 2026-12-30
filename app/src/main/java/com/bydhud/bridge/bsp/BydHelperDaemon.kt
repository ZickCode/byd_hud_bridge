package com.bydhud.bridge.bsp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.bydhud.bridge.adb.HelperProtocol
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 以 shell UID 通过 app_process 启动的独立守护进程。
 * 入口：CLASSPATH=<apk> setsid app_process /system/bin --nice-name=bydhud_helper
 *       com.bydhud.bridge.bsp.BydHelperDaemon <appUid> <token>
 *
 * 安全边界：只校验调用方 UID + 固定白名单交易码，不提供任意 shell 执行。
 */
object BydHelperDaemon {
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    private val logFile = File(HelperProtocol.DAEMON_LOG)
    // 锁文件带协议版本号：即便旧版本守护进程残留未死，也不会阻塞新版本拉起
    private val lockFile = File(HelperProtocol.DAEMON_LOCK)

    @JvmStatic
    fun main(args: Array<String>) {
        // 第一行日志必须最先落盘：App 端以“日志里有没有 BOOT”判断进程究竟有没有启动
        writeLog("=== BOOT-ENTRY ver=${HelperProtocol.VERSION} pid=${android.os.Process.myPid()} args=${args.size}")
        try {
            run(args)
        } catch (t: Throwable) {
            writeLog("FATAL(main): ${t.javaClass.name}: ${t.message}")
            t.stackTrace.take(16).forEach { writeLog("  at $it") }
        }
    }

    private fun run(args: Array<String>) {
        val expectedUid = args.getOrNull(0)?.toIntOrNull() ?: -1
        val token = args.getOrNull(1) ?: ""
        AutoserviceTransact.setLogSink { writeLog(it) }

        Thread.setDefaultUncaughtExceptionHandler { _, t ->
            writeLog("FATAL(thread ${Thread.currentThread().name}): ${t.javaClass.simpleName}: ${t.message}")
            t.stackTrace.take(10).forEach { writeLog("  at $it") }
        }

        val lockStream = runCatching { FileOutputStream(lockFile, true) }.getOrNull()
        val lock: FileLock? = runCatching { lockStream?.channel?.tryLock() }.getOrNull()
        if (lock == null) {
            writeLog("ALREADY_RUNNING lock=$lockFile")
            // app_process 启动了 Binder 线程池（非守护线程），main 直接 return 进程不会退出，
            // 会残留成僵尸进程。必须 exitProcess 才能真正结束。
            kotlin.system.exitProcess(0)
        }

        writeLog("BOOT start uid=$expectedUid pid=${Process.myPid()} ver=${HelperProtocol.VERSION} token=${token.isNotEmpty()}")

        val helperBinder = object : Binder() {
            override fun getInterfaceDescriptor(): String = HelperClientDescriptor

            @Throws(android.os.RemoteException::class)
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                val rep = reply ?: return false
                val uid = Binder.getCallingUid()
                if (expectedUid > 0 && uid != expectedUid && uid != 0) {
                    writeLog("DENY uid=$uid code=$code")
                    return false
                }
                // 走到这里说明是本 App（或 root）成功连上了：广播后备通道可以停了
                clientAttached = true
                // IBinder.getInterfaceDescriptor() 是 INTERFACE_TRANSACTION，parcel 里没有
                // interface token。必须在 enforceInterface 之前交回基类应答，否则 App 端
                // 反射取描述符时会抛异常（被判为非本服务而拒绝 attach）。
                if (code == IBinder.INTERFACE_TRANSACTION) {
                    return super.onTransact(code, data, rep, flags)
                }
                // 关键：App 侧用 writeInterfaceToken 写入描述符，这里必须消费掉，
                // 否则后续 readInt/readString 全部错位（目录为空、批量读参数乱码）。
                data.enforceInterface(HelperClientDescriptor)
                return try {
                    when (code) {
                        HelperProtocol.TX_PING -> {
                            rep.writeInt(HelperProtocol.VERSION)
                            true
                        }
                        HelperProtocol.TX_DUMP_FIDS -> {
                            val start = data.readInt().coerceAtLeast(0)
                            val maxLines = data.readInt().coerceIn(1, 400)
                            val lines = fidCatalog()
                            val end = (start + maxLines).coerceAtMost(lines.size)
                            if (start == 0) writeLog("TX_DUMP total=${lines.size} max=$maxLines")
                            rep.writeInt(lines.size)
                            rep.writeInt(end)
                            rep.writeString(if (start < end) lines.subList(start, end).joinToString("\n") else "")
                            true
                        }
                        HelperProtocol.TX_READ_INT, HelperProtocol.TX_READ_FLOAT -> {
                            val iface = data.readString() ?: ""
                            val device = data.readInt()
                            val fid = data.readInt()
                            val tx = if (code == HelperProtocol.TX_READ_FLOAT) 7 else 5
                            val (status, value) = AutoserviceTransact.read(iface, device, fid, tx)
                            rep.writeInt(status)
                            rep.writeInt(value)
                            true
                        }
                        HelperProtocol.TX_READ_BATCH -> {
                            val count = data.readInt().coerceIn(0, 256)
                            val results = mutableListOf<Pair<Int, Int>>()
                            repeat(count) {
                                val iface = data.readString() ?: ""
                                val device = data.readInt()
                                val fid = data.readInt()
                                val tx = data.readInt()
                                results += AutoserviceTransact.read(iface, device, fid, tx)
                            }
                            rep.writeInt(results.size)
                            results.forEach { (s, v) -> rep.writeInt(s); rep.writeInt(v) }
                            true
                        }
                        else -> super.onTransact(code, data, rep, flags)
                    }
                } catch (e: Exception) {
                    writeLog("transact $code error: ${e.javaClass.simpleName}: ${e.message}")
                    if (code == HelperProtocol.TX_READ_INT || code == HelperProtocol.TX_READ_FLOAT) {
                        rep.writeInt(-99); rep.writeInt(0); true
                    } else false
                }
            }
        }

        // addService 在 Java 层是 void：注册失败（SELinux/重名）不会抛异常，只能事后查询校验
        val smClass = runCatching { Class.forName("android.os.ServiceManager") }.getOrNull()
        val addErr = runCatching {
            smClass?.getMethod("addService", String::class.java, IBinderClass)
                ?.invoke(null, HelperProtocol.SERVICE_NAME, helperBinder)
        }.exceptionOrNull()?.let { e ->
            val root = generateSequence(e) { it.cause }.last()
            "${root.javaClass.simpleName}: ${root.message}"
        }
        val registered = runCatching {
            val got = smClass?.getMethod("getService", String::class.java)
                ?.invoke(null, HelperProtocol.SERVICE_NAME) as? Binder
            got === helperBinder
        }.getOrDefault(false)
        writeLog("addService(${HelperProtocol.SERVICE_NAME}) ok=$registered err=${addErr ?: "none"}")

        // 广播只作为注册失败、或 SELinux 允许 shell 注册却拒绝 App getService 时的后备通道。
        // 客户端 attach 后降到 60 秒一次，保留兜底又不会频繁唤醒 App。
        startBroadcastLoop(helperBinder, token)

        applyBackgroundAllowlist()
        startAppWatchdog()

        // 保持进程常驻（非守护线程不能退出）
        Object().let { synchronized(it) { it.wait() } }
    }

    @Volatile
    private var clientAttached = false

    /** 用 shell 权限执行命令（守护进程是 shell UID）。 */
    private fun runShell(cmd: String): String = runCatching {
        val p = ProcessBuilder("/system/bin/sh", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        out
    }.getOrDefault("")

    /**
     * 用 shell 权限把 App 加进后台白名单：等价于系统设置里打开"允许自启动/后台活动"，
     * 但不依赖用户手动点，也不怕被厂商清理策略改回去。
     */
    private fun applyBackgroundAllowlist() {
        val pkg = HelperProtocol.APP_PACKAGE
        listOf(
            "/system/bin/cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "/system/bin/cmd appops set $pkg RUN_IN_BACKGROUND allow",
            "/system/bin/dumpsys deviceidle whitelist +$pkg",
            "/system/bin/am set-standby-bucket $pkg active"
        ).forEach { cmd ->
            val out = runShell(cmd)
            writeLog("allowlist: $cmd -> ${out.take(120).ifBlank { "ok" }}")
        }
    }

    /**
     * App 看门狗：熄火下电时 DiLink 是深度休眠不是重启，BOOT_COMPLETED 不会来；
     * 守护进程以 shell UID 活着，唤醒后检查 App 进程是否还在，不在就重新拉起前台服务。
     * 用 pidof（很轻）而不是 dumpsys，避免每 15 秒做一次重 Binder 查询。
     */
    private fun startAppWatchdog() {
        Thread {
            var lastRestartMs = 0L
            var tick = 0
            while (true) {
                Thread.sleep(15_000)
                tick++
                // pm path 要经过 system_server，比较重；每 10 次（150 秒）查一次卸载即可。
                // pidof 只是扫 /proc，很轻，保持 15 秒一次以保证唤醒后尽快恢复。
                if (tick % 10 == 0) {
                    val installed = runShell("/system/bin/pm path ${HelperProtocol.APP_PACKAGE} 2>/dev/null").contains("package:")
                    if (!installed) {
                        writeLog("app ${HelperProtocol.APP_PACKAGE} not installed; watchdog exiting")
                        kotlin.system.exitProcess(0)
                    }
                }
                val alive = runShell("/system/bin/pidof ${HelperProtocol.APP_PACKAGE} 2>/dev/null").trim().any { it.isDigit() }
                if (alive) continue
                val now = System.currentTimeMillis()
                if (now - lastRestartMs < 60_000L) continue
                lastRestartMs = now
                writeLog("app not running; restarting foreground service")
                val out = runShell("/system/bin/am start-foreground-service -n ${HelperProtocol.APP_SERVICE}")
                writeLog("restart result: ${out.take(200)}")
            }
        }.apply {
            isDaemon = true
            name = "bydhud-watchdog"
            start()
        }
    }

    private const val HelperClientDescriptor = "com.bydhud.bridge.bsp.IHelper"
    private val IBinderClass: Class<*> by lazy { Class.forName("android.os.IBinder") }

    private fun startBroadcastLoop(binder: Binder, token: String) {
        Thread {
            var ctx: Context? = null
            runCatching {
                // 必须先准备好主 Looper，否则 ActivityThread.systemMain 会抛异常（"已为主线程创建"类）
                runCatching { android.os.Looper.prepareMainLooper() }
                val at = Class.forName("android.app.ActivityThread")
                val thread = at.getMethod("systemMain").invoke(null)
                ctx = at.getMethod("getSystemContext").invoke(thread) as? Context
            }.onFailure { e ->
                val root = generateSequence(e) { it.cause }.last()
                writeLog("systemContext unavailable: ${root.javaClass.simpleName}: ${root.message}")
            }

            while (true) {
                if (ctx != null && token.isNotEmpty()) {
                    runCatching {
                        val extras = android.os.Bundle().apply { putBinder("binder", binder) }
                        val intent = Intent(HelperProtocol.BROADCAST_ACTION)
                            .setComponent(ComponentName("com.bydhud.bridge", "com.bydhud.bridge.adb.HelperBinderReceiver"))
                            .putExtra("token", token)
                            .putExtras(extras)
                        ctx!!.sendBroadcast(intent)
                    }.onFailure { writeLog("broadcast failed: ${it.message}") }
                }
                // 客户端 attach 后降到 60 秒一次：保留后备通道（App 重启后仍可拿到 Binder），
                // 又不会像旧实现那样每 10 秒唤醒 App 进程。
                Thread.sleep(if (clientAttached) 60_000L else 10_000L)
            }
        }.apply {
            isDaemon = true
            name = "bydhud-binder-broadcast"
            start()
        }
    }

    /** 反射导出当前固件认可的全部 BYD FID 符号与设备号常量。任何异常都不得让诊断信息缺失。 */
    private fun fidCatalog(): List<String> = synchronized(this) {
        if (cachedCatalog != null) return@synchronized cachedCatalog!!
        val out = ArrayList<String>(1024)
        val failures = ArrayList<String>(4)
        val roots = listOfNotNull(
            loadClass("android.hardware.bydauto.BYDAutoFeatureIds", failures),
            loadClass("android.hardware.bydauto.BYDAutoConstants", failures),
            // 个别固件把常量和符号拆在另外两个类里
            loadClass("android.hardware.bydauto.BYDAutoFeatureIdsEx", failures),
            loadClass("android.hardware.bydauto.BYDAutoConstant", failures)
        ).distinctBy { it.name }
        roots.forEach { root ->
            runCatching { collectConstants(root, "", out, 0) }
                .onFailure { e -> failures += "walk ${root.name}: ${rootMessage(e)}" }
        }
        val auto = AutoserviceTransact.diagnose()
        out += "META.AUTOSERVICE_DESC=${auto.first}"
        out += "META.AUTOSERVICE_FOUND=${auto.second}"
        out += "META.AUTOSERVICE_CANDIDATES=${auto.third.joinToString(",")}"
        out += "META.ANDROID_RELEASE=${getProp("ro.build.version.release")}"
        out += "META.BUILD_DISPLAY=${getProp("ro.build.display.id")}"
        out += "META.DEVICE_MODEL=${getProp("ro.product.model")}"
        out += "META.ROOTS=${roots.joinToString(",") { it.name.substringAfterLast('.') }}"
        out += "META.LOAD_FAILURES=${failures.joinToString(" | ")}"
        cachedCatalog = out
        writeLog("fid catalog entries=${out.size} roots=${roots.size} failures=$failures")
        out
    }

    private fun rootMessage(e: Throwable): String {
        val root = generateSequence(e) { it.cause }.last()
        return "${root.javaClass.simpleName}: ${root.message}"
    }

    private fun loadClass(name: String, failures: MutableList<String>): Class<*>? =
        runCatching { Class.forName(name) }
            .onFailure { failures += "$name -> ${rootMessage(it)}" }
            .getOrNull()
            ?.also { writeLog("loaded $name from ${runCatching { it.protectionDomain?.codeSource?.location }.getOrNull()}") }

    private var cachedCatalog: List<String>? = null

    private fun collectConstants(clazz: Class<*>, prefix: String, out: MutableList<String>, depth: Int) {
        if (depth > 4) return
        val name = if (prefix.isEmpty()) clazz.simpleName else "$prefix.${clazz.simpleName}"
        for (f in clazz.declaredFields) {
            runCatching {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) {
                    f.isAccessible = true
                    val v = f.get(null)
                    if (v is Int || v is Long) out += "$name.${f.name}=${(v as Number).toLong()}"
                }
            }
        }
        val inners = runCatching { clazz.declaredClasses }.getOrElse { e ->
            writeLog("declaredClasses(${clazz.name}) failed: ${rootMessage(e)}")
            emptyArray()
        }
        for (inner in inners) {
            collectConstants(inner, name, out, depth + 1)
        }
    }

    private fun getProp(key: String): String = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        cls.getMethod("get", String::class.java).invoke(null, key) as? String ?: ""
    }.getOrDefault("")

    private val logLock = Any()

    private fun writeLog(line: String) {
        // Binder 线程、广播线程、idle 线程都会写日志；SimpleDateFormat 非线程安全，
        // 不加锁会出现交错/损坏的日志行。
        runCatching {
            synchronized(logLock) {
                if (logFile.length() > 256 * 1024) {
                    val tail = logFile.readText().takeLast(64 * 1024)
                    logFile.writeText("....(trimmed)....\n$tail")
                }
                logFile.appendText("${fmt.format(Date())} $line\n")
            }
        }
    }
}
