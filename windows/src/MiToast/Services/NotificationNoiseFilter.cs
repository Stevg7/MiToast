using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.RegularExpressions;
using MiToast.Models;

namespace MiToast.Services;

/// <summary>
/// 导航应用的高频实时播报过滤（与手机端 NavigationNoiseFilter 规则保持一致）。
///
/// 高德地图在导航/骑行时会以约 1 秒一条的频率推送「xx米后右转」「沿xx路直行xx米」
/// 这类进度播报（正文固定包含「高德导航中」），一次半小时的骑行就能产生一两千条，
/// 会淹没电脑端历史记录。这里在接收端直接丢弃这类播报，只保留导航开始/结束、
/// 到达目的地、路况与安全提醒等有信息量的通知；手机端未升级过滤时也有兜底。
/// </summary>
public static class NotificationNoiseFilter
{
    /// <summary>已知会产生秒级导航播报的应用。</summary>
    private static readonly HashSet<string> NavigationPackages = new(StringComparer.Ordinal)
    {
        "com.autonavi.minimap",   // 高德地图
        "com.baidu.BaiduMap",     // 百度地图
        "com.tencent.map"         // 腾讯地图
    };

    /// <summary>导航进行中播报的固定正文。</summary>
    private static readonly string[] LiveMarkers = { "高德导航中", "百度地图导航中", "腾讯地图导航中" };

    /// <summary>转弯距离播报：「80米后左转」「0米后右转」。</summary>
    private static readonly Regex DistanceTurn = new(@"^\s*\d+(\.\d+)?\s*米后", RegexOptions.Compiled);

    /// <summary>直行距离播报：「直行705米」。</summary>
    private static readonly Regex StraightAhead = new(@"直行\s*\d+(\.\d+)?\s*米", RegexOptions.Compiled);

    /// <summary>进入道路播报：「右转,进入凤翔路」「进入大学西路辅路」。</summary>
    private static readonly Regex EnterRoad = new(@"^(左转|右转)?\s*[,，]?\s*进入.+$", RegexOptions.Compiled);

    /// <summary>
    /// 有价值的关键词：即使命中上面的播报特征也保留。
    /// 覆盖导航开始/结束、到达、路况与安全类提醒。
    /// </summary>
    private static readonly string[] KeepKeywords =
    {
        "开始", "结束", "到达", "抵达",
        "拥堵", "事故", "封路", "施工", "限行", "超速", "违章", "拍照"
    };

    /// <summary>通知是否为导航应用的秒级进度播报（应过滤）。</summary>
    public static bool IsNavigationNoise(NotificationMessage message)
    {
        string package = message.PackageName;
        if (!NavigationPackages.Contains(package)) return false;

        string title = (message.Title ?? string.Empty).Trim();
        string body = ((message.Content ?? string.Empty) + " " + (message.BigText ?? string.Empty)).Trim();

        // 1) 正文为「xx导航中」的进度播报：转弯距离、直行、进入道路等
        bool isLiveProgress = LiveMarkers.Any(body.Contains);
        // 2) 标题本身就是距离/转向播报（部分版本正文为空）
        bool isTurnHint = DistanceTurn.IsMatch(title) ||
                          StraightAhead.IsMatch(title) ||
                          EnterRoad.IsMatch(title);

        if (!isLiveProgress && !isTurnHint) return false;
        if (KeepKeywords.Any(title.Contains)) return false;
        return true;
    }

    /// <summary>批量过滤（历史同步用），返回过滤后的新列表。</summary>
    public static List<NotificationMessage> Filter(IEnumerable<NotificationMessage> messages)
        => messages.Where(m => !IsNavigationNoise(m)).ToList();
}
