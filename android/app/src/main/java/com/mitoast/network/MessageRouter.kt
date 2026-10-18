package com.mitoast.network

import android.util.Log
import com.mitoast.model.CastDevicesMessage
import com.mitoast.model.HistorySyncMessage
import com.mitoast.model.PingMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * WS 与蓝牙两个通道共享的消息路由：握手、配对码认证、消息分发、广播下发都在这里，
 * 两个服务端（MiToastWebSocketServer / BluetoothServer）只是不同的传输皮。
 *
 * 通道差异通过构造参数注入：
 * - [reject]：认证超时/配对码错误时掐断连接。WS 通道 close(4001)；蓝牙通道先回
 *   auth_rejected 帧再断流（RFCOMM 没有 WS close code，PC 端需要显式回执）。
 * - [sendAuthAck]：蓝牙通道认证成功/失败时发送 auth_ok / auth_rejected 显式回执；
 *   WS 通道保持静默结算（PC 端以 close 4001 判定拒绝），旧 PC 版兼容性零影响。
 */
class MessageRouter(
    private val tag: String,
    private val reject: (Handle, String) -> Unit,
    private val sendAuthAck: Boolean
) {
    /** 一条已建立链路的抽象：WS 连接与蓝牙 socket 各自实现。 */
    interface Handle {
        /** 发送一条 JSON 文本；发送失败（链路断开等）返回 false。 */
        fun send(json: String): Boolean

        val isOpen: Boolean

        fun close()

        fun describe(): String
    }

    companion object {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        private const val AUTH_TIMEOUT_MS = 10_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 已完成配对码认证的客户端。"已连接电脑 N 台"按这个口径（未认证连接很快被掐断，不算已连接）。 */
    private val authedClients = ConcurrentHashMap<Handle, Boolean>()

    /** 认证人数变化回调：NetworkManager 借此把 WS + 蓝牙两条通道的人数合并成同一口径。 */
    var onAuthedCountChanged: (() -> Unit)? = null

    val authedCount: Int get() = authedClients.size

    /** 连接建立：10 秒内必须完成配对码认证，否则掐断；随后下发握手消息（带手机型号）。 */
    fun onConnect(h: Handle) {
        scope.launch {
            delay(AUTH_TIMEOUT_MS)
            if (!authedClients.containsKey(h)) {
                Log.w(tag, "Client auth timeout, closing: ${h.describe()}")
                reject(h, "auth timeout")
            }
        }
        val ping = PingMessage(
            deviceName = android.os.Build.MODEL,
            deviceModel = android.os.Build.MODEL
        )
        try { h.send(json.encodeToString(ping)) } catch (_: Exception) {}
    }

    fun onDisconnect(h: Handle) {
        val wasAuthed = authedClients.remove(h) != null
        Log.d(tag, "Client disconnected: ${h.describe()}")
        if (wasAuthed) onAuthedCountChanged?.invoke()
    }

    fun onMessage(h: Handle, message: String) {
        try {
            val obj = Json.parseToJsonElement(message).jsonObject

            // 未认证连接：只接受配对码消息，其余一律拒绝
            if (!authedClients.containsKey(h)) {
                if (obj["type"]?.jsonPrimitive?.contentOrNull == "auth" &&
                    com.mitoast.security.PairToken.matches(
                        com.mitoast.MiToastApp.instance,
                        obj["token"]?.jsonPrimitive?.contentOrNull
                    )
                ) {
                    authedClients[h] = true
                    Log.i(tag, "Client authenticated: ${h.describe()}")
                    if (sendAuthAck) {
                        try { h.send("{\"type\":\"auth_ok\"}") } catch (_: Exception) {}
                    }
                    onAuthedCountChanged?.invoke()
                } else {
                    Log.w(tag, "Client auth failed, closing: ${h.describe()}")
                    reject(h, "auth failed")
                }
                return
            }

            when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                "ping" -> {
                    // 电脑端保活/连通性探测：回一条 pong 当活性凭据（旧版电脑端不识别 pong，忽略即可）
                    try { h.send("{\"type\":\"pong\"}") } catch (_: Exception) {}
                }
                "open_app" -> {
                    val pkg = obj["packageName"]?.jsonPrimitive?.contentOrNull ?: return
                    NetworkManager.executeOpenApp(pkg)
                }
                "media_action" -> {
                    val key = obj["key"]?.jsonPrimitive?.contentOrNull ?: return
                    val idx = obj["actionIndex"]?.jsonPrimitive?.intOrNull ?: return
                    com.mitoast.notification.NotificationMonitor.getInstance()?.executeMediaAction(key, idx)
                }
                "cast_query" -> {
                    scope.launch {
                        broadcast(json.encodeToString(buildCastDevicesMessage()))
                    }
                }
                "cast_transfer" -> {
                    val routeId = obj["routeId"]?.jsonPrimitive?.contentOrNull ?: return
                    scope.launch {
                        val ok = com.mitoast.media.CastRouteManager.transfer(routeId)
                        Log.d(tag, "cast_transfer -> $routeId ok=$ok")
                        // 流转后稍等路由状态刷新，再把最新设备列表（含选中态/妙播状态）推给 PC
                        delay(600)
                        broadcast(json.encodeToString(buildCastDevicesMessage()))
                    }
                }
                "miplay_switch" -> {
                    // PC 端请求切换小米妙播：target="local" 切回本机；"device" 投放到音箱/电视
                    val target = obj["target"]?.jsonPrimitive?.contentOrNull ?: "local"
                    Log.d(tag, "miplay_switch -> $target")
                    com.mitoast.accessibility.MiToastAccessibilityService.switchMiPlay(target) { ok, detail ->
                        Log.i(tag, "miplay_switch result ok=$ok detail=$detail")
                        // 切换后妙播状态键会变化（observer 会推送一次），这里兜底再推一次最新状态
                        scope.launch {
                            delay(1200)
                            broadcast(json.encodeToString(buildCastDevicesMessage()))
                        }
                    }
                }
                "history_sync_request" -> {
                    // Windows 端请求同步离线期间的通知历史：
                    // since 为 Windows 端历史最新时间戳，按时间升序返回最多 2000 条，
                    // Windows 端满批次会继续用新游标请求下一批，直至追平。
                    val since = obj["since"]?.jsonPrimitive?.longOrNull ?: 0L
                    Log.d(tag, "history_sync_request since=$since")
                    try {
                        val entries = com.mitoast.history.HistoryStore.entriesSince(since, 2000)
                        Log.i(tag, "history_sync -> ${entries.size} entries since=$since")
                        h.send(json.encodeToString(HistorySyncMessage(notifications = entries)))
                    } catch (e: Exception) {
                        Log.e(tag, "history_sync send failed", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "onMessage parse error", e)
        }
    }

    /** 向所有已完成配对码认证的客户端广播原始 JSON，剔除发送失败/已关闭者（dead 清理语义与原 WS 实现一致）。 */
    fun broadcast(jsonStr: String) {
        val dead = mutableListOf<Handle>()
        for (client in authedClients.keys) {
            try {
                if (client.isOpen) client.send(jsonStr) else dead.add(client)
            } catch (e: Exception) {
                Log.e(tag, "Failed to send to client", e)
                dead.add(client)
            }
        }
        if (dead.isNotEmpty()) {
            dead.forEach { authedClients.remove(it) }
            onAuthedCountChanged?.invoke()
        }
    }

    /** 组装妙播设备消息：标准 MediaRouter2 路由 + HyperOS 小米妙播生态状态。 */
    fun buildCastDevicesMessage(): CastDevicesMessage {
        val mgr = com.mitoast.media.CastRouteManager
        val supported = mgr.miplaySupported()
        return CastDevicesMessage(
            devices = mgr.getDevices(),
            miplaySupported = supported,
            miplayCasting = mgr.miplayCasting(),
            carCasting = mgr.carCasting(),
            miplayControllable = supported &&
                    com.mitoast.accessibility.MiToastAccessibilityService.isRunning()
        )
    }
}
