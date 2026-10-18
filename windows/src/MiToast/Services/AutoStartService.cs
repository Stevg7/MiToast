using System;
using System.Diagnostics;
using System.IO;
using Microsoft.Win32;

namespace MiToast.Services;

/// <summary>
/// 开机自启：维护当前用户的 Run 启动项（HKCU\Software\Microsoft\Windows\CurrentVersion\Run）。
/// 注册表本身就是唯一状态来源 —— 用户在任务管理器「启动应用」里禁用了自启，设置窗口的开关也会如实
/// 反映出来，不再另存一份可能对不上的布尔值。
/// </summary>
public static class AutoStartService
{
    private const string RunKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string ValueName = "MiToast";

    /// <summary>
    /// 本程序可执行文件路径。单文件发布时 Assembly.Location 为空串，必须用 ProcessPath
    /// （它指向被双击/拉起的 exe，而不是自解压出来的临时目录）。
    /// </summary>
    public static string ExecutablePath =>
        Environment.ProcessPath ?? Process.GetCurrentProcess().MainModule?.FileName ?? string.Empty;

    /// <summary>启动项是否存在（不论指向哪个路径）。</summary>
    public static bool IsEnabled()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath);
            return key?.GetValue(ValueName) is string value && value.Trim().Length > 0;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>写入启动项：始终指向当前 exe（程序换过目录后重新打开一次开关即告修复）。</summary>
    public static bool Enable()
    {
        string exe = ExecutablePath;
        if (exe.Length == 0) return false;

        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(RunKeyPath, writable: true);
            if (key == null) return false;
            // 带引号：路径含空格时系统才能正确解析出 exe 与参数的分界
            key.SetValue(ValueName, $"\"{exe}\"", RegistryValueKind.String);
            return true;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>删除启动项；原本就没有时也算成功（幂等）。</summary>
    public static bool Disable()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: true);
            key?.DeleteValue(ValueName, throwOnMissingValue: false);
            return true;
        }
        catch
        {
            return false;
        }
    }

    /// <summary>
    /// 启动时校正：启动项已开启、但记下的 exe 已经不在（程序换过目录或旧副本被删）时改写到当前路径，
    /// 否则每次开机都会静默拉起失败。只在旧路径确实不存在时改写 —— 新旧两份都在时不动它，
    /// 免得随手跑一次开发构建就把开机启动项挪到调试目录。
    /// </summary>
    public static void SyncPathOnStartup()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath);
            if (key?.GetValue(ValueName) is not string value) return;

            string recorded = value.Trim();
            if (recorded.StartsWith('"'))
            {
                int end = recorded.IndexOf('"', 1);
                if (end > 1) recorded = recorded[1..end];
            }

            if (recorded.Length == 0 || File.Exists(recorded)) return;
            Enable();
        }
        catch
        {
            // 校正失败不影响本次运行
        }
    }
}
