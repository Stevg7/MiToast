package com.mitoast.network

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.mitoast.model.ClearNotificationMessage
import com.mitoast.model.NotificationMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

/**
 * 蓝牙经典 RFCOMM 服务端：校园网 AP 隔离等局域网不可达场景下，电脑端凭系统蓝牙配对
 * 链路直连手机取通知。
 *
 * 帧协议 NDJSON（每行一条 JSON，\n 分隔），消息语义与 WebSocket 通道完全一致，
 * 处理逻辑复用 [MessageRouter]（蓝牙通道发送 auth_ok / auth_rejected 显式回执）。
 *
 * 安全模型：`listenUsingRfcommWithServiceRecord` 是安全监听，系统层只接受已配对
 * （bonded）设备；未配对设备在链路层就握手失败，无需应用层重复处理。
 */
class BluetoothServer(authToken: String) {

    companion object {
        private const val TAG = "MiToastBTSrv"
        private const val SERVICE_NAME = "MiToast"

        /** 两端写死一致：Windows 端 BluetoothTransport 用同一 UUID 做 SDP 查询与 RFCOMM 连接。 */
        val SERVICE_UUID: UUID = UUID.fromString("e2e3f9a1-6f7c-4b8d-9a2e-1d3f5b7c9e01")
    }

    private val router = MessageRouter(TAG, ::rejectConnection, sendAuthAck = true).apply {
        // 认证人数变化时通知 NetworkManager 重算 WS+蓝牙合并口径的"已连接电脑 N 台"
        onAuthedCountChanged = { NetworkManager.onClientCountChanged() }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 认证超时/配对码错误：先回 auth_rejected 帧（PC 端凭它区分"配对码错"和"链路断"），再断流。 */
    private fun rejectConnection(h: MessageRouter.Handle, reason: String) {
        try { h.send("{\"type\":\"auth_rejected\"}") } catch (_: Exception) {}
        h.close()
    }

    /** 蓝牙通道是否已就绪（监听中）。权限缺失/蓝牙关闭时为 false，[disabledReason] 说明原因。 */
    @Volatile
    var enabled = false
        private set

    /** 未启用原因（权限缺失/蓝牙未开等），MainActivity 状态页展示用。 */
    @Volatile
    var disabledReason: String = ""
        private set

    val authedCount: Int get() = router.authedCount

    @Volatile
    private var running = false
    private var acceptThread: Thread? = null
    private var serverSocket: BluetoothServerSocket? = null
    private val sockets = ConcurrentLinkedQueue<BluetoothSocket>()

    /** 启动监听；权限/适配器不满足时静默禁用（记录原因），绝不影响 Wi-Fi 主通道。 */
    fun start() {
        if (running) return
        val context = com.mitoast.MiToastApp.instance
        // API 31+ 需要 BLUETOOTH_CONNECT 运行时权限；24-30 只需 manifest 安装时权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            disabledReason = "缺少蓝牙连接权限"
            Log.w(TAG, "Bluetooth disabled: $disabledReason")
            return
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null) {
            disabledReason = "设备不支持蓝牙"
            Log.w(TAG, "Bluetooth disabled: $disabledReason")
            return
        }
        if (!adapter.isEnabled) {
            disabledReason = "蓝牙未开启"
            Log.w(TAG, "Bluetooth disabled: $disabledReason")
            return
        }

        running = true
        disabledReason = ""
        acceptThread = thread(name = "mitoast-bt-accept") { acceptLoop(adapter) }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        sockets.forEach { try { it.close() } catch (_: Exception) {} }
        sockets.clear()
        enabled = false
        router.onAuthedCountChanged?.invoke()
    }

    private fun acceptLoop(adapter: BluetoothAdapter) {
        try {
            serverSocket = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
            enabled = true
            Log.i(TAG, "Bluetooth RFCOMM listening, uuid=$SERVICE_UUID")
            while (running) {
                val socket = serverSocket?.accept() ?: break
                onAccepted(socket)
            }
        } catch (e: SecurityException) {
            disabledReason = "蓝牙权限被拒"
            Log.e(TAG, "Bluetooth SecurityException", e)
        } catch (_: IOException) {
            // accept() 抛 IOException 通常是 stop() 关闭了 serverSocket，正常退出路径
        } catch (e: Exception) {
            Log.e(TAG, "Bluetooth accept loop error", e)
        } finally {
            enabled = false
        }
    }

    private fun onAccepted(socket: BluetoothSocket) {
        val h = BtHandle(socket)
        sockets.add(socket)
        Log.i(TAG, "BT client connected: ${h.describe()}")
        router.onConnect(h)
        thread(name = "mitoast-bt-read") {
            try {
                val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
                while (running && socket.isConnected) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    router.onMessage(h, line.trim())
                }
            } catch (_: Exception) {
                // 对端断开/链路复位：走 finally 收尾
            } finally {
                router.onDisconnect(h)
                sockets.remove(socket)
                try { socket.close() } catch (_: Exception) {}
                Log.i(TAG, "BT client disconnected: ${h.describe()}")
            }
        }
    }

    fun broadcastNotification(message: NotificationMessage) {
        scope.launch { router.broadcast(MessageRouter.json.encodeToString(message)) }
    }

    fun broadcastClear(message: ClearNotificationMessage) {
        scope.launch { router.broadcast(MessageRouter.json.encodeToString(message)) }
    }

    fun broadcastDndStatus(enabled: Boolean) {
        scope.launch { router.broadcast("{\"type\":\"dnd_status\",\"enabled\":$enabled}") }
    }

    /** 主动推送妙播设备列表（路由/妙播状态变化时由 NetworkManager 调用）。 */
    fun broadcastCastDevices() {
        scope.launch { router.broadcast(MessageRouter.json.encodeToString(router.buildCastDevicesMessage())) }
    }

    /** 单条蓝牙链路的消息收发句柄。RFCOMM 是流，写路径单连接加锁防交错。 */
    private class BtHandle(private val socket: BluetoothSocket) : MessageRouter.Handle {
        private val writeLock = Any()

        override val isOpen: Boolean get() = socket.isConnected

        override fun send(json: String): Boolean = try {
            synchronized(writeLock) {
                val out = socket.outputStream
                out.write((json + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
            true
        } catch (_: Exception) {
            false
        }

        override fun close() {
            try { socket.close() } catch (_: Exception) {}
        }

        override fun describe(): String = try {
            "bt:${socket.remoteDevice.address}"
        } catch (_: Exception) {
            "bt"
        }
    }
}
