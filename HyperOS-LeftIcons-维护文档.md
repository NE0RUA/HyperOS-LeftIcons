# HyperOS 状态栏图标左移模块 — 维护文档

适用版本：v1.0.5（versionCode 6）及后续开发
目标环境：小米 15 · HyperOS 4.0.4.0 · Android 17 · SukiSU 40994-5 · LSPosed 2.2.2
目标进程：`com.android.systemui`（唯一作用域）
包名：`io.github.hyperos.lefticons`（独立包名，可与 Pengeek 共存）

---

## 1. 项目结构

```
hyperos-left-icons/
├── app/build.gradle                 # 版本号、签名配置（keystore 路径硬编码为沙箱路径）
├── app/src/main/AndroidManifest.xml # Xposed 模块声明（libxposed API 101）
└── app/src/main/java/io/github/hyperos/lefticons/
    ├── LeftIconsModule.java         # 模块入口：onModuleLoaded / onPackageReady
    ├── Prefs.java                   # 偏好键、默认值、图标 slot 列表（SLOTS 数组）
    ├── MainActivity.java            # 设置 UI（纯代码构建，无 XML 布局），本地→远端偏好同步
    ├── LeftIconsHook.java           # 全部 SystemUI Hook 逻辑（第 1~8 节，见下文）
    └── ReflectHook.java             # 反射/Hook 工具层 + 日志 + 运行时诊断 dump
```

依赖：`io.github.libxposed:api:101.0.1`（compileOnly）、`io.github.libxposed:service:101.0.0`（implementation，用于 App 内 XposedServiceHelper 同步 RemotePreferences）。

## 2. 构建 / 签名 / 打包

沙箱环境：JDK 21 · Gradle 8.14.4 · AGP 8.13.2 · compileSdk 36（minSdk/targetSdk 35）。

```bash
cd <project-dir>
./gradlew assembleRelease --no-daemon
# 输出: app/build/outputs/apk/release/HyperOS-LeftIcons-<versionName>.apk

<android-sdk>/build-tools/36.0.0/apksigner verify --print-certs <apk>
```

签名：通过外部 `keystore.properties` 提供发布证书配置（私钥与密码不入库）。**换机器开发时需同步改 `src/app/build.gradle` 里的 `keystorePropertiesFile` 路径。必须沿用同一证书，否则用户无法覆盖安装。**

交付打包（手机 App 多文件下载会报 400，必须单 zip）：

```bash
cd <deliver-dir>
zip -qj HyperOS-LeftIcons-<ver>-all.zip <apk> <src.zip> <更新说明.txt>
```

每次发版递增 versionCode + versionName（build.gradle defaultConfig）。

## 3. 运行流程

```
LSPosed 加载模块
 → LeftIconsModule.onModuleLoaded   记录 processName，绑定 ReflectHook.moduleInst
 → onPackageReady(com.android.systemui, isFirstPackage)
    → getRemotePreferences("left_icons_prefs")   # App 内改动经 XposedService 实时写入
    → Prefs.readEnabled / readDebug / readNative / readPlain / readLeftSlots
    → LeftIconsHook.install(cl, leftSlots, nativeMode, plainMode)
```

App 侧：MainActivity 写 localPrefs，服务绑定后 `syncLocalToRemote` 全量同步到 RemotePreferences。
**改任何开关后需重启 SystemUI（LSPosed 内重启作用域或 `kill $(pidof com.android.systemui)`）才生效。**
**覆盖安装 APK 后必须重启手机**：LSPosed 守护进程可能缓存旧 APK 路径导致模块根本不加载（真机证实）。

## 4. 偏好键语义（Prefs.java）

| 键 | 默认 | 语义 |
|---|---|---|
| `enabled` | true | 总开关，false 时 install 直接不执行 |
| `debug_log` | true | 门控 `ReflectHook.logD`（诊断/热路径日志） |
| `native_compat_v2` | false | true = 关闭第 5/6 节实验性几何 Hook。**动画接线不受它控制，永远执行**。旧键 `native_compat` 已废弃（v1.0.1 语义错误，故换键名） |
| `plain_layout` | true | v1.0.5 新增。true = 第 8 节 iOS 式并排布局接管 onMeasure/onLayout，同时停用第 6 节 |
| `slot_<name>` | 见 SLOTS | 每个图标独立开关；volume/location/zen 默认开 |

注意：`ensureDefaults` 只在 `enabled` 键不存在时写默认值；老用户升级后新键不存在，靠 read* 的默认值兜底（`readPlain` 缺省 true）。新增键时保持这个模式。

## 5. LeftIconsHook 各节详解（按 install 内编号）

所有 Hook 均通过 ReflectHook 的 `hookMethodSilently / hookAllMethodsSilently / hookConstructorSilently`（找不到类/方法只记日志不崩溃）。容器识别统一靠 `tag = "leftIconsContainer"`，**绝不影响原生右侧容器**。

### 第 1 节：slot 名单与 blocklist 初始化
- Hook `com.android.systemui.statusbar.dagger.CentralSurfacesDependenciesModule_ProvideStatusBarIconListFactory.provideStatusBarIconList`（after）。
  - HyperOS 4 / Android 17 在 `statusbar.dagger` 包；`statusbar.phone` 是 Android 16 前的旧位置，保留为 fallback；再兜底 hook `StatusBarIconList(String[])` 构造器。
- 从返回的 IconList.mSlots 取全部 slot 名，然后 `updateBlockLists`：
  - 选中 slot → 加入 `MiuiIconManagerUtils.RIGHT_BLOCK_LIST`（右侧不再显示）；
  - 未选中 slot → 加入 `leftBlockList`（左侧容器不显示）。
  - `keyguardRightBlockList` 保存原始右侧名单，供第 7 节锁屏恢复。

### 第 2 节：动态 slot 守卫
- Hook `StatusBarIconList.findOrInsertSlot(String)`（after）：运行期新出现的未选中 slot 动态补进 leftBlockList、各 holder 的 `DarkIconManager.mBlockList` 和容器 `ignoredSlots`。

### 第 2b 节：图标变更诊断
- Hook `StatusBarIconControllerImpl.setIcon` 全部重载（`(CharSequence,String,int)` 和 `(String,StatusBarIconHolder)`；**removeIcon 方法不存在**）。debug 开启时输出 `[icon]` 并触发 postStateDump。

### 第 3 节：Dagger DI 捕获（核心难点）
- HyperOS 4 的状态栏是 Compose：`StatusBarRootKt` 的内容 lambda（`com.android.systemui.statusbar.pipeline.shared.ui.composable.StatusBarRootKt$$ExternalSyntheticLambdaN`，N=0..9 遍历）捕获了 DI 对象。
- 策略：按**字段类型名**匹配（lambda 字段名 f$0/f$1 不稳定）：`StatusBarIconController` / `DarkIconDispatcher` / `SwitchingProvider`（DarkIconManager 工厂）。见 `captureDiFromFields`。
- 真机证实：Lambda3.invoke(Object) 与 Lambda5.invoke(Object,Object) 均命中；工厂类为 `DaggerReferenceGlobalRootComponent$ReferenceSysUIDisplaySubcomponentImpl$SwitchingProvider$37`。
- 该 lambda 返回状态栏 FrameLayout，其 after-hook 即容器挂载点（此时 bind 已执行完）。
- 备用捕获：旧版 `StatusBarRootKt.StatusBarRoot` 参数扫描、`HomeStatusBarIconBlockListBinder.bind` 第 4 参。
- DarkIconManager 创建：反射工厂的 3 参方法 `(LinearLayout, StatusBarLocation, DarkIconDispatcher) → DarkIconManager`，传 `StatusBarLocation.HOME`。

### 第 4 节：生命周期
- `HomeStatusBarViewBinderImpl.bind(PhoneStatusBarView, ...)` after：捕获 `mInjector`；DI 就绪时兜底挂载（首挂靠第 3 节 lambda）。
- `HomeStatusBarViewBinderInjector.onUnbind` → `teardownLeftIcons`：注销岛监听、removeIconGroup、移除容器，防重复挂载。
- `hideEndSideContent / showEndSideContent` → `syncLeftContainerVisibility`：控制面板展开（`mControlPanelExpand`）时跳过，否则同步容器可见性。
- `MiuiPhoneStatusBarView.onAttachedToWindow`：重设反转 LayoutDirection + 重接 animatorController + `updateLayoutFrom(0)`。

### setupLeftIconsForHome（挂载流程，顺序敏感）
1. teardown 旧实例 / 清孤儿容器。
2. new `MiuiStatusIconContainer(Context)`，tag、HORIZONTAL、CENTER_VERTICAL、clip 关闭。
3. **LayoutDirection 反转**（系统 LTR → 容器 RTL），使图标锚在时钟旁、向屏幕中心生长。
4. WRAP_CONTENT × MATCH_PARENT，插入 `mStatusBarLeftContainer`（fallback：`mDripStatusBarNotificationIconArea` 的父 LinearLayout）。
5. **接线必须在 addIconGroup 之前**：`setNeedLimitIcon(false)` → `setAnimatorController` → `updateLayoutFrom(0)` → `setIslandController(ctrl, 0)` → `setIgnoredSlots(leftBlockList)`。
   （v1.0.1 教训：跳过接线 = 丢失原生 Folme 出现/消失动画，真机证实。**任何模式下接线都不可省。**）
6. 创建 DarkIconManager，**先填 mBlockList 再 `iconController.addIconGroup`**，否则 30 个 slot 全部 inflate 进左容器。

### 第 5 节：超级岛宽度镜像（nativeCompat=false 时生效，plain 模式也依赖它）
- Hook `IslandMonitor$RealContainerIslandMonitor.updateContainerSize(Rect, boolean, boolean)` before + returnAndSkip，仅处理 tagged 容器。
- 镜像原生公式算可用宽：LTR 系统 `newWidth = (loc[0]+containerW) - (islandRect.left - pad) - tx`；RTL 镜像。
- **关键 clamp（v1.0.4 真机修复）：`newWidth <= 0 → -1`**。不重叠时公式得负值（如 -72），直接应用会把容器压成 0 → 图标全空白。-1 = 无约束，与原生语义一致。
- 变化时 `setIslandWidth` + `islandWidthChanged=true` + `islandAnimate` + requestLayout。

### 第 6 节：旧几何修正（仅 `!nativeCompat && !plainLayout`，即 v1.0.0 实验模式）
- `NewStatusIconState.correctTranslationX(int, View)`：反转方向下的 Folme 位移补偿（`MiuiStatusBarFolmeViewState.resetToTranslationX`）。
- `MiuiStatusIconContainer.onLayout` before：置 `batteryChanged=true` 保证 MOVE 过渡。
- plain 模式下这两处必须停用（新布局自己摆位）。

### 第 7 节：锁屏右侧恢复
- `KeyguardStatusBarViewController.onViewAttached`：把 `mTintedIconManager.mBlockList` 恢复为原始右侧名单并 `refreshIconGroup`，避免锁屏右侧图标被误屏蔽。

### 第 8 节：iOS 式并排布局（v1.0.5 核心，plainLayout=true 默认开）
- Hook `MiuiStatusIconContainer.onMeasure(int,int)` 与 `onLayout(boolean,int,int,int,int)`，before + returnAndSkip，仅 tagged 容器。
- onMeasure：选中且非 GONE 子 View 用 `UNSPECIFIED` 宽 + `getChildMeasureSpec` 高测量；其余测 EXACTLY 0；总宽 = padding + Σ measuredWidth，`View.resolveSize` 后被 `islandWidth>0` cap；反射调 `setMeasuredDimension`。
- onLayout：按容器 LayoutDirection（已反转）从时钟侧向中心逐个摆放，垂直居中；超出岛 cap 或未选中的子 View `layout(0,0,0,0)`。
- slot 判定 `isLeftSlotChild`：`getSlot()` → `mSlot` 字段 → `slot` 字段，依次尝试（覆盖 StatusBarIconView / ModernStatusBar*View / Compose 图标 View）。
- 岛宽读取 `getIslandWidthFor`：容器 `_islandMonitor` → `getIslandWidth()`。
- 诊断标签 `[plain]`：`onMeasure shown=N total=... islandW=... -> WxH`、`onLayout w=... cap=... rtl=... laid=N`。

## 6. 真机已证实的关键事实（改动前必读）

### MiuiStatusIconContainer 运行时结构（诊断 dump 证实）
- 继承 `com.android.keyguard.AlphaOptimizedLinearLayout`。
- 字段：`_islandMonitor` `_layoutFrom` `_realIconsWidth` `animatable` `animatorController` `batteryChanged` `configuration` `dotPadding=10` `iconDotFrameWidth=78` `iconSpacing=6500` `ignoredSlots` `initTime` `isAodAnimate` `islandAnimate` `islandWidthChanged` `layoutStates` `limitIcon` `maxSize` `measureViews` `needsUnderflow` `reload` `screenType` `underflowWidth=63`。
- 方法：`setNeedLimitIcon(boolean)` `setIslandController(StatusBarIslandControllerImpl,int)` `updateLayoutFrom(int)` `setAnimatorController` `setIgnoredSlots(List)` `addIgnoredSlots(List)` `onViewAdded/onViewRemoved` `onMeasure/onLayout` `reloadDimens$3` `getIslandShowing/getIslandTranslationX/getRealIconWidth`。

### 多图标失败根因链（v1.0.0→1.0.5 排查结论）
1. 岛镜像负宽压扁容器（v1.0.4 已修，clamp -1）。
2. **MIUI underflow 停放**：第二图标已添加且可见（w=61/65），但原生 onLayout 把它停到 `translationX=6565`（=iconSpacing 6500+65），容器宽永远只给一个图标。`limitIcon=false`、`maxSize=MAX_INT` 均无效 → 不是数量限制、不是 blockList 问题。v1.0.5 用第 8 节整体绕过。
3. 容器会 inflate 全部 30 个 slot 子 View（多数 vis=8）；child[2] Compose 图标与 child[26] MobileView 可能 vis=0 但 w=0 —— 布局时必须按 slot 过滤，不能只看 visibility。

### 日志机制（重要）
- 模块日志走 `moduleInst.log` → LSPosed 模块日志文件，**不进 logcat**（logcat grep 抓不到）。
- 用户设备 LSPosed **只持久化 E 级别**：ReflectHook.logI/logD/logE 内部全部 `Log.ERROR`。新代码记日志一律走 ReflectHook，不要用 android.util.Log.i/d。
- `logD` 受 `debug` 开关门控；`logI/logE` 始终输出。热路径（measure/layout）日志必须放 logD。
- LSPosed 的 "dump_hook_debug" 导出是 hook 状态 dump，不是模块日志（"No process to dump" = 模块未加载）。

### 其他环境事实
- SystemUI 真实路径：`/system_ext/priv-app/MiuiSystemUI/MiuiSystemUI.apk`（需要反编译核对时用 MT 终端 cp 到 /sdcard/Download 让用户上传）。
- 用户无 adb，只有 MT 管理器终端（root）。所有取证命令必须给 MT 可执行形式：
  ```
  su
  kill $(pidof com.android.systemui)
  cp -r /data/adb/lspd/log /sdcard/Download/lspd-log
  cp /system_ext/priv-app/MiuiSystemUI/MiuiSystemUI.apk /sdcard/Download/MiuiSystemUI.apk
  ```
- Pengeek 的左移实现可作参考（DI 捕获策略同源），但其左移功能在用户设备上已关闭，**不能当作 HyperOS 4 行为标准**。可通过 jadx 反编译其 APK 参考结构。

## 7. ReflectHook 工具层约定

- `findClassIfExists / hookMethodSilently / hookAllMethodsSilently / hookConstructorSilently`：失败静默或记日志，永不抛给 SystemUI。
- `callMethodSilently`：找不到方法记 logD、异常记 logE；**热路径用 `callMethodQuietly`（完全无日志）**。
- 字段访问：`getObjectFieldSilently / getIntFieldSilently / setBooleanFieldSilently / getStaticObjectFieldSilently`（沿父类链查找）。
- `findFieldByTypeName`：按类型名匹配 lambda 捕获字段（字段名不稳定时的唯一可靠手段）。
- 诊断：`dumpClassStructure`（字段+方法，走到 android.* 为止）、`dumpPrimitiveFields`、LeftIconsHook 内 `dumpContainerState / postStateDump`（事件后 + 600ms 两次快照）。
- 反射调用自动处理装箱（Integer↔int），`updateLayoutFrom(0)` 等已真机验证。

## 8. 调试工作流

1. App 开「输出调试日志」→ 重启 SystemUI。
2. 复现问题 → 导出模块日志（LSPosed → 日志 → 模块日志 → 保存；或 MT 终端 cp /data/adb/lspd/log）。
3. 按标签过滤：
   - `[init]/[register]`：模块加载、hook 注册是否成功（slotFactoryHooked / lambdaHooked）。
   - `[exec]/[move]`：DI 捕获、容器挂载。
   - `[diag]`：容器几何/子 View 状态/岛宽度计算。
   - `[icon]`：setIcon 触发链。
   - `[plain]`：并排布局测量/摆放结果（shown/laid 是关键数字）。
4. 按标签过滤日志（历史排查已积累数百条真机日志用于根因定位）。

## 9. 后续开发指引

### 加一个可左移的图标
只需在 `Prefs.SLOTS` 加一行 `SlotItem(slot名, 标题, 摘要, 默认开关)`；UI、blocklist、守卫全部自动生效。slot 名必须与 `config_statusBarIcons` 一致。

### 调整并排间距 / 顺序
- 间距：第 8 节 onMeasure 的 total 累加处与 onLayout 的 cursor 步进处同步加 gap（两处都要改，否则 cap 判断错位）。
- 顺序：目前按容器 child 顺序（= slot 注册顺序）。要自定义顺序，在第 8 节两个 hook 里先对子 View 按 leftIcons 的期望序排序再测量/摆放。

### 修改布局逻辑时的红线
- 只处理 `tag=leftIconsContainer`，任何 before hook 第一行先判 tag。
- 不要动接线五步（setNeedLimitIcon/setAnimatorController/updateLayoutFrom/setIslandController/setIgnoredSlots）及其在 addIconGroup 之前的顺序。
- 不要删第 5 节 clamp（newWidth<=0 → -1）。
- plain 模式下第 6 节必须保持停用；若发现 Folme 动画把 translationX 设到错位（原生 layoutStates 已过期），排查方向是 animatorController 的 MOVE 目标，而不是恢复第 6 节。
- 岛 cap 溢出目前策略是 `layout(0,0,0,0)` 收起；如要改成压缩/滚动，需同时改 onMeasure 的宽度分配。

### 适配新 HyperOS 版本
1. 先跑一次带 debug 的现版本，看 `[register]` 哪些 hook 失败。
2. 用 `dumpClassStructure` 输出新容器结构对比第 6 节字段表。
3. lambda 序号/包名变化：第 3 节已遍历 Lambda0..9 + 类型名匹配，通常自愈；仍失败则反编译 MiuiSystemUI.apk 找新的 StatusBarRoot 内容 lambda。
4. `provideStatusBarIconList` 工厂包名迁移：按 dagger → phone → 构造器三级 fallback 模式追加新位置。

### 发版 checklist
- [ ] build.gradle versionCode/versionName 递增
- [ ] `./gradlew assembleRelease --no-daemon` 真实编译通过
- [ ] apksigner verify 通过（同一证书）
- [ ] 更新说明.txt（含安装步骤：覆盖安装→重启手机→测试→导日志）
- [ ] 单 zip 打包（APK+源码 zip+说明）交付
- [ ] 不伪造编译结果；未真机验证的行为在说明中标注"待验证"

## 10. 版本历史与教训

| 版本 | code | 变化 | 真机结论 |
|---|---|---|---|
| 1.0.0-fixed | 1 | 修 dagger 包名 + lambda DI 捕获 | 单图标/动画/避让正常 |
| 1.0.1 | 2 | native_compat 默认开（跳过接线） | **证伪**：动画丢失，双图标仍失败 |
| 1.0.2 | 3 | 接线始终执行；native 仅门控几何 hook；换键 native_compat_v2；加运行时诊断 | 诊断可用 |
| 1.0.3 | 4 | 全部日志改 Log.ERROR | 首次抓到完整日志（446 条） |
| 1.0.4 | 5 | 岛镜像负宽 clamp → -1 | 岛修复生效；定位 underflow 停放根因（tx=6565） |
| 1.0.5 | 6 | 第 8 节 iOS 式并排布局（默认开），第 6 节 plain 下停用 | **待真机验证**：双图标并排/岛避让/动画 |