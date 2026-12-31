package com.bydhud.bridge.bt

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.bydhud.bridge.App
import com.bydhud.bridge.core.BtStatus
import com.bydhud.bridge.core.FrameCodec
import com.bydhud.bridge.core.Logs
import com.bydhud.bridge.core.VehicleData
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.min

/**
 * BLE 中心设备（Central）管理器：连接 ESP32 BLE 外设并把 16 字节 SPP 帧原样写入写特征。
 *
 * GATT 约定（与 ESP32 参考固件一致，采用 Nordic UART Service 的 UUID 布局）：
 *  - 服务  6E400001-B5A3-F393-E0A9-E50E24DCCA9E
 *  - 写特征 6E400002-...   App → ESP32，Write Without Response，每帧 16 字节（FrameCodec）
 *  - 通知特征 6E400003-... ESP32 → App（当前仅打开通知，不解析）
 *
 * 帧格式与经典蓝牙 SPP 完全相同，因此 ESP32 侧解析逻辑可以复用。
 * 注意：BLE 不适合长时间 100Hz 连续写（连接间隔与协议栈队列限制），建议 10~20Hz。
 */
class BleManager(private val context: Context) : TelemetryLink {
    override val protocolLabel: String = "BLE"

    @Volatile override var status: BtStatus = BtStatus.DISCONNECTED
    @Volatile override var deviceName: String = ""
    @Volatile override var mac: String = ""
    @Volatile override var framesSent: Long = 0L
    @Volatile override var writeErrors: Long = 0L
    @Volatile override var lastSendMs: Long = 0L
    @Volatile override var lastError: String = ""
        private set
    @Volatile var discoveryActive: Boolean = false
        private set

    // 延迟解析：BleManager 会在 TelemetryService 构造阶段（Service 尚未 attach）被创建，
    // 此时直接取 context.applicationContext 会抛 NullPointerException。
    private val appContext: Context by lazy { context.applicationContext }

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var rxChar: BluetoothGattCharacteristic? = null
    @Volatile private var connecting: Boolean = false
    @Volatile private var started: Boolean = false
    private var backoffMs: Long = 1000L

    /**
     * 发送队列容量比 SPP 小（8 帧）：BLE 单次连接间隔内能发出去的包有限，
     * 与其积压旧帧不如直接丢最旧，保证 HUD 显示的是当前车速。
     */
    private val queue = Channel<ByteArray>(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val handler = CoroutineExceptionHandler { _, t -> Logs.e("Ble", "coroutine error", t) }
    private var scope: CoroutineScope? = null
    private var connectExecutor: ExecutorService? = null
    private var writerJob: Job? = null
    private var reconnectJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var scanCallback: ScanCallback? = null
    private var scanTimeout: Runnable? = null
    @Volatile private var pendingResult: ((Boolean) -> Unit)? = null

    /** 每次现取适配器，不缓存权限未授予时的 null 结果。 */
    private fun adapter(): BluetoothAdapter? = runCatching {
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
    }.onFailure { Logs.w("Ble", "getAdapter: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()

    private fun granted(perm: String): Boolean = runCatching {
        appContext.checkCallingOrSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun permissionSummary(): String {
        val pairs = if (Build.VERSION.SDK_INT >= 31) {
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT to "CONNECT",
                Manifest.permission.BLUETOOTH_SCAN to "SCAN"
            )
        } else {
            listOf(
                Manifest.permission.BLUETOOTH to "BT",
                Manifest.permission.BLUETOOTH_ADMIN to "ADMIN",
                Manifest.permission.ACCESS_FINE_LOCATION to "LOC"
            )
        }
        return pairs.joinToString(",") { (perm, label) -> "$label=" + if (granted(perm)) "1" else "0" }
    }

    override fun hasPermissions(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
        return needed.all { granted(it) }
    }

    override fun adapterPresent(): Boolean = adapter() != null

    override fun isEnabled(): Boolean {
        if (!hasPermissions()) return false
        return runCatching { adapter()?.isEnabled == true }.getOrDefault(false)
    }

    override fun bondedDevices(): List<BtDeviceInfo> = emptyList()

    // ───────────────────────── 生命周期 ─────────────────────────

    override fun start() {
        if (started) return
        started = true
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        connectExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ble-connect").apply { isDaemon = true }
        }
        backoffMs = 1000L
        scheduleReconnect(1000L)
    }

    override fun stop() {
        started = false
        stopScan()
        writerJob?.cancel()
        writerJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        connecting = false
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        closeGattInternal()
        drainQueue()
        status = BtStatus.DISCONNECTED
        completePending(false)
        scope?.cancel()
        scope = null
        connectExecutor?.shutdown()
        connectExecutor = null
    }

    // ───────────────────────── 扫描 ─────────────────────────

    override fun startScan(onFound: (BtDeviceInfo) -> Unit, onState: (String) -> Unit): String {
        if (!hasPermissions()) {
            lastError = "缺少蓝牙权限（附近设备），请先点「授予蓝牙权限」"
            onState(lastError)
            return lastError
        }
        val a = adapter()
        if (a == null) {
            lastError = "蓝牙适配器不可用（系统蓝牙服务未就绪）"
            onState(lastError)
            return lastError
        }
        if (!isEnabled()) {
            lastError = "系统蓝牙未开启，无法扫描 BLE 设备"
            onState(lastError)
            return lastError
        }
        val scanner = runCatching { a.bluetoothLeScanner }.getOrNull()
        if (scanner == null) {
            lastError = "系统未提供 BLE 扫描器"
            onState(lastError)
            return lastError
        }
        stopScan()
        // 同一设备会多次回调（普通广播 + 扫描响应）：仅在首次或补全到真实设备名时才上报
        val seen = HashMap<String, String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev: BluetoothDevice = result.device ?: return
                val addr = runCatching { dev.address }.getOrNull() ?: return
                val scanName = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                val name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: scanName ?: addr
                val prevName = seen[addr]
                if (prevName != null && !(prevName == addr && name != addr)) return
                seen[addr] = name
                val hasNus = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
                val info = BtDeviceInfo(
                    name = name,
                    address = addr,
                    rssi = result.rssi,
                    bonded = false,
                    hasServiceUuid = hasNus
                )
                mainHandler.post { onFound(info) }
            }

            override fun onScanFailed(errorCode: Int) {
                stopScan()
                val msg = "BLE 扫描失败（错误码 $errorCode）"
                lastError = msg
                Logs.w("Ble", msg)
                mainHandler.post { onState(msg) }
            }
        }
        return try {
            scanner.startScan(
                null,
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                cb
            )
            scanCallback = cb
            discoveryActive = true
            lastError = ""
            Logs.i("Ble", "scan started")
            onState("正在扫描 BLE 设备…")
            val timeout = Runnable {
                if (discoveryActive) {
                    stopScan()
                    onState("扫描结束（超时）")
                }
            }
            scanTimeout = timeout
            mainHandler.postDelayed(timeout, 12_000L)
            ""
        } catch (e: SecurityException) {
            stopScan()
            lastError = "扫描被拒绝（权限不足）：${e.message}"
            Logs.w("Ble", lastError)
            onState(lastError)
            lastError
        } catch (e: Exception) {
            stopScan()
            lastError = "扫描失败：${e.javaClass.simpleName}: ${e.message}"
            Logs.w("Ble", lastError)
            onState(lastError)
            lastError
        }
    }

    override fun stopScan() {
        scanTimeout?.let { mainHandler.removeCallbacks(it) }
        scanTimeout = null
        val cb = scanCallback
        scanCallback = null
        discoveryActive = false
        if (cb != null) runCatching { adapter()?.bluetoothLeScanner?.stopScan(cb) }
    }

    // ───────────────────────── 连接 ─────────────────────────

    override fun connectAddress(address: String, onResult: ((Boolean) -> Unit)?) {
        if (!hasPermissions()) {
            status = BtStatus.NO_PERMISSION
            lastError = "缺少蓝牙权限"
            onResult?.invoke(false)
            return
        }
        if (address.isBlank()) {
            lastError = "无效的设备地址"
            onResult?.invoke(false)
            return
        }
        if (connecting) {
            onResult?.invoke(false)
            return
        }
        if (status == BtStatus.CONNECTED && gatt != null) {
            onResult?.invoke(true)
            return
        }
        val a = adapter()
        if (a == null) {
            lastError = "蓝牙适配器不可用"
            onResult?.invoke(false)
            return
        }
        val dev = runCatching { a.getRemoteDevice(address.uppercase()) }.getOrNull()
        if (dev == null) {
            lastError = "无法获取 BLE 设备 $address"
            onResult?.invoke(false)
            return
        }
        val exec = connectExecutor
        if (exec == null) {
            lastError = "BLE 链路尚未启动"
            onResult?.invoke(false)
            return
        }
        connecting = true
        status = BtStatus.CONNECTING
        lastError = ""
        pendingResult = onResult
        mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
        exec.execute { connectGattNow(dev, address) }
    }

    private fun connectGattNow(dev: BluetoothDevice, address: String) {
        val name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() }
        try {
            closeGattInternal()
            val g = dev.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (g == null) {
                failConnect("connectGatt 返回 null")
                return
            }
            gatt = g
            mac = address.uppercase()
            deviceName = name ?: address
            Logs.i("Ble", "connecting to $deviceName (${address})")
        } catch (e: SecurityException) {
            failConnect("连接被拒（权限不足）：${e.message}")
        } catch (e: Exception) {
            failConnect("连接异常：${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, stat: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (g !== gatt) { runCatching { g.close() }; return }
                    Logs.i("Ble", "gatt connected, discovering services")
                    val ok = runCatching { g.discoverServices() }.getOrDefault(false)
                    if (!ok) failConnect("discoverServices 调用失败")
                }
                BluetoothProfile.STATE_DISCONNECTED -> handleDisconnected(g, stat)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, stat: Int) {
            if (g !== gatt) return
            if (stat != BluetoothGatt.GATT_SUCCESS) {
                failConnect("服务发现失败（GATT $stat）")
                return
            }
            val svc = g.getService(SERVICE_UUID)
            val rx = svc?.getCharacteristic(CHAR_RX_UUID)
            if (rx == null) {
                failConnect("未找到写特征（UUID $CHAR_RX_UUID），请确认 ESP32 运行的是 BLE 固件")
                return
            }
            rxChar = rx
            // 优先用 Write Without Response：一帧 16 字节在默认 MTU(23) 下单包即可发完，吞吐最高
            val noRsp = (rx.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            runCatching {
                rx.writeType = if (noRsp) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
            }
            // 打开通知特征（可选）：ESP32 若回传状态，App 侧目前只订阅不解析
            val tx = svc.getCharacteristic(CHAR_TX_UUID)
            if (tx != null) {
                runCatching {
                    g.setCharacteristicNotification(tx, true)
                    val cccd = tx.getDescriptor(CCCD_UUID)
                    if (cccd != null) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        } else {
                            @Suppress("DEPRECATION")
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            @Suppress("DEPRECATION")
                            g.writeDescriptor(cccd)
                        }
                    }
                }.onFailure { Logs.w("Ble", "enable notify: ${it.message}") }
            }
            connecting = false
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            status = BtStatus.CONNECTED
            lastError = ""
            backoffMs = 1000L
            App.prefs.lastBtMac = mac
            App.prefs.autoReconnect = true
            drainQueue()
            startWriter()
            Logs.i("Ble", "ready: service=ok rxWriteType=${rx.writeType} noRsp=$noRsp")
            completePending(true)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, stat: Int) {
            if (stat != BluetoothGatt.GATT_SUCCESS) {
                writeErrors++
                Logs.w("Ble", "write callback status=$stat")
            }
        }
    }

    private fun handleDisconnected(g: BluetoothGatt, stat: Int) {
        if (g !== gatt) {
            runCatching { g.close() }
            return
        }
        val wasConnecting = connecting
        gatt = null
        rxChar = null
        connecting = false
        writerJob?.cancel()
        writerJob = null
        runCatching { g.close() }
        drainQueue()
        if (status != BtStatus.OFF) status = BtStatus.DISCONNECTED
        if (wasConnecting) {
            mainHandler.removeCallbacks(connectTimeoutRunnable)
            if (lastError.isBlank()) lastError = "BLE 连接断开（status=$stat）"
            completePending(false)
            scheduleReconnect(backoffMs)
        } else {
            Logs.w("Ble", "disconnected status=$stat")
            if (started && App.prefs.autoReconnect && App.prefs.lastBtMac.isNotBlank()) {
                scheduleReconnect(1000L)
            }
        }
    }

    private fun failConnect(msg: String) {
        lastError = msg
        Logs.w("Ble", msg)
        connecting = false
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        closeGattInternal()
        status = BtStatus.DISCONNECTED
        completePending(false)
    }

    private val connectTimeoutRunnable = Runnable {
        if (connecting || status == BtStatus.CONNECTING) {
            connecting = false
            lastError = "BLE 连接超时（ESP32 未响应，请确认在广播且未被其他设备占用）"
            Logs.w("Ble", lastError)
            closeGattInternal()
            status = BtStatus.DISCONNECTED
            completePending(false)
            scheduleReconnect(backoffMs)
        }
    }

    private fun closeGattInternal() {
        val g = gatt
        gatt = null
        rxChar = null
        if (g != null) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
    }

    private fun completePending(ok: Boolean) {
        val cb = pendingResult
        pendingResult = null
        if (cb != null) mainHandler.post { runCatching { cb(ok) } }
    }

    override fun disconnect() {
        App.prefs.autoReconnect = false
        stopScan()
        writerJob?.cancel()
        writerJob = null
        connecting = false
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        closeGattInternal()
        drainQueue()
        status = BtStatus.DISCONNECTED
        completePending(false)
    }

    override fun reconnectNow() {
        backoffMs = 1000L
        if (!started) return
        val addr = App.prefs.lastBtMac
        if (addr.isBlank() || status == BtStatus.CONNECTED || connecting) return
        val sc = scope ?: return
        sc.launch {
            if (connectAndWait(addr)) backoffMs = 1000L
        }
    }

    private fun scheduleReconnect(delayMs: Long) {
        val sc = scope ?: return
        if (reconnectJob?.isActive == true) return
        reconnectJob = sc.launch {
            delay(delayMs)
            while (isActive) {
                // 与 SPP 一致：不以 isEnabled() 作为硬门槛，部分车机固件对后台应用返回值不可靠
                if (started && App.prefs.autoReconnect && App.prefs.lastBtMac.isNotBlank() &&
                    status != BtStatus.CONNECTED && !connecting && hasPermissions()
                ) {
                    val ok = connectAndWait(App.prefs.lastBtMac)
                    if (!ok) {
                        delay(backoffMs)
                        backoffMs = min(backoffMs * 2, 30_000L)
                        continue
                    }
                }
                delay(2000L)
            }
        }
    }

    private suspend fun connectAndWait(address: String): Boolean = suspendCancellableCoroutine { cont ->
        connectAddress(address) { ok -> if (cont.isActive) cont.resume(ok) }
    }

    // ───────────────────────── 发送 ─────────────────────────

    override fun send(data: VehicleData, adbRecovering: Boolean): Boolean {
        if (status != BtStatus.CONNECTED || rxChar == null) return false
        queue.trySend(FrameCodec.encode(data, adbRecovering))
        return true
    }

    private fun startWriter() {
        writerJob?.cancel()
        val sc = scope ?: return
        writerJob = sc.launch {
            var lastWriteAt = 0L
            for (frame in queue) {
                if (status != BtStatus.CONNECTED) break
                val ch = rxChar ?: break
                val g = gatt ?: break
                // 最小写间隔 10ms（≤100Hz）：不这么限速，100Hz 设置下 writeCharacteristic 会被协议栈拒绝
                val wait = MIN_WRITE_GAP_MS - (SystemClock.elapsedRealtime() - lastWriteAt)
                if (wait > 0) delay(wait)
                val ok = try {
                    @Suppress("DEPRECATION")
                    ch.value = frame
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(ch)
                } catch (e: Exception) {
                    Logs.w("Ble", "write: ${e.javaClass.simpleName}: ${e.message}")
                    false
                }
                lastWriteAt = SystemClock.elapsedRealtime()
                if (ok) {
                    framesSent++
                    lastSendMs = lastWriteAt
                } else {
                    // 队列拥塞或连接已断：不立刻判死，丢这一帧并让下一帧再试
                    writeErrors++
                    delay(15)
                }
            }
        }
    }

    private fun drainQueue() {
        while (queue.tryReceive().isSuccess) {
            // discard
        }
    }

    // ───────────────────────── 诊断 ─────────────────────────

    override fun diagnostic(): String {
        val a = adapter()
        val enabled = runCatching { a?.isEnabled }.getOrNull()
        return "协议=BLE 权限[${permissionSummary()}] adapter=${if (a != null) "ok" else "null"} " +
            "enabled=$enabled 扫描=${if (discoveryActive) "进行中" else "否"} " +
            "gatt=${gatt != null} rx=${rxChar != null} 状态=${status.label} 错误=${lastError.ifBlank { "--" }}"
    }

    override fun statusSummary(): String {
        val age = if (lastSendMs > 0) (SystemClock.elapsedRealtime() - lastSendMs) else -1
        return "帧=$framesSent 失败=$writeErrors 最后发送=${if (age < 0) "--" else "${age}ms前"}"
    }

    companion object {
        /** Nordic UART Service 风格 UUID：ESP32 BLE 参考固件与 App 必须一致。 */
        val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val CHAR_RX_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
        val CHAR_TX_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        const val DEVICE_NAME = "BYD-HUD-BLE"
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val MIN_WRITE_GAP_MS = 10L
    }
}
