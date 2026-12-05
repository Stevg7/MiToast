using System;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace MiToast.UI;

/// <summary>
/// ScrollViewer 鼠标滚轮平滑滚动（附加属性）。
/// WPF 原生滚轮是每格直接跳 48px，没有过渡，内容长时看起来一顿一顿的。这里接管滚轮：
/// 每格只累加"目标偏移"，再在每帧（CompositionTarget.Rendering）把当前偏移按指数缓动
/// 逼近目标——连续滚动时目标不断后推，动画自然衔接，不会一格一停。
///
/// 只接管滚轮；拖滚动条、触摸平移、键盘翻页仍走原生逻辑，且一旦发生就中止正在跑的缓动，
/// 避免两边抢偏移。下拉弹层（Popup，独立的视觉树）和内部可滚动的子 ScrollViewer 不接管，
/// 由它们自己处理。
///
/// 用法：&lt;ScrollViewer ui:SmoothScroll.IsEnabled="True" .../&gt;
/// </summary>
public static class SmoothScroll
{
    /// <summary>每 120 单位滚轮增量（一格）滚动的像素数，按系统"一次滚动行数"折算（默认 3 行 ≈ 96px）。</summary>
    private static double PixelsPerNotch => Math.Max(1, SystemParameters.WheelScrollLines) * 32.0;

    /// <summary>缓动速度（1/秒）：越大越跟手。18 约等于 55ms 时间常数，一格大约 200ms 内滚完。</summary>
    private const double Speed = 18.0;

    public static readonly DependencyProperty IsEnabledProperty =
        DependencyProperty.RegisterAttached("IsEnabled", typeof(bool), typeof(SmoothScroll),
            new PropertyMetadata(false, OnIsEnabledChanged));

    public static bool GetIsEnabled(DependencyObject obj) => (bool)obj.GetValue(IsEnabledProperty);
    public static void SetIsEnabled(DependencyObject obj, bool value) => obj.SetValue(IsEnabledProperty, value);

    private static readonly DependencyProperty StateProperty =
        DependencyProperty.RegisterAttached("State", typeof(State), typeof(SmoothScroll));

    private sealed class State
    {
        public required ScrollViewer Viewer;
        public double Current;
        public double Target;
        public bool Running;
        public TimeSpan LastFrame;

        public void Start()
        {
            if (Running) return;
            Running = true;
            LastFrame = TimeSpan.Zero;
            CompositionTarget.Rendering += OnRendering;
        }

        public void Stop()
        {
            if (!Running) return;
            Running = false;
            CompositionTarget.Rendering -= OnRendering;
        }

        private void OnRendering(object? sender, EventArgs e)
        {
            // Rendering 在同一帧内可能触发多次，按 RenderingTime 去重
            var now = ((RenderingEventArgs)e).RenderingTime;
            if (now == LastFrame) return;
            double dt = LastFrame == TimeSpan.Zero ? 1.0 / 60 : (now - LastFrame).TotalSeconds;
            LastFrame = now;
            dt = Math.Clamp(dt, 0, 0.1); // 卡顿一帧后别一步跳到底

            // 内容高度可能在滚动途中变化（折叠区展开/收起），目标随时夹在合法范围内
            Target = Math.Clamp(Target, 0, Viewer.ScrollableHeight);

            double diff = Target - Current;
            if (Math.Abs(diff) < 0.5)
            {
                Current = Target;
                Viewer.ScrollToVerticalOffset(Current);
                Stop();
                return;
            }

            // 帧率无关的指数缓动：每帧走完剩余距离的 1 - e^(-k·dt)
            Current += diff * (1 - Math.Exp(-Speed * dt));
            Viewer.ScrollToVerticalOffset(Current);
        }
    }

    private static void OnIsEnabledChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is not ScrollViewer viewer) return;

        if ((bool)e.NewValue)
        {
            viewer.SetValue(StateProperty, new State { Viewer = viewer });
            viewer.PreviewMouseWheel += OnPreviewMouseWheel;
            // 用户改用其他方式滚动（拖滚动条、触摸、手写笔）时让出控制权
            viewer.PreviewMouseDown += OnUserTakeOver;
            viewer.PreviewTouchDown += OnUserTakeOver;
            viewer.PreviewStylusDown += OnUserTakeOver;
            viewer.PreviewKeyDown += OnUserTakeOver;
            viewer.Unloaded += OnUnloaded;
        }
        else
        {
            GetState(viewer)?.Stop();
            viewer.ClearValue(StateProperty);
            viewer.PreviewMouseWheel -= OnPreviewMouseWheel;
            viewer.PreviewMouseDown -= OnUserTakeOver;
            viewer.PreviewTouchDown -= OnUserTakeOver;
            viewer.PreviewStylusDown -= OnUserTakeOver;
            viewer.PreviewKeyDown -= OnUserTakeOver;
            viewer.Unloaded -= OnUnloaded;
        }
    }

    private static State? GetState(ScrollViewer viewer) => viewer.GetValue(StateProperty) as State;

    private static void OnUnloaded(object sender, RoutedEventArgs e)
        => GetState((ScrollViewer)sender)?.Stop(); // 关窗时摘掉 Rendering 订阅，避免静态事件持有窗口

    private static void OnUserTakeOver(object? sender, RoutedEventArgs e)
    {
        if (sender is ScrollViewer viewer) GetState(viewer)?.Stop();
    }

    private static void OnPreviewMouseWheel(object sender, MouseWheelEventArgs e)
    {
        var viewer = (ScrollViewer)sender;
        var state = GetState(viewer);
        if (state == null || e.Handled || viewer.ScrollableHeight <= 0) return;
        if (!ShouldHandle(viewer, e)) return;

        // 没在动画中：以当前实际偏移为起点（期间可能被滚动条/键盘改过）
        if (!state.Running)
        {
            state.Current = viewer.VerticalOffset;
            state.Target = viewer.VerticalOffset;
        }

        state.Target = Math.Clamp(state.Target - e.Delta / 120.0 * PixelsPerNotch, 0, viewer.ScrollableHeight);
        e.Handled = true; // 吃掉事件，阻止原生 ScrollViewer 再跳一次
        if (Math.Abs(state.Target - state.Current) >= 0.5) state.Start();
    }

    /// <summary>滚轮是否该由本页面滚动处理；弹层里的列表、可滚动的子容器交给它们自己。</summary>
    private static bool ShouldHandle(ScrollViewer viewer, MouseWheelEventArgs e)
    {
        // 下拉框展开时鼠标被它捕获，滚轮应滚下拉列表而不是整页
        if (Mouse.Captured is ComboBox { IsDropDownOpen: true }) return false;

        if (e.OriginalSource is not DependencyObject source) return true;

        // Popup 内容是独立视觉树，但路由事件会沿逻辑树冒泡到这里：不同根说明来自弹层
        if (source is Visual sourceVisual
            && PresentationSource.FromVisual(sourceVisual) is { } sourceRoot
            && sourceRoot != PresentationSource.FromVisual(viewer))
        {
            return false;
        }

        // 鼠标下有还能竖向滚动的子 ScrollViewer：让它先滚
        for (var node = source; node != null && node != viewer; node = GetParent(node))
        {
            if (node is ScrollViewer inner && inner.ScrollableHeight > 0) return false;
        }
        return true;
    }

    private static DependencyObject? GetParent(DependencyObject node)
        => node is Visual or System.Windows.Media.Media3D.Visual3D
            ? VisualTreeHelper.GetParent(node)
            : LogicalTreeHelper.GetParent(node);
}
