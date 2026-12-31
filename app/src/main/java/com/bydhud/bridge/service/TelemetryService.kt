package com.bydhud.bridge.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import com.bydhud.bridge.App
import com.bydhud.bridge.adb.AdbLocalClient
import com.bydhud.bridge.adb.CarVehicleSource
import com.bydhud.bridge.adb.FidCatalog
import com.bydhud.bridge.adb.HelperBinderReceiver
import com.bydhud.bridge.adb.HelperBootstrap
import com.bydhud.bridge.adb.HelperClient
import com.bydhud.bridge.core.AdbStatus
import com.bydhud.bridge.core.BtStatus
import com.bydhud.bridge.core.Logs
import com.bydhud.bridge.core.MetricLibrary
import com.bydhud.bridge.core.RuntimeState
import com.bydhud.bridge.bt.BtLinkManager
import com.bydhud.bridge.testchannel.TestSource
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

/** 常驻前台服务：统一驱动车况采样、测试通道、蓝牙发送与状态上报。 */
class TelemetryService : Service() {
    private val token = UUID.randomUUID().toString()
    val helperClient = HelperClient(token)
    val adbClient = AdbLocalClient(App.prefs.adbPort)
    val helperBootstrap = HelperBootstrap(adbClient, helperClient)
    val fidCatalog = FidCatalog(helperClient)
    val carSource = CarVehicleSource(adbClient, helperBootstrap, helperClient, fidCatalog)
    val testSource = TestSource()
    val btLink = BtLinkManager(this)

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
            Logs.e("Telemetry", "loop error", t)
        }
    )
    private var loopJob: kotlinx.coroutines.Job? = null
    private val binderReceiver = HelperBinderReceiver()

    override fun onCreate() {
        super.onCreate()
        instance = this
        HelperBinderReceiver.AppHolder.client = helperClient
        val filter = IntentFilter(com.bydhud.bridge.adb.HelperProtocol.BROADCAST_ACTION)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                // 守护进程以 shell UID 投递 Binder，需 EXPORTED；由 token + 接口描述符双重校验保证安全
                registerReceiver(binderReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION") registerReceiver(binderReceiver, filter)
            }
        }.onFailure { Logs.w("Telemetry", "register HelperBinderReceiver: ${it.message}") }
        btLink.start()
        startForegroundSafe()
        startLoop()
        startMetricLoop()
        Logs.i("Telemetry", "service started")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafe()
        if (loopJob?.isActive != true) startLoop()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // 依赖 START_STICKY 由系统重启；没有 alarm/BootReceiver 兜底（旧注释是误导）
        Logs.w("Telemetry", "service destroyed; relying on START_STICKY restart")
        loopJob?.cancel()
        btLink.stop()
        runCatching { unregisterReceiver(binderReceiver) }
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundSafe() {
        createChannel()
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, com.bydhud.bridge.ui.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(com.bydhud.bridge.R.string.app_name))
            .setContentText(getString(com.bydhud.bridge.R.string.channel_notification))
            .setSmallIcon(com.bydhud.bridge.R.drawable.ic_launcher)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()
        runCatching {
            // 只声明 connectedDevice：dataSync 在 targetSdk 34+ 有 6 小时超时限制，
            // 而本服务并不做数据同步。
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                @Suppress("DEPRECATION") startForeground(1, notification)
            }
        }.onFailure {
            Logs.w("Telemetry", "startForeground typed failed: ${it.message}")
            runCatching { @Suppress("DEPRECATION") startForeground(1, notification) }
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "车况桥接", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun startLoop() {
        loopJob?.cancel()
        loopJob = scope.launch {
            var framesAtLastStat = 0L
            var statMs = SystemClock.elapsedRealtime()
            // 发送频率缓存：旧实现每帧读 SharedPreferences（100Hz = 200 次/秒内存查询）
            var hzCache = App.prefs.sendHz
            while (isActive) {
                val t0 = SystemClock.elapsedRealtime()
                val hz = hzCache
                val isTest = testChannelActive
                val data = if (isTest) testSource.poll() else carSource.poll()
                val adbStatus = if (isTest) com.bydhud.bridge.core.AdbStatus.OK else carSource.status
                val adbDetail = if (isTest) "手机测试通道（不依赖 ADB）" else carSource.detail
                val btStatus = when {
                    !btLink.hasPermissions() -> BtStatus.NO_PERMISSION
                    btLink.status == BtStatus.CONNECTED || btLink.status == BtStatus.CONNECTING -> btLink.status
                    !btLink.isEnabled() -> BtStatus.OFF
                    else -> btLink.status
                }

                // ADB 掉线时只发 valid=0 空帧，绝不把上一次车速/挡位继续送给 HUD
                val recovering = !isTest && carSource.recovering
                btLink.send(data, recovering)

                // 界面不可见时不构造 AppState、不发射 StateFlow：这是后台最大的一笔无谓开销
                if (RuntimeState.uiVisible) {
                    RuntimeState.update { s ->
                        s.copy(
                            vehicle = data,
                            adb = adbStatus,
                            adbDetail = adbDetail,
                            bt = btStatus,
                            btDeviceName = btLink.deviceName,
                            btMac = btLink.mac,
                            testChannel = isTest,
                            sendHz = hz,
                            btProtocol = btLink.protocol
                        )
                    }
                }

                // 自适应周期：蓝牙未连时 1 秒；蓝牙和 ADB 都没就绪（熄火待机）时 5 秒，
                // 尽量少唤醒 CPU；ADB/FID 未就绪时 500ms 驱动恢复；
                // 只有真正需要转发时才跑用户设定的频率。
                val periodMs = when {
                    isTest -> 1000L / hz.coerceIn(1, 100)
                    btLink.status != BtStatus.CONNECTED ->
                        if (carSource.status == AdbStatus.OK) 1000L else 5000L
                    carSource.status != AdbStatus.OK -> 500L
                    else -> 1000L / hz.coerceIn(1, 100)
                }
                val elapsed = SystemClock.elapsedRealtime() - t0
                if (elapsed < periodMs) delay(periodMs - elapsed)

                val now = SystemClock.elapsedRealtime()
                if (now - statMs >= 1000L) {
                    // 设置页改频率后 1 秒内生效
                    hzCache = App.prefs.sendHz
                    if (RuntimeState.uiVisible) {
                        val actual = (btLink.framesSent - framesAtLastStat) * 1000f / (now - statMs)
                        val map = fidCatalog.mappingsOrEmpty()
                        RuntimeState.update { s ->
                            s.copy(
                                actualHz = actual,
                                framesSent = btLink.framesSent,
                                writeErrors = btLink.writeErrors,
                                fidSummary = if (map.size == 4) "FID 已就绪 (4/4)" else "FID 命中 ${map.size}/4"
                            )
                        }
                    }
                    framesAtLastStat = btLink.framesSent
                    statMs = now
                }
            }
        }
    }

    /** 扩展车辆数据采样：每 0.5 秒批量读取首页勾选的字段，不影响 50/100Hz 核心车速链路。 */
    private fun startMetricLoop() {
        scope.launch {
            while (isActive) {
                try {
                    val selected = MetricLibrary.parseSelection(App.prefs.homeMetrics)
                    // 界面不可见时连扩展字段都不读：没有接收端，读出来也没人看
                    val online = RuntimeState.uiVisible && !testChannelActive && carSource.status == AdbStatus.OK
                    val values = if (selected.isNotEmpty() && online) {
                        runCatching { fidCatalog.resolveMetrics() }
                        runCatching { fidCatalog.readMetrics(selected) }.getOrDefault(emptyMap())
                    } else {
                        emptyMap()
                    }
                    if (RuntimeState.uiVisible) {
                        RuntimeState.update { s ->
                            if (s.extras == values && s.selectedMetrics == selected) s
                            else s.copy(extras = values, selectedMetrics = selected)
                        }
                    }
                } catch (t: Throwable) {
                    Logs.e("Telemetry", "metric loop error", t)
                }
                // 界面不可见时 5 秒一次即可，避免待机时 2Hz 空转
                delay(if (RuntimeState.uiVisible) 500L else 5_000L)
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "byd_hud_bridge"
        @Volatile
        var instance: TelemetryService? = null
            private set

        /**
         * 测试通道开关：只存在于内存，绝不持久化。
         *
         * 旧实现写进 SharedPreferences：进入测试通道后按 Home 键不会走 onDestroy，
         * testChannel 会一直是 true，车机继续把 TestSource 的 60km/h 发给 ESP32；
         * 重启车机后也仍然是测试通道。对 HUD 来说"显示假车速"比"没有数据"危险得多，
         * 所以进程重启后的默认值必须是车机通道。
         */
        @Volatile
        var testChannelActive: Boolean = false

        fun start(context: Context) {
            runCatching {
                context.startForegroundService(Intent(context, TelemetryService::class.java))
            }.onFailure {
                Logs.w("Telemetry", "startForegroundService failed: ${it.message}")
                runCatching { context.startService(Intent(context, TelemetryService::class.java)) }
            }
        }
    }
}
