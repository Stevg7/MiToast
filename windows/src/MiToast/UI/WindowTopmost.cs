using System.Windows;

namespace MiToast.UI;

/// <summary>
/// 「激活时置顶、失活时取消」：通知卡片宿主是常驻置顶窗口，本应用的普通窗口
/// （设置/历史/总结等）默认会被刷新的卡片压住——卡片一弹出就盖在窗口边缘上。
/// 只在窗口处于激活状态时把它抬到卡片之上，切走立即恢复正常层叠，不改变其余场景；
/// 宿主侧的置顶锚定（EnsureTopmost）会把自家置顶弹出保护在原相对次序，不会把它压回去。
/// </summary>
public static class WindowTopmost
{
    public static void WhileActive(Window window)
    {
        window.Activated += (_, _) => window.Topmost = true;
        window.Deactivated += (_, _) => window.Topmost = false;
    }
}
