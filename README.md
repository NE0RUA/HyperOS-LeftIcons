# HyperOS-LeftIcons（HyperOS 4 状态栏图标左移）

面向小米 HyperOS 4（Android 17）的 LSPosed 模块（基于 `libxposed` API 101），将系统状态栏右侧的系统图标（如静音/震动、定位、勿扰等）移动到状态栏左侧紧邻时钟横向并排显示，完整保留原生 Folme 动画与超级岛自动避让。

- **当前版本**：`v1.0.18`（`versionCode 19`）
- **模块包名**：`io.github.hyperos.lefticons`（独立包名，可与 Pengeek 等模块共存）
- **唯一作用域**：`com.android.systemui`（系统界面）
- **实测环境**：小米 15 · HyperOS 4.0.4.0 · Android 17 · SukiSU 40994-5 · LSPosed 2.2.2

---

## 功能特性

- **多图标紧邻时钟横向并排**：在左侧容器内反转 `LayoutDirection`，使左移图标锚定在时钟旁并向屏幕中心方向自然排列。
- **光学边界裁剪与等距排版**：通过 `OpticalTrimDrawable` 测算图标可见像素边界并裁去多余透明留白，同时修复 HyperOS 4 `MiuiStatusIconContainer` 初始化 `iconSpacing=6500 px` 的问题，使「时钟 ↔ 静音 ↔ 勿扰 ↔ GPS」与原生右侧图标保持紧致等距。
- **超级岛自动避让**：Hook `IslandMonitor$RealContainerIslandMonitor.updateContainerSize` 进行左侧镜像宽度计算，并对非重叠场景负值进行 `<= 0 → -1` 钳制，防止容器被压扁。
- **保留原生 Folme 动画**：在 `addIconGroup` 之前完成 `animatorController`、`islandController` 等接线，完整保留原生出现/消失及平移动画。
- **锁屏状态栏右侧恢复**：通过 `KeyguardStatusBarViewController.onViewAttached` 恢复锁屏右侧原始屏蔽列表，避免锁屏状态下右侧图标被误隐藏。
- **低开销热路径**：默认关闭调试日志（`debug_log_v2 = false`），启动后缓存反射句柄与光学裁剪结果，并跳过 `mBlocked` 隐藏槽位。

---

## 支持左移的图标槽位

可在模块设置页自由开关（`Prefs.SLOTS`）：

| 槽位 (`slot`) | 名称 | 默认状态 |
|---|---|---|
| `volume` | 声音情景（静音 / 震动） | 开启 |
| `location` | GPS 定位 | 开启 |
| `zen` | 勿扰模式 | 开启 |
| `alarm_clock` | 闹钟 | 关闭 |
| `network_speed` | 实时网速 | 关闭 |
| `bluetooth` | 蓝牙 | 关闭 |
| `nfc` | NFC | 关闭 |
| `headset` | 耳机 | 关闭 |
| `vpn` | VPN | 关闭 |
| `hotspot` | 个人热点 | 开启 |
| `roaming`（虚拟槽位） | 漫游（R）（从 `mobile` 拆分） | 开启 |

### 其他设置项

- **启用左侧系统图标**（`enabled`，默认开启）：总开关，关闭后全部图标恢复系统右侧显示。
- **左侧间距**（`clock_icon_gap_x10` / `left_icon_gap_x10`）：提供两个 `0.5 dp` 步进滑块与「恢复默认」按钮，分别调整「时钟到首个图标」（`-6.0 ~ +12.0 dp`，默认 `0.0 dp` 系统原生，负值更贴近时钟）与「图标间距」（`0.0 ~ 12.0 dp`，默认 `4.0 dp`，同步作用于左移图标及漫游 `R` 标）；支持 `RemotePreferences` 实时预览。
- **禁用实验性几何 Hook**（`native_compat_v2`，默认关闭）：诊断开关，仅关闭超级岛宽度镜像与位移修正（动画接线始终保留）。
- **输出调试日志**（`debug_log_v2`，默认关闭）：开启后向 LSPosed 模块日志输出诊断信息，排查问题时使用。

---

## 安装与使用

1. 从 [Releases](../../releases) 下载最新 `HyperOS-LeftIcons-1.0.18.apk` 并安装。
   - **注意**：`v1.0.17` / `v1.0.18` 使用本仓库发布签名证书（`SHA-256: 0D:E4:DB:B6:...`），可直接覆盖安装；若此前安装的是不同签名证书的版本（如旧版 `v1.0.9` 或其他本地自签包），覆盖安装提示签名不一致时请先卸载旧版再安装。
2. 在 **LSPosed 管理器**中启用本模块，作用域**仅勾选 `系统界面 (com.android.systemui)`**。
3. 如设备同时安装有 **Pengeek**，请先在 Pengeek 中关闭「系统图标移到左侧显示」及相关左移图标选项，避免冲突。
4. 打开「状态栏图标左移」App 勾选需要左移的图标后，在 LSPosed 中重启 `com.android.systemui` 即可生效。
5. **覆盖安装新版 APK 后建议重启手机**：LSPosed 守护进程可能缓存旧版 APK 路径导致模块未加载。

---

## 项目结构

```text
HyperOS-LeftIcons/
├── README.md                                  # 项目说明
├── HyperOS-LeftIcons-维护文档.md              # 架构、Hook 原理与排障维护文档
├── v1.0.9-更新说明.txt                        # v1.0.9 根因修复与变更说明
└── src/                                       # Android Gradle 工程（compileSdk 36 / minSdk 35）
    ├── build.gradle
    ├── settings.gradle
    ├── gradle.properties
    └── app/
        ├── build.gradle
        └── src/main/
            ├── AndroidManifest.xml
            ├── resources/META-INF/xposed/
            │   ├── java_init.list
            │   ├── module.prop                # libxposed API 101
            │   └── scope.list                 # com.android.systemui
            └── java/io/github/hyperos/lefticons/
                ├── LeftIconsModule.java       # 模块入口与 RemotePreferences 读取
                ├── Prefs.java                 # 偏好键与 SLOTS 定义
                ├── MainActivity.java          # 纯代码设置 UI 与偏好同步
                ├── LeftIconsHook.java         # SystemUI 核心 Hook、光学裁剪与岛避让
                └── ReflectHook.java           # 反射/Hook 封装与日志工具
```

---

## 实现原理简述

1. **Slot 列表与双侧屏蔽（Blocklist）**：Hook `CentralSurfacesDependenciesModule_ProvideStatusBarIconListFactory.provideStatusBarIconList`（含旧包名与构造器兜底）及 `StatusBarIconList.findOrInsertSlot`，将选中槽位写入 `MiuiIconManagerUtils.RIGHT_BLOCK_LIST`、未选中槽位加入左容器屏蔽列表。
2. **Compose 状态栏 DI 捕获**：适配 HyperOS 4 Compose 状态栏，遍历 `StatusBarRootKt$$ExternalSyntheticLambdaN` 按字段类型名匹配捕获 `StatusBarIconController`、`DarkIconDispatcher` 及 `DarkIconManager` 工厂，并在状态栏 `FrameLayout` 返回后挂载左容器。
3. **容器挂载与接线**：创建 `MiuiStatusIconContainer`（`tag = "leftIconsContainer"`），在 `addIconGroup` 前绑定 `animatorController`、`islandController` 与 `ignoredSlots`，再通过工厂创建 `DarkIconManager` 并填充 `mBlockList`。
4. **光学裁剪与超级岛避让**：在 `MiuiStatusIconContainer.onMeasure` / `onLayout` 及尺寸刷新钩子中对可见左移图标应用 `OpticalTrimDrawable` 与统一间距，并镜像接管 `IslandMonitor$RealContainerIslandMonitor.updateContainerSize`。

更多底层细节、调试方法与演进记录请参阅 [HyperOS-LeftIcons-维护文档.md](./HyperOS-LeftIcons-维护文档.md) 与 [v1.0.9-更新说明.txt](./v1.0.9-更新说明.txt)。

---

## 本地构建

- **构建环境**：JDK 21 · Gradle 8.14.4 · AGP 8.13.2 · `compileSdk 36`（`minSdk 35` / `targetSdk 35`）
- **依赖**：`io.github.libxposed:api:101.0.1`、`io.github.libxposed:service:101.0.0`

`src/app/build.gradle` 依赖外部签名配置文件 `keystore.properties`（未包含在仓库中）。自行构建时请配置自己的 Android SDK 路径（`src/local.properties`）并修改 `src/app/build.gradle` 中的 `keystorePropertiesFile` 路径与签名配置：

```bash
cd src
./gradlew assembleRelease --no-daemon
```

---

## 最近更新（v1.0.18）

- **右侧大 5G/4G 超级岛避让原生级高斯模糊动画 + 信号格错峰防重叠**：采用 `RenderNode` + `RenderEffect.createBlurEffect`（`DECAL` 硬件高斯模糊）实现大 5G 模糊缩放退场（`260 ms`、`0 → 5.5 dp`）与解模糊浮现（`260 ms`），并通过 `OnPreDrawListener` 捕捉信号格真实位移差做错峰平滑平移（退场延迟 `105 ms` 待大 5G 充分模糊消散后再在 `240 ms` 内移入，恢复时信号格先行左移腾位 `75 ms` 后大 5G 再浮现），彻底消除重叠与闪现。
- **左侧漫游 `R` 标同步接入同款 GPU 高斯模糊超级岛避让过渡动画**，卸载解绑时自动取消并释放资源。

### v1.0.17

- **新增「时钟到首个图标」与「图标间距」滑块**：支持调整左侧时钟到第一个图标的距离（`-6.0 ~ +12.0 dp`，默认 `0.0 dp` 系统原生）与左侧图标/漫游 `R` 标之间的间距（`0.0 ~ 12.0 dp`，默认 `4.0 dp`）；时钟间距通过物理 `leftMargin`/`rightMargin`（全新 `LayoutParams`）生效，漫游 `R` 标非负间距采用物理 `padding`，容器 `onMeasure`/`onLayout` Hook 使用 `PRIORITY_LOWEST` 避免被同类右侧间距模块覆盖，配合 `RemotePreferences` 实时同步。
- **重绘 iOS 风格漫游 `R` 标并支持超级岛自动避让**：参考 SF Symbols `r.square.fill` 重绘 `12.5 × 12.5 dp` 圆角实心徽章 + `Path.Op.DIFFERENCE` 镂空粗体 `R`；在 `IslandMonitor.updateContainerSize`（含仅显示 `R` 标时）及容器尺寸变化时自动避让超级岛并带 `2 dp` 迟滞恢复。
- **同步与日志加固**：补齐 `syncLocalToRemote` 中的 `hotspot_hide_on_island`、`clock_icon_gap_x10` 与 `left_icon_gap_x10` 同步，新增 `[spacing]` / `[roam]` E 级诊断日志。

### v1.0.13

- **修复漫游（`R`）左移不生效**（基于 `System UI_17.03.260226.r.apk` 字节码核对）：`MobileIconsViewModel.createViewModel(int)` 返回的 `Triple.getThird()` 为 `MiuiMobileIconVMImpl`，现先经 `getCellProvider()` 解包 `MiuiCellularIconVM` 并直接读取其原始 `mobileRoamVisible` / `smallRoamVisible` 字段，避免自屏蔽为 `false`；同时为 `collectFlow` 增加 `JavaAdapterKt.collectFlow` 兜底与 `logI` 诊断日志。
- **右侧超级岛优先隐藏大 5G**：新增「超级岛优先隐藏大 5G」开关（`island_hide_big5g`，默认开启）。在右侧 `MiuiStatusIconContainer.onLayout` 中检测 `ModernStatusBarMobileViewInjector.islandInWidth`，当超级岛触及信号条（`mobile_signal_container`）且大 5G（`mobile_type_single`）位于远离岛的一侧时，延迟隐藏大 5G 以腾出宽度保留信号指示器，并在岛收起后按滞回间距自动恢复。

### v1.0.12

- **新增漫游（R）图标左移**：由于 HyperOS 4 的 `config_statusBarIcons` 中无独立 `roaming` 槽位，改为 Hook `MiuiCellularIconVM.getMobileRoamVisible()` / `getSmallRoamVisible()` 隐藏右侧漫游标识，并通过 `MobileIconsViewModel.createViewModel` 与 `JavaAdapter.alwaysCollectFlow` 订阅漫游状态，在左侧相邻挂载受 `DarkIconDispatcher` 着色的独立 `leftRoamingIcon`（默认开启）。

### v1.0.11

- **新增个人热点图标左移**：在 `Prefs.SLOTS` 中加入 `hotspot` 槽位（默认开启），并同步更新设置页标题与默认提示文案。

### v1.0.10

- **布局遍历与线程安全加固**：将光学裁剪与 Padding 归零移出 `onMeasure`，补齐主线程与 `isInLayoutHierarchy` 延迟保护；串行化 `lambda / bind / onUnbind` 生命周期；保护共享 blocklist、`diRefs`、`PENDING_SETUP / STATUS_BAR_GEN` 与锁屏 `refreshIconGroup` 恢复逻辑。
- **修复潜在每帧重投递循环**：抽取 `shouldNormalizeChild(...)`，统一排除 `AnimationDrawable` 与非 `StatusBarIconView` `ImageView`，并在 `onMeasure` 跳过已分离容器。
- **更换发布签名证书**：从 `v1.0.9` 升级前需先卸载旧版。

### v1.0.9

- **修复 SystemUI 启动崩溃 / ANR**：移除 `normalizeLeftIconView` 中会触发 `View.resolvePadding() -> onRtlPropertiesChanged() -> updateDrawable(true)` 递归环路的 Padding 调用；移除 3 个额外热路径 Hook 并加入 `ThreadLocal` 重入保护与 `mBlocked` 槽位跳过。
- **对齐时钟与图标间距**：移除容器尾部多余 `wantPadEnd`，并将 `TARGET_VISUAL_GAP_DP` 调整为 `4.0f`，使「时钟 ↔ 静音 ↔ 勿扰 ↔ GPS」间距与原生右侧图标保持一致。
