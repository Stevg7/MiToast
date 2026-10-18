# MiToast 通知体验四项改进计划

## Context

当前通知卡片存在四个体验问题：

1. **Emoji 显示异常**：通知文本中的 Emoji 显示为单色/方框。根因是全局字体 `UiFontFamily`（[App.xaml](file:///f:/project/MiToast/windows/src/MiToast/App.xaml) L13）的回退链为 `MiSans, 微软雅黑, ...`，不含彩色 Emoji 字体，WPF 找不到彩色字形。
2. **外卖进度阶段识别不准**：Android 端 [NotificationConverter.kt](file:///f:/project/MiToast/android/app/src/main/java/com/mitoast/notification/NotificationConverter.kt) `extractDeliveryProgress()`（L269-303）的 7 档关键词表覆盖不全（缺"备餐中/骑手到店/即将送达"等高频文案）。
3. **进度条跳变 + 快递误显进度条**：Windows 端 [MiFocusNotification.xaml.cs](file:///f:/project/MiToast/windows/src/MiToast/UI/MiFocusNotification.xaml.cs) `BuildDeliveryRouteBar()` 每次更新整体重建进度条 → 瞬间跳变；同时电商物流通知（淘宝/京东/菜鸟等含"派送/送达"文案）被 [NotificationCategory.kt](file:///f:/project/MiToast/android/app/src/main/java/com/mitoast/notification/NotificationCategory.kt) 误判为 `delivery`，显示骑手进度条，需完全去除快递进度条。
4. **全屏免打扰需开关化**：目前全屏时通知暂缓+补弹是固定行为（[MainWindow.xaml.cs](file:///f:/project/MiToast/windows/src/MiToast/MainWindow.xaml.cs) L234-238、L534-586），用户要求做成设置项「全屏时免打扰」放在勿扰模式栏，行为保持"暂缓后补弹"。

## 改动一：Emoji 彩色显示

**文件**：`windows/src/MiToast/App.xaml`（L13）

将全局字体回退链加入 `Segoe UI Emoji`（紧跟 MiSans，保证真实 Emoji 走彩色字形，CJK 仍回退雅黑）：

```
<FontFamily x:Key="UiFontFamily">MiSans, Segoe UI Emoji, 微软雅黑, Microsoft YaHei UI</FontFamily>
```

- 通知标题/正文/提示、历史窗口、总结窗口全部继承该资源，一处改全处生效。
- WPF（.NET 4.6.1+ / 现代 .NET）支持 COLR 彩色字体渲染，Segoe UI Emoji 在 Win10/11 输出彩色 Emoji。
- 配送条 🛵/🏪/🏁 已显式使用 Segoe UI Emoji，不受影响；媒体按钮用矢量 Path 和显式 `Segoe UI Symbol`，不受影响。

## 改动二：外卖阶段识别优化（Android）

**文件**：`android/app/src/main/java/com/mitoast/notification/NotificationConverter.kt` `extractDeliveryProgress()`（L269-303）

扩充阶段关键词表（保持"highest stage wins"扫描逻辑不变）：

- 档2 接单：+ `接单成功`、`商家已接单`
- 档3 制作：+ `制作中`、`备餐中`、`正在制作`、`商家备餐`
- 档4 取餐：+ `已出餐`、`出餐完成`、`骑手到店`、`骑手已到店`、`骑士到店`、`取货中`、`已取货`
- 档5 配送：+ `赶往`、`途中`、`即将送达`、`马上到`、`骑手距`
- 档6 送达：+ `已到达`

注意：**不引入**单独的"送达"/"签收"裸词（"预计送达时间"会误命中档6）。

## 改动三：快递去除进度条 + 外卖进度条平滑化

### 3a. 快递归类为 order（Android）

**文件**：`android/app/src/main/java/com/mitoast/notification/NotificationCategory.kt` `classify()`（L189-250）

1. 新增快递/物流包名集合 `EXPRESS_PACKAGES`：`com.cainiao.wuliu`（菜鸟）、`com.sf.activity`（顺丰）、`com.kuaidi100` 等主流快递 App（注释标注可扩充）。
2. 在第 3 步内容关键词判定中，对**电商包（COMMERCE_PACKAGES）∪ 快递包（EXPRESS_PACKAGES）** 分流：
   - 含外卖专属词（`外卖`、`骑手`、`骑士`、`送餐`）→ 仍归 `DELIVERY`（兼容淘宝闪购/京东外卖）；
   - 否则命中 `ORDER_KEYWORDS` 或泛配送词（`派送`、`送达`、`配送`）→ 归 `ORDER`（提前于通用 DELIVERY 规则）。
3. **文件**：`NotificationConverter.kt` `buildProgress()`（L179-197）：`ORDER` 分支显式返回 `null`，不再附带 `android.progress`（防御性；Windows 端本就不渲染 order 进度）。

同步更新 `NotificationCategoryTest` 单测：淘宝物流文案 → order、美团外卖 → delivery、淘宝闪购（含"外卖/骑手"）→ delivery。

### 3b. 外卖进度条平滑动画（Windows）

**文件**：`windows/src/MiToast/UI/MiFocusNotification.xaml.cs`

1. **重构 `BuildDeliveryRouteBar()`（L813-885）为"建一次、动画更新"**：
   - 首次构建持久元素：轨道 Border、填充 Border（`RenderTransform = ScaleTransform`，原点左端，`ScaleX = fraction`）、骑手 TextBlock（`RenderTransform = TranslateTransform`）；
   - 进度变化时不再 `StageBar.Children.Clear()` 重建，而是对 `ScaleX` 与骑手 `TranslateTransform.X` 起 `DoubleAnimation`（约 500ms、CubicEase EaseOut）从当前值过渡到目标值；
   - 仅当卡片宽度变化（Width/CardWidth 改变）时重建几何。
2. **`ApplyDeliveryProgress()`（L915-967）**：融合计算逻辑（阶段下限/距离/ETA）保持不变；去掉按 `_lastDeliveryPercentShown` 整体重建 `BuildStageBar` 的调用，改为更新动画目标；百分比文本照常刷新。
3. **本地走时加密**：`UpdateDeliveryTick()` 的 `DispatcherTimer` 间隔 15s → 5s（L975），配合动画形成细腻连续推进；无 ETA 时仍不 tick（逻辑不变）。
4. 取餐/下载的圆点阶段条（`BuildStageBar` 非 delivery 分支，L767-806）保持原样。

## 改动四：全屏时免打扰开关

1. **`windows/src/MiToast/Services/AppSettings.cs`**：新增属性（默认 `true`，保持现有暂缓行为为默认；JSON 自动持久化）：
   ```csharp
   /// <summary>全屏时免打扰：浏览器/视频/游戏全屏时通知暂缓弹出，退出全屏后按序补弹</summary>
   public bool FullscreenDnd { get; set; } = true;
   ```
2. **`windows/src/MiToast/Windows/SettingsWindow.xaml`**（勿扰模式 SectionCard，L365-400）：在「同步手机端勿扰」下新增一行 Grid（同前两行的两列布局 + ToggleSwitch 样式）：
   - Label：`全屏时免打扰`；Hint：`浏览器、视频或游戏全屏时通知暂缓弹出，退出全屏后按序补弹`；控件名 `FullscreenDndCheck`，Checked/Unchecked 挂 `FullscreenDndCheck_Toggled`。
3. **`windows/src/MiToast/Windows/SettingsWindow.xaml.cs`**：
   - 加载处（L58-59 附近）+ 刷新处（L125-126 附近）：`FullscreenDndCheck.IsChecked = settings.FullscreenDnd;`
   - 新增处理器（镜像 `DndSyncCheck_Toggled`，L237-242）：写入 `AppSettings.Instance.FullscreenDnd` 并 `Save()`。
4. **`windows/src/MiToast/MainWindow.xaml.cs`**：
   - `OnNotificationReceived`（L234）：暂缓条件改为 `if (Settings.FullscreenDnd && IsImmersiveFullscreen)`；开关关闭时全屏下照常 `ShowOrUpdateNotification`。
   - `EvaluateFullscreenAndApply()`（L534-586）：`!Settings.FullscreenDnd` 时按非全屏处理（`next = false`）——宿主保持置顶不压底；若存在遗留暂缓通知（全屏中关开关），走既有 `leftFullscreen → FlushDeferredNotifications()` 路径补弹。
   - `ApplySettings()`（L139，已被 `AppSettings.Changed` 订阅，L45）：末尾追加 `EvaluateFullscreenAndApply()`，使开关切换立即生效。

## 验证

1. **编译**：`dotnet build windows/src/MiToast`；Android `./gradlew :app:compileDebugKotlin`。
2. **单测**：`./gradlew :app:testDebugUnitTest --tests "*NotificationCategoryTest*"`（新增淘宝物流/淘宝闪购/菜鸟用例）。
3. **Emoji**：运行 Windows 端，用 SimulateReceiver（`adb shell am broadcast`）或任意含 Emoji 的通知验证标题/正文彩色 Emoji。
4. **外卖进度平滑**：SimulateReceiver 模拟美团外卖全流程（同 key 连续推送），观察进度条动画过渡、5 秒走时推进；阶段关键词覆盖"备餐中/骑手到店/即将送达"。
5. **快递**：模拟/真实淘宝物流通知 → 卡片只显示文字，无进度条；分类在历史列表显示为订单。
6. **全屏免打扰**：设置中开/关「全屏时免打扰」→ 浏览器 F11 全屏 + 手机推送：开=暂缓、退出全屏补弹；关=全屏上直接弹出。
