package com.bydhud.bridge.bt

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.min
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/**
 * 经典蓝牙 SPP (RFCOMM) 管理器：
 *  - 单写线程 + 有界队列（满时丢弃最旧帧，保证 HUD 低延迟）
 *  - 绑定上次设备 MAC，断线指数退避自动重连
 *
 * 适配器必须每次现取，不能作为字段缓存：TelemetryService 在 App 启动时就创建，
 * 此时 BLUETOOTH_CONNECT/SCAN 运行时权限往往还没授予，缓存下来会永久是 null，
 * 导致主界面永远“蓝牙关闭”、已配对列表为空、扫描无反应。
 */
class SppManager(private val context: Context) : TelemetryLink {
    override val protocolLabel: String = "经典蓝牙 SPP"
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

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

    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var output: OutputStream? = null

    /**
     * 帧发送队列：有界 24 帧、满时丢最旧（实时性优先于完整性）。
     *
     * 必须用 Channel 而不是 LinkedBlockingQueue：后者 take() 是不可取消的阻塞调用，
     * 协程 cancel() 唤不醒它。旧实现每次重连都会永久泄漏一个 Dispatchers.IO 线程，
     * 泄漏满 64 个后 IO 调度器无法再执行采样循环，整个 App 会静默卡死。
     * Channel 的 for-in 在挂起点可被 cancel 正常唤醒，不会留下阻塞线程。
     */
    private val queue = Channel<ByteArray>(
        capacity = 24,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    private val handler = CoroutineExceptionHandler { _, t -> Logs.e("Spp", "coroutine error", t) }
    /** 可重启：切换协议时 stop() 会释放，再次 start() 重新创建。 */
    private var scope: CoroutineScope? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var writerJob: Job? = null
    private var reconnectJob: Job? = null
    /** 手动连接专用线程：RFCOMM connect() 可能阻塞 10 秒以上，不能占用调用方线程。 */
    private var connectExecutor: java.util.concurrent.ExecutorService? = null
    @Volatile private var connecting = false
    private var backoffMs = 1000L
    private var discoveryReceiver: BroadcastReceiver? = null
    private var discoveryTimeout: Runnable? = null

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                    if (state == BluetoothAdapter.STATE_ON) {
                        backoffMs = 1000L
                        scheduleReconnect(500L)
                    } else if (state == BluetoothAdapter.STATE_OFF) {
                        closeSocket()
                        status = BtStatus.OFF
                    }
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> scheduleReconnect(500L)
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> scheduleReconnect(1000L)
            }
        }
    }

    /** 每次现取 BluetoothAdapter；权限未授予或服务未就绪时返回 null（不缓存失败结果）。 */
    private fun adapter(): BluetoothAdapter? = runCatching {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
    }.onFailure { Logs.w("Spp", "getAdapter: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()

    override fun start() {
        if (scope != null) return
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        connectExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "spp-connect").apply { isDaemon = true }
        }
        backoffMs = 1000L
        runCatching { registerReceiverCompat(btReceiver, IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }) }
        scheduleReconnect(1000L)
    }

    override fun stop() {
        stopDiscoveryReceiver()
        runCatching { context.unregisterReceiver(btReceiver) }
        closeSocket()
        writerJob?.cancel()
        reconnectJob?.cancel()
        reconnectJob = null
        scope?.cancel()
        scope = null
        connectExecutor?.shutdown()
        connectExecutor = null
        connecting = false
        status = BtStatus.DISCONNECTED
    }

    fun permissionSummary(): String {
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
        return pairs.joinToString(",") { (perm, label) ->
            "$label=" + if (checkGranted(perm)) "1" else "0"
        }
    }

    private fun checkGranted(perm: String): Boolean = runCatching {
        context.checkCallingOrSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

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
        return needed.all { checkGranted(it) }
    }

    override fun adapterPresent(): Boolean = adapter() != null

    override fun isEnabled(): Boolean {
        if (!hasPermissions()) return false
        return runCatching { adapter()?.isEnabled == true }.getOrDefault(false)
    }

    override fun bondedDevices(): List<BtDeviceInfo> {
        if (!hasPermissions()) return emptyList()
        val a = adapter() ?: return emptyList()
        return runCatching { a.bondedDevices?.toList() ?: emptyList() }
            .onFailure { Logs.w("Spp", "bondedDevices: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrDefault(emptyList())
            .mapNotNull { dev ->
                val addr = runCatching { dev.address }.getOrNull() ?: return@mapNotNull null
                val name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: addr
                BtDeviceInfo(name = name, address = addr, bonded = true)
            }
    }

    /**
     * 开始扫描经典蓝牙设备。返回空串表示已启动，否则返回失败原因（用于界面提示）。
     * onState 会在“正在扫描 / 扫描结束 / 超时”时回调。
     */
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
        stopDiscoveryReceiver()
        runCatching { a.cancelDiscovery() }

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }
                        if (dev != null) {
                            val addr = runCatching { dev.address }.getOrNull()
                            if (!addr.isNullOrBlank()) {
                                val name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: addr
                                val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                                onFound(BtDeviceInfo(name = name, address = addr, rssi = if (rssi == Short.MIN_VALUE) null else rssi.toInt()))
                            }
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_STARTED -> onState("正在扫描…")
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        stopDiscoveryReceiver()
                        onState("扫描结束")
                    }
                }
            }
        }
        return try {
            registerReceiverCompat(receiver, filter)
            discoveryReceiver = receiver
            discoveryActive = true
            val started = a.startDiscovery()
            if (!started) {
                stopDiscoveryReceiver()
                lastError = "系统拒绝启动扫描（请确认系统蓝牙已开启）"
                onState(lastError)
                lastError
            } else {
                lastError = ""
                Logs.i("Spp", "discovery started")
                onState("正在扫描…")
                val timeout = Runnable {
                    if (discoveryActive) {
                        runCatching { adapter()?.cancelDiscovery() }
                        stopDiscoveryReceiver()
                        onState("扫描结束（超时）")
                    }
                }
                discoveryTimeout = timeout
                mainHandler.postDelayed(timeout, 12_000L)
                ""
            }
        } catch (e: SecurityException) {
            stopDiscoveryReceiver()
            lastError = "扫描被拒绝（权限不足）：${e.message}"
            Logs.w("Spp", lastError)
            onState(lastError)
            lastError
        } catch (e: Exception) {
            stopDiscoveryReceiver()
            lastError = "扫描失败：${e.javaClass.simpleName}: ${e.message}"
            Logs.w("Spp", lastError)
            onState(lastError)
            lastError
        }
    }

    override fun stopScan() {
        runCatching { adapter()?.cancelDiscovery() }
        stopDiscoveryReceiver()
    }

    private fun stopDiscoveryReceiver() {
        discoveryActive = false
        discoveryTimeout?.let { mainHandler.removeCallbacks(it) }
        discoveryTimeout = null
        discoveryReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        discoveryReceiver = null
    }

    fun cancelDiscovery() {
        runCatching { adapter()?.cancelDiscovery() }
        stopDiscoveryReceiver()
    }

    fun connect(device: BluetoothDevice): Boolean {
        if (!hasPermissions()) {
            status = BtStatus.NO_PERMISSION
            lastError = "缺少蓝牙权限"
            return false
        }
        if (connecting) return false
        connecting = true
        status = BtStatus.CONNECTING
        runCatching { adapter()?.cancelDiscovery() }
        var newSocket: BluetoothSocket? = null
        return try {
            newSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
            newSocket.connect()
            closeSocket()
            socket = newSocket
            output = newSocket.outputStream
            mac = device.address.orEmpty()
            deviceName = runCatching { device.name }.getOrNull() ?: device.address
            App.prefs.lastBtMac = mac
            status = BtStatus.CONNECTED
            lastError = ""
            backoffMs = 1000L
            Logs.i("Spp", "connected to $deviceName ($mac)")
            startWriter()
            true
        } catch (e: IOException) {
            lastError = "连接失败：${e.message}"
            Logs.w("Spp", "connect ${device.address} failed: ${e.message}")
            status = BtStatus.DISCONNECTED
            runCatching { newSocket?.close() }
            false
        } catch (e: SecurityException) {
            status = BtStatus.NO_PERMISSION
            lastError = "连接被拒（权限不足）：${e.message}"
            Logs.w("Spp", "connect denied: ${e.message}")
            runCatching { newSocket?.close() }
            false
        } catch (e: Exception) {
            lastError = "连接异常：${e.javaClass.simpleName}: ${e.message}"
            Logs.w("Spp", "connect error: ${e.javaClass.simpleName}: ${e.message}")
            status = BtStatus.DISCONNECTED
            runCatching { newSocket?.close() }
            false
        } finally {
            connecting = false
        }
    }

    /** 后台线程连接，完成后主线程回调，避免阻塞界面（RFCOMM connect 可能耗时数秒）。 */
    fun connectAsync(device: BluetoothDevice, onResult: ((Boolean) -> Unit)? = null) {
        if (!hasPermissions()) {
            status = BtStatus.NO_PERMISSION
            lastError = "缺少蓝牙权限"
            onResult?.invoke(false)
            return
        }
        if (connecting) {
            onResult?.invoke(false)
            return
        }
        val exec = connectExecutor
        if (exec == null) {
            lastError = "蓝牙链路尚未启动"
            onResult?.invoke(false)
            return
        }
        exec.execute {
            val ok = connect(device)
            if (ok) {
                App.prefs.autoReconnect = true
            }
            mainHandler.post { onResult?.invoke(ok) }
        }
    }

    override fun connectAddress(address: String, onResult: ((Boolean) -> Unit)?) {
        if (address.isBlank()) {
            lastError = "无效的设备地址"
            onResult?.invoke(false)
            return
        }
        val dev = runCatching { adapter()?.getRemoteDevice(address) }.getOrNull()
        if (dev == null) {
            lastError = "无法获取蓝牙设备 $address"
            onResult?.invoke(false)
            return
        }
        connectAsync(dev, onResult)
    }

    fun connectLast(): Boolean {
        val addr = App.prefs.lastBtMac
        if (addr.isBlank() || !hasPermissions()) return false
        val dev = runCatching { adapter()?.getRemoteDevice(addr) }.getOrNull() ?: return false
        return connect(dev)
    }

    override fun disconnect() {
        App.prefs.autoReconnect = false
        closeSocket()
        status = BtStatus.DISCONNECTED
    }

    override fun reconnectNow() {
        backoffMs = 1000L
        scheduleReconnect(200L)
    }

    /** 非阻塞入队：满队列时丢弃最旧帧，不阻塞采样线程。 */
    override fun send(data: VehicleData, adbRecovering: Boolean): Boolean {
        if (status != BtStatus.CONNECTED || output == null) return false
        // DROP_OLDEST 由 Channel 保证原子性；旧实现 offer 失败后 poll+offer 非原子
        queue.trySend(FrameCodec.encode(data, adbRecovering))
        return true
    }

    private fun startWriter() {
        writerJob?.cancel()
        val sc = scope ?: return
        writerJob = sc.launch {
            // for-in 在挂起点可被 cancel() 正常唤醒，不会留下阻塞线程；
            // 旧实现的 while(isActive){ queue.take() } 中 isActive 检查在 take() 之前，
            // 被取消的旧 writer 被唤醒后还会多写一帧，造成帧乱序。
            for (frame in queue) {
                val out = output ?: break
                try {
                    out.write(frame)
                    out.flush()
                    framesSent++
                    lastSendMs = SystemClock.elapsedRealtime()
                } catch (e: Exception) {
                    onWriteFailure(e)
                    break
                }
            }
        }
    }

    private fun onWriteFailure(e: Exception) {
        writeErrors++
        lastError = "写入失败：${e.javaClass.simpleName}: ${e.message}"
        Logs.w("Spp", "write failed: ${e.javaClass.simpleName}: ${e.message}")
        closeSocket()
        status = BtStatus.DISCONNECTED
        scheduleReconnect(1000L)
    }

    private fun scheduleReconnect(delayMs: Long) {
        val sc = scope ?: return
        if (reconnectJob?.isActive == true) return
        reconnectJob = sc.launch {
            delay(delayMs)
            while (isActive) {
                // 不依赖 isEnabled() 作为硬门槛：个别车机固件对后台应用的 isEnabled 返回不可靠，
                // 只要权限在就尝试连接，失败会走退避重试。
                if (App.prefs.autoReconnect && App.prefs.lastBtMac.isNotBlank() &&
                    status != BtStatus.CONNECTED && !connecting && hasPermissions()
                ) {
                    val ok = connectLast()
                    if (!ok) {
                        delay(backoffMs)
                        backoffMs = min(backoffMs * 2, 30_000L)
                        continue
                    }
                }
                // 已连接时 2 秒巡检一次即可；ACL 断开有广播触发，不依赖这个轮询
                delay(2000L)
            }
        }
    }

    private fun closeSocket() {
        runCatching { output?.close() }
        runCatching { socket?.close() }
        output = null
        socket = null
        drainQueue()
    }

    /** 丢弃积压帧：断线期间的旧数据没有意义，重连后必须从最新帧开始。 */
    private fun drainQueue() {
        while (queue.tryReceive().isSuccess) {
            // discard
        }
    }

    private fun registerReceiverCompat(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    /** 一行式蓝牙诊断，供诊断页和设备管理页显示。 */
    override fun diagnostic(): String {
        val a = adapter()
        val enabled = runCatching { a?.isEnabled }.getOrNull()
        val bonded = bondedDevices().size
        val cr = runCatching { socket?.isConnected }.getOrNull()
        return "权限[${permissionSummary()}] adapter=${if (a != null) "ok" else "null"} " +
            "enabled=$enabled bonded=$bonded 扫描=${if (discoveryActive) "进行中" else "否"} " +
            "socket=$cr 状态=${status.label} 错误=${lastError.ifBlank { "--" }}"
    }

    override fun statusSummary(): String {
        val age = if (lastSendMs > 0) (SystemClock.elapsedRealtime() - lastSendMs) else -1
        return "帧=$framesSent 失败=$writeErrors 最后发送=${if (age < 0) "--" else "${age}ms前"}"
    }
}
