# 变更日志

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)。
版本历史自 v1.6.2 起（更早无记录）；每个版本的完整改动见
[GitHub Releases](https://github.com/kirikryu/MixUnfold/releases)。

## [Unreleased]
- 移除：偶数页补页 / 末尾空白页保护，以及「边距优化关闭时也补足双数页」开关（折叠屏右手可达性遗留）；桌面页数现在完全跟随原厂，模块不补页、不拦截原厂清理。
- 修复：旋转能力解锁使原厂 `setWorkspaceCellPadding` 误选 rotatable 边距资源，竖屏边距被改动；现在竖屏与开关关闭时均恢复原厂边距，仅开关开启且横屏才覆盖为 0px。
- 修复：横屏多页切回竖屏后 `CellScreen` 页宽残留为横屏值，导致第二页叠加在单页上；`Workspace.onLayout` 兜底按当前方向重设页宽。

- 定位：**从折叠屏适配改为普通手机横屏分页**。宽屏判断金标准由屏幕像素宽度
  （`smallestScreenWidthDp >= 600`）/ 折叠状态检测改为**横屏方向**——横放即
  分页，不再限定折叠机型；桌面旋转始终跟随传感器。
- 新增：横屏页面组配置新增「一页」选项（原两页/三页）。
- 变更：横屏一/二/三页边距统一 0px 全铺满、页间无缝；补双数页策略统一为
  「横屏一律不补页」（竖屏保持原样）。
- 修复：横屏同屏多页只有第一页图标可点（hook 当前屏命中判断，同屏每页均可点）；
  两页模式网格宽度按整屏计算导致的页面重叠。
- 移除：**桌面单页布局列数**滑杆与列数强制 hook（2/3/3b/9）。桌面列数完全
  跟随系统原厂，竖屏行为与原厂一致；仅横屏改变同屏页数与边距。配套的小部件
  越界收缩 hook（17/18/19）同步停用。

## [1.9.8] - 2026-12-03

- 新增：**上下留白均衡**（钩子 20/21，开关 `cetus_home_vpad_opt`，**默认关**，
  纳入备份）。原厂桌面整体偏上：状态栏到首行图标太近，末行文字到页面
  指示器却很远——格子高度按"工作高度÷行数"铺满而图标内容在格内顶部
  对齐，格高超出内容的部分全部堆在末行标题下方；竖屏（外屏与内屏竖持）
  余量大症状明显，横屏轻微但同向（机主实测确认；原厂从未调过内屏竖持
  形态）。修正为**运行时解方程**：在 `CellLayout.setCellPaddingTop`（唯一
  写入口）按实时网格解 `T_bal = (T0 + 格高 + 手势条上边距 − 内容高 − 图标
  上内边距)/2 + 视觉偏置`（行数/行距在推导中消去），使「状态栏→首行
  图标」=「末行文字→页面指示器」后按屏加视觉偏置（内屏 8dp / 外屏 14dp——
  图标块视觉重心偏上、文字轻，光学居中低于几何居中；数值均经真机
  A/B 观感选定）；横屏竖屏各自平衡、
  旋转自动重解。图标与文字的间距 +4dp 曾先后以两版实现（全局 getter /
  桌面作用域 `TitleTextView.onMeasure`）尝试，分别因波及面过宽、横竖
  切换后修正丢失而撤下，标题边距维持原厂 0dp（过程与候选方向见
  DESIGN.md §18）。分屏与快捷
  呼叫网格回厂；任何读取失败回厂，不影响布局稳定性。
  根因、推导与已知近似见 DESIGN.md §18

## [1.9.7] - 2026-12-01

- 修复：cetus 重启后，当前屏可能没有应用已保存的旋转锁。首次解锁后
  核对当前屏的锁定模式和角度，不一致时通过原厂旋转设置路径重新应用当前屏
  的设置。模块面板补充了外屏锁定仍未生效时的恢复方法。

## [1.9.6] - 2026-12-01

- 新增：**小米妙享重连修复（MilinkFix）**——iPhone/电脑连接小米妙享桌面
  后断开、再次连接必失败（`requireResource onFailed failCode:-101` →
  `LyraServiceManager: Channel creation failed, reason 15016`）。根因
  （mirror 18.02.01-26.09.10 + mi_connect_service 6.0.456.10，Android 13，
  baksmali 实证）：mirror 建通道前经 `content://com.xiaomi.resource.lock`
  申请通道资源锁，provider 侧 `ResourceLockContentProvider.call` 在
  `getParcelable("resource_call")` 处抛 NPE、catch 后固定返回
  `call_result=100`，mirror 把这个传输层故障同步当成拒绝（provider 抛
  异常重试 500 ms 无响应的码 1 同理）；真实策略性拒绝（如锁被占用，
  203）走异步 ContentObserver 通知，不经过该分支。修复为 hook mirror
  进程内 `n5.b#b`（requireResource 唯一入口）把回调换成动态代理：仅当
  resultCode ∈ {100, 1} 且请求类型为 `res:channel_wlan_only` /
  `res:channel_p2p_only` 时改调**原回调**的 onGranted（grantedType 与
  `r2.n#S()` 的 128/32 对齐，其余类型完全不干预），其余失败码原样透传；
  另备 `p2.M$b#a` 兜底 hook（主目标缺失时启用）。所有分支 try/catch，
  异常时保持原厂流程；模块不写任何原厂状态
- 变更：LSPosed 作用域新增 **小米妙享（`com.xiaomi.mirror`）**——本机
  LSPosed 2.2.1 实测升级后自动套用新增推荐作用域（若未生效，在 LSPosed
  手动勾选即可；不需要妙享修复的用户可不勾，其余功能不受影响）；
  `xposedminversion` 82 → **93**（LSPosed 世代 API，目标框架即
  LSPosed）；**不 hook `mi_connect_service`**（provider 侧缺陷不修，
  只在客户端把"没处理成功"翻译成"成功"，作用面更小）
- 新增：控制面板「小米妙享重连修复」开关（`cetus_home_milink_fix`，
  **默认关，opt-in**——并非所有用户环境都装有新互联组件 mirror，不开启
  就绝不干预 mirror；纳入备份）——hook 命中判断前实时读取，改动即时
  生效、无需重启 mirror 进程，prefs 不可读时也按"关"处理
- 兼容性：混淆名仅对妙享 `18.02.01-26.09.10` 验证；妙享大版本更新后若
  失效，模块静默降级只打日志（logcat 过滤 `MilinkFix`），需按 DESIGN
  §17 的类/方法/字段表重新 baksmali 定位。真机验证（cetus，
  HyperOS V816.0.8.0 / LSPosed Zygisk）：断开重连建链成功
  （`HIT: code=100 → onGranted(res:channel_wlan)` →
  `Channel creation success`），数据正常收发，5 秒空闲自动释放与
  `release_resources` 走完原厂流程；错误码集合与 grantedType 映射已由
  JVM 回归钉住
- 变更（开发）：新增自包含 `MilinkFix`（入口由 `MainHook.handleLoadPackage`
  分发，逻辑与已验证版本逐行一致）；`XposedHelpers` 编译桩补
  `newInstance` / `setObjectField`（运行时 LSPosed 同签名）；新配置键
  `cetus_home_milink_fix` 进 `PrefsKeys.CONFIG_KEYS`（备份白名单，不进
  1.8.x 迁移清单）；`MilinkFixTest` 钉住错误码集合 {100, 1}、
  grantedType 映射、null 结果哨兵与开关键表四条红线；`run-tests.sh`
  编译列表加入 `MilinkFix`/`HookPrefs`/`MixPrefs` 与 Xposed 桩

## [1.9.5] - 2026-11-25

本版为累积更新：自线上 1.9.1 起的 1.9.2、1.9.3 两版改动一并带出。

- 修复：**嵌入双栏应用竖屏转横屏时窗口要等几秒才铺满**（如 IT之家、酷安
  的平行窗口双栏；横转竖一直是 0.2–0.5 秒秒回）。真机 Perfetto 定位
  （2026-11-25）：堵点不在应用、也不在嵌入 organizer，而是原厂
  `WindowManagerServiceImpl.createAppearance` —— 它每次布局都裁剪缓存的
  模糊壁纸位图并逐像素求平均色来定状态栏图标明暗，**全程在窗口管理器
  全局锁内**；调用方每侧只有一个缓存槽且拒绝缓存 -1 结果，两个窗格用不同
  矩形请求时互相顶掉，于是每次 relayout 都重算（实测 91 次 >50 ms、均值
  158 ms、99.9% 纯 CPU，合计 14.4 s / 30 s）。修复为钩住该方法加一层
  （位图, 矩形）有界备忘（`AppearanceMemo`）：纯函数结果逐位复用，连位图
  裁剪都省掉，换壁纸自动失效，不写任何原厂状态、无开关。实测竖→横
  4.32/9.39/10.78/3.92 s → **0.26/0.35 s**，横→竖不变，主线程卡顿
  （`PerfMonitor longMsg`）从每轮 3–12 条降到 0，状态栏与双栏视觉无变化
- 变更（开发）：新增 `AppearanceMemo`（有界备忘纯逻辑）与
  `AppearanceMemoTest`（命中/未命中/负结果缓存/位图失效/容量淘汰），
  `run-tests.sh` 编译列表加入；DESIGN §11 补记根因、Perfetto 证据与排查
  过程中走过的三条弯路（透明栏开关、splitMinWidth、organizer 队列）

## [1.9.3] - 2026-11-24

- 修复：最后一页长按图标呼出快捷菜单列表、松手后，偶数页保护补出的
  末尾空白页会消失（待办清单 #3 第三项）——原厂清页的瞬间桌面往回跳
  一页，配对页被挤出视野。根因：原厂只有一条删页通路（`CellLayout`
  自删 runnable → `Workspace.deleteScreen`），每次拖拽落回动画结束、进出
  编辑模式、桌面装载完成后都会清理末尾空页——原厂只在多选编辑期间才
  保留末尾空页；而 1.8.2 起的否决门只在 `isInNormalEditingMode()` 为真时
  生效，快捷菜单态与普通态都不满足，整个长按过程无人拦截。修复为在
  `deleteScreen` 入口（尚未写库、未动视图）改为**原厂未在拖拽中即
  否决**：拖拽标志在 `endDrag` 开头清零，早于落回动画与其后的清理，而
  原厂拖边建页的删/建都发生在拖拽中，故拖拽期间照旧放行（1.8.2
  "拖边建页失效"的教训不变）。受保护的仅限**前一页有内容**的末尾空白页
  （即补页会补出的形状），两页连续空白照旧由原厂清理。编辑模式的原
  否决原样保留。`removeScreen`
  入口不扩展（数据库行已删，否决只会留下孤儿页视图）
- 变更：补页与保护改为**共用「外侧边距优化」开关**——补页存在的理由
  就是反向对齐需要成对页，关闭边距优化即恢复原厂分页、不补页也不拦截。
  这修掉了一处 1.6.2 起就有的偏差：此前保护看该开关、补页不看（真机
  实测 1.9.2 在开关关闭时仍 `even-pages: appended 1`）
- 新增：「**边距优化关闭时也补足双数页**」选项（默认关）——不优化边距
  但希望页数成对的用户可单独开启，开启后配对空白页同样受保护。横屏
  三页模式在一切组合下都不补页（该模式吸附单位是 3，补偶数没有意义，
  且会与三页吸附钩子冲突）
- 修复：重启桌面后奇数页数不补页、要等下次回桌面才补（钩子 11c）——
  原先所有补页触发点都落在装载期间，此时 `CellLayout` 还是空的、末页
  被误判为"末尾空白页"而跳过；现挂 `Launcher.finishLoading`（原厂自己
  的末页清理也在那里）在页数最终确定后补检查
- 变更（开发）：新增 `PageParity`（策略门 + 否决时机门 + 几何门的纯
  逻辑）与 `PageParityTest`（三开关组合矩阵、末页/非末页/有内容页/
  连续空白页、三页吸附单位、长按快捷菜单、拖边建页与装载期补页序列）；
  `run-tests.sh` 编译列表加入 `PageParity`；新配置键
  `cetushome_always_pad` 纳入备份（`PrefsKeys.CONFIG_KEYS`，与旧键分开，
  不进 1.8.x 迁移清单）。原厂删页通路经 `RELEASE-4.39.12.6887` 反编译
  与设备 APK dexdump 复核（DESIGN §12 根因三）
- 真机验证（cetus，横屏双页、8 页且末页为配对空白页，「外侧边距
  优化」开启）：1.9.2 复现——松手后 147 ms 原厂清掉配对页、13 ms 后
  模块补回，但桌面已回跳一页；1.9.3 下长按呼出快捷菜单并松手、关闭
  菜单、桌面重启三处的原厂清理均被否决，视图不再跳动；竖屏双页下
  结果相同；「边距优化关 + 补页选项关」重启后停在原厂页数、模块零
  干预；「边距优化关 + 补页选项开」重启后装载完成即补成双数、配对页
  受保护；「边距优化开」重启后同样在装载完成即补页（11c 修复前要等
  下一次回桌面）
- 真机回归（1.9.3）：图标拖拽 9 次，状态流转 `7 → 17 → 9 → 7` 完整、
  拖拽中无否决；编辑模式进出的清理被否决、页列表不变；末页有内容时
  拖边新建页照常可用（原厂建页不受影响），拖回图标时配对空白页、
  非末尾空白页、奇数页数下的末尾空白页三种情形的取舍均符合设计
  （详见 DESIGN §12）
- 已知行为（非本版引入，A/B 实测 1.9.2 相同）：在最后一组进出编辑
  模式后视图停在前一组——原厂退出编辑时的落点规则（推测以末个有
  内容的页为基准），与删页无关；左滑一次即回到配对空白页

## [1.9.2] - 2026-11-23

- 修复：系统设置里关闭微信"平行视窗"后，横屏下打开公众号文章会自动转回
  竖屏、需重新横置设备才恢复。真机定性（2026-11-22）：引擎的写点中和只
  覆盖构造期 manifest 声明的方向，运行期 `setRequestedOrientation`
  请求原样站立；E1b 又只认嵌入窗格，纯全屏记录两头落空。修复为**读点
  竖屏钉普适掩码**（E2 `ActivityRecord.getOrientation` / E3
  `getRequestedConfigurationOrientation`，legacy W2/W3 同目标点的新语义）：
  展开内屏上应用强制的竖屏钉（PORTRAIT/NOSENSOR/SENSOR_PORTRAIT/
  REVERSE_PORTRAIT）在读点改答"跟随旋转"——形态无关、零改写、排除清单
  变更瞬间回原厂；USER/LOCKED（用户旋转锁意愿）与显式横屏请求全部放行，
  视频全屏按钮/横屏游戏行为不变；系统分屏/小窗/PIP 保持原厂（机主确认）。
- 变更（开发）：新增 `OrientationPolicy`（竖屏钉判定 + 形态范围纯逻辑，
  JVM 回归 `OrientationPolicyTest`）；DESIGN §11 修正两处 1.9.0 时代的
  反编译推断——E1b 命中谓词实际只有 `isEmbedded()`（微信 magic-window
  窗格 windowingMode 从不为 101）、引擎模式并无还原路径
  （`restoreStockOrientation` 调用点全在未注册的 legacy W2/W3）；
  补记 2026-11-22 侦察证据（设置应用 Inner/Outer 签名对照组、微信任务
  TaskFragment 结构、"排除后无请求记录仍跟随"边界）。
- 已知边界：从未发过方向请求的应用（如微信聊天主窗格）跟随的是被引擎
  放开的显示旋转，排除清单对它们无感（"排除=原厂"仅在"原厂=请求站立"
  意义下成立）；要不要为排除应用主动加钉属后续产品决策。
- 已知未修复：最后一页长按呼出快捷菜单时，偶数页保护补出的末尾空白页
  会消失（待办清单 #3 第三项）。本版未动桌面侧钩子，该问题计划下个
  小版本处理。

## [1.9.1] - 2026-11-06

- 新增：设置备份（导入/导出）——控制面板底部「备份与恢复」可把全部
  配置导出为文本备份文件（SAF 自选位置，无需存储权限），卸载重装/换机
  前先导出、装回后导入。备份文件按不可信输入处理（`BackupCodec`：结构
  校验 + 键白名单 + int 类型/范围校验，排除清单写入时再过
  `ExcludeCodec`），导入只覆盖备份中出现的项；旋转与排除清单导入后
  ≤0.5 秒生效，桌面布局项需重启系统桌面。不涉及任何钩子改动。
- 变更（开发）：新增 `BackupCodec`（行式备份格式 v1 纯编解码，
  `java.util` 实现、零 Android 依赖）与 `BackupCodecTest`（round trip、
  结构拒绝、逐键丢弃、范围边界），`PrefsKeys` 新增 `validInt` 导入范围
  守卫与 `MODULE_PKG` 常量；`run-tests.sh` 编译列表加入 `BackupCodec`。
  真机验证（MIUI 文件选择器导出/导入、卸载重装→恢复全流程）待做。

## [1.9.0] - 2026-11-05

- 安全修复：配置存储从 `Settings.System` 迁移到模块私有
  `SharedPreferences("mixunfold_prefs")`，从结构上消除 Mimosa 反复报告的
  跨文件污点链（`finding:5ed4ef6ce64178f2ca8f9225`：旧配置键对持
  `WRITE_SETTINGS` 的第三方应用可写，模块未获授权时经
  `SettingsWriter → RootWriter.exec("su")` 回退写入）。1.9.0 起模块 app
  是唯一写方（`MixPrefs`，`commit()` 同步落盘），launcher / SystemUI /
  system_server 只经 classic `XSharedPreferences` 只读（`HookPrefs`）；
  删除 `RootWriter`、`shellQuote`、`settingShellLine` 与
  `WRITE_SETTINGS` 声明，配置写入不再需要权限或 root。`ExcludeCodec`
  保留为迁移值/备份恢复值的输入校验，旧键只读回落、不再写回。
- 变更：升级兼容——覆盖安装首次打开 app 时把 1.8.x 的 8 个旧键快照进私有
  存储（`contains` 判定缺失键，不用默认值比较；缺失项写默认值，排除清单
  过白名单）。升级后尚未打开 app 时钩子只读回落旧键，行为与 1.8.4 一致；
  卸载重装以默认值工作（`firstInstallTime == lastUpdateTime` 判为非升级，
  旧键被忽略）。只清除应用数据（不卸载）可能重新导入旧键，属已知边界。
- 变更：即时性——`cetus_free_rot` / `cetus_free_rot_exclude` 在
  system_server 内 500ms 去抖 `reload()` 兜底，LSPosed 文件 watcher
  （`xposedsharedprefswatcher` 元数据）可用时置 dirty 跳过等待；真机
  （LSPosed 2.2.1）实测监听器注册成功、总开关关/开切换 `free-rot config
  reloaded` 即时出现、无需重启。列数/页数/边距/锁屏开关仍按原语义重启
  桌面/SystemUI 生效。
- 变更：跨进程读取实测——classic `XSharedPreferences` 直读
  `/data/data` 被 SELinux 拦截（hook 进程 `contains()` 恒 false），
  改用 LSPosed 新 XSharedPreferences（清单 `xposedsharedprefs` 元数据 +
  String 构造器，lspd root 守护读取，不依赖 prefs 文件世界可读位）；
  app 侧 `MODE_WORLD_READABLE` 被拒（探测一次后缓存、回落
  MODE_PRIVATE，无害）。launcher / SystemUI / system_server 三进程实测
  `readable=true`、`source=prefs`。
- 变更：安装通道——`adb install`（流式）产生的 APK 路径在本机
  LSPosed 2.2.1 守护开机扫描时报 ENOENT、system_server 静默不注入
  （未改动 1.8.4 基线对照复现，非本版回归）；处置为 `adb push` 后设备
  本地 `pm install -r` 再重启（设计文档第 10/15 节），实测恢复三进程
  注入。
- 变更：README 的 `adb shell settings put system cetus_*` 命令不再生效，
  配置只通过控制面板修改；控制面板移除「授予修改系统设置」入口与相关
  文案，写入失败提示改为检查应用存储空间。排除计数改用 `ExcludeCodec`，
  与实际生效清单一致。卸载重装配置归零、覆盖升级保留。
- 变更（开发）：新增 `PrefsKeys`（键/默认值唯一表）、`PrefsMigration`
  （contains 语义纯逻辑）、`MixPrefs`（app 写入 + 旧键迁移）、
  `HookPrefs`（只读 XSP 桥）与 `XSharedPreferences` 编译期 stub；
  `tools/run-tests.sh` 改为编译 `ExcludeCodec` / `PrefsKeys` /
  `PrefsMigration` / `WidgetSpan`，新增 `PrefsMigrationTest`（20 项），
  删除 shell 引号用例，全套 55 项。控制面板「重启系统桌面」保留原有
  `su` + 固定命令（全仓库唯一 exec，无配置值流入；取舍见设计文档第 15 节）。
- 安全验证：Mimosa deep 复扫（真机验证后终态）
  `scan-2026-11-05T08-12-48.840Z-17944a7abb92`（Seal
  `sha256:50ac27a5…f3f74dd0ea`）：**0 findings**，1.8.4 的唯一跨文件污点
  finding 消失；依赖风险 0。
- 已知行为：锁屏开关在首次解锁前（direct boot 窗口）按默认开处理——
  credential-protected prefs 在该窗口不可读，与 1.8.4 默认值一致；
  device-protected 存储路径已实现（`MixPrefs.USE_DEVICE_PROTECTED`
  常量）未默认启用。第二空间（多用户）路径已实现、未实测。

## [1.8.4] - 2026-11-05

- 修复：三列（及以下）列数模式下的小部件三类异常——① 原厂 4 列网格
  放置的 2x4 不显示：越界条目（`cellX+spanX` 超过列数）在
  `CellLayout.updateCellOccupiedMarks` 直写占用数组时抛越界异常，被
  `Launcher.bindAppWidget` 静默吞掉，条目从未上屏（数据库行完好）；②
  新加 2x3 偶发不显示：4 列坐标里合法的落点（cellX≥1）收窄后越界，
  同一异常路径；③ 日历"临近日程"等**添加不了**：MIUI 小部件选择器的
  `createItemInfo` 在"当前列数==最小列数"时用选择器 bundle 的原厂网格
  标注 span 覆盖像素映射结果，模块把最小列数钉到设置值使该门恒真，
  4 列标注的 spanX=4 被 `Workspace.acceptDrop` 直接拒绝放置。修复为
  两个装载/添加单点钳制：`ItemInfo.load` after（全部五类条目共用的解析
  汇流点，`spanX→列数` 上限、`cellX` 左移入界，**不写回数据库**，列数
  调回重启即恢复原尺寸）+ `MIUIWidgetCompat.createItemInfo` after
  （`spanX` 钳制，覆盖选择器拖出/预备/替换三个调用方）；MIUI 原生
  gadget/maml 与 Android 原生小部件一并覆盖（设计文档第 14 节，含
  4.39.12 反编译行号证据）；④ 长按「更换小部件」选择新部件**不生效**
  （4 列正常、<4 列均触发）：`MIUIWidgetReplaceHandler.canReplace` 要求
  旧部件运行时 span ≥ 新部件的原厂网格标注 span，收窄网格下 3≥4 恒假、
  在移除旧部件之前无声 abort——修复为标注值超出当前列数时折算到当前
  网格再比（钩子 19），不超界情形原厂语义逐位保留；新增 `WidgetSpan`
  纯函数与 21 项 JVM 回归（`tools/run-tests.sh` 全套 39 项）
- 变更（开发）：`tools/run-tests.sh` 加固——javac 改 `--release 8`（原先
  `-source/-target 8` 可链接 Java 9+ API，本地绿但 Android Java 8 运行时
  `NoSuchMethodError` 的假绿，实测 `List.of` 旧配置可编过、新配置正确
  拒绝）；统一 `-encoding UTF-8`；测试类自动发现（新增 `*Test.java` 无需
  改脚本）；失败也跑完全部测试再统一退出；`android.util.Log` shim 补全
  公开签名（新日志调用不再以 `NoSuchMethodError` 崩测试）；仓库根软链
  守卫（`rm -rf` 只可能在仓库根内执行）+ JDK/android.jar 缺失时人话报错；
  产物目录 `build/tests` → `build/jvm-tests`

## [1.8.3] - 2026-11-04

- 安全修复：排除清单解析与 root shell 写入注入加固（Mimosa 深度扫描
  `scan-2026-11-04T13-06-48.048Z-2c5dbccc5a50`，medium「疑似跨文件污点」
  经专家复核裁决为 confirmed 条件命令注入链）：`Settings.System` 键对持
  `WRITE_SETTINGS` 的第三方应用可写，毒化的 `cetus_free_rot_exclude`
  存量值经排除选择器回读重组后曾原样拼入常驻 su shell 的单引号包裹，
  单引号可闭合逃逸执行任意命令。现 parse / join / 写入三层均按
  `^[A-Za-z0-9_.]+$` 白名单过滤非法段（丢弃并记 logcat；新增公共
  `ExcludeCodec`，AppPickerActivity 与 MainHook.readExclude 统一接入）；
  su shell 命令行的键值统一经 POSIX 单引号转义（`RootWriter.shellQuote`），
  传入字符串无法闭合引号（su 的 stdin 必经 shell 解析，参数数组无法消除
  该层，故在 sink 转义兜底）。新增 `tools/run-tests.sh` JVM 回归测试
  （合法包名保留、注入段丢弃、引号文法不可闭合校验，15 项全过）
- 变更：Release 资产 APK 文件名中 versionCode 改用下划线接在
  versionName 后（如 `MixUnfold-v1.8.2_23-release.apk`，KernelSu 同款
  `v{versionName}_{versionCode}` 风格）；此前点连接的 `v1.8.2.23` 易被
  误读为四段版本号。本地 `./build.sh` 产物路径不变

## [1.8.2] - 2026-11-04

- 修复：桌面偶发**一次多出两页空白页**（如 3 页内容变 5 页）——补页钩子
  的 `insertNewScreen` 会触发原厂 `reorderScreens` 回调并同步内联重入
  补页逻辑，重入时新页尚未计入页数、仍读到奇数，于是再补一页（单次
  事件 +2）；另修同族"横屏三页模式误补 1 页且原厂清理不掉"：补页/补页
  保护以 app 上下文的方向判定"两页配对/三页免补"，该上下文在折叠切换后
  残留旧方向（第 8 节外屏误旋转的同一过期源）。现补页加重入锁、
  `reorderScreens` 触发改为 post 延迟；补页检查补挂到 `onConfigurationChanged`
  （Launcher 自消化旋转不触发 onResume，此前"横屏变奇数页 → 转竖屏"后不补页、
  要等锁屏解锁）；页数为奇且末页**有内容**时才补空白页，末尾空白页
  **一律不动**——原厂拖边建页的预备页（图标尚在拖拽中）与用户在编辑
  模式刚添加的空页曾被当作垃圾删掉，导致普通模式拖图标到末页右缘
  不弹新页、编辑模式加的页被删；偶数页保护否决门收窄到**仅编辑模式**
  生效（普通模式的末页移除属于原厂拖边建页自身流程，拦截会弄死
  手势）；全部方向/模式判定
  （边距/对齐模数/页宽/三页工作宽/三页吸附/补页/补页保护，共 9 处）
  统一改读实时桌面 Activity 的 configuration
- 已知行为：拖动图标新增页面使总页数变为奇数时，末尾的配对空白页
  **不会立即出现**——偶数页策略的触发点是锁屏解锁、旋转/折叠、离开
  桌面再返回，拖拽建页本身不触发；做一次上述操作空白页即补上
  （见 [FAQ](docs/faq.md#拖动图标新增页面后末尾空白页未立即出现)）
- 变更：Release 资产 APK 文件名带版本号（如
  `MixUnfold-v1.8.2.23-release.apk`，取自 AndroidManifest 的
  versionName/versionCode），避免 Release 页面跨版本出现多个同名
  `MixUnfold.apk`；本地 `./build.sh` 产物路径不变

## [1.8.1] - 2026-11-02

- 修复：MIUI 平行窗口应用内运行期方向请求（公众号文章页、详情页等
  `setRequestedOrientation` 竖屏锁定页）未被中和，把整个应用与显示钉死
  竖屏——引擎对多窗口记录的写点豁免是原生行为，未指定方向的记录此前只是
  巧合地跟随自由显示旋转。新增 E1 钩子双路桥接（通用机制，非单应用特例）：
  E1a 打开嵌入控制器读点的编译期旋转开关（cetus
  `config_embedded_activity_rotate=false`，惠及规则内嵌入应用）；E1b 对
  平行窗口记录（嵌入 TaskFragment 或 magic-window 窗口模式）中和运行期
  方向请求（legacy W1 的引擎模式孪生：总开关/排除清单/折叠态/size-compat
  门控与即时还原全部沿用，写点双写消除竖屏闪帧）
- 修复：排除应用选择器不显示新安装的应用——应用列表此前仅在页面创建时
  加载一次，选择器驻留后台期间新装的应用不会出现；现改为每次回到页面
  重新查询，并在页面存续期间监听安装/替换/卸载广播实时刷新；列表为空时
  提示检查「读取应用列表」权限
- 修复：排除应用选择器勾选/取消勾选不生效——root 兜底写入是异步落库
  （su 启动 + `settings` CLI），而写后立即回读只隔约 1ms，读到的一直是
  旧值，导致每次勾选都被判定"写入未生效"而回退；现改为轮询回读（直写
  路径同步落库不受影响），失败重试一次，且仅以最新一次写入的校验为准
- 修复：root 兜底写入未对值加引号——排除清单是分号分隔的包名列表，
  `;` 会被 sh 当作命令分隔符，多选时只有第一个包名被存入，其余被当作
  独立命令执行失败；现对 shell 值统一加单引号

## [1.8.0] - 2026-10-31

- 新增：内屏自由旋转（作用域新增 **系统框架**）——内屏展开时所有应用
  跟随系统自动旋转（含原生锁定方向的应用）。system_server 侧最终采用
  **引擎模式**：点亮休眠的 MIUI 折叠横屏引擎（`MiuiOrientationImpl`，
  写点中和 + 内外屏旋转设置原生分离 + 外屏默认锁竖屏/视频全屏放行），
  并将排除清单桥接为引擎按包允许表；手写钩子 W1–W5 保留为引擎不可用
  时的回退
- 新增：排除应用选择器（设置页整页可滚动、搜索过滤、勾选即时生效）与
  总开关「内屏自由旋转」
- 新增：配置项 `cetus_free_rot`、`cetus_free_rot_exclude`
- 已知代价：已参与旋转的应用运行期方向请求（播放器全屏、游戏切横屏）
  被吸收为跟随旋转，转回手持方向即可；相机与嵌入类应用始终排除
- 优化：登记时同步中和方向请求（引擎等效行为），消除"先竖屏闪一帧再横屏"
- 修复：启动预览窗按 `info.screenOrientation` 渲染导致的残留闪帧（W1 现双写
  `info` 与请求参数，等同引擎 case-1）；总开关关闭/排除清单时把已中和记录
  还原为原厂方向请求
- 新增：合盖强制竖屏（W4 显示级旋转锁）——cetus 原厂无生效的外屏锁定机制，
  自由旋转类应用合盖后会转横；现按"内屏自由、外屏锁定"实现
- 变更：嵌入/平行窗口应用跟随旋转（先前嵌入崩溃记录经机主更正为第三方
  模块配置冲突所致，撤销该排除）
- 优化：设置页搜索框紧贴应用列表，桌面布局区移至列表尾部
- 修复：冷启动残留竖屏闪帧（任务快照启动窗渲染竖屏截图所致，快照与
  `info` 无关；旋转不匹配的快照启动窗一律跳过，W5）
- 新增：合盖强制竖屏（W4 显示级旋转锁）——cetus 原厂无生效的外屏锁定机制，
  自由旋转类应用合盖后会转横；现按"内屏自由、外屏锁定"实现；显式横屏
  请求（视频全屏）放行
- 变更：MIUI 平行窗口（嵌入）应用跟随旋转（先前嵌入崩溃记录经机主更正为
  第三方模块配置冲突所致，撤销该排除；分屏/小窗仍保持原厂）
- 优化：排除应用列表拆分为二级界面，主页面收纳为单屏结构
- 优化：折叠判定叠加 ROM 全局折叠态查询，杜绝合盖切换期竞态改写

## [1.7.0] - 2026-10-31

- 新增：内屏展开态锁屏允许横竖旋转（新增作用域 **系统界面**，总开关
  「锁屏允许横屏」默认开）
- 新增：配置项 `cetus_home_lockscreen_rot`
- UI：配置页文字颜色改为主题自适应

## [1.6.5] - 2026-10-30

- 修复：配置页浅色背景文字不可读（文字颜色主题自适应 + WCAG AA 对比度保底）

## [1.6.4] - 2026-10-30

- 修复：折叠态实时判定与方向请求重发，修复外屏误旋转 / 内屏旋转失效
- 构建：签名与构建配置通用化（`signing.properties`、标准 debug 签名、
  CI Secrets 注入）；输出目录缺失时自动创建，修复干净克隆构建失败
- CI：校验值迁出 Release 正文，改随附件 `SHA256SUMS.txt` 分发；
  新增 gitleaks 全历史密钥扫描与 pre-commit 防线

## [1.6.2] - 2026-10-30（初始发布，Pre-release）

- 旋转解锁：展开内屏后桌面跟随系统横竖旋转
- 统一网格 + 外侧边距独立可调
- 两页反向对齐：页缝两侧列距一致
- 横屏三页模式（可选）
- 控制面板：滑杆调参 + 一键重启桌面

[1.8.1]: https://github.com/kirikryu/MixUnfold/compare/v1.8.0...v1.8.1
[1.8.0]: https://github.com/kirikryu/MixUnfold/compare/v1.7.0...v1.8.0
[1.7.0]: https://github.com/kirikryu/MixUnfold/compare/v1.6.5...v1.7.0
[1.6.5]: https://github.com/kirikryu/MixUnfold/compare/v1.6.4...v1.6.5
[1.6.4]: https://github.com/kirikryu/MixUnfold/compare/v1.6.2...v1.6.4
[1.6.2]: https://github.com/kirikryu/MixUnfold/releases/tag/v1.6.2
