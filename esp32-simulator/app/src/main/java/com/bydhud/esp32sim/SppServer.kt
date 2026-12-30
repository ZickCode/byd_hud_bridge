package com.bydhud.esp32sim

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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
import java.util.UUID

/** 以经典蓝牙 SPP 服务端角色模拟 ESP32，等待车机端连接并接收 16 字节帧。 */
class SppServer(
    private val context: Context,
    private val parser: FrameParser,
    private val onEvent: (Event) -> Unit
) {
    sealed class Event {
        data class Status(val state: LinkState, val detail: String = "") : Event()
        data class Frame(val data: Telemetry) : Event()
    }

    private val uuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    private val adapter: BluetoothAdapter? = runCatching {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    }.getOrNull()

    private val handler = CoroutineExceptionHandler { _, t -> onEvent(Event.Status(LinkState.ERROR, t.message ?: "未知错误")) }
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
    private var job: Job? = null
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var clientSocket: BluetoothSocket? = null

    fun hasPermission(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.BLUETOOTH, Manifest.permission.BLUETOOTH_ADMIN)
        }
        return needed.all {
            context.checkCallingOrSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun isEnabled(): Boolean = hasPermission() && adapter?.isEnabled == true

    fun start() {
        stop()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
        job = scope.launch {
            while (isActive) {
                if (!hasPermission()) {
                    onEvent(Event.Status(LinkState.NO_PERMISSION, "请授予蓝牙权限"))
                    delay(1500L)
                    continue
                }
                if (adapter?.isEnabled != true) {
                    onEvent(Event.Status(LinkState.OFF, "请开启手机蓝牙"))
                    delay(1500L)
                    continue
                }
                var srv: BluetoothServerSocket? = null
                try {
                    srv = adapter.listenUsingRfcommWithServiceRecord("BYD-HUD-SPP", uuid)
                    serverSocket = srv
                    onEvent(Event.Status(LinkState.LISTENING, "等待车机连接…"))
                    val client = srv.accept() // 阻塞等待车机
                    serverSocket = null
                    runCatching { srv.close() }
                    clientSocket = client
                    val name = runCatching { client.remoteDevice.name }.getOrNull() ?: client.remoteDevice.address.orEmpty()
                    val mac = client.remoteDevice.address.orEmpty()
                    onEvent(Event.Status(LinkState.CONNECTED, "$name · $mac"))
                    readLoop(client)
                } catch (e: IOException) {
                    // socket 关闭或重监听导致的中断，属正常流程
                } catch (e: SecurityException) {
                    onEvent(Event.Status(LinkState.NO_PERMISSION, e.message ?: "蓝牙权限被拒绝"))
                } catch (e: Exception) {
                    onEvent(Event.Status(LinkState.ERROR, e.message ?: "监听异常"))
                } finally {
                    closeClient()
                    closeServer()
                }
                if (isActive) delay(400L)
            }
        }
    }

    private fun readLoop(client: BluetoothSocket) {
        val input = client.inputStream
        val buffer = ByteArray(2048)
        while (scope.isActive) {
            val n = input.read(buffer)
            if (n <= 0) break
            val frames = parser.feed(buffer.copyOfRange(0, n))
            for (f in frames) onEvent(Event.Frame(f))
        }
    }

    fun restart() = start()

    fun stop() {
        job?.cancel()
        job = null
        closeClient()
        closeServer()
        scope.cancel()
    }

    private fun closeClient() {
        runCatching { clientSocket?.close() }
        clientSocket = null
    }

    private fun closeServer() {
        runCatching { serverSocket?.close() }
        serverSocket = null
    }
}

enum class LinkState(val label: String) {
    LISTENING("等待车机连接"),
    CONNECTED("已连接车机"),
    OFF("蓝牙未开启"),
    NO_PERMISSION("缺少蓝牙权限"),
    ERROR("监听异常"),
    STOPPED("已停止")
}
