package com.mitoast.notification

import java.util.regex.Pattern

/**
 * 导航应用的高频实时播报过滤。
 *
 * 高德地图在导航/骑行时以约 1 秒一条的频率刷新「xx米后右转」「沿xx路直行xx米」
 * 这类进度播报（正文固定为「高德导航中」），一次半小时的骑行就能产生一两千条，
 * 既淹没手机与电脑的历史记录，也浪费同步带宽和电量。这里在采集端直接丢弃这类
 * 播报，只保留导航开始/结束、到达目的地、路况与安全提醒等真正有信息量的通知。
 */
object NavigationNoiseFilter {

    /** 已知会产生秒级导航播报的应用。 */
    private val NAVIGATION_PACKAGES = setOf(
        "com.autonavi.minimap",   // 高德地图
        "com.baidu.BaiduMap",     // 百度地图
        "com.tencent.map"         // 腾讯地图
    )

    /** 导航进行中播报的固定正文。 */
    private val LIVE_MARKERS = listOf("高德导航中", "百度地图导航中", "腾讯地图导航中")

    /** 转弯距离播报：「80米后左转」「0米后右转」。 */
    private val DISTANCE_TURN = Pattern.compile("^\\s*\\d+(\\.\\d+)?\\s*米后")

    /** 直行距离播报：「直行705米」。 */
    private val STRAIGHT_AHEAD = Pattern.compile("直行\\s*\\d+(\\.\\d+)?\\s*米")

    /** 进入道路播报：「右转,进入凤翔路」「进入大学西路辅路」。 */
    private val ENTER_ROAD = Pattern.compile("^(左转|右转)?\\s*[,，]?\\s*进入.+$")

    /**
     * 有价值的关键词：即使命中上面的播报特征也保留。
     * 覆盖导航开始/结束、到达、路况与安全类提醒。
     */
    private val KEEP_KEYWORDS = listOf(
        "开始", "结束", "到达", "抵达",
        "拥堵", "事故", "封路", "施工", "限行", "超速", "违章", "拍照"
    )

    fun shouldDrop(packageName: String, title: String, text: String, bigText: String): Boolean {
        if (packageName !in NAVIGATION_PACKAGES) return false

        val t = title.trim()
        val body = (text + " " + bigText).trim()

        // 1) 正文为「xx导航中」的进度播报：转弯距离、直行、进入道路等
        val isLiveProgress = LIVE_MARKERS.any { body.contains(it) }
        // 2) 标题本身就是距离/转向播报（部分版本正文为空）
        val isTurnHint = DISTANCE_TURN.matcher(t).find() ||
            STRAIGHT_AHEAD.matcher(t).find() ||
            ENTER_ROAD.matcher(t).matches()

        if (!isLiveProgress && !isTurnHint) return false
        if (KEEP_KEYWORDS.any { t.contains(it) }) return false
        return true
    }
}
