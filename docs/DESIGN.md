# 设计文档

> **当前定位（本次重构）**：本模块面向**普通手机横屏桌面分页**。宽屏模式的判断
> 金标准是**横屏方向**——手机横放即进入分页模式，不再使用
> `smallestScreenWidthDp >= 600` 像素门槛或折叠形态检测。横屏页面组支持
> 一页 / 两页 / 三页，多页边距统一 0px 全铺满、页间无缝，同屏每一页图标均可点击。
> 下文带有「cetus / 内屏 / 折叠 / 外屏」字样的章节是原始折叠屏适配时的逆向分析
> 与设计推导，作为实现背景保留；其中关于**页宽、网格宽度、当前页命中判断、
> 补双数页**的结论仍然有效，唯独"什么算宽屏"的判据已改为横屏方向。
> 竖屏边距与列数始终走原厂；边距开关只影响横屏。偶数页补页 / 末尾空白页保护（折叠屏右手可达性遗留）已整体移除，桌面页数完全跟随原厂。

目标设备：Xiaomi MIX FOLD 1（代号 `cetus`），HyperOS 1.0（Android 13），
系统桌面 `com.miui.home` 4.39.12.x（`RELEASE-4.39.12.6887`）。文中行号/
字段以该版本反编译结果为准，关键钩子点已经设备实机 dexdump 复核。

## 1. 为什么运行时挂钩是唯一可行路线

`com.miui.home` 为平台签名 priv-app。`INTERNAL_SYSTEM_WINDOW` 等
`signature|privileged` 权限由 PackageManager 在**每次开机扫描时按 APK
签名证书**授予，与 APK 所在分区无关。实测两条替换路线：

| 路线 | 结果 |
|---|---|
| Core Patch 将自签 APK 作为更新装入 `/data` | 桌面循环崩溃：`BadTokenException: permission denied for window type 2027`（`GestureStubView` 初始化全屏手势侧边条） |
| Magisk 模块将自签 APK 挂载回 `/product/priv-app/MiuiHomeT/` | 同样崩溃；`dumpsys package` 显示 `INTERNAL_SYSTEM_WINDOW: granted=false`、`START_ANY_ACTIVITY: granted=false` |
| LSPosed 运行时挂钩 | APK 未改动，权限授予不受影响 ✅ |

结论：除非持有小米平台密钥，否则一切"换 APK"路线都会在权限授予环节失败。

## 2. 桌面架构关键点（逆向结论）

- **页面单元**：折叠大屏态下 `CellScreen.createCellScreen` 将页宽设为
  `屏宽 / 2`；`ScreenView.onMeasure` 按 `视口宽 ÷ 页宽` 计算 `mVisibleRange`
  → 外屏 1 页、展开竖持 2 页同屏。翻页吸附按 `mVisibleRange` 倍数校准
  （`calibrateCurrentScreenIndex`），成对出现
- **网格实例选择**：`LauncherCellCountCompat.getInstance()` 的分支顺序中
  `isFoldDevice()` 先于 `cetus` 判断 → cetus 上实际实例化的是
  `LauncherCellCountCompatDeviceFold`；`…DevicesCetus` 为不可达死代码
- **网格钉死**：两个设备类的 `getCellCountXDef/Max/Min` 均返回常量 4，
  且 `SharedPreferences` 初始化时会写回，因此仅改默认值无效，
  必须 Min/Max/Def（或其上游入口）一起接管
- **旋转排除**：`DeviceConfig.updateRotate` 硬编码
  `sRotatable = isInFoldDeviceLargeScreen(ctx) && !Build.DEVICE.equals("cetus")`
- **页内边距**：`CellLayout` 仅有 `mCellPaddingLeft`（无右内边距、无居中），
  网格自 `paddingLeft` 起笔、按 `mCellWidth + mWidthGap` 铺设
- **页间缝的几何来源**：`跨页列距 − 页内列距 ≡ 2 × workspaceCellPaddingSide`
  （展开态 stock 83px → 页间缝多出 166px）

## 3. 钩子清单

挂在 `com.miui.home` 进程内（经典 Xposed API）：

| # | 目标 | 方式 | 效果 |
|---|---|---|---|
| 1 | `DeviceConfig.updateRotate` | after | `sRotatable = isInFoldDeviceLargeScreen(ctx)`，去除 cetus 排除；上下文优先取**实时桌面 Activity**（见 1b） |
| 1b | `DeviceConfig.isRotatable` | before | 消费点实时重判折叠态：按桌面当前所在屏的 `smallestScreenWidthDp`（内屏 ≈654dp、外屏 ≈393dp，阈值 600），MIUI 自家 `isInFoldDeviceLargeScreen(实时上下文)` 作后备 |
| 2 | `LauncherCellCountCompatDevice.shouldUseDeviceValue` | replace→true | 绕过密度/主题门槛，保证设备值生效 |
| 3 | 基类 `getCellCountXDef/Max/Min` + Fold/Cetus 子类 `…FromDevice` | replace→统一列数 | 桌面列数（配置键 `cetus_home_columns`，私有 prefs，见第 15 节） |
| 4 | `DeviceConfig.setWorkspaceCellPadding` | after | 展开态 `sWorkspaceCellPaddingSide = B/2`（B 为外侧边距，竖/横独立键） |
| 5 | `CellLayout.onScreenOrientationChanged/onScreenSizeChanged` | after | 偶数页 `paddingLeft = B`、奇数页 `= 0`（反向对齐，模数随横屏页数）；仅展开态生效 |
| 6/7 | `CellScreen.createCellScreen/onScreenSizeChanged/onScreenOrientationChanged` | after | 页宽刷新：竖持 `屏宽/2`、横持三页模式 `屏宽/3`（原生仅在创建时赋值一次） |
| 8 | `DeviceConfig.calcGridSize` | after | 三页模式下工作宽跟随 `屏宽/3`，并触发 `calculateCellSize` 重算 |
| 9 | `DeviceConfig.getCellCountX` | before→实时列数 | 原生列数进程启动后缓存且旋转不重读；配置值进程内缓存一次，热路径零额外查询 |
| 10 | `Application.onCreate` | after | 注册进程内重启广播接收器 |
| 11/12 | `Launcher.onResume` / `Launcher.onConfigurationChanged`（13b 复用路径）/ `Workspace.reorderScreens`（后两者 post 延迟执行） | after | 偶数页策略：页数为奇且末页**有内容**时补 1 页空白；末尾空白页**一律不动**（可能是原厂拖拽预备页或用户刚建的页，见第 12 节）；编辑模式跳过；重入锁防双补；onResume 顺带触发 13b 的方向重发（去重，无开销）。**策略门**（`PageParity.policyActive`）：「外侧边距优化」开启，或用户显式开启「边距优化关闭时也补足双数页」（配置键 `cetushome_always_pad`，默认关）；两者皆关即原厂分页、不补页。横屏三页模式在任何组合下都豁免 |
| 11c | `Launcher.finishLoading` | after | 桌面装载完成后 post 一次偶数页检查：其余触发点都发生在装载期间（`CellLayout` 还是空的），重启桌面后奇数页会被误判为"末尾空白页"而漏补、要等下次 resume；原厂自己的末页清理也在这里，页数此刻才是最终值 |
| 13 | `Launcher.checkDualScreen` | after | 三页模式下把每页页宽重新设为 `屏宽/3`：原生在每次配置变化后重断言页宽 `屏宽/2`，会覆盖钩子 6/7 的结果 |
| 13b | `Launcher.onConfigurationChanged` | after | 折叠/展开切换后重跑方向请求决策（复刻 `RotationHelper.notifyChange` 并按 `mLastActivityFlags` 去重）；顺带 post 偶数页检查——Launcher 自消化 configChanges（旋转不重建、不触发 onResume），不挂这里的话旋转后奇偶约束的切换要等下次 resume 才生效 |
| 14 | `FoldScreenIndexCalculator.obtainValidCurrentScreenIndex` | before | 三页模式下吸附目标改为 3 页组边界（原生硬编码 `% 2` 成对校准并强制末页回退一位）；非三页模式不动 |
| 15/16 | `Workspace.deleteScreen(long)` / `removeScreen(int)` | before | 偶数页保护：移除末页会破坏翻页单位奇偶、该页为空白页且前一页有内容（即补页会补出的形状）时否决移除（非空页始终放行，两页连续空白照旧由原厂清理）。`deleteScreen` 是原厂**唯一**删页入口、此刻尚未改动任何状态：**原厂未在拖拽中即否决**，外加编辑模式中的原否决（拖拽中亦然）；`removeScreen` 发生在数据库行已删之后（否决会留下孤儿页视图），**仅保留**编辑模式否决。与补页共用同一策略门 `PageParity.policyActive`（边距优化 或 补页选项；横屏三页模式豁免），开关全关时不拦截。判定纯逻辑见 `PageParity`，根因见第 12 节 |
| 17 | `ItemInfo.load(Context, Cursor)` | after | 运行时小部件收缩：桌面容器（`container==-100`）条目解析后 `spanX→min(spanX,列数)`、`cellX→min(cellX,列数−spanX)`（仅 X 侧——模块从不改行数，Y 不可能越界）。**不写回数据库**，列数调回原值重启桌面即恢复原始尺寸。根因与数学见第 14 节 |
| 18 | `MIUIWidgetCompat.createItemInfo(Launcher, Bundle)` | after | MIUI 小部件添加路径 span 归一：选择器 bundle 的 span 按**原厂网格**标注，原生仅在 `getCellCountX()==getCellCountXMin()` 时（"最窄网格，选择器尺寸可信"）用 bundle 原值覆盖——模块把 Min 钉到设置列数使该门恒真，4 列标注的 spanX=4 进入 3 列网格被 `Workspace.acceptDrop`（:1320）直接拒绝（"添加不了"）。钳制返回对象的 `spanX`，覆盖选择器拖出 / 预备 / 替换全部三个调用方（§14 根因三） |
| 19 | `MIUIWidgetReplaceHandler.canReplace(Bundle, MIUIWidgetBasicInfo)` | before | 更换小部件路径的同一标注错配、且早一重门：`canReplace`（:15-20）要求**旧部件运行时 spanX ≥ 新部件 bundle 标注 spanX**——收窄网格下旧部件显示宽为钳制后的 3、bundle 仍标 4，`3>=4` 恒假 → `replaceWidget abort`（:72-74，在移除旧部件之前返回）→ 更换无声无息不生效（4 列 4≥4 恒过；列数 <4 均触发）。仅当标注 spanX 超出当前列数时按 `WidgetSpan.fitSpanX` 折算后重判，Y 比较与不超界情形完全走原厂语义（§14 根因四） |
| 20 | `CellLayout.setCellPaddingTop(int)` | before | 上下留白均衡（开关 `cetus_home_vpad_opt`，默认关）：在唯一写入口改参数，实时解 `T_bal = (T0 + 格高 + 手势条上边距 − 图标内容高 − 图标上内边距)/2 + 视觉偏置`，使「状态栏→首行图标」距离 =「末行文字→页面指示器」距离后按屏再加视觉偏置（内屏 8dp / 外屏 14dp，图标块视觉重心偏上，光学居中低于几何居中，机主真机 A/B 观感选定）；横屏竖屏各自求解（原厂各态都偏上，竖屏明显、横屏轻微），分屏与快捷呼叫网格回厂，`mCellHeight<=0`（构造器早期路径）回厂，任何读取失败回厂。根因与推导见 §18 |

下表为历史钩子全景：列数（3/9）、偶数页补页与保护（11c/15/16）、小部件收缩（17/18/19）均已移除；当前仅保留 11/13b 的旋转请求重发。表中钩子 4/5/6/7/8/11/12/14 的方向/模式判定统一经 `modeCtx()`
取**实时桌面 Activity** 的 configuration（Activity 尚未创建的进程启动早期
回退 app 上下文）。根因见第 12 节：app 上下文的方向在折叠切换后同样残留
旧值，曾致横屏三页模式偶发误补空白页。

配置来源自 1.9.0 起为模块私有 `SharedPreferences`（写路径、迁移与
跨进程读取见第 15 节）；钩子目标、方式、数学与编号均未变化。

另有 `Application.onCreate` after 中注册的进程内广播接收器
（`cetushome.rotationunlock.RESTART`），保留作手动/调试重启入口；控制
面板的「重启系统桌面」走固定命令的 su 路径（见第 15 节），不发送该广播。

第三目标进程 `system_server`：**引擎模式（E0+E1+E2/E3+E4，见第 11 节）**
——点亮休眠的 MIUI 折叠横屏引擎并桥接排除清单（E0）与平行窗口旋转
（E1），读点竖屏钉掩码（E2/E3），以及状态栏外观取样备忘（E4，旋转卡顿
根因见第 11 节末）；第 10 节的 W1–W5 为引擎不可用时的回退实现（当前 ROM
已验证引擎可用，未注册）。

另一目标进程 `com.android.systemui`（锁屏旋转解锁，根因与风险见第 9 节）：

| # | 目标 | 方式 | 效果 |
|---|---|---|---|
| S1 | `NotificationShadeWindowControllerImpl.adjustScreenOrientation`（`hookAllMethods`，避开 State 参数类型耦合） | after | 仅当结果为 PORTRAIT 且 `State.inLargeScreen`（内屏展开）时改写 `mLpChanged.screenOrientation` 为 USER；折叠态外屏锁屏与解锁路径（UNSPECIFIED）一律不改写。总开关 `cetus_home_lockscreen_rot`（默认开），同一轮 `apply()` 内 `applyWindowLayoutParams()` 会把改写后的参数推送上窗 |

第四目标进程 `com.xiaomi.mirror`（小米妙享 mirror 客户端，1.9.6，根因见
第 17 节）：逻辑整体自包含在 `MilinkFix`，由 `MainHook.handleLoadPackage`
分发（Xposed 入口类仍是 `cetushome.hook.MainHook`）：

| # | 目标 | 方式 | 效果 |
|---|---|---|---|
| M1 | `n5.b#b(m5.e, m5.f)`（`ResourceLockServiceImpl.requireResource` 唯一入口） | before + 回调动态代理 | 把 `args[1]`（`m5.f` 回调）替换为代理：仅当 `a(l5.a)`（onFailed）的 resultCode ∈ {100, 1}（provider 传输层故障）且请求类型 ∈ {`res:channel_wlan_only`, `res:channel_p2p_only`} 时，构造 `l5.a(bizId, Resource(grantedType))` 改调**原回调**的 `b()`（onGranted），mirror 自己的成功逻辑原样执行；其余失败码（含 203 真实拒绝）原样透传。grantedType 映射与 `r2.n#S()` 一致：wlan_only→`res:channel_wlan`（128）、p2p_only→`res:channel_p2p`（32），其他类型完全不干预 |
| M2 | `p2.M$b#a(l5.a)`（`ResourceLockRequestController` onFailed） | before | **兜底**，仅当 M1 目标类缺失时启用：同样过滤后置 `p2.M.e = grantedType`、调 `r2.d#f(true, 0)`（notifyResult 成功）、`setResult(null)` 跳过原失败逻辑 |

总开关 `cetus_home_milink_fix`（**默认关，opt-in**——并非所有用户环境都
装有新互联组件 mirror，不开启绝不干预）在每次 hook 命中判断前经
HookPrefs 实时读取，关闭时所有分支直接放行——面板改动即时生效、无需
重启 mirror 进程。混淆名仅对 mirror **18.02.01-26.09.10** 验证过；升级后漂移即静默
降级（只打 `primary target classes not found`，logcat 过滤 `MilinkFix`
排障）。所有 hook/转换 try/catch 包裹，异常时保持原流程。作用域仅新增
`com.xiaomi.mirror`，**严禁 hook `com.xiaomi.mi_connect_service`**（见
第 17 节）。

## 4. 反向对齐的几何推导

设页宽 `W`（= 屏宽/2）、列宽 `c`、外侧边距 `B`、列数 `n`：

- 钩子 4 使 `工作宽 = W − B`，故 `c = (W − B) / n`
- 偶数页（paddingLeft = B）：列中心位于 `B + c/2 + k·c`，最右列贴到页缝
- 奇数页（paddingLeft = 0）：列中心位于 `W/2 + c/2 + k·c`，最右列留 `B` 到屏幕边
- 跨页列距 = `(W/2 + c/2) − (B + (n−1)c + c/2) = W/2 − B − (n−1)c = c`

即**跨页列距 ≡ 页内列距**，与列数、屏幕方向无关；边距 `B` 因此可以
任意加大而不会在页缝处产生豁口。对称边距方案则恒有
`跨页 − 页内 = 2 × padding`，这是两种方案的本质差异。

前提：翻页吸附按 `mVisibleRange` 倍数成对校准（见第 2 节），
否则会出现奇偶错位的页面组合。

## 5. 替换路线的失败证据

`/data` 更新路线崩溃栈（节选）：

```
FATAL EXCEPTION: FsGestureSecondaryThread
Process: com.miui.home
android.view.WindowManager$BadTokenException: Unable to add window
  -- permission denied for window type 2027
  at com.miui.home.recents.GestureStubView.<init>(GestureStubView.java:356)
```

`/product` 挂载路线的权限状态（`dumpsys package com.miui.home`）：

```
android.permission.INTERNAL_SYSTEM_WINDOW: granted=false
android.permission.START_ANY_ACTIVITY:     granted=false
```

两台状态下桌面均在全屏手势初始化时崩溃，与补丁内容无关。

## 6. LSPosed 注入注意事项

通过 adb 更新模块 APK 后，LSPosed 偶发不向随后启动的作用域应用重新
注入（无任何模块日志，功能整体回到原版行为）。整机重启可恢复。
判别方法：

```bash
adb logcat -d | grep CetusHomeHook   # 出现 "init complete" 即注入成功
```

因此发布/测试流程中，安装后建议整机重启一次再验证功能。

## 7. 原生的"销毁即自杀"机制（与本模块无关的后台重载）

`Launcher.onDestroy`（原版逻辑，非本模块代码）：

```java
if (Application.getLauncher() != this) {
    Process.killProcess(Process.myPid());   // Launcher.java，原生
    return;
}
```

系统在内存压力下销毁后台已久的桌面 Activity 时，若销毁实例与应用内
注册的当前实例不一致，MIUI 会故意杀掉整个进程并让系统经 FallbackHome
重新拉起——用户侧表现为"桌面崩溃重载"。触发条件是系统级内存压力，
与本模块无关（崩溃缓冲区无记录、模块接收器未触发、调用栈纯原生）。
伴随特征：整机 swap 高占用、load 飙升、某前台应用失控占用 CPU。

## 8. 外屏误旋转的根因与修正（v1.6.4）

预期是"外屏正常（锁定竖屏）、展开内屏跟随系统旋转"，实测展开后再折叠，
外屏桌面也能转到横屏。逆向结论（4.39.12）：

1. **方向请求的唯一出口**：`RotationHelper.notifyChange()`——
   `isRotatable()==true` 时 `setRequestedOrientation(UNSPECIFIED)`
   （跟随传感器/系统自动旋转），false 时按状态机请求锁定（空闲 →
   `PORTRAIT`）。请求**只在 notifyChange 里发出**，且其公开的重入点
   （`setCurrentStateRequest/setCurrentTransitionRequest`）都对"状态
   未变"去重。
2. **折叠切换不触发重判**：`Launcher` 声明了全部 `configChanges`
   （旋转/折叠均不重建 Activity），而 `RotationHelper.onConfigurationChanged`
   是一个**空方法**——折叠后没有任何路径重新调用 notifyChange，
   展开态发出的 `UNSPECIFIED` 请求原样残留在外屏上。
3. **静态值本身也过期**：`updateRotate` 只在
   `Application.onConfigurationChanged/onDisplayFoldChanged` 等少数时点
   调用，且实参是**应用上下文**；`isInFoldDeviceLargeScreen` 走
   `Configuration.getScreenType()` 反射路径，应用上下文的配置不随折叠
   可靠更新，折叠后仍判"大屏"→ `sRotatable=true`。

修正（钩子 1b + 13b）：

- **消费点实时重判**（1b）：`isRotatable()` before 钩子按桌面 Activity
  实时所在的屏重新推导（`smallestScreenWidthDp ≥ 600`，MIUI 自家
  判定作后备），所有消费方读到的都是当前真实状态，不再依赖任何缓存。
- **折叠后重发请求**（13b）：`Launcher.onConfigurationChanged` after
  钩子复刻 notifyChange 的决策并按 `mLastActivityFlags` 去重重发——
  展开态不变（`UNSPECIFIED`，去重为零开销），折叠后立即回落到
  `PORTRAIT` 锁定，与原版外屏行为一致。`Launcher.onResume` 顺带走
  同一去重路径作保险。

## 9. 锁屏旋转的根因与 SystemUI 钩子（S1）

适配 HyperOS V816.0.8.0.TJTCNXM（Android 13）的 MiuiSystemUI。实测
cetus 的锁屏（内屏展开/外屏折叠/下拉通知中心/bouncer/AOD）全部被锁死
竖屏，而解锁后旋转链路完全正常；WMS 的方向决策来源正是锁屏窗口
`NotificationShade`（`deepestLastOrientationSource=Window{NotificationShade}`）。

**根因**（反编译确认）：`NotificationShadeWindowControllerImpl.adjustScreenOrientation`
在 keyguard 相关分支里：

```java
if ((MiuiKeyguardUtils.IS_FOLD && !state.inLargeScreen)
        || Build.DEVICE.equalsIgnoreCase(DeviceConfig.DEVICE_CETUS)) {
    mLpChanged.screenOrientation = 1;   // PORTRAIT：cetus 无条件命中
} else if (isKeyguardScreenRotationAllowed()) { … }
```

`|| DEVICE == "cetus"` 恒真，折叠判定与旋转设置（AOSP `lockscreen.rot_override`
路径）全部短路失效——只有改写本方法的结果才行。方法在 `apply(State)`
中部被调用，其后 `applyWindowLayoutParams()` 会 `mLp.copyFrom(mLpChanged)`
并 `updateViewLayout` 上窗，故 after 钩子里只改 `mLpChanged` 即可，无需
自行 `setAttributes`。

**门控顺序**（折叠态外屏无条件不动）：

1. 总开关 `cetus_home_lockscreen_rot`（默认开，故障快速关闭）；
2. `lp.screenOrientation == 1`（PORTRAIT）才处理——解锁路径写
   `-1`（UNSPECIFIED），天然穿透，保证解锁后行为与原厂一致；
3. `State.inLargeScreen`（内屏展开）才改写为 `2`（USER，跟随系统自动
   旋转开关与用户旋转设定）；折叠态外屏的 PORTRAIT 原样保留。

**已知风险与回退**：MIUI 特判 cetus 疑因一代内屏横屏锁屏 UI 未适配。
横屏锁屏可能布局异常（时钟/壁纸/手势区/相机入口/通知中心）；横屏熄屏
AOD（`mDozing` 路径）若异常，在 after 内加
`if (XposedHelpers.getBooleanField(param.args[0], "mDozing")) return;`
即可回退 AOD 而保留亮屏锁屏旋转；整体不可接受则开关默认关。设置值
SystemUI 进程内读取一次，关闭开关后重启 SystemUI
（`pkill -f com.android.systemui`）恢复原厂行为。

**验收**：内屏展开+锁屏+横放
`dumpsys window windows | grep -A3 'u0 NotificationShade}' | grep or=`
应为 USER、`dumpsys window | grep mRotation=` 可到 1；折叠态外屏锁屏
必须仍为 PORTRAIT（无条件回归项）；解锁后旋转与改造前一致。

## 10. 内屏全局旋转的根因与 system_server 钩子（W1/W2/W3）

适配 HyperOS V816.0.8.0.TJTCNXM（Android 13）。cetus 上 MIUI 折叠屏横屏
适配引擎整体未启用：`ro.config.miui_orientation_enable` 未设置，引擎所有
调用链被 `MiuiOrientationStub.isEnabled()` 门控（`ActivityRecord.setOrientation`
的 MIUI 补丁 services.jar ~7094-7126 三重 guard 提前 return），实测为死代码。
应用各按 manifest 方向声明运行。因此不 hook 引擎写点，而在活跃写点
（W1 登记+中和）与两个**活跃读取点**施加等效改写（效果等同引擎
FULL_LANDSCAPE 分支：显示跟随自动旋转与控制中心旋转锁）：

| # | 目标 | 方式 | 效果 |
|---|---|---|---|
| W1 | `ActivityRecord.setOrientation(int, WindowContainer)` | before | 登记 + 请求中和：requested ∉ {-1,-2,3}、非相机包、且 `firstWindowDrawn==false`（构造期请求，此时 `mActivityComponent` 已赋值，取包名安全）→ 记入弱表（value = 登记时原请求，供恢复）；随后 d–g 门控全部满足时把请求参数与 `info.screenOrientation` 同时改写为 -1（等同引擎 FULL_LANDSCAPE case-1 的双写：启动预览窗按 `info` 渲染，漏写 `info` 会先闪一帧竖屏预览）；门控不满足则保留原请求、仅登记（由 W2/W3 在读点继续守护）。2 参覆写是 ActivityRecord 上唯一声明的 setOrientation（ctor 单参调用 ~1844 行经 `WindowContainer.setOrientation(int)` 虚派发必经此处） |
| W2 | `ActivityRecord.getOrientation(int)` | after | 命中成员改写为 `SCREEN_ORIENTATION_UNSPECIFIED(-1)`。**必须 hook 覆写本身**：本 ROM 的 ActivityRecord 覆写该方法且不调 super（~7206 行，内含投屏/嵌入干预分支），hook WindowContainer 基类版本实测零触发 |
| W3 | `WindowContainer.getRequestedConfigurationOrientation(boolean)` | after | `args[0]==true` 为 display 级变体，直接 return（永不涉及 activity）；`ActivityRecord.isInstance` 限定（ActivityRecord 未覆写该方法，已核实）；命中成员改写为 `Configuration.ORIENTATION_UNDEFINED(0)`。漏掉此点会出现"显示已横、窗口仍竖"的错位渲染 |
| W4 | `DisplayRotation.rotationForOrientation(int, int)` | before | 合盖强制竖屏：折叠时把默认显示的旋转决策钉死为 `ROTATION_0`（仅 `isDefaultDisplay` + `mPolicy.isDisplayFolded()`，总开关管辖）；**显式横屏请求（LANDSCAPE/SENSOR_LANDSCAPE/REVERSE_LANDSCAPE，即视频全屏类）放行**，外屏全屏视频保留原厂横屏能力。ROM 自身"外屏锁竖屏"配置对（`mUserRotationModeOuter`）从不被应用（全部更新路径被 `isEnabled()` 门控，实机 `mUserRotationMode=USER_ROTATION_FREE`），全局自动旋转常开时自由旋转类应用在原厂也会把外屏转横——W4 兑现"内屏自由、外屏锁定"（机主要求，超出原厂的显式模块行为） |
| W5 | `ActivityRecord.isSnapshotCompatible(TaskSnapshot)` | after | 功能开启时（d/c/e/f/g 门控通过）对快照启动窗一律返回 false：任务快照窗渲染磁盘缓存的截图位图，与 `info`/`mOrientation` 无关、也不要求应用已登记（原生 UNSPECIFIED 的拨号/时钟/日历从不进弱表）——竖屏持久化快照会在旋转跟随窗口前闪一帧竖屏；快照窗被跳过后回落 splash（已随 W1 的 info 中和跟随）。曾尝试"快照 rotation 与显示 rotation 不一致才跳过"的精细化判定，实机失效（启动窗决策时记录尚无可靠显示挂载），已回退为无条件跳过。TaskSnapshot 参数类在本 ROM 类加载器不可解析（ClassNotFoundError 实测），故按方法名 `hookAllMethods` 挂钩 |

**W2/W3 改写前提**（全部满足才改写；W2 实际顺序 b→d→e→a→c→f→g，与
原始 a→b→c→d→e→f→g 的偏差是**恢复可达性**要求所致：d/e 兼作恢复门，
而被中和记录的当前值恰为 -1，谓词 a 会先行 bail——d/e 若在 a 之后，
总开关关闭与排除清单的即时还原永远不可达，实机表现为"清理后台才生效"。
改写路径内 c 之后保持原顺序）：

b) 成员在弱表（弱表为空整链快速 bail——W2 是递归热路径）；
d) 总开关开启（否则还原已中和记录并返回）；
e) 包名不在用户排除清单（否则还原并返回）；
a) requested/当前值通过目标谓词 ∉ {-1,-2,3}。W3 里映射为配置空间等价形式：
   结果 ∈ {ORIENTATION_PORTRAIT(1), ORIENTATION_LANDSCAPE(2)}（UNDEFINED 即穿透）；
c) 不在内置相机名单 `HashSet.contains`；
f) **折叠门（硬保障）**：先查 ROM 自身全局折叠态
   `mPolicy.isDisplayFolded()`（与 MIUI 补丁同源的
   `mAtmService.mWindowManager.mPolicy.isDisplayFolded()` 反射调用，关闭
   折叠切换期 reparent 记录合并配置滞后的竞态窗口），再按 ActivityRecord
   实时合并配置的 `smallestScreenWidthDp` 判定（实机：内屏 676dp、外屏
   320dp，阈值 600——与桌面侧钩子同一判别式；低于任务书参考值 654/393，
   对阈值更宽容）。每次求值实时反射判定，任何异常或无法求值一律闭合为
   "折叠"→ 不改写，保证折叠态外屏永不触碰；
g) 非多窗口、非 MIUI 尺寸兼容——**例外：MIUI 平行窗口（嵌入）记录跟随
   旋转**（`inMultiWindowMode()` 为真时放行 `mMiuiEmbeddingEnabled`==true
   的记录，构造期 final 字段 ~340/~1826 按包启用；分屏/小窗/PIP 等其余
   多窗口保持原厂）。本 ROM 实际 API（均已反编译核实）：
   `ConfigurationContainer.inMultiWindowMode()`（继承，~253）、
   `ActivityRecord.inMiuiSizeCompatMode()`（~7178，MIUI 专有）。任一调用
   失败或 API 缺失一律闭合为"不允许改写"。原 `isEmbedded()` 检查已撤销：
   早前记录的"嵌入包解锁导致 MIUI 嵌入扩展崩溃（微博 → MiuiSplitController
   Invalid Task id）"经机主更正，实为第三方旋转模块（完美横屏应用计划，
   Magisk 模块）配置冲突所致，非嵌入解锁本身；如复现异常可重新收紧。

**弱表 key 选择**：ActivityRecord 实例本身（`WeakHashMap` +
`Collections.synchronizedMap`，求值在 WMS 锁下多线程进行）。W1 登记与
W2/W3 查询取的是同一引用（各自的 `param.thisObject`），零反射；IBinder
token 方案需在两侧各加一次反射取 token，无收益。

**配置**（两项，模块私有 prefs；存储、迁移与跨进程读取见第 15 节。
system_server 在 `freeRotOn()` 内做 500ms 去抖重读，切换 ≤0.5s 生效，
无需重启）：

- 总开关 `cetus_free_rot`：1=开（默认）。关闭后即使成员在弱表中也全部
  不改写（全机恢复原厂）。
- 排除清单 `cetus_free_rot_exclude`：分号分隔包名。语义只有一种：清单内
  的应用不旋转（维持原厂方向行为），其余全部跟随旋转。段按
  `^[A-Za-z0-9_.]+$` 白名单过滤（公共 `ExcludeCodec` 统一解析/重组，
  非法段丢弃并记 logcat）：该值可能来自 1.8.x `Settings.System` 的
  迁移，仍按不可信输入处理，非法段不进入匹配逻辑。

懒加载红线：`handleLoadPackage("android")` 时 SettingsProvider 未就绪；
私有 prefs 无 provider 依赖。仅当本次是覆盖升级且 prefs 仍缺 key 时，
才只读回落旧 `Settings.System`——provider 未就绪则保持未加载态、下次
调用重试（期间取默认值：功能开、无排除）。迁移完成后 8 个键齐全，不再
读旧命名空间。

**内置相机名单**（代码常量，不可配置，任何状态排除；成像方向依赖传感器，
永远不动）：`com.android.camera`、`com.android.cameraextensions`、
`com.xiaomi.cameratools`（2026-10-31 实机 `pm list packages | grep -iE
'camera'` 核实）。

**已知偏差（设计代价，非 bug）**：弱表内成员运行期的
`setRequestedOrientation`（播放器点全屏、游戏切横屏）会被吸收为"跟随
旋转"，用户转回手持方向即可——"所有应用自由旋转"的固有代价；**未登记**
活动（构造后 `firstWindowDrawn==true` 才首次发出锁定请求的极少数路径）
的运行期请求保持原样。两条表述的区别：已登记 = 构造期请求进入过弱表，
此后其运行期方向请求全部被吸收；未登记 = 构造期从未发出过锁定请求，
其后续行为完全原厂。**外屏合盖强制竖屏（W4）**为模块行为而非原厂行为：
原厂在全局自动旋转开启时自由旋转类应用合盖后仍会转横（外屏锁定机制在
cetus 上是死代码，实机确认）；本模块按机主要求合盖钉死竖屏，关闭总开关
即回到原厂行为。

**LSPosed 注入注意（system_server 特有）**：lspd 对 system_server 的注入
发生在 PackageManager 就绪之前，模块 APK 路径取自其 `modules_config.db`。
覆盖安装若换了 `/data/app` 路径而 LSPosedService 未及刷新（其刷新例程
恰是开机扫描，路径失效即死循环），system_server 将静默不注入（app 进程
不受影响，lspd 会经 PM 重新解析）。现象：`logcat` 出现
`LSPosedService: Failure to parse package archive ... No such file or
directory`。处置：趁系统运行重新 `pm install -r` 一次（触发
PACKAGE_REPLACED 刷新路径）后重启；"系统框架"作用域在 LSPosed 中存储为
`system` 包名行，重装模块后需机主在管理器中重新确认。

**验收**：内屏展开后锁竖屏（设置/浏览器）与锁横屏（游戏/播放器）应用都
跟随物理旋转，`dumpsys window | grep 'mRotation='` 跟随变化；排除/开关
变更 `logcat` 中 `free-rot config reloaded` 逐一命中、无需重启；合盖后
所有应用竖屏 `mRotation=0`（无条件回归项）。

## 11. 引擎模式（E0）：点亮原生折叠横屏引擎

机主提出"移除全部 cetus 限制、与后面几代一视同仁"后，逆向确认该路线
成立并已实施，W1–W5（第 10 节）整体退役为回退实现：

- **引擎本体**：`com.android.server.wm.MiuiOrientationImpl`
  （miui-services.jar，`MiuiStubUtil` 单例，反编译确认实例即该类）。
  `isEnabled() = ENABLED(prop ro.config.miui_orientation_enable，cetus
  未设) && MIUI 优化 && 智能旋转设置` → cetus 上恒 false；但
  `IS_FOLD = persist.sys.muiltdisplay_type==2` 实机为 **true**，引擎完整
  可用。E0 = hook `isEnabled()` 前置返回总开关状态（`cetus_free_rot`，
  懒加载 + 500ms 去抖重读，配置存储见第 15 节）。
- **点亮后的原生能力**（全部是手搓 W1–W5 试图复刻的）：写点中和
  （`info.screenOrientation=-1` + `super(-1)`，启动窗构造性一致，闪帧/
  颓顿问题簇不存在）；内外屏旋转设置原生分离
  （`accelerometer_rotation_outer/inner`、`user_rotation_outer/inner`，
  折叠切换时经 `setUserRotation` 应用，外屏默认 LOCKED 竖屏、显式横屏
  （视频全屏）放行——第 10 节 W4 的语义原生成立）；嵌入记录引擎原生
  豁免（`isNeedUpdateConfig` 对嵌入记录返回 false → 引擎不干预；平行窗口
  的方向入口是嵌入控制器，由 E1 接管，见下）；相机有专属策略
  （`FullScreen3AppCameraStrategy`）。
- **允许表桥接**：引擎内屏解锁是**按包允许表**（system/user 两级 map，
  cetus 系统表为空 → 不桥接则全 stock）。模块在首次 isEnabled 调用与
  排除清单变更时重建用户表：**全部已装应用 − 用户排除 − 相机 −
  桌面（com.miui.home，保留桌面侧自有钩子）**，值 `nr`（FULL_LANDSCAPE
  使能位），经 `clearUserSettings + setUserSettings` 全量重建，引擎持久
  化到自身设置文件。同步在配置线程执行（避免 WMS 锁内做 PM 查询）。
- **平行窗口旋转桥接（E1a + E1b）**：引擎对平行窗口是双重豁免——求值豁免
  （`isNeedUpdateConfig` 对嵌入记录返回 false）且**写点豁免**（services.jar
  MIUI 补丁：`inMultiWindowMode()` → `super.setOrientation(请求值)` 直通，
  运行期方向请求从未被任何机制中和）。实机（微信公众号文章页复现）定位出
  两条独立链路，分别桥接：

  - **E1a（读点门，惠及规则内嵌入应用）**：嵌入控制器
    （`com.android.server.wm.MiuiActivityEmbeddingController`，
    miui-embedding-window.jar 随包反编译复核）的旋转支持在 cetus 编译关闭：
    构造期 `mSupportGlobalRotation = MiuiEmbeddingWindowStub.IS_TABLET ? true
    : resources.getBoolean(0x11050022)`（即
    `android.miui:bool/config_embedded_activity_rotate`，cetus false），字段
    全 jar 仅 `shouldOverrideOrientation` 一处读，且为 false 时
    `overrideOrientation` 恒返回 -3（UNSET）。调用链：`ActivityRecord.
    getOrientation(int)`（MIUI 覆写，第 10 节 W2 所指 ~7206 处）每次求值、于
    `mOrientation` 之前调用
    `MiuiEmbeddingWindowServiceStub.get().overrideOrientation(this)`。
    E1a = 按方法名 hook `shouldOverrideOrientation`（同 S1/W5 避开参数类型
    耦合）：总开关关 / 相机 / 排除清单命中 → 强制 false（与 stock 字段 false
    逐位一致）；否则逐次置 true 放行——嵌入规则、可见性、`!isDisplayFolded()`
    （合盖外屏永不通过）等 stock 门控保持原语义。
    **实测边界（重要）**：动态嵌入规则 `isEmbeddingEnabledForPackage` 对
    **自适配平行窗口应用恒为 false**（微信实测：静态配置表
    `cmd miui_embedding_window dump-rule` 显示 `EmbeddedEnable->true`，
    但动态判定叠加 `isAppSelfAdaptEmbed` / `isAppNeedSystemAdaptation` /
    `mFullRules` / `mSizeCompatRules` 检查后恒 false——微信走自家 magic-window
    适配 + freeform 管理，不受系统嵌入规则管辖；开机即 false 且整个会话无
    翻转）。E1a 对这类应用从未生效；
  - **E1b（写点中和，覆盖自适配平行窗口）**：平行窗口此前"能横屏"的真相是
    **未指定方向的记录（manifest UNSPECIFIED）跟随自由的显示旋转**，与嵌入
    路径无关；而应用在平行窗口内运行期调 `setRequestedOrientation(PORTRAIT)`
    （微信文章页实锤：`mOriginScreenOrientation=UNSPECIFIED` 但
    `mOriginRequestOrientation=PORTRAIT`，经 `ActivityRecord.setOrientation`
    落盘 `mOrientation=1`）会把整个任务与显示钉死竖屏，物理重转才偶发恢复、
    锁定方向时粘死。E1b = hook `ActivityRecord.setOrientation(int,
    WindowContainer)`（legacy W1 的引擎模式孪生）：请求 ∉ {-1,-2,3}、总开关
    开、非相机、非排除、**平行窗口记录**（live `isEmbedded()` 或 magic-window
    窗口模式 101 "miui-magic-windows"；分屏/小窗/PIP 与全屏记录不命中——
    全屏记录的运行期请求由 E2/E3 读点掩码兜底，见下）且非折叠、非
    size-compat 时双写中和（`args[0]=-1` + `info.screenOrientation=-1`，
    引擎 case-1 等效），计入 `ROT_REG`。**2026-11-22 真机修正**（两处，
    原表述系反编译推断、未经运行期验证）：
    ① 命中谓词实际只有 `isEmbedded()`——微信 magic-window 任务是
    **fullscreen 任务 + 嵌入 organizer 接管的 TaskFragment 窗格**（窗格
    mode=multi-window(6)，文章页碎片甚至带全屏边界），窗格自身
    windowingMode 从不等于 101，`==101` 分支从未命中；
    ② 引擎模式没有注册任何还原路径（`restoreStockOrientation` 的调用点
    全在未注册的 legacy W2/W3 里，E1b 原注释"排除变更时重发原请求即时
    还原"不成立），存量已中和记录保持 -1 直到应用重发或 activity 重建；
    站立钉的排除语义由 E2/E3 读点门控即时提供（见下），已吸收记录的
    残留与本节末"已知限制"同族。**折叠门教训**：平行窗口窗格的合并
    配置 `smallestScreenWidthDp≈338dp`（窄竖栏），第 10 节 f 门的"per-record
    sw<600 视为折叠外屏"判定会把展开内屏上的窗格记录**误判为折叠**导致改写
    永不命中——E1b 的折叠门只查 ROM 全局折叠态
    （`mPolicy.isDisplayFolded()`，与第 10 节 f 门第一段同源），查询失败保守
    跳过，外屏保障不变。即时性与允许表不同：写点/读点逐次求值、无持久状态，
    总开关与排除清单变更即时生效。
  - 仅引擎模式注册（legacy W1–W5 的 g 门本就放行嵌入记录，再挂会双重接管）。
  - **E2/E3（读点竖屏钉普适掩码，1.9.2）**：2026-11-22 真机证据链——引擎的
    写点中和**只覆盖构造期（manifest 声明）方向**：对照组设置应用（manifest
    PORTRAIT）构造期即被引擎拆写 `mScreenOrientationInner=UNSPECIFIED /
    Outer=PORTRAIT`（内外屏分离签名字段，引擎实锤在工作）；而微信文章页
    （manifest UNSPECIFIED，构造期无事可做）在平行视窗关闭、记录退为纯全屏后，
    运行期 `setRequestedOrientation(PORTRAIT)` **原样站立**（`mOrientation=1`、
    无 Inner/Outer 签名、无 TaskFragment → `isEmbedded()` 亦 false，E1b 双双
    失守），把整个显示拖回竖屏——即"关掉平行视窗后文章页钉竖屏"病灶。
    据此放弃继续在写点按窗口形态分支补丁，改为在**读点**（形态无关的唯一
    咽喉）挂普适规则：E2 hook `ActivityRecord.getOrientation(int)`（喂显示
    旋转决策，同 legacy W2 目标点）、E3 hook
    `WindowContainer.getRequestedConfigurationOrientation(boolean)`（喂应用
    收到的配置，防"显示已转、窗口仍竖"错位，同 legacy W3 教训；仅记录
    变体）。命中谓词与形态范围抽入 `OrientationPolicy`（纯逻辑，JVM 回归）：
    - **只拦应用强制的竖屏钉**（PORTRAIT(1)/NOSENSOR(5)/SENSOR_PORTRAIT(7)/
      REVERSE_PORTRAIT(9)；E2 改答 UNSPECIFIED(-1)、E3 改答
      ORIENTATION_UNDEFINED）。USER/LOCKED/USER_PORTRAIT 是用户自身旋转锁
      意愿，不拦；横屏一族全放行——镜像引擎"解除竖屏锁、尊重显式横屏"的
      哲学（机主确认），视频全屏按钮/横屏游戏行为不变；
    - **形态范围**：全屏记录与嵌入窗格（`isEmbedded()` 或模式 101）在网内，
      系统分屏/小窗/PIP（多窗口且非嵌入）保持原厂——与引擎豁免区、legacy
      g 门边界一致（机主确认）；反射失败传保守默认值，范围一律闭合；
    - **门控**（最便宜在前）：结果判定 → 总开关 → 相机/排除 → **仅 ROM
      全局折叠态**（吸取 E1b 折叠门教训，不查 per-record sw）→ 形态范围；
      任何异常保留原值；
    - **零改写、零登记**：不动任何记录字段 → 排除清单变更**瞬间**回原厂
      （站立钉立刻重新生效），E1b 还原路径缺失不再有行为影响；非竖屏钉
      结果在热路径只付一次 int 比较。
  - 同仅引擎模式注册（legacy W2/W3 未挂，读点不双注册）。
- **E4（状态栏外观取样备忘，1.9.5）——旋转卡顿的真正堵点**。症状
  （机主实测 + 复现）：嵌入双栏应用竖→横要 4–11 秒窗口才铺满，横→竖
  只要 0.2–0.5 秒。2026-11-25 真机 Perfetto（cetus，IT之家双栏，两轮
  往返）定位到与方向无关的**原厂缺陷**：
  - `WindowManagerServiceImpl.createAppearance(Rect)`（miui-services.jar）
    裁剪缓存的模糊壁纸位图并逐像素求平均色（`getPixel` + 4 次
    `Color.*`），用于决定状态栏图标明暗；由
    `MiuiEmbeddingWindowService.addStatusBarAppearanceRegionsForLetterBox`
    （:1633，门控 `isFullyTransparentBarAllowed` = AE ∥ FO）从
    `DisplayPolicy.applyPostLayoutPolicyLw`（:1652）逐窗调用，**整段在
    窗口管理器全局锁内**，且随每次 relayout 重跑（trace：`relayoutWindow
    → performSurfacePlacement → applySurfaceChanges → applyPostLayoutPolicy`）。
  - **为什么每次都重算**：调用方每侧只有一个缓存槽，且命中条件要求上次
    结果 ≠ -1，**负结果永不缓存**；两个窗格请求的矩形不同（窗格矩形与
    任务宽矩形），互相把槽位顶掉，于是每轮布局两个矩形都重新采样。
  - 实测代价：`applyPostLayoutPolicy` 呈**双峰**——400 次 <1 ms，91 次
    >50 ms（均值 158 ms），合计 14.4 s / 30 s trace，其中 **99.9% 是
    纯 CPU**（非等锁、非 Binder）；重活分散在 23 个 binder 线程上，即
    **每个 relayout 调用方都持锁付一次**，窗口锁饱和度约 90%，应用自己的
    配置回调（IT之家主线程 `activityConfigChanged` 累计 9.0 s、
    `relayoutWindow` 平均 106 ms/次）只能排队。
  - **为什么只有竖→横重**：竖→横要新建/重排两个宽窗格，relayout 次数
    成倍；横→竖时旧窗格本就溢出满屏，重排路径不触发（跨应用一致）。
    直播吧配置成"仅横屏分栏"后 0.19 s，是因为该路径不下发窗格 resize
    （`MiuiSplitController` 固定横屏分支直接 return、零 WCT），不是同一个
    循环跑得更快。
  - **E4 实现**：hook 该方法加一层有界备忘（`AppearanceMemo`，纯逻辑，
    JVM 回归 `AppearanceMemoTest`），键 =（位图弱引用, 矩形），命中直接
    返回上次的 int、连位图裁剪分配都省掉。`createAppearance` 是
    （位图像素, 矩形）的纯函数，**输出逐位一致**（含 -1），位图换引用
    （换壁纸）自然失效；不写任何原厂状态，无开关、无还原路径。
  - **实测效果**（同一协议、同一双栏任务）：竖→横 **0.26 / 0.35 s**
    （修复前 4.32 / 9.39 / 10.78 / 3.92 s），横→竖 0.26 / 0.28 s 不变，
    `PerfMonitor longMsg` 从每轮 3–12 条降到 **0**；状态栏图标明暗与双栏
    占位页视觉检查无变化。
  - **排查记录（避免重走弯路）**：① `set-transparentBarAE 0` 无效——门是
    AE ∥ FO 或门，FO 路对任何非嵌入包默认放行（`isTransparentBar` 无规则
    返回 true，规则默认值 "true"），要关得两条一起关，且它会改变状态栏
    透明外观，只能做 A/B 不能当修复；② `splitMinWidth=800` 只挡住"竖屏
    分栏形成"，对已形成的双栏（含自适配应用）无效——IT之家规则里本来就
    有 `splitMinWidth=800.0` 且竖屏照样分栏，酷安的规则根本不经系统表；
    ③ 客户端 organizer 队列、3 s 空容器超时等异步边界真实存在，但 trace
    显示它们不是这几秒的主因（app 主线程时间几乎都在等窗口锁）。
- **E5（开机补用当前屏旋转锁，cetus）**：`DisplayRotation` 的构造期
  `updateRotationMode()` 只在内外屏缓存与各自保存值不一致时调用
  `setUserRotation()`，没有比较实际生效的全局 `accelerometer_rotation` /
  `user_rotation`；首次折叠通知若未能应用（例如主显示尚未就绪），合盖开机
  可沿用另一块屏的全局设置。重新折叠或在外屏再开旋转锁会重新走原厂路径。
  - E5 hook `WindowManagerService.systemReady()`，在 `DisplayFoldController`
    的 handler 上一次性接收 `BOOT_COMPLETED`（首次解锁后，模块私有配置
    可读），强制重读总开关；只在引擎开启、折叠态已知时处理默认显示。
  - 用引擎自身的 getter 读取当前屏的模式和角度，与全局系统设置比较；
    值有效且不一致才走 `DisplayRotation.setUserRotation(int, int)`；在同一
    折叠态下调用 `updateSettings()` 回读，再请求 WMS 更新旋转，不依赖可能
    被折叠标记抑制的异步观察者。选屏和 setter 与折叠回调同线程并持 WMS 锁，
    不直接写另一屏、不模拟折叠事件、不加轮询。原厂异步观察者与折叠切换
    重叠时的竞争不在此修复范围内。
  - `OrientationPolicyTest` 覆盖开机模式/角度不一致、已同步与无效值。
    真机验收：分别设置外屏锁定、内屏自动旋转，在内屏关机，关机后合盖再
    开机（避免系统提前应用外屏设置）。首次解锁后不碰控制中心，核对外屏
    模式；展开确认内屏仍自动旋转。外屏关机再展开开机做反向验证。记录
    `E5 reapplied ...`（仅不一致时产生）与 `dumpsys window`。
- **总开关语义**：关 → `isEnabled()` 恢复 false → 引擎休眠、全机原厂
  （允许表文件残留但引擎不读，无行为影响）。
- **已知限制（排除清单变更需重启才完美应用，机主标记待修）**：引擎在
  允许表命中时于**写点持久中和**记录（`info.screenOrientation` 与
  `mOrientation` 均写为 -1），允许表变更对存量记录不追溯，两个方向的
  即时性都不完整：
  1. 新装应用不在允许表 → 不跟随（需重启或任意排除变更触发重建）；
  2. 新排除的应用此前已被中和 → 存量 ActivityRecord 仍保持跟随（需重启
     或该记录重建）；
  3. E2/E3 之后的边界（2026-11-22）：站立竖屏钉的排除/关闭语义已即时
     （读点门控逐次求值），但 (a) 引擎/E1b **已中和**的存量记录保持 -1
     直到记录重建（上文 2 的同族）；(b) 从未发过方向请求的 UNSPECIFIED
     记录跟随的是被引擎放开的显示旋转，排除清单对它们无感（机主实测：
     排除微信后平行窗格主界面仍能横）——"排除=原厂"仅在"原厂=请求站立"
     的意义下成立，要不要为排除应用**主动加钉**属后续产品决策。
  修复方向：排除变更时按允许表 diff 对存量记录做**反向还原**（等价于
  第 10 节 W2 时代的 `restoreStockOrientation`：把 `info.screenOrientation`
  /`mOrientation` 写回原厂值，该实现仍在引擎模式的回退代码里可复用）；
  新装应用监听 PACKAGE_ADDED 增量同步。选择器自身的应用列表已实时刷新
  （onResume 重查 + 安装/替换/卸载广播）。
- **侦察记录**：`MiuiStubUtil` 与引擎策略不在 services.jar（在
  miui-services.jar / miui-framework），`TaskSnapshot` 类在 system_server
  类加载器不可解析（W5 按名挂钩的原因）；引擎模式下 `systemContext()`
  必须用 lpp.classLoader（`actRecCls` 未解析，曾致 NPE 静默断链）。

## 12. 偶数页误补的根因与修正

**症状**（机主实测）：桌面偶发**一次多出两页空白页**（如 3 页内容变
5 页）；另曾观察到横屏三页模式下补出 1 页空白页、且原厂编辑模式清理
不掉；第三轮实测又发现普通模式拖图标到末页右缘**不弹新页**（编辑模式
里同样手势才可用），且编辑模式刚添加的空页随后被模块删掉。

**根因一（双补，"+2 页"的主因）**：补页入口 `ensureEvenPages` 单次调用
最多补 1 页（modulo=2，deficit≤1），"+2"必然是两次调用都读到了补页前
的旧页数。`insertNewScreen`/`removeScreen` 会触发原厂自身的
`reorderScreens` 回调，其 after 钩子**同步内联重入** `ensureEvenPages`，
此刻新页尚未计入 `getScreenCount` → 仍读到奇数 → 再补一页 → 一次事件
+2 页。是否重入取决于原厂内部路径，故"偶发"。

**根因二（过期方向，"+1 页"）**：三页豁免门原以
`isLandscape(appContext())` 判定"两页配对补齐还是三页免补"，而 app
上下文的 configuration 在折叠切换后不随折叠可靠更新（第 8 节已实证的
同一过期源；v1.6.4 修外屏误旋转时内屏判定 `onInnerScreen` 已迁移到
实时桌面 Activity，方向判定漏迁）。展开到横屏后残留竖屏方向：三页
豁免门失效 → 3 页被判作竖屏两页模式的奇数页 → 误补 1 页；同一误判还
令 15/16 的否决门在真三页横屏下错误生效，拦掉原厂对末尾空白页的清理。

**修正**（钩子 11/12）：

1. **重入锁**：`paddingLock` 覆盖增/删执行期，重入调用直接跳过并记
   日志（`even-pages: re-entrant call skipped`）；
2. **`reorderScreens` 触发改为 post 延迟**：不在原厂增/删页操作中途
   读页数（`onResume` 路径本就 post）；
3. **触发点补全（`onConfigurationChanged`）**：Launcher 自消化全部
   configChanges（旋转不重建、不触发 onResume），旋转/折叠切换后
   无人重估奇偶——"横屏变奇数页 → 转竖屏"后不补页、要等锁屏解锁。
   13b 路径复用 `postEvenPagesCheck` 补齐；
4. **奇数且末页有内容才补页；末尾空白页一律不动**。曾实现过"奇数 +
   末尾空白 → 删空白页"的自愈，实机日志证明它会误删两类合法页：原厂
   拖边建页先建好的预备页（图标尚在拖拽中、页面为空，日志
   `dropped trailing empty page, count 9 -> 8` 连续命中每次手势重试）、
   用户在编辑模式刚添加的空页。末尾空白保留时奇数页不处理——末位
   空白独立收尾最后一对，内容页配对不受影响；
5. **否决门（15/16）收窄到编辑模式**：实机日志（`vetoed removal …
   count=8`）证明普通模式拖边建页流程内部会先移除末尾页再重建，无
   编辑门限的否决把该流程拦死（拖边建页失效）。原设计要防的"编辑
   进出时原厂清页"仍被覆盖；若退出编辑的清页发生在编辑标志清除
   之后，空白页会被原厂清掉，由下一个触发点按第 4 条补回（可接受
   的抖动。1.9.3 起该残留由第 7 条在 `deleteScreen` 入口拦下，见
   下文根因三）；
6. **方向判定统一走 `modeCtx()`**（实时 Launcher Activity 优先、app
   上下文兜底）：钩子 4/5/6/7/8/11/12/14/15/16 共 9 处，消除根因二。
   `onInnerScreen` 内部与钩子 13（`param.thisObject` 即实时 Launcher）
   本就正确，不动。

**根因三（长按呼出快捷菜单后配对页消失，1.9.3；待办 #3 第三项）**

**症状**（机主实测）：最后一页长按图标呼出快捷菜单列表时，偶数页
保护补出的末尾空白页消失。

**原厂删页通路**（`RELEASE-4.39.12.6887`，jadx 反编译 + 设备 APK
dexdump 复核，APK sha256 `d6271fb2…be39851e`）：

- 全桌面只有一条：`CellLayout` 的自删 runnable → `CellLayout.deleteSelf()`
  → `Workspace.deleteScreen(long)`（该方法的唯一调用者），经
  `ScreenRemoveTask` 删库后回调 `bindScreenRemoved` → `removeScreen(int)`；
- 该 runnable 由 `CellLayout.checkToDeleteSelf()` 投递（本页移除条目、
  待定条目移除、删除末页三个单页入口也走它）；批量清理走
  `Workspace.checkAllScreensToSelfDelete()`，调用点 5 处：
  `Launcher.bindScreenTrim`（每次拖拽落回动画结束后，经
  `Workspace.onDropAnimationFinish` → `ScreenTrimTask`）、
  `Launcher.setEditingState` 的 case 7（退出编辑）与 case 8（进入编辑）、
  `Launcher.finishLoading`（装载完成）、图标整理结束；
- 能否删由 `CellLayout.canBeDeleted()` 决定，末页额外看
  `Workspace.needShowLastEmptyScreen()`——仅多选勾选了不在末个非空页
  的图标时为真。即原厂只在多选编辑期间保留末尾空页，其余时候模块补
  的配对页对它始终是"可清理"的。

第 5 条把否决门收窄到 `Workspace.isInNormalEditingMode()`，而它等价于
`mEditingMode ∉ {7, 9}`（初值 7）：普通态、快捷菜单态
（`mEditingState = 17`，`Launcher.onDragStart` 进入）与快速编辑过渡态
都不满足。长按 → 松手落回（`onDropAnimationFinish`）→ 关闭菜单回到
普通态（`setEditingState(7)`）的两次清理因此都不被拦截。

**真机定性**（2026-11-24，cetus / HyperOS 1.0.8.0 / 桌面
`RELEASE-4.39.12.6887-01231503`；机主配置 `columns=3 landPages=2
padOpt=true`，横屏双页，8 页且末页为配对空白页；1.9.2 复现）：长按
索引 6（末个内容页）的图标 → `edit state changed from 7 to 17` →
松手 `action_drag_off`，147 ms 后原厂清掉配对页（`Screens before
reorder` 少一项），13 ms 后模块经 `reorderScreens` 回调补回。页数
虽然约 40 ms 内复原，但原厂删页瞬间重算了滚动范围并把桌面往回吸附
了一页——视图停在索引 5 | 6（应为 6 | 7），配对页被挤出视野，补回的
新页也不会把视图拉回；关闭菜单（`17 → 7`）再清一次、再补一次。机主
看到的"消失"即此视图错位。

**修正（第 7 条，钩子 15）**：`DragController.mDragging` 在 `endDrag()`
开头即清零，早于落回动画与其后的全部清理；而原厂拖边建页的删/建都
发生在拖拽中。故 `deleteScreen` 入口改为**原厂未在拖拽中即否决**；
"编辑模式"的原否决原样保留；拖拽中一律放行，第 5 条的教训不变。受
保护的仅限"**前一页有内容**的末尾空白页"——正是补页会补出的形状；
两页连续空白不是配对页而是遗留（旧版双补、用户清空的页），照旧由
原厂清理。`removeScreen` 入口不扩展——此时数据库行已删，否决只会留下
孤儿页视图。拖拽状态经**字段**读取（`Workspace.mLauncher →
Launcher.mDragController → mDragging`），不解析 Launcher 的方法签名
（原因见 `renotifyRotationRequest` 注释）；读不到时按"拖拽中"处理，
宁可不放行否决。判定抽为纯逻辑 `PageParity`（时机门 + 几何门），JVM
回归 `PageParityTest`。

**策略开关语义（1.9.3 对齐设计）**：补页的存在理由是边距优化的反向
对齐需要成对页（偶数页左边距 B、奇数页 0，成对才咬合；原厂边距按页
对称，单数页不穿帮）。因此**补页与保护共用同一策略门**
`PageParity.policyActive`：「外侧边距优化」开启 → 生效；关闭 → 原厂
分页、不补页也不拦截。这修掉了一处 1.6.2 起就存在的偏差——此前补页
不看该开关（关闭边距优化后仍会补页，真机实测 1.9.2 复现：`padOpt=false`
下 `even-pages: appended 1`），而保护看。另为"不优化边距但就想要成对
页"的用户新增独立选项「**边距优化关闭时也补足双数页**」（`cetushome_always_pad`，
默认关），开启后策略在原厂边距下同样运行、配对页同样受保护。

**横屏三页模式在一切组合下豁免**（含新选项打开）：该模式吸附单位是
3，偶数页奇偶锁没有意义；补到偶数反而会在三页分组外留下孤组，与模块
自己的三页吸附钩子（第 14 条）冲突。这是 1.8.2 的既定设计，未改。

**装载期漏补（同批修复，钩子 11c）**：补页的所有触发点都发生在桌面
装载期间——此时 `CellLayout` 还是空的，末页被判"末尾空白页"而跳过
（真机实测：重启后 16.296/18.229 两次 `trailing empty page left as-is
(count=7)`，最后一个图标 19.923 才装完，此后无人检查，页数停在 7）。
以前数据库里长期存着那页空白掩盖了它；「关闭 → 开启补页 → 重启」会
稳定撞上。修法：挂 `Launcher.finishLoading`（原厂自己的末页清理也在
这里）post 一次检查，页数此刻才是最终值。

**真机验证**（同机同配置，1.9.3 debug 构建，2026-11-24）：

- 桌面重启：`Screens loaded [1, 2, 3, 4, 9, 10, 11, 12]` 后原厂的
  启动清理被否决（`vetoed removal of trailing parity page (count=8,
  stock-idle)`），页列表不再经历"删 12 → 补 12"；
- 长按呼出快捷菜单（`7 → 17`）并松手：落回后 140 ms 记一次否决，
  视图停在索引 6 | 7 不动；关闭菜单（`17 → 7`）再记一次否决；竖屏
  双页下（临时锁定竖屏）结果相同；
- 图标拖拽共 9 次（末页内挪动、拖到配对页、配对页拖回、拖边建页后
  还原）：状态流转 `7 → 17 → 9 → 7` 完整，拖拽中没有任何否决，落手
  后原厂发起的清理均被否决；
- 编辑模式进出（最后一组）：进入（`7 → 8`）与退出（`8 → 7`）各记
  一次否决，页列表不变；
- 拖边新建页：末页有内容时把图标拖到右缘，原厂在 `17 → 9` 后 49 ms
  即建好新页（`Screens before reorder` 多一项），模块只记"末尾空白页
  保持不动"；图标放到新页后总页数 9，按 HOME 才补成 10（FAQ 既有
  行为）。随后把图标拖回时，10 页状态下的配对空白页被否决保护
  （`count=10`），中间的非末尾空白页照常被原厂删除，页数变 9 后末尾
  空白页不再受保护、照常删除——与 `PageParity` 的几何门逐条一致。

**开关语义真机验证**（同上设备，2026-11-24 晚）：

- 1.9.2 关闭「外侧边距优化」后重启：`padOpt=false` 仍出现
  `even-pages: appended 1, count 7 -> 8`——坐实旧代码补页不看开关；
- 1.9.3「边距优化关、补页选项关」重启：原厂把末页空白清掉后模块不再
  补页，停在 7 页，长按快捷菜单全程模块零日志（纯原厂分页）；
- 1.9.3「边距优化开」重启：模块在装载期两次记
  `trailing empty page left as-is (count=7)`（末页图标尚未装完），
  页数停在 7 直到下一次 resume 才补——由此定位钩子 11c，见上文。

**待复测（钩子 11c 与新补页选项之后）→ 已全部实测通过（2026-11-24 晚）**：

- 「边距优化关 + 补页选项开」重启：`padOpt=false alwaysPad=true`，装载
  完成后 `appended 1, count 7 -> 8`，随后原厂的末页清理被否决
  （`count=8`）——不优化边距也补页且受保护；长按快捷菜单的两次清理
  同样被否决；
- 「边距优化关 + 补页选项关」重启：原厂清掉末页空白、模块零日志，
  停在 7 页（原厂分页）；
- 「边距优化开」重启（7 页起步）：装载期先记一次"末尾空白页保持不
  动"，`Launcher.finishLoading` 后立即 `appended 1, count 7 -> 8` 并
  否决随后的清理——11c 修复前这里要等下一次 resume 才补。

**已知残留（非本修复引入）**：在最后一组进出编辑模式后，视图落在
索引 5 | 6 而非 6 | 7——退出编辑时原厂自行滚动到
`setCurrentScreenInner:5`，期间没有任何删页；1.9.2 上同样落 5 | 6
（A/B 实测，其后还有一轮删—补）。中间页组进出编辑视图不动；落在
5 | 6 后左滑一次即回到 6 | 7（实测）。推测是原厂退出编辑时以末个有
内容的页为落点基准，未在代码中逐行核实。要不要让配对页在退出编辑后
回到视野，属后续产品决策。

**残留既定行为**：竖屏两页模式下内容页为奇数、且末页有内容时仍合法
补 1 页配对（钩子 11/12 的设计目标）。触发点覆盖 resume / 配置变化
（旋转、折叠切换）/ reorder / 装载完成（11c）四类；奇数页若在免补模式
（横屏三页）下产生，转入两页模式的旋转当拍即触发补页检查（13b 复用
路径）。该配对空白页在横屏三页下短暂可见，进出一次编辑模式即由原厂
清理（修正后 15/16 在三页横屏不再误拦）。折叠态外屏任何情况都不增删
页（`onInnerScreen` 门保障）。

## 13. 排除清单注入加固与安全扫描 Seal 语义

**1.9.0 退役说明**：配置迁入模块私有 prefs 后，`RootWriter` /
`shellQuote` / `settings put` 写入链已整体删除，本节加固的 su 注入面
不复存在；`ExcludeCodec` 保留为迁移值 / 备份恢复值的输入校验。以下
为 1.8.x 历史记录与 Seal 语义，新配置存储见第 15 节。1.9.0 复扫回执
`scan-2026-11-05T05-27-59.604Z-c054b961ad74`（Seal
`sha256:a6136f52…47e44c7`，deep）：**0 findings**，旧 finding 随
`RootWriter` 删除消失；发布后机主复核深扫（优先复核迁移改动文件）
`scan-2026-11-05T08-30-31.496Z-e3dc0657370d`（Seal
`sha256:d36c9e9a…3df01cf5`）同为 **0 findings**（详见第 15 节）。

**根因**：`cetus_free_rot_exclude` 存于 `Settings.System`，该命名空间对
持用户授予 `WRITE_SETTINGS` 的任意第三方应用可写（无 per-key ACL）。
毒化存量值（含单引号的段）经排除选择器回读重组后，曾原样拼入常驻
su shell 的单引号包裹——单引号可闭合逃逸，构成条件性 root shell
命令注入链（触发需：恶意 app 已获 WRITE_SETTINGS + 用户在排除选择器
toggle + 模块自身未持该权限走 su 回退）。

**修复**（分支 `fix/exclude-shell-hardening`，commit `695a822`）：三层
白名单（`ExcludeCodec` parse/join 统一 `^[A-Za-z0-9_.]+$`、非法段丢弃
记 logcat；`SettingsWriter` String 写入前过滤）+ sink 侧
`RootWriter.shellQuote` POSIX 单引号转义（su 非交互参数形式在主流实现
仍过 `sh -c`，参数数组不能消除 shell 层，故在 sink 转义兜底）。回归：
`tools/run-tests.sh`（当轮 15 项，含严格引号文法不可闭合校验；1.9.0 起
shell 层用例已随 `RootWriter` 删除，parse/join 白名单用例保留）。

**Seal 语义**（Mimosa 扫描，重要）：扫描产物目录中的 **Seal 派生自
扫描元数据（含时间戳等实例信息），不是纯内容哈希——同一工作区重扫
Seal 必变**。不得用 Seal 比对"代码内容是否变化"；内容比对用 commit
hash。Seal 的用途仅是锁定单次扫描产物（findings / coverage / report）
的完整性与可复核性。本修复链的对应关系：旧基线
`scan-2026-11-04T13-06-48.048Z-2c5dbccc5a50`（Seal `3b73c756…f4e28d1`，
confirmed 条件注入）→ 修复后
`scan-2026-11-04T13-49-45.328Z-abf210abac64`（Seal `32700b0b…1232553f`，
同 finding 静态残留 FP，见 commit message disposition）。

**Advisory 处置**（误报关闭，2026-11-04）：deep 扫描
`scan-2026-11-04T14-48-57.059Z-e3b688e03b1d`（Seal
`a530b4c5…c24a5179`）报告唯一 finding——MEDIUM 跨文件污点
`MainHook.java:1258 → RootWriter.java:29`（"命令行参数 → Runtime/
ProcessBuilder 命令执行"），与上段修复后扫描的静态残留同族。人工复核
判定误报/不可利用：(1) 锚点行位于 E1 的 Javadoc 注释内，污点源头是把
Xposed 回调参数 `param.args[0]` 误认作进程 argv——注释行不构成运行时
数据流；(2) 唯一 sink 为 `RootWriter.write` 内固定 `exec("su")`，无变量
拼接（finding 报告的 sink 行 29 实为方法签名行，exec 在 34，行号仅近似
锚定）；(3) 全仓库仅 `SettingsWriter` 调用 `RootWriter.write`——int
重载 value 为 `int` 类型安全，String 重载经 `ExcludeCodec` 白名单 +
`shellQuote` 转义双层防线。该次扫描 completeness partial（动态派发调用
图缺口），不构成清白证明，但上述证据链不足以维持漏洞定性，不阻塞
发布。**复核触发条件**：新增绕过 `SettingsWriter` 直接调用
`RootWriter.write` 的路径；`shellQuote` / `ExcludeCodec` 被修改或移除；
发现其他动态派发真实调用链；`exec("su")` 后 stdin 写入逻辑变化且未
转义。再次扫描命中同类 advisory 时按本节三元组（注释锚点 / 固定 sink /
唯一入口）快速比对，回归防线见 `tools/run-tests.sh`。处置提交：
`8961413`、`303702d`。

**行为级背书**（真机 cetus / MIUI V816.0.8.0，Magisk root + LSPosed，
1.8.3/vc24 含加固 commit）：su 写入链已行为级验证——toggle 走 su 回退
（WRITE_SETTINGS app-op 保持 default，排除直写路径），Magisk 授权库
确认真实 su 授权，写入成功且存储值无碎引号，shellQuote 输出被真实
su shell 原样消化，测试无残留。原扫描盲区③（静态边界/无运行时验证）
就此闭环；盲区①（调用图 partial）②（依赖闭包未扫描）为静态侧固有
边界，维持已记录状态。HEAD 复扫回执
`scan-2026-11-04T15-42-44.425Z-e4f339cb4a2f`（Seal
`bef4203b…04b38d3be`）：同一 findingId 持久复现、无新 finding，sink
行号 29→36 随本次加固注释移动，印证锚点追踪 sink 本体。
1.8.4 发布前全量复扫回执 `scan-2026-11-05T04-20-12.541Z-cbfbb80715d8`
（Seal `sha256:16dea688…967865a`，deep）：0 high / 1 medium / 0 low /
0 business-logic，唯一 finding 的 findingId 与昨日 HEAD 扫描**逐位
相同**（`finding:5ed4ef6ce64178f2ca8f9225`，sink 仍为 RootWriter.java:36
固定 `exec("su")`），锚点随钩子 17-19 的插入漂移 1258→1421（仍在 E1
Javadoc 注释内）——findingId 为内容哈希派生身份，逐位相同即同源；
钩子 17-19 与 run-tests.sh 加固零新增 finding，本节判定继续有效
（Seal 跨次扫描不可比，见上文 Seal 语义）。

注：Mimosa 钩子不读取本节处置状态，同一 scan ID 的 advisory
会在后续提交/CI 中重复提示，属预期行为；以本节判定为准，勿重复处置。

## 14. 三列模式下小部件不显示的根因与运行时收缩（钩子 17）

**症状**（机主实测，v1.8.3）：`桌面列数=3`（一页三列，非横屏三页）时——
1. 原厂 4 列时代放置的 2x4 小部件（满页宽）不显示，应收缩成 2x3 维持显示；
2. 新添加的 2x3 小部件偶发不显示（MIUI/HyperOS 标准小部件；Android 原生
   小部件疑似同病未测）；
3. 日历"临近日程"等一批小部件**添加不了**（2026-11-05 真机反馈，
   钩子 17 之后的增量表现，根因三）；
4. 长按小部件 →「更换小部件」选择新部件**不生效**，仍是原部件
（2026-11-05 真机反馈，钩子 18 验收后的增量表现；4 列正常、<4 列均触发，
根因四）。

**不显示的机制**（4.39.12 jadx 行号）：绑定渲染链
`Workspace.addInScreen → CellLayout.addView`（CellLayout.java:1488）→
`updateCellOccupiedMarks`（CellLayout.java:3501-3510）按
`cellX..cellX+spanX` 对 `mOccupiedCell` 二维数组**无边界守卫直写**——
任何 `cellX+spanX > mHCells`（=模块列数）的行抛 `ArrayIndexOutOfBounds`，
异常沿 `Launcher.bindAppWidget` 的 `catch (RuntimeException)` 被静默吞掉
（"server side exception,ignore it"，Launcher.java:4674-4677）→ 条目
从未 add 进 CellLayout，**不渲染但数据库行完好**（全程无 markDeleted
参与）。两症状同根：

- 源一：存量 2x4（spanX=4）任何位置都越界（症状 1）；
- 源二：**4 列坐标里合法的 cellX≥1**——spanX=3 的"2x3"放在 cellX=1 在
  4 列网格完全合法，列数收窄到 3 后 1+3>3 同样越界（症状 2"偶发"的正解：
  取决于部件落点，cellX=0 显示、cellX≥1 消失）；
- 源三：原厂 `reCalculateSpan`（LauncherModel.java:1161-1168）跨网格
  迁移时**只重写 span 不挪 cellX**（span 4→3 后 cellX=1 仍越界）。

**添加不了的机制**（根因三，jadx 行号）：MIUI 小部件选择器的添加入口
`MIUIWidgetCompat.createItemInfo(Launcher, Bundle)`（MIUIWidgetCompat.java:255-300）
从 bundle 读取 `widget_span_x/y`——**按原厂网格标注**。appwidget 分支先经
`fromProviderInfo→initSpans`（像素映射，clamp 安全），但随后：

```java
if (DeviceConfig.getCellCountX() == DeviceConfig.getCellCountXMin(launcher)) {
    info.spanX = bundleSpanX;   // "最窄网格时选择器尺寸可信"——原厂 4==4，
}                               // 选择器本就按 4 列出尺寸，自洽
```

模块把 Min 钉到设置列数，`3==3` 恒真 → 4 列标注的 spanX=4 原样覆盖进
3 列网格 → `Workspace.acceptDrop`（Workspace.java:1320）`spanX > 列数`
直接拒绝放置——小部件拖到桌面即被弹回，**根本进不了放置/装载链**。
无 provider 的市场下载子分支（:281-289）更是无条件直取 bundle 原值。
maml 分支（:302 `new MaMlWidgetInfo(i3,i4)`）构造器内 `calculateSpan()`
（MaMlWidgetInfo.java:58-66）经 `getWidgetSpanX` 收敛，不受此门影响。
三个调用方——选择器拖出 `AssistantDragOverlay`:555/:603（含
prepare_add_widget 预备）与桌面替换 `MIUIWidgetReplaceHandler`:76——
全部汇过该单点。

**为什么原厂机制没救回来**：MIUI 按格数分库存桌面
（`DeviceConfig.calcGridSize`，DeviceConfig.java:417-433 →
`launcher_3x6.db`），首启缺库时 `tryToMigrateDefaultDatabase`
（DeviceConfig.java:2191-2212）从最接近的旧库（4x6）整库拷贝并置
`sNeedRecalculateWidgetSpan`——但该重算**只挂在 appwidget 装载路径**
（LauncherModel.java:781-783），MIUI 自家 gadget/maml 的装载
（`loadGadget` LauncherModel.java:840 / `loadMaMl` :909）不做任何 span
重算，且不修正 cellX。模块在 getter 层改列数绕过了整套迁移编排，越界行
原样进入渲染链。

**修复**（钩子 17，装载路径）：`ItemInfo.load(Context, Cursor)`
（ItemInfo.java:239-261）是全部五类桌面条目（shortcut / folder /
appwidget / gadget / maml）装载解析的**唯一汇流点**——各子类 `load` 均
super 调用（LauncherAppWidgetInfo:155-156、GadgetInfo :539-540、
FolderInfo :369-370、ShortcutInfo :529-530；maml 经 LauncherModel.java:909）。
after 钩子在解析完成后就地钳制内存 ItemInfo：

- 仅桌面容器（`container==-100`）：文件夹内容用各自网格且恒 1x1，不碰；
- `spanX→min(spanX,列数)`、`cellX→min(cellX,列数−spanX)`（负值抬 0）；
  纯数学见 `WidgetSpan`（`WidgetSpanTest` 21 项断言，`tools/run-tests.sh`
  全套 39 项）；
- **不写回数据库**（机主选定的运行时收缩语义）：切回原列数重启即恢复
  原始尺寸；原厂后续自行重排若持久化钳制值亦无冲突。

**修复**（钩子 18，添加路径）：`createItemInfo` after 钳制返回对象的
`spanX→min(spanX,列数)`（复用 `WidgetSpan.fitSpanX`），在 acceptDrop/
预览/放置任何消费方读到之前生效；maml 分支内部已收敛，钳制为无害幂等。
初版曾据静态分析断言"新加部件 span 全部经 `getWidgetSpanX` clamp
（`sCellCountX` 经 `loadCellsCountConfig` :1851-1863 被已钩住的 Min/Max
收敛到列数）、无需添加侧归一、钩子 18 取消"——该结论漏算了
`createItemInfo` 的 bundle 覆盖门（根因三），2026-11-05 真机反馈证伪，
钩子 18 恢复并落在此单点。落点侧仍无需归一：
`findNearestVacantAreaByCellPos` 始终在 mHCells 边界内搜索。

**残留行为**：被钳制的行若与其他条目同格会产生视觉重叠（优于不显示）；
经钩子 18 添加的小部件按钳制后的 span 持久化（3 列下即 2x3），后续切回
4 列保持 2x3 不再放大——与存量条目的可逆语义不同，属添加必然落库的
固有行为；原生 `targetCellWidth` 元数据分支
（LauncherAppWidgetProviderInfo.java:38-44）已被 maxSpanX≤列数的区间检查
挡回像素映射，无独立风险。

**更换不生效的机制**（根因四，2026-11-05 真机反馈补录）：钩子 17/18 验收
通过后（添加/移动/移除/切列数/补页全部正常，无小部件盖图标、多余图标
自动挤到末页——原厂 vacant 搜索的行为，与模块正交），唯一残留是长按
小部件 →「更换小部件」→ 选择新部件**不生效、桌面原地不动**。链条：
`replaceWidget`（MIUIWidgetReplaceHandler.java:58-100）在移除旧部件**之前**
先过 `canReplace`（:15-20）——要求旧部件**运行时** spanX/Y ≥ 新部件
bundle 的**标注** spanX/Y。收窄网格下旧部件显示宽为钳制值（3 列下 3），
bundle 仍按原厂 4 列标注（4）→ `3>=4` 恒假 → abort 于任何状态改动之前，
无任何用户可见反馈。4 列下 4≥4 恒过故不触发；列数 <4 均触发（2 列更甚）。
修复（钩子 19）：`canReplace` before 钩子，仅当标注 spanX 超出当前列数时
把标注值经 `WidgetSpan.fitSpanX` 折算到当前网格再比（X 折算、Y 原样——
行数不受模块影响）；标注本就 ≤ 列数或键缺失时完全不碰，原厂判定逐位
保留。通过后的落位复用钩子 18（`replaceWidget` 第 :76 行同样经
`createItemInfo` 建新部件，span 已钳制），cellX/cellY 拷贝自旧部件
（装载时已入界），无需额外处理。

**Mimosa 提示处置**（2026-11-05，本节一次性记录）：编辑
`tools/run-tests.sh` 时钩子对其 `mkdir`/`rm` 行报"命令注入"（锚点行号
随编辑漂移，首见 :15 后移至 :51——与 §13 sink 29→36 同现象）——涉及
变量（`OUT_DIR` 等）均为脚本内硬编码常量或开发者自设 env 覆盖，无任何
外部输入流入命令，且新增软链调用守卫后 `rm -rf` 只可能在仓库根内执行；
与 §13 已裁决的静态残留同族误报，不处置。

1.9.0 的配置存储迁移只改变列数/边距的读取来源，钩子 17–19 的钳制数学、
`WidgetSpan` 纯函数与"不写回数据库"语义不变。

## 15. 配置存储迁移（1.9.0）

**根因**：1.8.x 的 8 个配置键存于 `Settings.System`，该命名空间对持
用户授予 `WRITE_SETTINGS` 的任意第三方应用可写（无 per-key ACL）；模块
app 未获该权限时经 `SettingsWriter → RootWriter.exec("su")` 回退写入。
Mimosa 因此反复报告跨文件污点
`finding:5ed4ef6ce64178f2ca8f9225`（source 为配置读取、sink 为 su
shell；锚点随代码漂移，1.8.4 复扫落在 E1 Javadoc 注释内）。1.8.3 的
白名单 + `shellQuote` 只能让静态分析无法证明闭合，不能消除 source/sink
本身。

**目标架构**：

| 进程 | 角色 | 机制 | 生效 |
|---|---|---|---|
| 模块 app | 唯一写方 | `SettingsWriter → MixPrefs → SharedPreferences("mixunfold_prefs", MODE_PRIVATE)`，`commit()` 同步落盘 | 立即 |
| `com.miui.home` | 只读 | `HookPrefs`（classic `XSharedPreferences`）在 `loadCfg` 一次读取 | 重启桌面 |
| `com.android.systemui` | 只读 | `loadLockRotCfg` 一次读取 | 重启 SystemUI |
| `system_server` | 只读 | `ensureSysCfg` 首读；`freeRotOn()` 内 500ms 去抖 `reload()`；XSP 监听器可用时置 dirty 跳过等待 | ≤0.5s |
| 任意 hook 进程 | 禁止写 | `XSharedPreferences.edit()` 抛 `UnsupportedOperationException`；代码无 `Settings.System` 写路径 | — |

键名与默认值原样保留（`PrefsKeys`）：`cetus_home_columns`(3)、
`cetus_home_padding_side`(120)、`cetus_home_padding_side_land`(120)、
`cetus_home_land_pages`(3)、`cetus_home_pad_opt`(0)、
`cetus_home_lockscreen_rot`(1)、`cetus_free_rot`(1)、
`cetus_free_rot_exclude`("")。`PrefsKeys.LEGACY_KEYS` 是迁移与回落的
唯一键表，`PrefsMigrationTest` 逐字锁定。1.9.3 新增
`cetus_home_always_pad`(0，「边距优化关闭时也补足双数页」)：它没有
`Settings.System` 前身，**不进** `LEGACY_KEYS`/迁移；用户可见键的完整
清单是 `CONFIG_KEYS`（备份顺序，含新旧全部键），`isConfigKey` 是备份
解析的白名单。

**迁移判定**：`SharedPreferences.contains()` 是唯一判据——已存的 0/false
是有效值，不与默认值比较。app 每次启动补齐缺失键并写
`mixunfold_migrated_v1`；是否把旧 `Settings.System` 值作为来源由
`PackageInfo.firstInstallTime < lastUpdateTime` 决定：

| 场景 | 判定 | app 行为 | hook 行为 |
|---|---|---|---|
| 1.8.4 覆盖升级 | firstInstall < lastUpdate | 复制旧值，缺失键写默认；exclude 过 `ExcludeCodec`；写 marker | app 运行前缺 key 只读旧值；运行后 8 键齐全 |
| 全新安装 / 卸载重装 | firstInstall == lastUpdate | 忽略旧命名空间，写默认 + marker | 默认值（卸载即失效） |
| 升级后未打开 app | firstInstall < lastUpdate，prefs 空 | 未迁移 | 只读旧值，行为与 1.8.4 一致 |
| 清除应用数据（未卸载） | firstInstall < lastUpdate | 重新导入旧值 | 已知边界：如需彻底归零，卸载重装（见 FAQ） |

旧 `Settings.System` 键不删除（模块无写权限，且升级回落需要）；重装靠
安装时间判定忽略它们。多用户按 hook 进程 `uid / 100000` 拼
`/data/user[_de]/<user>/...`；用户 0 完整支持，第二空间仅在模块同样
安装并打开过时有效（待真机验证）。

**存储上下文（真机实测，LSPosed 2.2.1 / cetus HyperOS 1.0）**：首选的
classic 直读路线（`XSharedPreferences(File)` 读
`/data/data/<pkg>/shared_prefs`）**实测被 SELinux 拦截**——桥构造成功但
`contains()` 恒 false（`source=legacy/default` 而值正确），hook 进程对
其它 app 私有文件无读权。已切换 **LSPosed 新 XSharedPreferences（V3）**：
清单声明 `xposedsharedprefs` + `xposedsharedprefswatcher` 元数据，app 侧
尝试 `MODE_WORLD_READABLE`（模块 app 进程实测被拒 `SecurityException:
MODE_WORLD_READABLE no longer supported`，探测一次后缓存、回落
MODE_PRIVATE——**V3 由 lspd root 守护读取/转发，不依赖 DAC 世界可读位**，
回落无害），hook 侧用 `XSharedPreferences(pkg, name)` String 构造器由
LSPosed 解析可读路径。实测 launcher / SystemUI / system_server 三进程
`prefs bridge ready, readable=true`、`config loaded ... source=prefs`。
`MixPrefs.USE_DEVICE_PROTECTED` 仍默认 `false`（CE 路径实测可用）；
DE 路径保留常量开关未实测（direct boot 需求出现时再切换）。

**跨进程即时性（真机实测）**：watcher 通道**可用**——modules 日志
`prefs change listener registered`（system_server），清单
`xposedsharedprefswatcher` 元数据生效；总开关关/开真机切换，
`free-rot config reloaded: on=false` / `on=true` 均在切换后即时出现
（无需重启，多次连续切换逐一跟上、顺序正确）。写侧无逐毫秒时间戳，
未测得精确延迟值；通道语义为 watcher 置 dirty → 下一次 hook 调用立即
`reload()`（跳过 500ms 等待），watcher 不可用时退化为 500ms 轮询。
500ms 轮询兜底保留。

**安装通道坑（真机复现 + HEAD 对照）**：`adb install`（流式/增量）产生
的 APK 路径，lspd 守护开机扫描时 `ziparchive` 打开报 ENOENT（守护
verbose 日志），PackageParser 解析失败 → system_server 静默不注入；
launcher/SystemUI 走 zygote 注入不受影响。**HEAD（未改动 1.8.4 基线）
对照复现同样失败**，确认非本迁移回归、为环境问题。处置即 DESIGN 第 10
节已记录路径：`adb push` 到设备本地后 `pm install -r`（触发
PACKAGE_REPLACED 刷新）再重启——实测 `parse_failures=0`、三进程正常
注入。另：卸载重装后模块需在管理器重新启用 + 「系统框架」作用域需重新
确认（FAQ 已有）。

**安全边界**：删除 `RootWriter`、`shellQuote`、`settingShellLine` 与
`WRITE_SETTINGS` 声明；配置写入不再需要权限或 root。`ExcludeCodec`
保留（迁移值/备份恢复值仍按不可信输入过滤）。`MainActivity` 的
「重启系统桌面」保留原有 `Runtime.exec("su")` + 固定命令
（`am force-stop` + HOME）——这是全仓库唯一 exec，无任何配置/用户数据
流入；它是 1.8.4 实机验证过不会留下 AMS 脏状态的重启路径。是否改为
广播或移除按钮需机主另行决定（任务书"全仓库无 exec"理想与此处的取舍
见 CHANGELOG 1.9.0）。

**回退路线**：1.9.x 保留只读旧键回落；下个大版本删除回落与 `MixPrefs`
中的 legacy 读取。`USE_DEVICE_PROTECTED` 切换不需要改键名或迁移逻辑。

**Mimosa 回执**（2026-11-05，1.9.0 终态，deep）：
`scan-2026-11-05T08-12-48.840Z-17944a7abb92`（Seal
`sha256:50ac27a5…f3f74dd0ea`），**0 findings**；依赖风险 0
（completion=not_applicable）。真机验证后的终态复扫：1.8.4 基线唯一
finding `finding:5ed4ef6ce64178f2ca8f9225` 消失——`RootWriter` /
`shellQuote` 已删除，配置读取不再流向任何 su 汇点；V3 元数据 /
MODE_WORLD_READABLE 探测回落 / HookPrefs 监听器等新增面零 finding。

发布后机主复核深扫回执（v1.9.0 tag/Release 发布之后）：
`scan-2026-11-05T08-30-31.496Z-e3dc0657370d`（Seal
`sha256:d36c9e9a…3df01cf5`，deep，仅静态分析）：**0 findings、无
hypotheses（投研阶段未产生待复核猜想）**；依赖 `not_applicable`
（无依赖清单，0 包进入依赖扫描，符合零 AAR 约定）；优先复核项为迁移
提交 `6190817` 的全部现存改动文件（MixPrefs / HookPrefs /
PrefsMigration / MainHook / SettingsWriter / MainActivity /
AppPickerActivity / PrefsKeys / ExcludeCodec / AndroidManifest）。与
终态扫描结论同源一致。照例声明：0 finding 是本轮静态深扫的密封结论，
佐证迁移消除了既有危险项，不等同于"项目无风险"（静态覆盖边界见第
13 节 Seal 语义与 completeness 说明）。

## 16. 设置备份（导入/导出，1.9.1）

**动因**：1.9.0 起配置存于模块私有 SharedPreferences 且清单声明
`allowBackup="false"`——平台自动备份/换机迁移没有，卸载重装配置归零；
而「官方版与本地构建版签名不一致必须卸载重装」是 README FAQ 的官方
场景。1.9.1 补上手动导出/导入：用户在卸载重装/换机前经 SAF 自选位置
导出文本备份，装回后导入恢复。

**边界**：纯 app 侧功能，不涉及任何钩子（第 3 节清单不变）；SAF
（`ACTION_CREATE_DOCUMENT` / `ACTION_OPEN_DOCUMENT`）无需存储权限；写入
仍只走 `SettingsWriter → MixPrefs`，无新 exec、无配置值流向 shell。

**格式 v1**（`BackupCodec`，行式纯文本、UTF-8、容忍 BOM/CRLF/空白行，
首个非空行必须为魔数行）：

```
MixUnfold config backup
schema=1                      格式门：>1 整文件拒绝（提示先升级模块）
pkg=cetushome.rotationunlock  来源门：必须与本模块包名一致
version=1.9.1                 信息性
exportedAt=<millis>           信息性
<key>=<value>                 用户可见配置键，CONFIG_KEYS 顺序
```

选行式而非 JSON 的原因：排除清单值被 `ExcludeCodec` 保证只含
`[A-Za-z0-9_.;]`，行式无需转义；`BackupCodec` 因此是纯 `java.util` 类，
JVM 回归无需 android.jar 或 org.json shim（org.json 在 android.jar 内是
stub，走 JSON 即破坏零依赖测试约定）。

**威胁模型**：备份文件是**不可信输入**（用户经 SAF 选择，可能被手改或
来自陌生来源）。四层校验，层间不互信：

| 层 | 位置 | 行为 |
|---|---|---|
| ① 结构 | `BackupCodec.parse` | 魔数 / schema / pkg / 无 `=` 行 / 重复键 / 超 64 KiB → 整文件拒绝并报告原因 |
| ② 键白名单 | `BackupCodec.parse` | 非 `PrefsKeys.LEGACY_KEYS` 键丢弃计数（schema=1 向前兼容加键），不整拒 |
| ③ 类型+范围 | `BackupCodec.parse` + `PrefsKeys.validInt` | int 键必须可解析且在合法域内（columns 2–6、landPages 2\|3、布尔键 0\|1、pad 0..10000 宽松带），否则丢弃计数；hook 侧无范围防御，越界值绝不落盘 |
| ④ 写入过滤 | `SettingsWriter.putString` | exclude 值写入时再过一次 `ExcludeCodec`（1.9.0 已有，注释点名 restored backup） |

`KEY_MIGRATED` 是内部迁移状态，不进备份、不可导入。导入语义为
**present-wins**：只覆盖备份中出现的键，缺失键不动——与
`ensureMigrated` 的 contains 哲学一致，永不悄悄用默认值覆盖已存值。

**UI 与生效**：MainActivity 底部新增「备份与恢复」区（导出/导入两按钮，
SAF 回调在工作线程读写流，读取限长 64 KiB）。导入成功后取消待执行的
去抖写入（否则 400 ms 后旧 UI 状态覆盖刚导入的值），再
`refreshUiFromPrefs()` 回读刷新控件（`refreshing` 守卫 + spinner 既有
相等判断避免回环写）。生效链路无新工作：`cetus_free_rot` / 排除清单
≤0.5 s（第 15 节 watcher/轮询），布局键复用「重启系统桌面」。

**测试**：`BackupCodecTest`（round trip、结构拒绝、逐键丢弃、
`validInt` 边界、CRLF/BOM/空白行容忍）；`run-tests.sh` 编译列表加入
`BackupCodec`。真机验证（TODO）：MIUI 文件选择器导出/导入、卸载重装→
导入恢复全流程、导入后生效时序。

**Mimosa 预判**：纯 app 侧改动、无新权限与污点汇点（备份解析不流向任何
exec）；复扫回执待发布后补记。

## 17. 小米妙享资源锁误拒的根因与修复（MilinkFix，1.9.6）

**故障**：iPhone/PC 连接小米妙享桌面后第一次能连，断开→重连必失败：
`ResourceLockRequestController: requireResource onFailed` →
`failCode:-101` → `Business-DeviceChannelManager: refuse` →
`LyraServiceManager: Channel creation failed, reason 15016`。

**根因**（mirror 18.02.01-26.09.10 + mi_connect_service 6.0.456.10，
Android 13；混淆符号 baksmali 对安装版 APK 核对）：mirror 建通道前需申请
资源锁 `res:channel_wlan_only` / `res:channel_p2p_only`，经
`content://com.xiaomi.resource.lock` 的 `require_resources` **同步**问询；
mi_connect_service 侧
`com.xiaomi.resource.lock.service.ResourceLockContentProvider#call` 在
`bundle.getParcelable("resource_call", Call.class)` 处抛 NPE（Android 13
Parcel 反序列化问题，日志 `ResourceLock-ResourceLockContentProvider:
call: get call error`），catch 后**固定返回 `call_result = 100`**。mirror
客户端 `n5.b#b` 收到非 0 的 call_result → 同步回调
`m5.f.a(l5.a{resultCode=100})` → `p2.M$b.a` → `M.f(false, -101)` → 拒绝
通道。provider 整体抛异常时，客户端 `m5.g` 重试 500 ms 无响应后同样以
同步失败码 `1` 收尾——100/1 都是"provider 根本没处理请求"的传输层
特征码。

**放行不误伤的依据**：真实的策略性拒绝（锁被其他会话占用）走**异步**
路径——provider 受理时同步返回 `call_result=0`，决策码（如 203）稍后经
ContentObserver 通知送达。因此同步 100/1 只出现在传输层故障，放行它们
不会放走真实拒绝。错误码集合 {100, 1} 与 grantedType 映射是**红线**
（不得扩大/改动），由 `MilinkFixTest` 钉住。

**修复形态**：主 hook M1 在 `n5.b#b` 入口把回调 `args[1]` 换成动态代理；
代理在 `a(l5.a)`（onFailed）且码 ∈ {100,1}、请求类型匹配时，构造
`new l5.a(bizId, new Resource(grantedType))` 调**原回调**的 `b()`
（onGranted）——让 mirror 自己的完整成功逻辑原样执行，模块不写任何
原厂状态。grantedType 与 `r2.n#S()`（DeviceChannelManager）一致：
`res:channel_wlan_only → res:channel_wlan`（mediumType 128）、
`res:channel_p2p_only → res:channel_p2p`（32）；其他类型（如 res:none）
完全不干预。M2 兜底语义相同、更贴近业务层（见第 3 节表）。所有
hook/转换 try/catch 包裹，异常时放回原失败流程；回调已是被代理对象时
不再二次包装（`Proxy.isProxyClass` 防叠加）。

**作用域与开关**：作用域只新增 `com.xiaomi.mirror`。**不 hook
`com.xiaomi.mi_connect_service`**——provider 侧的 NPE 不修：动互联核心
进程风险不可控，而本修复只在 mirror 客户端把"provider 没处理成功"
翻译成"成功"，语义面更小。开关 `cetus_home_milink_fix` **默认关
（opt-in）**——并非所有用户环境都装有新互联组件 mirror，未开启绝不
干预；每次命中判断前经 HookPrefs reload 实时读，面板改动即时生效、
无需重启 mirror（mirror 无 launcher activity，重启它需要 root 手动
拉起，这是"实时读"选型的直接动因；prefs 不可读时同样按"关"处理）。

**兼容性声明**：混淆名（`n5.b` / `m5.e` / `m5.f` / `l5.a` / `p2.M`字段
d/e、外层实例字段 b / `r2.d#f(ZI)V` / `Resource#e()` / `new Resource(String)`
等）仅对 mirror **18.02.01-26.09.10** 验证；mirror 升级后漂移时模块
静默降级（只打 `primary target classes not found` / `fallback target
classes not found either`），需按第 3 节表重新 baksmali 定位。排障入口：
`adb logcat -d | grep MilinkFix`（XposedBridge 与 Log.i 双写，
loaded / armed / wrapped / HIT / passthrough / 降级六类日志齐全）。

**实机验证**（2026-12-01，cetus / HyperOS V816.0.8.0（Android 13）/
LSPosed Zygisk，mirror 18.02.01-26.09.10）：

```
[MilinkFix] armed primary hook: n5.b#b(Lm5/e;Lm5/f;)V
[MilinkFix] callback wrapped: bizId=mirror reqType=res:channel_wlan_only
[MilinkFix] HIT: requireResource onFailed code=100 (provider call error) bizId=mirror reqType=res:channel_wlan_only -> onGranted(res:channel_wlan)
LyraServiceManager: Channel creation success: 11/982C76AC   ← 原必失败场景建链成功
```

数据正常收发；5 秒空闲自动释放（reason 52014）与 `release_resources`
走完原厂流程。回归预期：真实拒绝路径出现
`onFailed code=203 ... passthrough` 属正常；投屏电视与小米互传
（`milink.service` / `mishare.connectivity` 进程）不经过 `n5.b#b`，
不受影响。

**集成注意（Xposed API 桩）**：LSPosed 运行时把
`de.robv.android.xposed.*` 重映射到随机包名（反检测），方法按完整
描述符（参数 + 返回值）精确匹配——`findAndHookMethod` 运行时返回
`XC_MethodHook.Unhook` 而非 void，本仓库编译桩本就一致；本次为
MilinkFix 补了 `XposedHelpers.newInstance(Class, Object...)` 与
`setObjectField(Object, String, Object)` 两个桩（运行时 LSPosed 同
签名，桩签名不一致会在运行期以 NoSuchMethodError 形式暴露）。
`xposedminversion` 随此整合从 82 上调到 **93**（LSPosed 世代 API；
本模块目标框架即 LSPosed，README 支持范围不变）。

## 18. 上下留白均衡的根因与修正（钩子 20，1.9.8）

**症状**（机主实测）：桌面整体偏上——第一行图标离状态栏太近，末行文字与
页面指示器之间却空出一大截；竖屏（外屏与内屏竖持）明显，内屏横持轻微。
机主的目标形态：**状态栏到首行图标的距离 = 末行文字到页面指示器的距离**。

**竖向布局的数学**（桌面 4.39.12 jadx 反编译结论，与实机 HyperOS
V816.0.8.0 一致）：

- **顶部内边距**：`DeviceConfig.setWorkspaceCellPadding` 经
  `DimenUtils1X.getDimensionPixelSize` 按屏取 `workspace_cell_padding_top`
  系列资源（外屏 `_fold`=39dp、内屏竖持 `_fold_in`=42.7dp、内屏横持
  `_fold_in_land`=20dp；折叠设备再经 `getWorkspaceCellPaddingTopFoldDevice`
  ——大屏/有搜索栏取上值，外屏无搜索栏取
  `workspace_cell_padding_top_no_search_bar_fold`=56dp）。存入
  `sWorkspaceCellPaddingTop` 后，`getWorkspaceCellPaddingTop(Context)` 是
  唯一读点。Workspace 视图自身在 `drag_layer.xml` 带
  `paddingTop=status_bar_height`，网格行坐标从状态栏线起笔。
- **格子尺寸**：`DeviceProfile.calculateCellSize`：
  格高 = (工作高度 − 行距×(行数−1)) / 行数。网格**精确铺满**到底部内边距
  线（`calcGridSize` 的工作高度 = 屏高 − 状态栏 − 顶部内边距 − 底部内边距）。
- **底部内边距的构成**（`loadScreenSize`）：
  `sWorkspaceCellPaddingBottom = sWorkspaceIndicatorMarginBottom
  + slide_bar_height + slide_bar_margin_top`，其中
  `sWorkspaceIndicatorMarginBottom` = dock（热区）栈高。页面指示器就是
  Workspace 内的 slide bar/seek point 视图（高 `slide_bar_height`，
  `bottomMargin = sWorkspaceIndicatorMarginBottom`，见 `Workspace` 构造）
  ——所以**网格底线到指示器顶的距离恰 = `slide_bar_margin_top`**（同一
  DimenUtils1X 读点：外屏手势导航 40dp/无 24dp、内屏竖持 20dp、内屏横持
  0dp）。底部余量出厂就是充足的，问题不在它。
- **格内内容**：`layout/application.xml` 图标布局填满整格
  （match_parent），`icon_container`（4dp 上内边距 + 图标 + 标题）以
  **顶部对齐**置于格顶，标题之下不留任何填充。

**根因**：格高按"工作高度÷行数"铺满，而内容顶部对齐——格高超出图标内容
高（上内边距 4dp + 图标 60dp + 标题边距 + 文字 ≈ 84-90dp）的余量全部堆在
每格标题下方，末行的堆料直接落在指示器上方——"末行离指示器太远"；顶部
内边距出厂值小——"贴着状态栏"。竖屏工作高度大、余量大，症状明显；横屏
工作高度小、余量小，症状轻微但同向（机主实测确认）。原厂从未调过内屏
竖持形态（原厂内屏桌面只出横屏），这不是模块旋转解锁引入的问题。

**修正：运行时解方程，把图标内容区在 [状态栏线，指示器顶] 区间垂直居中**。
设原厂顶部内边距 `T0`、格高 `h`、手势条上边距 `mt`、图标内容高
`c`、图标上内边距 `e`（首行图标框 = 网格顶 + `e`；末行文字底 = 末格顶 +
`c`；网格几何底线到指示器顶 = `mt`）。上间隙 = `T_bal + e`，下间隙 =
`T0 + h + mt − T_bal − c`（展开时 n·格高+(n−1)·行距 = 工作高度、
(n−1)·(格高+行距) 相消——**行数与行距从方程中完全消掉**）。令两段相等：

```
T_bal = (T0 + h + mt − c − e) / 2
```

- 横竖屏各自的 `T0/h/mt` 实时取值，各自成立；旋转重过 `setCellPaddingTop`
  自动重解，无残留。
- **范围**：横屏竖屏都参与。开发过程反复过两轮：先全方向生效 → 机主
  反馈横屏图标观感异常后一度回退为仅竖屏 → 最终机主确认横屏下移无不可
  接受之处，恢复全方向（观感上的"图标变大"来自构图留白变化，图标像素
  尺寸链路从未被触碰）。
- 不动行距、列数、行数、底部内边距——只动一个标量，工作高度（`calcGridSize`
  用原厂 T0 计算）与行坐标的失配 = T_bal−T0，全部体现在透明格子底部跨过
  指示器带的不可见部分，可见内容恰好均衡。
- **视觉重心偏置**（机主实测反馈）：几何居中后整体观感仍偏上——图标块
  视觉重、下方文字轻，光学居中点低于几何居中点。在解值上加偏置，**按屏
  取值**：内屏 `+8dp`（`VPAD_BIAS_INNER_DP`）、外屏 `+14dp`
  （`VPAD_BIAS_COVER_DP`）——外屏做过真机 A/B：按字面"上间隙=文字→指示
  器"校准的 10dp 反而不如 14dp（视觉锚点是 dock 一侧的留白与图标重心，
  不是指示器圆点），机主观感选定 14。外屏底部搜索栏/dock 区的空档是
  原厂 chrome，不在本旋钮范围。

**图标与文字的间距（两版尝试均已撤下）**：出厂 `icon_title_margin_top`=
**0dp**，标题与图标容器之间只靠文字字形 ascent 撑出视觉空隙（机主反馈
"文字贴着图标太近"）。两版尝试均未通过真机验证：

- **v1 全局 getter**：挂 `LauncherThemeCompatBorderless/Classic
  .getTitleMarginTop` 加 4dp——该 getter 是全局读点，所有应用抽屉、
  文件夹等一切标题界面同步变化，波及面超出桌面图标，撤下；
- **v2 桌面作用域 onMeasure**：挂 `TitleTextView.onMeasure` after，
  祖先链 3 跳内存在 `CellLayout` 才加 4dp，其余界面放行。机制上自洽
  （每次测量仅当边距等于原厂值时写入一次，不累加、无布局循环），但真机
  验证发现**横竖切换数轮后内屏竖屏的修正会丢失**——原厂每次测量都从
  getter 重写边距，重绑定/折叠切换的时序下自愈修正跟不上重写，机主
  决定撤下，标题边距维持原厂 0dp。

若未来重启此需求，候选方向：资源层 dimen replacement
（`icon_title_margin_top`，主题语义正规路径，需在主题 compat 构造前
生效且处理双屏密度差异）、或 hook 条目绑定路径（`ItemIcon` 尺寸更新处）
在重绑定后才写入边距。

**实现**（钩子 20）：`CellLayout.setCellPaddingTop(int)` 是顶部内边距的
**唯一写入口**（构造器 + `onScreenOrientationChanged/onScreenSizeChanged/
onMultiWindowModeChanged` 三条刷新路径全经 `updateCellPaddingTopNotQuickCall`
汇入，无外部调用方），before 改参数即可覆盖全部生命周期。输入全部运行时
读取：`T0`=方法原参数；`h`=本 CellLayout 的 `mCellHeight` 字段（三条刷新
路径都在调用前刚赋新值）；`mt`=`DimenUtils1X.getDimensionPixelSize(ctx,
"slide_bar_margin_top")`（与原厂 B 的构成同函数同上下文，保证一致）；
`c`= `icon_padding_top` + `LauncherIconSizeProvider.getLauncherIconHeight()`
+ `LauncherThemeCompat.getTitleMarginTop()` + 文字 `workspace_icon_text_size`
的 FontMetrics bottom−top；`e`=`icon_padding_top`。

**门控**：开关 `cetus_home_vpad_opt`（默认关，纯观感 opt-in）；分屏
（`DeviceConfig.isInMultiWindowMode()`）与快捷呼叫网格
（`isQuickCallCellLayout()`）回厂；`mCellHeight<=0`（构造器早期路径，网格
未测量）回厂，随后的刷新路径自动补上均衡值；任何读取失败回厂（观感功能
绝不破坏布局）。面板开关属桌面布局项，改动需「重启系统桌面」生效。

**已知近似与遗留注意**：

- `c` 按统一图标行建模：若末行是小部件（跨行/占底格），该页末行底缘与
  模型不符——均衡以"图标行"为参照（与机主描述一致），属预期近似。
- 文字高取 FontMetrics bottom−top（含 includeFontPadding），与原厂
  `calcAllAppsCellSize` 的口径同级近似；主题缩放图标走
  `LauncherIconSizeProvider`/`LauncherThemeCompat` 与原厂同链。
- 若未来桌面版本新增 `setCellPaddingTop` 的独立写入口或拆掉汇点，均衡会
  静默失效（开关无效而非崩溃），按本节重新定位写入口。
