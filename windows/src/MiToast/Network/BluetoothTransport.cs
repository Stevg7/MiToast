using System;
using System.Collections.Generic;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Devices.Enumeration;
using Windows.Devices.Radios;
using Windows.Networking.Sockets;
using Windows.Storage.Streams;

namespace MiToast.Network;

/// <summary>认证结果（蓝牙没有 WS close code，手机端用显式回执帧表达）。</summary>
public enum BtAuthResult
{
    Ok,
    Rejected,
    LinkLost
}

/// <summary>
/// 蓝牙经典 RFCOMM 传输（设置里手动切换的"蓝牙"通道）。
///
/// 前提：手机与电脑已通过系统蓝牙配对。连接序列：
/// 1. 枚举已配对设备（GetDeviceSelectorFromPairState）；
/// 2. 对每台设备做 Uncached 的 SDP 服务查询——手机端 SDP 记录只在 MiToast 蓝牙监听期间存在，
///    缓存模式会拿到陈旧结果，Uncached 是必须的；
/// 3. StreamSocket 必须显式指定 BluetoothEncryptionAllowNullAuthentication，默认保护级别
///    与安卓安全 RFCOMM 通道协商会失败；
/// 4. 帧协议 NDJSON（每行一条 JSON），消息语义与 WS 通道一致；
/// 5. 连接后发配对码，手机回 auth_ok / auth_rejected（RFCOMM 无 close code，必须显式回执）。
/// </summary>
public sealed class BluetoothTransport : IJsonTransport
{
    /// <summary>两端写死一致（Android BluetoothServer.SERVICE_UUID）。</summary>
    public static readonly Guid ServiceUuid = new("e2e3f9a1-6f7c-4b8d-9a2e-1d3f5b7c9e01");

    /// <summary>本机蓝牙适配器可用性：null=未探测；false=无适配器/蓝牙栈异常（缓存住，避免每轮重试）。</summary>
    private static bool? _radioUnavailable;

    /// <summary>最近一次探测的蓝牙适配器可用性（状态栏文案用）。</summary>
    public static bool RadioUnavailable => _radioUnavailable == true;

    private readonly StreamSocket _socket;
    private readonly DataWriter _writer;
    private readonly DataReader _reader;
    private readonly SemaphoreSlim _sendLock = new(1, 1);
    private readonly Queue<string> _pending = new();
    private readonly List<byte> _lineBuffer = new(8192);
    private volatile bool _authRejected;
    private volatile bool _closed;

    private BluetoothTransport(StreamSocket socket)
    {
        _socket = socket;
        _writer = new DataWriter(socket.OutputStream);
        _reader = new DataReader(socket.InputStream);
        // Partial：有数据就返回，不等填满缓冲（否则 NDJSON 读会卡在半包上）
        _reader.InputStreamOptions = InputStreamOptions.Partial;
    }

    public bool IsOpen => !_closed;

    public bool AuthRejected => _authRejected;

    // ── 连接 ──

    /// <summary>扫描已配对设备并连接 MiToast 蓝牙服务；找不到/全部失败返回 null（不抛异常）。</summary>
    public static async Task<BluetoothTransport?> ConnectAsync(CancellationToken ct)
    {
        if (_radioUnavailable == true) return null;
        if (!await IsRadioAvailableAsync()) return null;

        try
        {
            // 枚举所有经典蓝牙设备后，靠 SDP 服务 UUID 匹配 MiToast。不做 IsPaired 前置过滤：
            // DeviceInformation.Pairing.IsPaired 在部分设备上不可靠（实测把已配对手机判成未配对）。
            // 未配对的耳机/音箱根本没有 MiToast 的 Rfcomm 服务，SDP 查询后自然会被 UUID 过滤跳过。
            var all = await DeviceInformation.FindAllAsync(BluetoothDevice.GetDeviceSelector()).AsTask(ct);
            foreach (var info in all)
            {
                ct.ThrowIfCancellationRequested();

                BluetoothDevice? device = null;
                try
                {
                    device = await BluetoothDevice.FromIdAsync(info.Id).AsTask(ct);
                    if (device == null) continue; // 无权访问（系统蓝牙隐私设置）

                    // Uncached：实时 SDP 查询，绕开系统缓存里可能陈旧的服务记录；
                    // 客户端按 Uuid 过滤出 MiToast 服务
                    var services = await device.GetRfcommServicesAsync(BluetoothCacheMode.Uncached).AsTask(ct);
                    if (services.Error != BluetoothError.Success) continue;

                    foreach (var service in services.Services)
                    {
                        if (service.ServiceId?.Uuid != ServiceUuid) continue;
                        var transport = await TryConnectServiceAsync(service, ct);
                        if (transport != null) return transport;
                    }
                }
                catch (OperationCanceledException) { throw; }
                catch (Exception) { }
                finally { try { device?.Dispose(); } catch { } }
            }
        }
        catch (OperationCanceledException) { throw; }
        catch (Exception) { }

        return null;
    }

    private static async Task<BluetoothTransport?> TryConnectServiceAsync(RfcommDeviceService service, CancellationToken ct)
    {
        StreamSocket? socket = null;
        try
        {
            socket = new StreamSocket();
            // 安卓端 listenUsingRfcommWithServiceRecord 是安全通道，保护级别必须显式指定
            await socket.ConnectAsync(
                service.ConnectionHostName, service.ConnectionServiceName,
                SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication).AsTask(ct);
            return new BluetoothTransport(socket);
        }
        catch (OperationCanceledException)
        {
            try { socket?.Dispose(); } catch { }
            throw;
        }
        catch
        {
            try { socket?.Dispose(); } catch { }
            return null;
        }
    }

    private static async Task<bool> IsRadioAvailableAsync()
    {
        try
        {
            // 在所有系统射频里找蓝牙（Radio.GetDefaultAsync 拿到的不一定是蓝牙）
            var radios = await Radio.GetRadiosAsync().AsTask();
            bool available = radios.Any(r => r.Kind == RadioKind.Bluetooth && r.State == RadioState.On);
            _radioUnavailable = available ? null : true;
            return available;
        }
        catch (Exception)
        {
            _radioUnavailable = true;
            return false;
        }
    }

    // ── 认证 ──

    /// <summary>
    /// 发送配对码并等待手机端显式回执（auth_ok / auth_rejected），10s 超时按链路失败处理。
    /// 等待期间收到的其它消息（握手 ping 等）进入待投递队列，会话开始后由 ReadMessageAsync 按序回放。
    /// </summary>
    public async Task<BtAuthResult> AuthenticateAsync(string pairCode, CancellationToken ct)
    {
        if (!await SendAsync($"{{\"type\":\"auth\",\"token\":{JsonEscape(pairCode)}}}", ct))
        {
            return BtAuthResult.LinkLost;
        }

        // 认证阶段收到的非认证消息（握手 ping 等）先暂存，认证成功后再并入 _pending 供接收循环回放。
        // 不能直接 _pending.Enqueue：ReadMessageAsync 优先从 _pending 取，会立刻把刚入队的同一条
        // 消息又取出，形成同一条消息的无限循环，永远读不到 socket 里真正的 auth_ok。
        var deferred = new List<string>();
        long deadline = Environment.TickCount64 + 10_000;
        while (Environment.TickCount64 < deadline)
        {
            ct.ThrowIfCancellationRequested();
            var message = await ReadMessageAsync(ct);
            if (message == null) return BtAuthResult.LinkLost;

            if (IsType(message, "auth_ok"))
            {
                foreach (var m in deferred) _pending.Enqueue(m);
                return BtAuthResult.Ok;
            }
            if (IsType(message, "auth_rejected"))
            {
                _authRejected = true;
                return BtAuthResult.Rejected;
            }
            deferred.Add(message);
        }
        return BtAuthResult.LinkLost; // 认证超时
    }

    /// <summary>配对码按 JSON 字符串字面量转义（手机端固定 6 位大写字母数字，这里纯兜底）。</summary>
    private static string JsonEscape(string s) => "\"" + s.Replace("\\", "\\\\").Replace("\"", "\\\"") + "\"";

    private static bool IsType(string json, string expected)
    {
        try
        {
            using var doc = System.Text.Json.JsonDocument.Parse(json);
            return doc.RootElement.TryGetProperty("type", out var type) &&
                   type.GetString() == expected;
        }
        catch { return false; }
    }

    // ── IJsonTransport ──

    public async Task<bool> SendAsync(string json, CancellationToken ct)
    {
        if (_closed) return false;
        try
        {
            await _sendLock.WaitAsync(ct);
            try
            {
                if (_closed) return false;
                _writer.WriteString(json + "\n");
                await _writer.StoreAsync().AsTask(ct);
                return true;
            }
            finally { _sendLock.Release(); }
        }
        catch
        {
            _closed = true;
            return false;
        }
    }

    public async Task<string?> ReadMessageAsync(CancellationToken ct)
    {
        if (_pending.Count > 0) return _pending.Dequeue();

        while (true)
        {
            int newline = _lineBuffer.IndexOf((byte)'\n');
            if (newline >= 0)
            {
                var line = Encoding.UTF8.GetString(_lineBuffer.GetRange(0, newline).ToArray()).Trim();
                _lineBuffer.RemoveRange(0, newline + 1);
                if (line.Length > 0) return line;
                continue; // 空行跳过
            }

            ct.ThrowIfCancellationRequested();
            uint loaded = await _reader.LoadAsync(8192).AsTask(ct);
            if (loaded == 0)
            {
                _closed = true; // 对端关闭/链路断开
                return null;
            }
            uint count = _reader.UnconsumedBufferLength;
            for (uint i = 0; i < count; i++) _lineBuffer.Add(_reader.ReadByte());
        }
    }

    public void Abort()
    {
        _closed = true;
        try { _socket.Dispose(); } catch { }
    }

    public void Dispose()
    {
        _closed = true;
        try { _writer.Dispose(); } catch { }
        try { _reader.Dispose(); } catch { }
        try { _socket.Dispose(); } catch { }
        _sendLock.Dispose();
    }
}
