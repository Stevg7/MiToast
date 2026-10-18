using System;
using System.Threading;
using System.Threading.Tasks;

namespace MiToast.Network;

/// <summary>
/// 消息传输抽象：局域网 WebSocket 与蓝牙 RFCOMM 两个通道共用同一套
/// 认证/接收/保活/消息处理（NetworkManager 会话层不感知底层传输）。
/// </summary>
public interface IJsonTransport : IDisposable
{
    /// <summary>链路是否可用（WS Open / 蓝牙 socket 已连接）。</summary>
    bool IsOpen { get; }

    /// <summary>发送一条 JSON 文本；失败（链路断开等）返回 false。实现内部自带并发保护。</summary>
    Task<bool> SendAsync(string json, CancellationToken ct);

    /// <summary>读取一条完整消息；返回 null 表示对端已关闭/链路已断。</summary>
    Task<string?> ReadMessageAsync(CancellationToken ct);

    /// <summary>强制掐断链路（半开链路兜底、认证失败收尾）。</summary>
    void Abort();

    /// <summary>手机端拒绝配对码（WS close 4001 / 蓝牙 auth_rejected 帧）。</summary>
    bool AuthRejected { get; }
}
