using System;
using System.IO;
using System.Net.WebSockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace MiToast.Network;

/// <summary>
/// ClientWebSocket 的 IJsonTransport 等价包装（局域网通道）。
/// 连接参数与原 NetworkManager 内联实现一致：不走系统代理（校园网挂代理时
/// ws://192.168.x.x 会被送去代理）、15s 协议层保活（AP 回收空闲连接的兜底）。
/// </summary>
public sealed class WebSocketTransport : IJsonTransport
{
    /// <summary>手机端拒绝配对码时的 WebSocket 关闭码（与 MiToastWebSocketServer 一致）。</summary>
    public const int AuthRejectCloseCode = 4001;

    private readonly ClientWebSocket _socket;
    private readonly byte[] _buffer = new byte[32768];
    private readonly MemoryStream _ms = new();
    // 保活、连通性探测、UI 指令、历史续拉会并发发送：同一 WebSocket 上不可并发，统一过发送锁
    private readonly SemaphoreSlim _sendLock = new(1, 1);

    public WebSocketTransport(ClientWebSocket socket) => _socket = socket;

    /// <summary>底层 socket（认证结算需要读 CloseStatus）。</summary>
    public ClientWebSocket Socket => _socket;

    public bool IsOpen => _socket.State == WebSocketState.Open;

    /// <summary>手机端以 close(4001) 拒绝配对码。与原实现 `(int)(socket.CloseStatus ?? 0) == 4001` 等价。</summary>
    public bool AuthRejected => (int)(_socket.CloseStatus ?? 0) == AuthRejectCloseCode;

    public async Task<bool> SendAsync(string json, CancellationToken ct)
    {
        try
        {
            if (_socket.State != WebSocketState.Open) return false;
            await _sendLock.WaitAsync(ct);
            try
            {
                if (_socket.State != WebSocketState.Open) return false;
                await _socket.SendAsync(
                    new ArraySegment<byte>(Encoding.UTF8.GetBytes(json)),
                    WebSocketMessageType.Text, true, ct);
                return true;
            }
            finally { _sendLock.Release(); }
        }
        catch { return false; }
    }

    /// <summary>读一条完整 WS 文本消息（跨帧聚合）；Close 帧或二进制帧返回 null。</summary>
    public async Task<string?> ReadMessageAsync(CancellationToken ct)
    {
        _ms.SetLength(0);
        WebSocketReceiveResult result;
        do
        {
            result = await _socket.ReceiveAsync(new ArraySegment<byte>(_buffer), ct);
            if (result.MessageType == WebSocketMessageType.Close) return null;
            _ms.Write(_buffer, 0, result.Count);
        } while (!result.EndOfMessage);

        return result.MessageType == WebSocketMessageType.Text
            ? Encoding.UTF8.GetString(_ms.ToArray())
            : null;
    }

    public void Abort() { try { _socket.Abort(); } catch { } }
    public void Dispose()
    {
        try { _socket.Dispose(); } catch { }
        try { _sendLock.Dispose(); } catch { }
    }
}
