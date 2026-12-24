# HyperOS-LeftIcons

面向小米 **HyperOS 4（Android 17）** 的 LSPosed 模块（基于 `libxposed` API 101）。将系统状态栏右侧图标（静音/震动、定位、勿扰、个人热点、漫游 `R` 等）移至状态栏左侧紧邻时钟横向并排显示，完整保留原生 Folme 动画，并针对双侧超级岛避让、左侧光学等距排版与高斯模糊过渡动画做了深度适配。

| 项目 | 信息 |
| --- | --- |
| **当前正式版** | [`v1.1`](../../releases/tag/v1.1)（`versionCode 21`） |
| **模块包名** | `io.github.hyperos.lefticons`（独立包名，可与同类状态栏模块共存） |
| **LSPosed 作用域** | 仅需勾选 `com.android.systemui`（系统界面） |
| **实测环境** | Xiaomi 15（`dada`）· HyperOS 4.0.4.0 · Android 17（SDK 37）· LSPosed 2.2.3 |

---

## 核心特性

### 1. 状态栏系统图标左移 & 原生并排
- 在左侧状态栏挂载独立 `MiuiStatusIconContainer` 并反转容器 `LayoutDirection`，使左移图标紧邻时钟锚定、向屏幕中心自然并排生长。
- 在 `addIconGroup` 前完成 `animatorController`、`islandController` 与 `ignoredSlots` 接线，完整保留 HyperOS 原生出现、消失与位移动画。
- 支持锁屏状态栏右侧恢复（`KeyguardStatusBarViewController.onViewAttached`），锁屏界面右侧图标不被误隐藏。

### 2. 漫游（`R`）独立拆分 & iOS 风格徽章
- 适配 HyperOS 4 Compose / ViewModel 架构：从 `MiuiMobileIconVMImpl.getCellProvider()` 解包 `MiuiCellularIconVM`，屏蔽信号格内自带的漫游标识，同时通过 `JavaAdapter` 实时订阅漫游状态，在左侧相邻挂载受 `DarkIconDispatcher` 深浅色着色的独立漫游标。
- 参考 iOS / SF Symbols（`r.square.fill`）绘制 `12.5 × 12.5 dp` 圆角实心徽章 + `Path.Op.DIFFERENCE` 单路径镂空粗体 `R`，兼容硬件加速与深浅色状态栏自动切换。

### 3. 光学边界裁剪 & 左侧位置/间距实时调节
- 通过 `OpticalTrimDrawable` 自动测算状态栏图标真实可见像素边界并裁去多余透明留白，修复 HyperOS 4 容器初始化 `iconSpacing = 6500 px` 导致的异常撑开。
- 内置「左侧位置与间距」实时调节卡片（一键恢复默认），经 `RemotePreferences` 实时同步，**不修改右侧图标或电池间距**，避免与其他右侧美化模块冲突：
  - **时钟到首个图标**（`-6.0 ~ +12.0 dp`，`0.5 dp` 步进，默认 `0.0 dp` 系统原生）：通过物理 `leftMargin / rightMargin` 精准调节时钟与左侧首个图标的距离（支持负值收紧）。
  - **图标间距**（`0.0 ~ 12.0 dp`，`0.5 dp` 步进，默认 `4.0 dp`）：同步控制左移图标之间及与漫游 `R` 标之间的光学间距；容器 Hook 采用 `PRIORITY_LOWEST` 优先级，防止左容器 `iconSpacing` 被其他右侧间距模块覆盖。
  - **图标上下位移**（`-4.0 ~ +4.0 dp`，`0.2 dp` 精细步进，默认 `0.0 dp`）：同步微调左侧图标容器与漫游 `R` 标的垂直位置（负值向上、正值向下），实现与时钟/右侧图标的像素级垂直对齐。

### 4. 双侧超级岛智能避让 & 原生级高斯模糊动画
- **左侧超级岛避让**：镜像接管 `IslandMonitor$RealContainerIslandMonitor.updateContainerSize`，自动避让左侧容器及漫游 `R` 标（含左侧仅显示 `R` 标场景），带 `2 dp` 迟滞防边界闪烁。
- **右侧超级岛优先隐藏大 `5G/4G`**：超级岛触及右侧信号条时，优先隐藏大 `5G/4G`（`mobile_type_single`）以保留信号格（`mobile_signal_container`），空间恢复后按 `4 dp` 迟滞自动还原。
- **GPU 高斯模糊退场 + 信号格错峰防重叠**：采用 `RenderNode` + `RenderEffect.createBlurEffect(..., DECAL)` 实现 `260 ms` 高斯模糊（`0 → 5.5 dp`）+ 缩放淡出与解模糊浮现，并经一次性 `OnPreDrawListener` 捕捉信号格真实位移差做错峰平滑平移（退场延迟 `105 ms`、恢复先行左移腾位），彻底避免重叠与闪现。
- **热点超级岛防重复**：监听 `DynamicIslandController.onIslandViewChanged`，个人热点超级岛显示期间自动隐藏重复的 `hotspot` 图标，超级岛消失后按系统真实态恢复。

### 5. 稳定性与低开销
- 全链路视图变更严格遵守主线程校验与 `postOutsideLayout` 延迟保护，杜绝在 `onMeasure` / `onLayout` 遍历期间触发 `FrameLayout.layoutChildren` 空指针崩溃。
- 默认关闭调试日志（`debug_log_v2 = false`），启动后缓存反射句柄与光学裁剪边界，热路径零多余开销。

---

## 支持左移的图标槽位

可在模块设置页按需开关（默认开启 5 项常用图标）：

| 槽位 (`slot`) | 名称 | 默认状态 |
| --- | --- | --- |
| `volume` | 声音情景（静音 / 震动） | 默认开启 |
| `location` | GPS 定位 | 默认开启 |
| `zen` | 勿扰模式 | 默认开启 |
| `hotspot` | 个人热点 | 默认开启 |
| `roaming`（虚拟槽位） | 漫游（`R`）（从移动信号拆分） | 默认开启 |
| `alarm_clock` | 闹钟 | 关闭 |
| `network_speed` | 实时网速 | 关闭 |
| `bluetooth` | 蓝牙 | 关闭 |
| `nfc` | NFC | 关闭 |
| `headset` | 耳机 | 关闭 |
| `vpn` | VPN | 关闭 |

### 其他设置项

- **启用左侧系统图标**：总开关，关闭后全部图标恢复系统右侧原生位置。
- **超级岛优先隐藏大 5G**（默认开启）：右侧超级岛触及信号条时先以模糊动画收起大 `5G/4G`，优先保留信号格。
- **热点超级岛显示时隐藏热点图标**（默认开启）：个人热点超级岛显示时自动隐藏状态栏热点图标，消失后恢复。
- **左侧位置与间距**（实时生效）：独立调节「时钟到首个图标」、「图标间距」与「图标上下位移」（`0.2 dp` 步进），支持一键恢复默认。
- **禁用实验性几何 Hook**（默认关闭）：排查兼容问题用的诊断开关，仅关闭超级岛宽度镜像与位移修正。
- **输出调试日志**（默认关闭）：排障时开启，日志输出至 LSPosed 模块日志（标签 `HyperOSLeftIcons`）。

---

## 安装与使用

1. 前往 [Releases](../../releases) 下载最新正式版 **`HyperOS-LeftIcons-1.1.apk`** 并安装。
   - **签名说明**：正式版 `v1.0` / `v1.1` 使用同一发布签名证书（`SHA-256: 0de4dbb6...`），支持直接覆盖升级；若设备上安装的是其他签名证书的旧版，提示签名不一致时请先卸载旧版再安装。
2. 在 **LSPosed 管理器**中启用本模块，作用域**仅勾选 `系统界面 (com.android.systemui)`**。
3. 如同时安装了其他状态栏美化模块（如 Pengeek / HyperChanger 等），请关闭其内部的「状态栏图标左移」功能以避免重复挂载；右侧图标/电池间距可正常共存。
4. 打开「状态栏图标左移」App 完成配置后，在 LSPosed 内重启 `com.android.systemui`（覆盖安装新版 APK 后建议重启手机以防守护进程缓存旧路径）。

---

## 项目结构

```text
HyperOS-LeftIcons/
├── README.md                                  # 项目说明（当前页面）
├── docs/
│   ├── DEVLOG.md                              # 开发与故障排查日志
│   ├── HyperOS-LeftIcons-维护文档.md          # 架构、Hook 原理与适配维护手册
│   └── previews/                              # 开发过程 Preview 版（v1.0.9 ~ v1.0.18）历史更新记录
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
                ├── LeftIconsModule.java       # 模块入口与 RemotePreferences 监听
                ├── Prefs.java                 # 偏好键、滑块范围与槽位定义
                ├── MainActivity.java          # 纯代码设置界面与配置同步
                ├── LeftIconsHook.java         # SystemUI 核心 Hook、光学裁剪、超级岛避让与模糊动画
                └── ReflectHook.java           # 反射与 libxposed API 101 Hook 封装
```

---

## 本地构建

- **构建环境**：JDK 17+ · Gradle 8.14.4 · AGP 8.13.2 · `compileSdk 36`（`minSdk 35` / `targetSdk 35`）
- **核心依赖**：`io.github.libxposed:api:101.0.1`、`io.github.libxposed:service:101.0.0`

在项目根目录放置自有的 `keystore.properties`（已被 `.gitignore` 忽略）并配置 Android SDK 后执行：

```bash
cd src
./gradlew assembleRelease --no-daemon
```

---

## 版本历史

- **`v1.1`（正式版，Latest）**：在「左侧位置与间距」新增「图标上下位移」精细滑块（`-4.0 ~ +4.0 dp`，`0.2 dp` 步进），同步微调左侧图标与漫游 `R` 标垂直对齐，支持 `RemotePreferences` 实时预览与一键恢复默认。
- **`v1.0`（首个正式版）**：整合全部已验证特性与稳定性加固——系统图标左移、iOS 风格漫游 `R` 标拆分与避让、左侧实时双滑块间距、右侧大 5G 优先避让 + GPU 高斯模糊与信号格错峰防重叠动画、热点超级岛自动隐藏。
- **`v1.0.9 ~ v1.0.18`（Preview 开发过程版）**：已统一标记为 GitHub `Pre-release`，详细迭代记录归档于 [`docs/previews/`](./docs/previews/) 与 [`docs/DEVLOG.md`](./docs/DEVLOG.md)。
