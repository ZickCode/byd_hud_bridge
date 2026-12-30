package com.bydhud.bridge.adb

import com.bydhud.bridge.App
import com.bydhud.bridge.core.AdbStatus
import com.bydhud.bridge.core.Logs
import com.bydhud.bridge.core.VehicleData
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors

/**
 * 车机数据源：ADB 状态自检 + Helper 保活 + 批量读取 4 个 FID 字段。
 *
 * 稳定性设计（v1.7.9）：
 *  - 授权成功后不再每 3 秒新建 ADB 连接跑 `shell id`（车机 adbd 偶发慢/拒绝会导致
 *    authOk 被瞬间置 false，界面约 5 秒一次「离线→在线」闪烁）。改为每 60 秒轻量复核，
 *    且复核先走 CNXN 握手本身，失败还要再确认一次才判定掉线。
 *  - 采样单帧失败（binder 瞬时失败 / 挡位/信号某帧越界）先保持 1.5 秒宽限，连续失败
 *    才把状态切为离线/不可用，避免界面闪烁。
 *  - 授权成功后完全不做定时探测（v1.8.2）：状态只跟随真实数据通路，
 *    数据能读就始终保持「ADB 在线」；仅守护进程持续读取失败时才按需复核授权（15 秒节流），
 *    从根源上消除周期性「ADB 未授权→在线」闪动。
 *  - 守护进程拉起仍在独立后台线程并指数退避，poll() 永不阻塞。
 */
class CarVehicleSource(
    private val adb: AdbLocalClient,
    private val bootstrap: HelperBootstrap,
    private val client: HelperClient,
    private val catalog: FidCatalog
) {
    @Volatile var status: AdbStatus = AdbStatus.UNKNOWN
    @Volatile var detail: String = "初始化中"
    @Volatile var recovering: Boolean = false
        private set

    private var lastResolveMs = 0L

    @Volatile private var authOk = false
    @Volatile private var authChecked = false
    @Volatile private var authStage = "正在检查 ADB 授权..."
    @Volatile private var authLoopStarted = false
    @Volatile private var revalidateRequested = false
    @Volatile private var lastRevalidateAt = 0L
    private val authExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "adb-auth").apply { isDaemon = true }
    }

    /** 请求授权线程尽快复核一次 ADB 状态（例如守护进程重建失败时）。 */
    fun requestAuthRevalidate() {
        revalidateRequested = true
    }

    /**
     * 独立授权线程：未授权时保持一条连接等待用户在车机屏幕点「允许调试」。
     * 已授权后进入低频巡检（60 秒一次），不再高频新建连接干扰 adbd。
     */
    private fun startAuthLoop() {
        if (authLoopStarted) return
        synchronized(this) {
            if (authLoopStarted) return
            authLoopStarted = true
        }
        authExecutor.execute {
            Logs.i("CarSource", "auth loop started module=${com.bydhud.bridge.BuildConfig.VERSION_NAME} key=${runCatching { adb.keyFingerprint() }.getOrDefault("?")}")
            while (true) {
                try {
                    if (authOk) {
                        // v1.8.2：已授权后不再做定时新建连接的探测。
                        // 之前每 60 秒用新连接握手复核，adbd 偶发慢响应/拒绝就会被误判为
                        // 授权失效，authOk 被清空 → 界面瞬间「ADB 未授权」，随后授权流程
                        // 立即重新握手成功又切回「ADB 在线」，形成周期性闪动。
                        // 现在授权状态只由真实数据通路决定：数据一直能读就始终视为在线；
                        // 仅当守护进程持续读取失败、需要重建时才按需复核一次（带节流）。
                        if (!revalidateRequested) {
                            // 5 秒足够：这个线程只在需要复核授权时才干活，没必要 1Hz 空转
                            Thread.sleep(5000)
                            continue
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastRevalidateAt < 15_000L) {
                            Thread.sleep(500)
                            continue
                        }
                        lastRevalidateAt = now
                        revalidateRequested = false
                        val quick = runCatching {
                            adb.authorizeSession(3500L, sendPublicKey = false) { }
                        }.getOrDefault(AuthResult.ERROR)
                        if (quick == AuthResult.AUTHORIZED ||
                            runCatching { adb.isShellAuthorized(5000) }.getOrDefault(false)
                        ) {
                            Logs.i("CarSource", "ADB auth revalidate ok")
                            continue
                        }
                        if (quick == AuthResult.UNREACHABLE) {
                            runCatching { adb.autoDetectEndpoint() }
                        }
                        Logs.w("CarSource", "ADB auth revalidate failed (quick=$quick), entering auth flow")
                        authOk = false
                    }

                    val probe = runCatching { adb.quickProbe() }.getOrNull()
                    if (probe != null) {
                        authChecked = true
                        authStage = "ADB 未就绪：$probe"
                        val found = runCatching { adb.autoDetectEndpoint() }.getOrDefault(false)
                        if (found) {
                            authStage = "已定位 adbd ${adb.host}:${adb.port}，正在检查授权..."
                            continue
                        }
                        val restore = AdbRecovery.tryRestore(App.context())
                        authStage = "ADB 未就绪：$probe · 自动恢复：$restore"
                        Thread.sleep(2500)
                        continue
                    }

                    authChecked = true
                    // 端口已通但未授权：先确保系统开关为开（值已是 1 时不会重复写，避免重启 adbd）
                    AdbRecovery.tryRestore(App.context())
                    var lastStage = ""
                    authStage = "端口 ${adb.port} 已通，正在触发「允许调试」授权..."
                    val r = adb.authorizeSession(90_000L) { s ->
                        if (s != lastStage) {
                            lastStage = s
                            Logs.i("AdbAuth", "stage=$s host=${adb.host}:${adb.port}")
                        }
                        authStage = s
                    }
                    when (r) {
                        AuthResult.AUTHORIZED -> {
                            authOk = true
                            authStage = "ADB 已授权"
                            Logs.i("CarSource", "ADB authorized at ${adb.host}:${adb.port}")
                            // 授权完成，撤掉无障碍服务，避免它常驻接收全局窗口事件
                            AdbRecovery.disableAccessibility(App.context())
                            // 刚授权成功，强制重新拉起/识别一次
                            helperReady = false
                            ensureGapMs = 0L
                            lastEnsureEndMs = 0L
                        }
                        AuthResult.PENDING -> {
                            authStage = "等待车机屏幕点「允许调试」（90 秒后自动重新触发弹窗）"
                            Thread.sleep(1200)
                        }
                        AuthResult.UNREACHABLE -> {
                            authStage = "ADB 端口已断开，正在重新查找 adbd"
                            Thread.sleep(1500)
                        }
                        AuthResult.ERROR -> {
                            authStage = "ADB 授权握手异常，将自动重试"
                            Thread.sleep(2000)
                        }
                    }
                } catch (t: Throwable) {
                    Logs.e("CarSource", "auth loop error", t)
                    runCatching { Thread.sleep(2000) }
                }
            }
        }
    }

    @Volatile private var helperReady = false
    @Volatile private var ensuring = false
    @Volatile private var lastEnsureEndMs = 0L
    @Volatile private var ensureGapMs = 0L
    @Volatile private var ensureAttempts = 0
    @Volatile private var lastEnsureError = ""
    private val ensureExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "helper-ensure").apply { isDaemon = true }
    }

    /** FID 探测专用线程：一次 resolve() 可能要几百毫秒到数秒，绝不能在采样线程里同步跑。 */
    private val resolveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fid-resolve").apply { isDaemon = true }
    }
    @Volatile private var resolving = false

    /** 后台拉起守护进程；失败按 2s→4s→8s→16s→20s 退避，成功则清空退避。 */
    private fun scheduleEnsure(now: Long) {
        if (ensuring) return
        if (ensureGapMs > 0L && now - lastEnsureEndMs < ensureGapMs) return
        ensuring = true
        ensureAttempts++
        ensureExecutor.execute {
            val ok = runCatching { runBlocking { bootstrap.ensure(App.context()) } }.getOrNull() == true
            if (ok) {
                helperReady = true
                ensureGapMs = 0L
                ensureAttempts = 0
                lastEnsureError = ""
                Logs.i("CarSource", "helper ready")
            } else {
                val tail = bootstrap.daemonLog()
                lastEnsureError = tail.lineSequence().lastOrNull { it.isNotBlank() }?.takeLast(160) ?: ""
                ensureGapMs = if (ensureGapMs <= 0L) 2000L else (ensureGapMs * 2).coerceAtMost(20_000L)
                Logs.w("CarSource", "helper not ready (attempt=$ensureAttempts, next=${ensureGapMs}ms) log=${tail.takeLast(160)}")
                // 守护进程起不来可能是 ADB 授权已失效，让授权线程复核一次
                requestAuthRevalidate()
            }
            lastEnsureEndMs = System.currentTimeMillis()
            ensuring = false
        }
    }

    // 单帧失败宽限：避免 binder 瞬时失败或某帧信号越界导致界面闪烁
    private var failSinceMs = 0L
    private var lastOkData: VehicleData? = null
    private val FAIL_GRACE_MS = 300L

    private fun softFail(newStatus: AdbStatus, newDetail: String, onExpire: () -> Unit = {}): VehicleData {
        val now = System.currentTimeMillis()
        if (failSinceMs == 0L) failSinceMs = now
        val held = lastOkData
        if (held != null && now - failSinceMs < FAIL_GRACE_MS) {
            return held
        }
        failSinceMs = 0L
        lastOkData = null
        status = newStatus
        detail = newDetail
        recovering = true
        onExpire()
        return VehicleData.invalid()
    }

    fun poll(): VehicleData {
        startAuthLoop()
        if (!authOk) {
            helperReady = false
            recovering = true
            failSinceMs = 0L
            lastOkData = null
            if (!authChecked) {
                status = AdbStatus.CONNECTING
                detail = "正在检查 ADB 授权..."
            } else {
                status = AdbStatus.NO_PERMISSION
                detail = authStage
            }
            return VehicleData.invalid()
        }

        if (!helperReady) {
            val t = System.currentTimeMillis()
            scheduleEnsure(t)
            status = AdbStatus.STARTING_HELPER
            val remainSec = if (ensureGapMs <= 0L) 0 else ((ensureGapMs - (t - lastEnsureEndMs)).coerceAtLeast(0) / 1000).toInt()
            detail = when {
                ensuring && ensureAttempts <= 1 -> "正在以 shell 权限启动守护进程"
                lastEnsureError.isNotBlank() ->
                    "守护进程启动失败（已试 $ensureAttempts 次），${remainSec.coerceAtLeast(1)} 秒后自动重试 · $lastEnsureError"
                else -> "守护进程启动失败（已试 $ensureAttempts 次），${remainSec.coerceAtLeast(1)} 秒后自动重试"
            }
            recovering = true
            return VehicleData.invalid()
        }

        // ADB 已授权后，FID 未凑齐时在后台线程重新探测（车辆刚上电或刚授权时可能读不到）。
        // 旧实现在采样线程里同步 resolve()：一次探测最多 150 候选 × 2 次采样，
        // 会卡住几百毫秒到数秒，期间 20~100Hz 循环停摆，ESP32 侧 300ms 看门狗直接清屏。
        var mapped = catalog.mappingsOrEmpty()
        val nowMs = SystemClock.elapsedRealtime()
        if (mapped.size < VehicleField.entries.size) {
            status = AdbStatus.FID_PENDING
            detail = "正在识别车况 FID 字段..."
            recovering = true
            if (!resolving && (lastResolveMs == 0L || nowMs - lastResolveMs > 10_000L)) {
                resolving = true
                lastResolveMs = nowMs
                resolveExecutor.execute {
                    runCatching { catalog.resolve() }
                        .onSuccess { Logs.i("CarSource", "FID resolved: ${it.summary}") }
                        .onFailure { Logs.w("CarSource", "FID resolve failed: ${it.message}") }
                    resolving = false
                }
            }
            mapped = catalog.mappingsOrEmpty()
            if (mapped.size < VehicleField.entries.size) {
                val missing = VehicleField.entries.filterNot { mapped.containsKey(it) }.joinToString("/") { it.key }
                detail = "FID 未完全识别（${mapped.size}/4），缺 $missing；可在诊断页点「重新识别 FID」或导出目录"
                return VehicleData.invalid()
            }
        }

        // 单次 Binder 事务批量读 4 个字段，满足 50~100 Hz 低延迟要求
        val specs = VehicleField.entries.map { f ->
            val m = mapped.getValue(f)
            AutoReadSpec(m.iface, m.device, m.fid, m.txCode)
        }
        val results = runCatching { client.readBatch(specs) }.getOrNull()
        if (results == null || results.size != specs.size) {
            // 守护进程可能被杀/崩溃/重启：宽限期内先保留上一帧，连续失败再让后台线程重建
            return softFail(AdbStatus.STARTING_HELPER, "autoservice 连接中断，正在重建守护进程") {
                helperReady = false
                ensureGapMs = 0L
                lastEnsureEndMs = 0L
                requestAuthRevalidate()
            }
        }

        val values = VehicleField.entries.mapIndexedNotNull { idx, f ->
            val (st, raw) = results[idx]
            if (st < 0) return@mapIndexedNotNull null
            val v = mapped.getValue(f).decoder.decode(raw)
            if (f.min <= v && v <= f.max) f to v else null
        }.toMap()

        if (values.size != VehicleField.entries.size) {
            // 某帧偶发越界（例如换挡瞬间 raw=0）：宽限期内沿用上一帧，连续失败才显示暂无信息
            return softFail(AdbStatus.LOST, "车况信号暂不可用（车辆可能未上电）")
        }

        val data = VehicleData(
            speedKmh = values.getValue(VehicleField.SPEED),
            // BYD GEARBOX_AUTO_MODE_TYPE 原始枚举：1=P, 2=R, 3=N, 4=D；转换成 0..3
            gear = (values.getValue(VehicleField.GEAR).toInt().coerceIn(1, 4)) - 1,
            socPct = values.getValue(VehicleField.SOC),
            rangeKm = values.getValue(VehicleField.RANGE),
            valid = true,
            timestampMs = SystemClock.elapsedRealtime(),
            source = VehicleData.Source.CAR
        )
        failSinceMs = 0L
        lastOkData = data
        recovering = false
        status = AdbStatus.OK
        detail = "autoservice 实时数据正常"
        return data
    }
}
