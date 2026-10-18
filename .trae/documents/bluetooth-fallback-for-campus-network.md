# 蓝牙连接通道：校园网 AP 隔离下的手动切换方案

## Context（背景）

MiToast 当前依赖局域网：手机监听 WS(8080)，PC 通过 UDP 广播发现(9000)/网段扫描/缓存地址竞速连接。校园网普遍开启 **AP 隔离（客户端隔离）**，UDP 广播被丢弃、客户端间 TCP 也不通，PC 完全无法发现手机——现有针对措施（多网卡广播、子网扫描、手动填地址）全部失效。

需求：增加**蓝牙经典 RFCOMM** 传输通道，绕开 AP 隔离。采用**手动切换**策略：用户在 PC 设置里选择"局域网 / 蓝牙"通道，不自动回退。

## 方案总览（已与用户确认的三个决策）

1. **传输**：经典蓝牙 RFCOMM（非 BLE）。流式、吞吐足够、两端 API 成熟。
2. **触发**：**手动切换通道**。设置里选择"局域网 / 蓝牙"，切换即 `Reconnect(force:true)`。不做自动回退、不做粘滞切换。
3. **前提**：手机与 PC 先完成一次系统蓝牙配对（bonded）。应用层仍校验配对码。

* **角色**：手机端监听 RFCOMM（与 WS 服务端对称）；PC 主动连接已配对设备。手机无需 discoverable、无需 BLUETOOTH\_SCAN。

* **帧协议**：NDJSON（每行一条 JSON，`\n` 分隔），消息语义 100% 复用现有 WS 协议（`auth/ping/pong/notification/clear/dnd_status/cast_devices/history_sync_request/history_sync/open_app/media_action/cast_query/cast_transfer/miplay_switch`）。

* **认证差异**：RFCOMM 无 WS close code。PC 发 `{"type":"auth","token":...}` 后，手机回 `{"type":"auth_ok"}` 或 `{"type":"auth_rejected"}`；WS 路径保持静默结算 + close(4001) 不变（旧 PC 兼容性零影响）。配对码校验复用 `PairToken`。

* **UUID**（两端写死一致）：`e2e3f9a1-6f7c-4b8d-9a2e-1d3f5b7c9e01`

* 手机端蓝牙监听随 `NetworkManager.start()` 常开（与 WS 并存），PC 端无论选哪个通道都不受影响。

## 消息时序（蓝牙建连 + 认证）

```
PC                                        手机(BluetoothServer)
 |-- 枚举已配对设备 + Uncached SDP 查询 -->|
 |-- StreamSocket.ConnectAsync(RFCOMM) -->| accept() 返回（已配对设备免弹窗）
 |-- {"type":"auth","token":"XXXXXX"}\n ->| PairToken.matches
 |<-- {"type":"auth_ok"}\n ---------------|  或 auth_rejected + 断开
 |<-- {"type":"ping","deviceName":...}\n -|  握手（PC 记 PhoneName）
 |-- {"type":"history_sync_request"}\n -->|
 |<-- {"type":"history_sync",...}\n ------|
 |<-- {"type":"notification",...}\n ------|  双通道广播（WS+BT 都发）
 |-- {"type":"ping"}\n ------------------>| 20s 保活
 |<-- {"type":"pong"}\n ------------------|
```

## Android 端改动

### 新增 `android/app/src/main/java/com/mitoast/network/MessageRouter.kt`

把 `MiToastWebSocketServer.kt` 内联在 `onMessage` 的消息处理抽成共享路由器，WS 与 BT 两个服务端都委托它：

```kotlin
class MessageRouter(...) {
    interface Handle { fun send(json: String): Boolean; val isOpen: Boolean; fun close() }
    // authed 集合（ConcurrentHashMap<Handle,Boolean>）
    fun onConnect(h)      // 立即发握手 ping(deviceName)；10s 认证超时 → reject
    fun onMessage(h, msg) // 未认证只收 auth；通过后进 authed；已认证走现有 when(type) 分支
    fun onDisconnect(h)
    fun broadcast(json)   // 只发 authed，剔除发送失败/关闭者（保留 dead 清理语义）
}
```

构造参数注入差异点：`sendAuthAck`（WS=false 静默结算 / BT=true）、`reject: (Handle)->Unit`（WS: `close(4001,"auth required")` / BT: 断开 socket）。
**零行为回归要求**：WS 分支逐行搬移；`close(4001)`、10s 认证超时、认证前拒收一切消息、广播只发 authed、dead 清理五点原样保留。

### 新增 `android/app/src/main/java/com/mitoast/network/BluetoothServer.kt`

* `BluetoothAdapter.listenUsingRfcommWithServiceRecord("MiToast", SERVICE_UUID)` + accept 循环线程；每连接一个读线程（`BufferedReader` 按行读 NDJSON），写路径单连接加锁。

* `@Volatile enabled`：SDK≥31 无 `BLUETOOTH_CONNECT` 或适配器缺失 → false 并上报原因，不抛异常。

* `start()/stop()` 与 WS 服务生命周期对称；`broadcastNotification/Clear/DndStatus/CastDevices` 委托 router。

### 修改 `MiToastWebSocketServer.kt`

`onOpen/onMessage/onClose/broadcast*` 改为委托 MessageRouter（`sendAuthAck=false`）。

### 修改 `NetworkManager.kt`

* `start()/stop()` 同步起停 BluetoothServer（权限缺失时跳过）。

* `broadcastNotification/broadcastClear/broadcastDndStatus/broadcastCastDevices` 双通道下发。

* `connectedClients` = WS authed + BT authed（新增 `recountClients()`，`onClientCountChanged` 触发重算）。

### 修改 `AndroidManifest.xml`

```xml
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30"/>
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30"/>
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT"/>
```

不加 SCAN/ADVERTISE（PC 主动连，手机只 accept）。

### 修改 `MainActivity.kt`

* 仿 `postNotificationLauncher`（L151-153）增加 `BLUETOOTH_CONNECT` 运行时申请；授权后触发 NetworkManager 重建蓝牙通道。

* 状态卡"已连接电脑 N 台"自动读合并数（readUiState 已读 `NetworkManager.connectedClients`，无需大改）。

## Windows 端改动

### 新增 `windows/src/MiToast/Network/IJsonTransport.cs`

```csharp
public interface IJsonTransport : IDisposable
{
    bool IsOpen { get; }
    Task<bool> SendAsync(string json, CancellationToken ct);  // 内部发送锁
    Task<string?> ReadMessageAsync(CancellationToken ct);     // 完整一条消息；null=对端关闭
    void Abort();
    bool AuthRejected { get; }  // WS: CloseStatus==4001；BT: 收到 auth_rejected 置位
}
```

### 新增 `windows/src/MiToast/Network/WebSocketTransport.cs`

`ClientWebSocket` 的纯等价包装（含现有 Proxy=null、KeepAliveInterval=15s 参数），行为零变化。

### 新增 `windows/src/MiToast/Network/BluetoothTransport.cs`

连接序列（关键坑都在这）：

```
1. BluetoothDevice.GetDeviceSelectorFromPairState(true) → DeviceInformation.FindAllAsync
   （枚举已配对设备；无结果/无蓝牙适配器 → 标记不可用，只报一次状态，不重试）
2. 每台设备 BluetoothDevice.FromIdAsync → GetRfcommServicesAsync(BluetoothCacheMode.Uncached,
   RfcommServiceId.FromUuid(UUID))   // 实时 SDP 查询，绕开系统缓存陈旧问题
   （手机端 SDP 记录只在监听期间存在，Uncached 是必须的）
3. RfcommDeviceService.FromIdAsync(id) → null ⇒ 系统蓝牙访问被拒/未配对，报 hint 不重试
4. StreamSocket.ConnectAsync(service.ConnectionHostName, service.ConnectionServiceName,
   SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication)  // 安卓安全 RFCOMM 必须显式指定
5. DataWriter.WriteString(json+"\n")+StoreAsync 发送；DataReader.LoadAsync 自缓冲按 '\n' 切行接收
6. AuthenticateAsync(pairCode)：发 auth 行，等 auth_ok/auth_rejected（10s 超时），返回 Settle 三态
```

### 修改 `NetworkManager.cs`（传输无关化 + 通道分支）

* `_webSocket`→`_transport`（IJsonTransport），`ConnectedSocket`→`ConnectedTransport(IJsonTransport, string Endpoint)`；`IsConnected/KeepAliveLoopAsync/VerifyLiveConnectionAsync/ReceiveLoopAsync/SendRawAsync/DropAndRescan` 换用接口。

* `AuthSettleAsync`（500ms 静默窗口 + 4001 判定）保留给 WS；BT 走 `AuthenticateAsync`，返回同样的 settle 三态复用现有分支。

* 主循环**按** **`AppSettings.ConnectionChannel`** **分支**（手动切换的核心）：

  * `Lan`（默认）：现有逻辑完全不变（发现/扫描/竞速/网关门控）。

  * `Bluetooth`：跳过 `NetworkInterface.GetIsNetworkAvailable()` 门控与 DiscoverAsync，直接 `BluetoothTransport.ConnectAsync`；失败后重试间隔沿用退避但起步 15s（蓝牙建连慢，1s 硬试无意义）。

  * BT 连接成功后同一套接收/保活/ProcessMessage；`ConnectedDevice` 显示 `"蓝牙（手机名）"`；状态栏文案 `已连接 XXX（蓝牙）`。

  * `OnNetworkAddressChanged` 的 VerifyLiveConnection 只对 WebSocketTransport 做（BT 不受网卡抖动影响，不误杀）；蓝牙模式下网络变化事件不触发重扫。

### 修改 `Services/AppSettings.cs`

```csharp
/// <summary>连接通道：lan=局域网（默认）；bluetooth=蓝牙 RFCOMM（手动切换，不自动回退）。</summary>
public string ConnectionChannel { get; set; } = "lan";
```

### 修改 `Windows/SettingsWindow.xaml(.cs)`

* 连接区块加"连接通道"选择（两个 RadioButton：局域网 / 蓝牙），选中蓝牙时 `Save()` + `NetworkManager.Reconnect(force:true)`（仿 L300-335 保存流程与开关模式）。

* 选蓝牙时显示说明："需先在系统蓝牙设置中将手机与电脑配对，并保持手机 MiToast 服务运行。"

### 修改连接失败提示文案（`NoteFailure` 的 HintRequested）

按通道区分：蓝牙通道失败时提示"未找到已配对的 MiToast 手机。请确认：① 手机与电脑已完成系统蓝牙配对；② 手机 MiToast 服务已启动；③ 手机端已授予蓝牙权限。"

## 边界情况

| 情况         | 处理                                   |
| ---------- | ------------------------------------ |
| PC 无蓝牙适配器  | 枚举失败/空 → BT 标记不可用，只报一次状态，永不重试        |
| 手机拒绝 BT 权限 | `enabled=false`，手机 UI 显示禁用原因；授权后重建通道 |
| 配对被删除      | ConnectAsync 报错 → 提示重新配对，按退避重试       |
| 手机服务停止     | PC 读到 null → 走既有重连逻辑                 |
| 用户切回局域网通道  | `Reconnect(force:true)` 走原有 LAN 全流程  |
| BT 传输时网卡抖动 | 跳过 VerifyLiveConnection              |

## 实施顺序

1. **MessageRouter 抽取**（Android，单独验证 WS 回归）
2. **Android BT 服务端 + 权限 + MainActivity**
3. **Windows IJsonTransport/WebSocketTransport**（纯等价重构，验证 LAN 行为不变）
4. **BluetoothTransport + NetworkManager 通道分支**
5. **设置 UI（通道切换）+ 提示文案**

## 验证

* **构建**：`android/gradlew.bat assembleDebug`；`dotnet build windows/MiToast.sln`。

* **WS 回归**：手机+PC 同一 Wi-Fi、通道=局域网，正常发现连接、收通知、配对码错误时提示正确（4001 语义未变）。

* **蓝牙路径**：手机与 PC 完成系统蓝牙配对 → PC 设置切到"蓝牙"通道 → 托盘显示"已连接 XXX（蓝牙）"→ 手机来通知 PC 弹 toast；验证历史同步、勿扰状态、打开应用指令在 BT 通道可用。

* **切换**：蓝牙模式下切回局域网，确认恢复原有发现/连接行为。

* **日志**：Android `adb logcat | grep -E "MiToast(BTSrv|Router|NetMgr)"`；Windows 调试输出观察连接序列。

