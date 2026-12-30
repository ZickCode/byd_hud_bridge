package com.bydhud.esp32sim

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

data class SimState(
    val link: LinkState = LinkState.STOPPED,
    val detail: String = "",
    val telemetry: Telemetry = Telemetry(),
    val validFrames: Long = 0,
    val invalidFrames: Long = 0,
    val crcErrors: Long = 0,
    val lostFrames: Long = 0,
    val measuredHz: Float = 0f,
    val lastFrameMs: Long = 0L
)

/** UI 与服务共享的只读状态流。 */
object SimStore {
    private val _state = MutableStateFlow(SimState())
    val state: StateFlow<SimState> = _state
    // 原子 CAS：SPP 读线程和 UI 线程都会写，非原子的读-改-写会丢更新
    fun update(block: (SimState) -> SimState) { _state.update { block(it) } }
    fun resetStats() { _state.value = _state.value.copy(validFrames = 0, invalidFrames = 0, crcErrors = 0, lostFrames = 0, measuredHz = 0f) }
}

class SimService : Service() {
    private lateinit var parser: FrameParser
    private var server: SppServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        parser = FrameParser()
        startForegroundCompat()
        server = SppServer(this, parser) { event ->
            when (event) {
                is SppServer.Event.Status -> SimStore.update {
                    it.copy(link = event.state, detail = event.detail)
                }
                is SppServer.Event.Frame -> SimStore.update {
                    it.copy(
                        telemetry = event.data,
                        validFrames = parser.validFrames,
                        invalidFrames = parser.invalidFrames,
                        crcErrors = parser.crcErrors,
                        lostFrames = parser.lostFrames,
                        measuredHz = parser.measuredHz,
                        lastFrameMs = parser.lastFrameMs
                    )
                }
            }
        }
        server?.start()
    }

    fun resetStats() {
        parser.resetStats()
        SimStore.resetStats()
    }

    fun restartListener() {
        server?.restart()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        server?.stop()
        instance = null
        SimStore.update { it.copy(link = LinkState.STOPPED, detail = "") }
        // 显式移除前台通知，避免"关闭接听"后通知栏还留着一条
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val channelId = "esp32_sim_listen"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
                    .apply { description = getString(R.string.channel_desc) }
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("ESP32 模拟器运行中")
            .setContentText("模拟 ESP32 接收车机蓝牙车况")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(1, notification)
            }
        }.onFailure {
            // 蓝牙权限未授予时 connectedDevice 类型可能被系统拒绝，退回无类型前台服务
            runCatching { startForeground(1, notification) }
        }
    }

    companion object {
        @Volatile var instance: SimService? = null
    }
}
