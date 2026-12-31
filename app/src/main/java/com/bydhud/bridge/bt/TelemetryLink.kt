package com.bydhud.bridge.bt

import com.bydhud.bridge.core.BtStatus
import com.bydhud.bridge.core.VehicleData

/** 蓝牙设备的统一描述（经典蓝牙与 BLE 共用），供设备管理页展示。 */
data class BtDeviceInfo(
    val name: String,
    val address: String,
    val rssi: Int? = null,
    val bonded: Boolean = false,
    /** BLE 广播中是否带有本应用的 NUS 服务 UUID（经典蓝牙恒为 false） */
    val hasServiceUuid: Boolean = false
)

/**
 * 车辆数据蓝牙链路的统一抽象：
 *  - [SppManager] 经典蓝牙 SPP（RFCOMM）
 *  - [BleManager] BLE GATT（NUS 风格服务，写特征）
 *
 * 两者对外暴露完全相同的状态与发送接口，上层（TelemetryService / 设备管理页 / 诊断页）
 * 不再关心底层是哪种蓝牙协议，[BtLinkManager] 根据设置中的协议选择当前生效的实现。
 */
interface TelemetryLink {
    /** 展示用协议名：BLE / 经典蓝牙 SPP */
    val protocolLabel: String
    val status: BtStatus
    val deviceName: String
    val mac: String
    val framesSent: Long
    val writeErrors: Long
    val lastSendMs: Long
    val lastError: String

    fun start()
    fun stop()
    fun send(data: VehicleData, adbRecovering: Boolean = false): Boolean
    fun reconnectNow()
    fun disconnect()
    fun hasPermissions(): Boolean
    fun adapterPresent(): Boolean
    fun isEnabled(): Boolean

    /** 已配对设备（BLE 不使用经典配对，返回空列表） */
    fun bondedDevices(): List<BtDeviceInfo>

    /** 开始扫描。返回空串表示已启动，否则返回失败原因。onFound / onState 保证在主线程回调。 */
    fun startScan(onFound: (BtDeviceInfo) -> Unit, onState: (String) -> Unit): String
    fun stopScan()

    /** 按 MAC 地址连接；onResult 在主线程回调。 */
    fun connectAddress(address: String, onResult: ((Boolean) -> Unit)? = null)

    fun diagnostic(): String
    fun statusSummary(): String
}
