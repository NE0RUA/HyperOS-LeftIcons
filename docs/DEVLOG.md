# HyperOS-LeftIcons 开发日志

## 2026-12-22 — HyperOS 4（Android 17）SystemUI 启动崩溃排查与布局/线程安全加固

- **关联提交**：`d9a9966`（基于 `a9ee8a7` / `v1.0.9`，`versionCode 10`）
- **版本状态**：暂未递增 `versionCode` / `versionName`，待真机回归验证后再打包签名 Release
- **涉及文件**：`src/app/src/main/java/io/github/hyperos/lefticons/LeftIconsHook.java`

### 1. 问题背景与复现特征

- **运行环境**：Xiaomi 15（`dada`），`OS4.0.4.0.XOCCNXM`（Android 17 / SDK 37），LSPosed release `2.2.3 (7982)`，模块 `io.github.hyperos.lefticons` v1.0.9。
- **现象**：重启 `com.android.systemui` 时常连续崩溃 3～12 次后才存活（曾记录连续 12 次与连续 6 次崩溃）。
- **崩溃堆栈**：27 次主线程崩溃均为同一堆栈：
  ```text
  java.lang.NullPointerException: Attempt to invoke virtual method 'int android.view.View.getVisibility()' on a null object reference
      at android.widget.FrameLayout.layoutChildren(FrameLayout.java:303)
      at android.widget.FrameLayout.onLayout(FrameLayout.java:281)
      at android.view.View.layout(View.java:28225)
      at android.view.ViewGroup.layout(ViewGroup.java:6674)
      at androidx.constraintlayout.widget.ConstraintLayout.onLayout(go/retraceme ...:66)
      at android.view.View.layout(View.java:28225)
      at android.view.ViewGroup.layout(ViewGroup.java:6674)
      at android.widget.FrameLayout.layoutChildren(FrameLayout.java:351)
      at android.widget.FrameLayout.onLayout(FrameLayout.java:281)
      at android.view.View.layout(View.java:28225)
      at android.view.ViewGroup.layout(ViewGroup.java:6674)
      at android.view.ViewRootImpl.performLayout(ViewRootImpl.java:6728)
  ```
- **环境快照**：13 条 dropbox 记录均为 `DefaultScreen-State: ON`、`Keyguard-Locked: true`、`Process-Runtime: 7.7s ~ 13.6s`。
- **日志线索**：多次崩溃前 `0.2s ~ 1.8s` 最后一条模块日志为 `[trim]`；最终存活的 PID `14263` 在挂载 `13.6s` 后才执行下一次 `[trim]`。同作用域 `com.android.systemui` 同时启用了其他模块，且日志仅包含 E 级别 logcat。

### 2. 代码审计与客观结论

审计了仓库全部 5 个 Java 源码文件（`LeftIconsModule.java`、`Prefs.java`、`ReflectHook.java`、`MainActivity.java`、`LeftIconsHook.java`），重点检查所有视图树修改、测量/布局回调、线程安全与重复挂载逻辑。

#### 直接路径判定

- **未发现本仓库直接向 `FrameLayout` 调用 `addView` / `removeView` / `removeAllViews` / `removeViewAt` 的路径**，也未注册任何 `ViewTreeObserver` / `OnGlobalLayoutListener` / `OnPreDrawListener` Hook。
- 仓库内所有直接视图增删仅作用于 `LinearLayout`（`mStatusBarLeftContainer` 或 `mDripStatusBarNotificationIconArea` 的父 `LinearLayout`，以及继承 `AlphaOptimizedLinearLayout` 的 `MiuiStatusIconContainer`）。
- 因此，在多模块共存条件下，不能断言 `FrameLayout.layoutChildren(303)` 子 View 为 `null` 一定由本模块直接造成；直接触发源仍可能是其他模块或 HyperOS 4 SystemUI 自身在锁屏亮屏初始化时的布局竞态，或者本模块测量/绑定阶段的额外遍历请求放大了竞态窗口。

#### 实际发现的隐患（修复前 `a9ee8a7` 行号）

1. **`onMeasure` 内同步修改 Drawable 与 Padding（与 `[trim]` 时机吻合）**
   - `onMeasure(before)`（`1363-1391`）调用 `normalizeLeftIconView`（`544-605`），在测量阶段执行 `iv.setImageDrawable(null)`、`iv.setImageDrawable(wrapped)`（`592-594`）、`orig.draw(canvas)`（`491`）及 `c.setPaddingRelative(0, 0, 0, 0)`（`1389`），触发测量期 `requestLayout()`。
   - 同时发现 `591` 行注释语义写反：先置 `null` 实际上是为了防止 `updateDrawable(wrapped)` 在 `mDrawable` 仍指向 `orig` 时清空刚刚绑定到 `OpticalTrimDrawable` 上的回调。
2. **生命周期与视图操作缺少主线程及 `isInLayout` 保护**
   - `teardownLeftIcons`（`737-762`）、`setupLeftIconsForHome`（`765-929`）在 Compose lambda（`1134-1152`）及 `HomeStatusBarViewBinderImpl.bind`（`1218-1265`）中同步增删视图。
   - `KeyguardStatusBarViewController.onViewAttached`（`1626-1650`）无条件清空 `mTintedIconManager.mBlockList` 并同步执行 `refreshIconGroup`，缺少空名单保护、差异判断、主线程校验和 `isInLayout` 延迟。
   - `syncLeftContainerVisibility`（`686-697`）与 `IslandMonitor$RealContainerIslandMonitor.updateContainerSize`（`1412-1546`）缺少主线程/布局保护，且后者共用可变数组 `int[] locBuf`。
3. **重复挂载与潜在 `DarkIconManager` 泄漏**
   - `lambdaHook` 接收任意 `FrameLayout`，若返回的是外层包装容器而非 `HomeStatusBarView`，会与 `bind` 使用不同的 `holderMap` key，互相按 `orphan` 拆掉对方容器并泄漏旧 `DarkIconManager`。
   - `setupLeftIconsForHome` 在校验目标锚点前就执行 teardown，缺少重入保护，且 `holderMap.put` 位于 `addIconGroup` 之后。
4. **共享集合与 DI 发布缺少同步**
   - `leftBlockList`、`keyguardRightBlockList`、`MiuiIconManagerUtils.RIGHT_BLOCK_LIST`（`640-683`）与 `findOrInsertSlot`（`1059-1094`）无锁读写；`updateBlockLists` 二次调用时会用已修改的 `RIGHT_BLOCK_LIST` 覆盖 `keyguardRightBlockList`（`654-656`）。
   - `diRefs` 为普通 `Object[]`，跨线程发布工厂实例与创建方法缺少可见性保障。

### 3. 修复内容（`d9a9966`）

所有修改仅落在 `LeftIconsHook.java`，不改变图标顺序、视觉间距算法、光学裁剪参数、Folme 动画接线顺序及超级岛负宽钳制（`<= 0 -> -1`）：

- **主线程与布局阶段延迟机制**：新增 `isMainThread()`、`isInLayoutHierarchy(View)`、`postOutsideLayout(...)`（基于 `MAIN_HANDLER.post`、`WeakReference`、最多 8 次重试、异常捕获及重试耗尽时的 `onDrop` 清理回调）。
- **将裁剪和 Padding 归零移出 `onMeasure`**：
  - `onMeasure(before)` 仅保留纯字段写入 `applyUniformIconSpacing`，检测到需要裁剪或归零 padding 时通过 `scheduleNormalizeContainer` 去重延迟至测量/布局外执行。
  - `normalizeLeftIconView` 增加主线程与 `!isInLayoutHierarchy` 检查，保留 `iv.setImageDrawable(null)` 并修正注释。
  - `dimensSanitizeHook` 与 `MiuiPhoneStatusBarView.onAttachedToWindow` 对 `setLayoutDirection` / padding 归零 / 控制器重绑增加非主线程与布局中延迟保护（并补充 `instanceof FrameLayout` 检查）。
- **生命周期去重、串行化与幂等保护**：
  - `lambdaHook` 使用 `isSameOrDescendant` 将外层 `FrameLayout` 归一到 `injector.mStatusBar`，与 `bind` 统一经 `scheduleSetupLeftIcons`（`PENDING_SETUP` + `STATUS_BAR_GEN` 代际号）去重延迟执行。
  - `onUnbind` 先递增代际号取消未执行挂载、原子移除 `holderMap` 条目，再延迟调用 `teardownHolder`，依赖 `MAIN_HANDLER` FIFO 保证 `onUnbind -> rebind` 有序执行。
  - `setupLeftIconsForHome` 增加 `IS_SETTING_UP` 重入保护，先定位并校验 `leftContainer` 锚点及 `!isInLayoutHierarchy`，复用/重绑已有受管容器，并在 `addIconGroup` 前登记 `holderMap`。
- **锁屏恢复、可见性与超级岛避让加固**：
  - `KeyguardStatusBarViewController.onViewAttached` 在 `BLOCK_LIST_LOCK` 下快照 `keyguardRightBlockList`，跳过空名单、与 `RIGHT_BLOCK_LIST` 同引用及集合内容无变化（`sameSlotSet`）的情况；仅在主线程做快速比对，实际更新和 `refreshIconGroup` 延迟至布局外并在执行前检查 `isAttachedToWindow()`。
  - `syncLeftContainerVisibility` 在非主线程或布局中延迟切换可见性。
  - `updateContainerSize` 改用 `ThreadLocal<int[]>`、拷贝 `Rect`，非主线程时同步 `returnAndSkip(null)` 并将逻辑延迟至主线程，布局中延迟调用 `requestLayout()`。
- **共享状态线程安全**：
  - 引入 `BLOCK_LIST_LOCK` 保护 `updateBlockLists`、`updateBlockListsAndKnown` 及 `findOrInsertSlot` 的共享列表访问，新增 `keyguardSnapshotTaken` 保证只记录一次原始 `RIGHT_BLOCK_LIST` 快照。
  - `findOrInsertSlot` 非主线程时将 `mBlockList` / `ignoredSlots` 写入切回主线程。
  - `diRefs` 改为 `AtomicReferenceArray<Object>`，按先 `createMethod`（索引 `3`）后 factory（索引 `2`）的顺序发布。
  - `dumpContainerState` 增加 `ch == null` 防御判断。

### 4. 构建与自测记录

- **环境限制**：无 `/root/workspace/keystore.properties`，未改动仓库 `src/app/build.gradle`。验证时将 `src/` 复制到临时 scratch 目录并仅替换调试构建配置，执行 `./gradlew assembleDebug --no-daemon`（JDK 21 / Gradle 8.14.4 / `compileSdk 36`）。
- **构建过程**：
  - 首次编译报错：`isInLayoutHierarchy` 和 `isSameOrDescendant` 中误将 `View` 赋给 `ViewParent`（2 处 `incompatible types`）。已修正为 `View` 游标通过 `getParent()` 向上遍历，并包含在提交 `d9a9966` 中。
  - 二次构建：**`BUILD SUCCESSFUL in 23s`**（exit code `0`，生成 `app-debug.apk`，`2.5M`）。
- **未验证项**：未执行签名 Release 构建（缺少发布 keystore），未在 Xiaomi 15 / HyperOS 4 真机上安装与压测。

### 5. 后续待办与真机回归建议

1. **锁屏亮屏连续重启压测**：在 `DefaultScreen-State: ON`、`Keyguard-Locked: true` 条件下连续执行 15～20 次 `kill $(pidof com.android.systemui)`，对比崩溃率并检查 `modules_*.log` 是否出现 `[exec] skipped deferred UI action`。
2. **模块二分排查**：若仍复现 `FrameLayout.layoutChildren(303)` NPE，在 LSPosed 中仅保留 `HyperOS-LeftIcons` 复测，再逐个恢复同作用域其他模块，定位直接触发源。
3. **功能与视觉回归**：
   - 静音/震动、勿扰、GPS 多图标同时显示时的顺序与等距效果（关注延迟 1 帧裁剪是否出现可见闪烁或宽度跳变）。
   - 锁屏右侧图标完整性（确认未误膨胀隐藏槽位）。
   - 超级岛展开/收起避让、Folme 进退场与平移动画、控制面板显隐同步、方向/字号/暗色切换重绑。
4. **发版收尾**：真机验证稳定后，递增 `src/app/build.gradle` 的 `versionCode` / `versionName` 与 `LeftIconsModule.java` 日志版本号，使用原发布证书执行 `assembleRelease` 与 `apksigner verify`。

---

## 2026-12-22（续）— `LSPosed_20261222_223317.zip` 复核、补充修复与 `v1.0.10` 发版

- **版本状态**：已递增至 `v1.0.10`（`versionCode 11`），使用新发布签名证书（SHA-256：`9B:B7:3F:0D:60:80:3F:21:25:3D:E0:CF:F1:39:8F:16:B8:8F:59:AB:8A:18:C7:4B:A1:7D:89:E1:A5:70:5D:90`）。旧版升级需先卸载再安装。
- **日志复核新增结论**：
  - 日志中全部 37 个 `com.android.systemui` 进程均运行 `v1.0.9`，尚未包含 `d9a9966`。
  - 早间 7 次崩溃（`14740`、`9477`–`12333`）距最后一次 `[trim]` 为 `0.60s ~ 1.91s`；晚间 6 次崩溃（`22136`–`30485`）**无第二次 `[trim]`**，距 `[move] Attached` 为 `5.72s ~ 6.79s`。说明第二次 `[trim]` 非必现条件，崩溃发生在锁屏亮屏启动布局窗口。
  - `modules_config.db` 确认 `com.android.systemui` 作用域下同时启用 10 个模块（含 `com.moting.linkgo`，其加载时报错）。
- **补充修复（`LeftIconsHook.java`）**：
  - 抽取 `shouldNormalizeChild(...)`，在 `onMeasure` 与 `scheduleNormalizeContainer` 统一排除 `AnimationDrawable` 与非 `StatusBarIconView` `ImageView`，避免每帧重复调度。
  - `onMeasure` 调度前补充 `c.getParent() == null` 检查。
  - 以 `STATUS_BAR_GEN` 锁保护 `PENDING_SETUP` 与 `STATUS_BAR_GEN` 的原子更新（`scheduleSetupLeftIcons`、`clearPending`、执行体、`onUnbind`）。
- **待真机验证**：按上方第 5 节执行锁屏亮屏连续重启压测；若仍出现 `FrameLayout.layoutChildren(303)` NPE，仅保留本模块做二分排查。
