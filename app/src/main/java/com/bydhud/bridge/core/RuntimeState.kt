package com.bydhud.bridge.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class AdbStatus(val label: String) {
    UNKNOWN("检测中"),
    OK("ADB 在线"),
    CONNECTING("ADB 连接中"),
    STARTING_HELPER("守护进程启动中"),
    FID_PENDING("ADB 在线 · 识别数据字段"),
    LOST("ADB 未连接"),
    NO_PERMISSION("ADB 未授权")
}

enum class BtStatus(val label: String) {
    OFF("蓝牙关闭"),
    NO_PERMISSION("缺少蓝牙权限"),
    NO_DEVICE("未绑定设备"),
    DISCONNECTED("蓝牙未连接"),
    CONNECTING("蓝牙连接中"),
    CONNECTED("蓝牙已连接"),
    ERROR("蓝牙连接失败")
}

data class AppState(
    val vehicle: VehicleData = VehicleData.invalid(),
    val adb: AdbStatus = AdbStatus.UNKNOWN,
    val adbDetail: String = "",
    val bt: BtStatus = BtStatus.DISCONNECTED,
    val btDeviceName: String = "",
    val btMac: String = "",
    val btProtocol: String = "ble",
    val testChannel: Boolean = false,
    val sendHz: Int = 50,
    val actualHz: Float = 0f,
    val framesSent: Long = 0L,
    val writeErrors: Long = 0L,
    val fidSummary: String = "未探测",
    val extras: Map<String, Float> = emptyMap(),
    val selectedMetrics: List<String> = emptyList()
)

/** 进程内共享状态：TelemetryService 写入，MainActivity 订阅展示。 */
object RuntimeState {
    /** 主界面/测试页是否可见：不可见时服务跳过 AppState 构造和 StateFlow 发射，省 CPU。 */
    @Volatile var uiVisible: Boolean = false

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    fun update(transform: (AppState) -> AppState) {
        // 必须用原子 CAS：采样循环（50~100Hz）、指标循环（2Hz）、设置页都会并发调用，
        // `_state.value = transform(_state.value)` 的读-改-写不是原子的，会互相覆盖丢更新
        // （表现为数据卡片数值回跳、状态闪旧值）。
        _state.update { transform(it) }
    }
}
