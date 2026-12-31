package com.bydhud.bridge.bt

import android.content.Context
import com.bydhud.bridge.App
import com.bydhud.bridge.core.BtStatus
import com.bydhud.bridge.core.Logs
import com.bydhud.bridge.core.Prefs

/**
 * 蓝牙链路门面：同时持有经典蓝牙 SPP 与 BLE 两个实现，
 * 根据设置项 [Prefs.btProtocol] 选择当前生效的一个（默认 BLE）。
 *
 * 切换协议时立即停掉旧链路并按新协议重新启动（自动重连上次设备，MAC 地址两者通用）。
 */
class BtLinkManager(private val context: Context) {
    // 注意：本类在 TelemetryService 的字段初始化阶段（Service 构造函数内）被创建，
    // 此时系统尚未 attach Context，`context.applicationContext` 会抛 NPE。
    // 因此这里只保存原始引用，真正取 applicationContext 延后到首次使用时。
    private val spp = SppManager(context)
    private val ble = BleManager(context)

    @Volatile private var running: Boolean = false

    @Volatile var protocol: String = App.prefs.btProtocol
        private set

    /** 当前生效的链路实现，UI 与诊断都应通过它读取状态。 */
    val active: TelemetryLink
        get() = if (protocol == Prefs.BT_SPP) spp else ble

    fun start() {
        protocol = App.prefs.btProtocol
        if (running) return
        running = true
        Logs.i("BtLink", "start protocol=$protocol")
        active.start()
    }

    fun stop() {
        running = false
        spp.stop()
        ble.stop()
        Logs.i("BtLink", "stopped")
    }

    /** 切换蓝牙协议（[Prefs.BT_BLE] / [Prefs.BT_SPP]），立即生效并持久化。 */
    fun setProtocol(value: String) {
        val next = if (value == Prefs.BT_SPP) Prefs.BT_SPP else Prefs.BT_BLE
        if (next == protocol) {
            App.prefs.btProtocol = next
            return
        }
        Logs.i("BtLink", "switch protocol $protocol -> $next")
        val wasRunning = running
        active.stop()
        protocol = next
        App.prefs.btProtocol = next
        if (wasRunning) active.start()
    }

    val status: BtStatus get() = active.status
    val deviceName: String get() = active.deviceName
    val mac: String get() = active.mac
    val framesSent: Long get() = active.framesSent
    val writeErrors: Long get() = active.writeErrors
    val lastSendMs: Long get() = active.lastSendMs
    val lastError: String get() = active.lastError

    fun send(data: com.bydhud.bridge.core.VehicleData, adbRecovering: Boolean = false): Boolean =
        active.send(data, adbRecovering)

    fun reconnectNow() = active.reconnectNow()
    fun disconnect() = active.disconnect()
    fun hasPermissions(): Boolean = active.hasPermissions()
    fun adapterPresent(): Boolean = active.adapterPresent()
    fun isEnabled(): Boolean = active.isEnabled()
    fun bondedDevices(): List<BtDeviceInfo> = active.bondedDevices()

    fun startScan(onFound: (BtDeviceInfo) -> Unit, onState: (String) -> Unit): String =
        active.startScan(onFound, onState)

    fun stopScan() = active.stopScan()

    fun connectAddress(address: String, onResult: ((Boolean) -> Unit)? = null) =
        active.connectAddress(address, onResult)

    fun diagnostic(): String = "协议=${if (protocol == Prefs.BT_SPP) "经典蓝牙 SPP" else "BLE"} · " + active.diagnostic()
    fun statusSummary(): String = active.statusSummary()

    companion object {
        fun protocolLabel(value: String): String = if (value == Prefs.BT_SPP) "经典蓝牙 SPP" else "BLE"
    }
}
