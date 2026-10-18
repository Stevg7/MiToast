package com.mitoast.network

import android.util.Log
import com.mitoast.model.ClearNotificationMessage
import com.mitoast.model.NotificationMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString

/**
 * 局域网 WebSocket 服务端：连接生命周期管理 + [MessageRouter] 委托。
 *
 * 握手、配对码认证、消息分发、广播的实际逻辑都在共享的 MessageRouter 里
 * （与蓝牙通道共用）；本类只负责 Java-WebSocket 的回调桥接：
 * - 未认证超时/配对码错误走 close(4001)（蓝牙通道是 auth_rejected 帧，见 BluetoothServer）
 * - sendAuthAck=false：认证成功保持静默，旧 PC 版以「静默 + 无 4001」判定连接成功
 */
class MiToastWebSocketServer(port: Int, authToken: String) : org.java_websocket.server.WebSocketServer(
    java.net.InetSocketAddress(port)
) {

    companion object {
        private const val TAG = "MiToastWS"
        val json get() = MessageRouter.json
    }

    init {
        // 服务重建时端口常被旧实例的 TIME_WAIT 占着：允许立刻重绑，避免端口空窗期电脑端"突然连不上"
        setReuseAddr(true)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val router = MessageRouter(TAG, ::rejectConnection, sendAuthAck = false).apply {
        // 认证人数变化时通知 NetworkManager 重算 WS+蓝牙合并口径的"已连接电脑 N 台"
        onAuthedCountChanged = { NetworkManager.onClientCountChanged() }
    }

    /** conn → Handle 的一一映射，保证 router 里的认证表 key 稳定（同一连接同一 Handle 实例）。 */
    private val handles = java.util.concurrent.ConcurrentHashMap<org.java_websocket.WebSocket, WsHandle>()

    /**
     * 端口是否已成功绑定。绑定失败（BindException）时服务线程会永久退出，
     * 由 NetworkManager 看门狗检测到 false 后重建实例重试。
     */
    @Volatile
    var portReady: Boolean = false
        private set

    /** WS 通道的"拒绝"就是 close(4001)，语义与旧版完全一致。 */
    private fun rejectConnection(h: MessageRouter.Handle, reason: String) {
        h.close()
    }

    override fun onOpen(conn: org.java_websocket.WebSocket?, handshake: org.java_websocket.handshake.ClientHandshake?) {
        conn ?: return
        val h = WsHandle(conn)
        handles[conn] = h
        Log.d(TAG, "Client connected: ${conn.remoteSocketAddress}")
        router.onConnect(h)
    }

    override fun onClose(conn: org.java_websocket.WebSocket?, code: Int, reason: String?, remote: Boolean) {
        conn ?: return
        handles.remove(conn)?.let { router.onDisconnect(it) }
        Log.d(TAG, "Client disconnected: ${conn.remoteSocketAddress} code=$code reason=$reason")
    }

    override fun onMessage(conn: org.java_websocket.WebSocket?, message: String?) {
        message ?: return
        conn ?: return
        val h = handles[conn] ?: return
        Log.d(TAG, "Received from ${conn.remoteSocketAddress}: $message")
        router.onMessage(h, message)
    }

    override fun onError(conn: org.java_websocket.WebSocket?, ex: Exception?) {
        Log.e(TAG, "WebSocket error", ex)
        // conn == null 表示服务端级错误（如端口绑定失败），标记为未就绪供看门狗重建
        if (conn == null) portReady = false
    }

    override fun onStart() {
        portReady = true
        Log.d(TAG, "WebSocket server started on port $port")
    }

    fun broadcastNotification(message: NotificationMessage) {
        scope.launch { router.broadcast(json.encodeToString(message)) }
    }

    fun broadcastClear(message: ClearNotificationMessage) {
        scope.launch { router.broadcast(json.encodeToString(message)) }
    }

    fun broadcastDndStatus(enabled: Boolean) {
        scope.launch { router.broadcast("{\"type\":\"dnd_status\",\"enabled\":$enabled}") }
    }

    /** 主动广播妙播设备列表（路由/妙播状态变化时由 NetworkManager 调用）。 */
    fun broadcastCastDevices() {
        scope.launch { router.broadcast(json.encodeToString(router.buildCastDevicesMessage())) }
    }

    /** 已完成配对码认证的客户端数——"已连接电脑 N 台"的真实口径（未认证连接很快被 4001 掐断，不算已连接）。 */
    fun getConnectedCount(): Int = router.authedCount

    /** WebSocket 连接的 [MessageRouter.Handle] 实现。close() 固定 4001："认证必需"。 */
    private class WsHandle(private val conn: org.java_websocket.WebSocket) : MessageRouter.Handle {
        override val isOpen: Boolean get() = conn.isOpen

        override fun send(json: String): Boolean = try {
            conn.send(json)
            true
        } catch (_: Exception) {
            false
        }

        override fun close() {
            try { conn.close(4001, "auth required") } catch (_: Exception) {}
        }

        override fun describe(): String = try {
            conn.remoteSocketAddress?.toString() ?: "ws"
        } catch (_: Exception) {
            "ws"
        }
    }
}
