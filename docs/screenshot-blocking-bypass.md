# souti-app 搜题通道与实时扫描 — v1.2.1 技术备查文档

> 当前版本为 **v1.2.1**，长题干片段匹配、重复题合并与连续 3 帧稳定检测见 [v1.2.1 发布说明](releases/v1.2.1.md)。已对照手机本地 2002 题验证失败样本，并获用户安装后“能稳定出结果”的反馈；尚未完成大样本准确率统计。下方 v1.0.x 数据作为历史记录保留；相机扫描、结果暂停/恢复和截图框选记忆见 [v1.2.0 发布说明](releases/v1.2.0.md)。

- **仓库**: `https://github.com/Vendetta-86/souti-app`
- **当前版本**：v1.2.1，代码提交 `104a985`，Android versionCode 121；[下载](https://github.com/Vendetta-86/souti-app/releases/tag/v1.2.1)。
- **当前功能**：截图框选记忆、相机自动扫描、连续 3 帧稳定触发、点击对焦、结果暂停/关闭恢复、长题干片段匹配、重复题合并。
- **基线提交**: `d0d87b0` (feat: polish mobile search interface)
- **核心提交**: `56b40ad` (feat: bypass FLAG_SECURE screenshot blocking via accessibility text-first search, 7 文件, +269/-10)
- **合规收敛提交**: `cd61294` (feat: accessibility consent gate + minimal-permission hardening, 7 文件, +169/-10)
- **历史版本**: `v1.0.8`（Release id 487622514，APK 73,915,888 字节/build14）；`v1.0.7`（id 486203495）/ `v1.0.6`（id 486134597）/ `v1.0.5`（id 484883771）/ `v1.0.4`（id 484810390）/ `v1.0.3`（id 484772636）/ `v1.0.2`（id 483338070）留档
- **当前构建验证**：v1.2.1 前端构建、Capacitor 同步、`assembleDebug` 成功；APK 74,162,336 字节，SHA-256 `689bc08e5f11426fb983c5e7f5b7b90d0250d941df1dad8ae212b71a796f2ead`。旧 build5～20 为历史构建编号，v1.2.x 未沿用编号。
- **文档更新范围**：同步至 v1.2.1 正文、发布记录、使用流程、匹配诊断及验证边界。

---

## 1. 问题背景

souti-app 是 Capacitor/Android 搜题应用：悬浮按钮 → `ScreenCaptureService`（MediaProjection VirtualDisplay 取一帧）→ 裁剪 → ML Kit 中文 OCR → 本地题库匹配（WebView IndexedDB）。

使用中出现三类"无法截屏"形态：

| # | 形态 | 表现 | 成因 |
|---|------|------|------|
| A | 入口拒绝 | 答题页按系统截屏键/快捷键提示"截屏功能不可用" | 目标 App 或设备策略在系统层面关闭截屏入口 |
| B | 黑帧 | 截到全黑或局部黑帧 | 窗口设 `FLAG_SECURE`，安全内容在合成输出中被涂黑 |
| C | 设备级禁用 | 整屏全黑、系统截屏入口直接关闭 | DPM `DevicePolicyManager.setScreenCaptureDisabled` 在用户/资料空间范围施加 FLAG_SECURE 行为 |

## 2. 机制分析（含 AOSP 源码核实）

### 2.1 FLAG_SECURE 的作用位置

- 生效层：**SurfaceFlinger 合成器**。安全窗口在"非安全显示"的输出流中，对应区域像素被涂黑。
- MediaProjection 的 VirtualDisplay 属于非安全显示，因此**第三方拿到的流里安全区域就是黑的**——会话合法建立、token 有效，但像素无内容。
- 核实来源：AOSP `MediaProjection.java`、`services/core/java/com/android/server/media/projection/MediaProjectionManagerService.java`（首次抓取旧路径 `services/media/...` 404，实际在 `services/core/...`，95,856 字节拉取成功）、`DisplayManagerService.java`。
- `CAPTURE_SECURE_VIDEO_OUTPUT` 是系统组件专用权限，用于"安全内容→安全显示"的高保真通道，**不开放给第三方**；本方案也**不需要**它。
- 结论（与官方定义一致）：FLAG_SECURE 覆盖截图、非安全显示输出、屏幕共享。没有任何第三方 API 能读出 FLAG_SECURE 窗口的**像素**。

### 2.2 无障碍文本树与像素体系的独立性

- `AccessibilityNodeInfo` 直接从应用**视图层级**读取语义文本（text / contentDescription），**不经过合成器、从不接触像素**。
- FLAG_SECURE 只约束"像素输出"路径，对无障碍树**无影响**（AOSP 行为与多方安全研究结论一致）。
- 这是本方案能绕过的根本原因：**换了一条不经过像素的取题通道**。

### 2.3 DPM `setScreenCaptureDisabled`

- 官方 DPM 文档明确：禁用屏幕采集的效果等价于对该用户窗口施加 `Display#FLAG_SECURE` 行为（"Disabling screen capture also prevents the content from being shown on display devices that do not have a secure video output. See Display#FLAG_SECURE"）。
- 效果范围：**用户/资料空间级**，即整屏 MediaProjection 输出全黑，系统截屏入口也直接关闭。
- 对无障碍树：同样无影响（DPM 改的是像素输出行为）。
- **未完全钉死的一点**：DPM 是否在 `MediaProjectionManagerService` 内部直接拒绝创建会话（即"连有效会话都拿不到"），在已抓取的源码路径中未找到该门控调用，推断位于 DisplayManagerService/systemui 相关路径，未逐行核实。但方案设计上**不依赖 MP 会话可用**，故此不确定性不影响成立性。

## 3. 对质疑的逐条核对

质疑原文要点（2026-12-15）："普通第三方 App 不能靠正常 MediaProjection 强行读出 FLAG_SECURE 窗口内容；CAPTURE_SECURE_VIDEO_OUTPUT 是系统组件专用权限；Android 官方将 FLAG_SECURE 定义为禁止截图及非安全显示输出；DPM 禁截屏时连有效的 MediaProjection 会话都不应获得。你的改动确定解决了这些问题吗？"

逐条回应：

1. **"第三方拿不到 FLAG_SECURE 像素"——对。** 本方案承认且从不依赖读像素。
2. **"CAPTURE_SECURE_VIDEO_OUTPUT 系统组件专用"——对，且用不到。** souti-app 走的是用户授权的 MediaProjection token（`createScreenCaptureIntent`），"普通内容→非安全显示"权限充足；安全窗口的处理结果（输出为黑）是代码里的**触发条件**，不是障碍。
3. **"DPM 场景连 MP 会话都可能拿不到"——机制成立（细节见 2.3 未钉死项）。** 正因如此，最终设计把主通道从"截屏后黑帧兜底"升级为**文本优先**：点悬浮按钮先走无障碍读题，**完全不经过 MediaProjection**，DPM 卡住会话也无所谓。
4. **所以"确定解决了吗"——取决于落点**：
   - 落点在"从 MP 拿像素"→ DPM/FLAG_SECURE 场景无解（像素就是拿不到）；
   - 落点在"无障碍文本树"（本方案）→ 只要**题干是文字且目标页面暴露文本节点**，A/B/C 三种形态在机制上均可读取并匹配（**机制上成立，未经真机验证**；图片/公式题及不暴露节点的 App 不成立，见第 7 节）；
   - **文字腿的前提**：用户开启无障碍服务；**图片/公式题**文字腿天然失效，仍需目标 App 允许截屏。

## 4. 解决方案设计

### 4.1 总策略

```
点悬浮搜索
   │
   ├─ ① 文本优先：SoutiAccessibilityService.readActiveWindowTextChecked()
   │     在实际根节点上核验授权和已确认的目标包名；需目标暴露可访问文本
   │     ├─ 读到 ≥8 字符 → searchTextFromOverlay(本地题库匹配) → 完成
   │     └─ 不足（图片题/公式题/无文本节点）→ ②
   │
   └─ ② 像素回落（保留原通道）：MediaProjection 一帧
         ├─ 正常帧 → 裁剪 → OCR → 匹配
         │            └─ OCR 为空 → ③ 文本兜底
         └─ 黑帧（均值亮度<22 且亮像素占比<2%）→ 跳过裁剪 → ③ 文本兜底
```

- **文本与像素通道独立**：文本通道只处理目标实际暴露的无障碍节点；不能保证 DPM、黑帧或所有禁截屏场景均能成功。
- 像素腿保留：允许截屏的 App、图片/公式题仍走原路径。
- 严格结论：已实现跨 App 无障碍文本读取的替代通道；"绕过截屏拒绝"仅在目标页面暴露文本节点的限定下机制上成立，未经真机攻防验证。

### 4.3 当前相机扫描与框选记忆（v1.2.1）

长按悬浮钮约 0.5 秒进入相机，对准纸面或另一块屏幕；无需拍照或手动框选。CameraX 最新帧分析 → ML Kit 中文 OCR → 连续 3 帧区域和文字内容稳定 → 本地题库匹配 → 悬浮结果卡。

- 预览保持比例，目标分析分辨率为 1920×1080，实际分辨率由设备协商；约每 800ms 分析一帧，忙时丢弃旧帧。点击预览对焦，保留暂停/继续和相册入口。
- 首轮 OCR 文字直接送匹配，不再裁剪后重复 OCR。提交匹配后暂停帧分析，关闭结果或错误卡后恢复；若用户手动暂停，则维持暂停。
- 匹配结合多行组合与长题干局部窗口，低得分或不同候选过于接近时不直接给答案；同题干、同答案、同选项记录合并。
- **截图框选记忆**独立于相机：持久保存归一化选框位置和大小，下次恢复；可继续拖动、拉伸，调整后更新记忆。相机扫描不需要选框。
- 清理相机结果中的旧截图“重新框选”入口，失败时提示重新对焦/对准题目及检查题库。

### 4.2 关键实现点

- `SoutiAccessibilityService`：AccessibilityService，`canRetrieveWindowContent="true"`；遍历前台窗口节点树收集 text + contentDescription，去重拼接；静态 `isRunning()` / `current()` 供外部探测。
- 黑帧启发式：采样均值亮度 <22 且亮像素占比 <2% 判黑（防纯白/正常页误判）。
- `ScreenCaptureService.setAppContext(Context)`：文本优先路径不启动 Service，但结果卡片渲染依赖应用上下文，由 MainActivity `onCreate` 注入。
- 匹配/展示全部复用既有 `MainActivity.searchTextFromOverlay(text)` → WebView `__souti_overlay_match` 通道，不引入新依赖。
- **合规收敛**：应用内显式授权闸门（`hasUserConsent`，默认拒绝，可撤销）覆盖所有读取路径；节点屏幕几何过滤（`getBoundsInScreen`）；移除 `flagIncludeNotImportantViews`；读取前记录前台包名审计日志（不存文本）；系统设置页可见的服务描述（`android:description` → `strings.xml`）。

## 5. 代码变更清单

### 5.1 提交 `56b40ad`（核心功能）

| 文件 | 变更 |
|------|------|
| `android/app/src/main/java/com/xiaoz/souti/SoutiAccessibilityService.java` | **新增**：无障碍服务 + 前台窗口文本树读取 |
| `android/app/src/main/res/xml/souti_accessibility_service.xml` | **新增**：服务配置（canRetrieveWindowContent=true） |
| `android/app/src/main/java/com/xiaoz/souti/MainActivity.java` | 悬浮按钮改 `tryAccessibilitySearch()` 文本优先；onCreate 注入 App 上下文；`TAG` 常量 |
| `android/app/src/main/java/com/xiaoz/souti/ScreenCaptureService.java` | `isBlackFrame` 黑帧检测 → 文本兜底；`readActiveWindowText()` 公开静态入口；`setAppContext` |
| `android/app/src/main/java/com/xiaoz/souti/NativeSearchOverlay.java` | `showStatus(Context, ...)` 支持无服务上下文渲染状态/结果卡片 |
| `android/app/src/main/java/com/xiaoz/souti/NativeOcr.java` | OCR 空结果 → 无障碍文本兜底（覆盖局部黑/裁剪落空） |
| `android/app/src/main/AndroidManifest.xml` | 注册无障碍服务（BIND_ACCESSIBILITY_SERVICE + intent-filter + meta-data） |

### 5.2 提交 `cd61294`（合规收敛，随 v1.0.3 发布）

| 文件 | 变更 |
|------|------|
| `SoutiAccessibilityService.java` | 授权闸门（`hasUserConsent`/`grantUserConsent`/`revokeUserConsent`，默认拒绝）；读取前包名/根类审计日志；节点屏幕几何过滤（`getBoundsInScreen`） |
| `MainActivity.java` | `tryAccessibilitySearch()` 三态：服务未启用→引导+回落 / 未授权→授权卡等待 / 已授权→读取 |
| `NativeSearchOverlay.java` | `showAccessibilityConsent()` 授权卡（同意并开启 / 暂不） |
| `ScreenCaptureService.java` | 静态兜底路径同过授权闸门 |
| `souti_accessibility_service.xml` | 移除 `flagIncludeNotImportantViews`；新增 `android:description` |
| `res/values/strings.xml` | 系统设置页可见的服务用途描述 |
| `docs/screenshot-blocking-bypass.md` | 文档 |

构建过程备注：build4 因 `MainActivity` 缺 `TAG` 常量编译失败（1 error），补常量后 build5 成功；build6/build7 因无障碍 API 误用失败（`getWindow()` 返回 `AccessibilityWindowInfo` 且该类型在该项目 compileSdk 下不可解析、`getScreenPositionRange` 不存在），改用 `AccessibilityNodeInfo.getPackageName()`/`getBoundsInScreen(Rect)` 后 build8 成功；`capacitor.build.gradle`/`capacitor.settings.gradle` 的换行符差异已还原，未混入提交。

### 5.3 提交 `a2ea1d2`（授权卡目标包名展示，随 v1.0.4 发布）

| 文件 | 变更 |
|------|------|
| `SoutiAccessibilityService.java` | `currentForegroundPackage()`：只读取窗口来源元数据（经无障碍根节点取包名，不枚举文本节点） |
| `MainActivity.java` | 授权卡前取包名，同意回调中读取 |
| `NativeSearchOverlay.java` | `showAccessibilityConsent(context, target, ...)`：卡片显示即将读取的目标 App |
| `docs/screenshot-blocking-bypass.md` | 最终评级（7.5）入库 |

### 5.4 同意后前台复核（build10，随 v1.0.5 发布）

| 文件 | 变更 |
|------|------|
| `SoutiAccessibilityService.java` | `lastConfirmedPackage`（内存态，不持久化）：记录同意卡上确认过的目标 App |
| `MainActivity.java` | 读取前复核"同意对象 == 当前前台"：不一致则取消本次读取、提示并针对新目标重新展示确认卡；首次同意后也经同一复核入口 |

背景：授权卡展示到用户点"同意"之间存在时间差，期间前台 App 可能切换，导致"同意时看到的目标与实际读取对象不一致"。复核后该窗口被消除（内存记录随进程生命周期，不新增持久化权限）。

### 5.5 功能完整走查（2026-12-16，静态确认）

| 链路 | 状态 |
|------|------|
| 悬浮按钮 → 文本优先（`MainActivity` L74） | ✅ |
| 授权闸门：主入口（L115）/ 黑帧兜底（`ScreenCaptureService` L214）/ OCR 为空（`NativeOcr` L28 → 静态入口 L207） | ✅ 三条路径统一 |
| 同意后前台复核：不一致 → 取消 + 重新确认（build10） | ✅ |
| 文本 <8 字符 → 回落截屏；黑帧（L157）→ 跳裁剪直接文本（L164）；OCR 空 → 文本（L28） | ✅ |
| 结果渲染不依赖 Service 生命周期（`setAppContext` 于 onCreate 注入） | ✅ |
| Manifest 服务注册 + 配置 XML + 描述字符串 | ✅ |
| 编译 | ✅ build10 `BUILD SUCCESSFUL` |

结论：**代码层面功能完整、接线正确、可构建、链路静态接通**；运行时能力（含前台切换场景的实际表现）待真机验证（见 7.4）。

### 5.6 读取入口统一：同一根节点上核验与读取（build11，随 v1.0.6 发布）

| 文件 | 变更 |
|------|------|
| `SoutiAccessibilityService.java` | 新增 `readActiveWindowTextChecked()`：授权闸门、来源可确认性、目标核对**全部在实际准备遍历的同一根节点上执行**，通过后才遍历；旧 `readActiveWindowText()`（先取根、再分两次调用）移除。新增结构化 `ReadResult`（ok/empty/no_consent/target_changed/identity_unconfirmed/root_unavailable/read_failed）。`lastConfirmedPackage` 改为持久化（仅包名元数据，不存文本，与审计策略一致），消除进程重启后已授权用户需反复重新确认的回归 |
| `MainActivity.java` | 主入口统一改走 `readActiveWindowTextChecked()`，不再"先查包名再读取"（消除检查与读取之间的窗口切换竞态）；文本 <8 字符也触发截屏回落；**首次同意回调不再忽略返回值**——文本不足时继续截屏回落，修复"同意后没反应" |
| `ScreenCaptureService.java` | 兜底路径 `readActiveWindowText(context)` 改走同一入口：黑帧/OCR 为空场景同样受"同意对象 == 实际根节点"约束；target_changed/identity_unconfirmed 有明确用户提示 |
| `NativeOcr.java` | OCR 为空兜底传 context 改走统一入口 |

背景（2026-12-17 复核发现）：build10 的目标核对存在两处遗漏——① 兜底路径只查持久授权、不核对目标；② 主入口"先查包名、再另取根节点读取"两次获取之间仍可能被窗口切换。build11 将三道检查（授权/来源/目标）与遍历合并到同一根节点上，并统一三条读取路径的入口；身份无法确认（实际根节点拿不到包名）时停止**文字**读取（主入口随后自动回落截图识别，提示文案如实为"已停止文字读取，改用截图识别"；兜底路径则提示重试/回目标页）。

### 5.7 身份无法确认时的文案修正（`17fd14c`，build12，随 v1.0.7 发布）

- 主入口 `identity_unconfirmed` 分支返回 `false` 后会回落截图识别，故"已停止读取"易被误读为整个操作结束；改为"已停止文字读取，改用截图识别"
- 兜底路径同分支文案同步改准确（该路径已是最后通道，停止即本次结束）
- README 与 bypass 文档同步该行为描述

### 5.8 弹层抢焦点导致目标核对死胡同（真机发现，`1dabac0`，build13，随 v1.0.8 发布）

- **现象**（真机 2026-12-18）：微信禁截屏页点搜题后卡在"正在读取文字… / 前台应用已切换"死胡同卡片，悬浮按钮消失、无重试入口，多张卡片叠放。
- **根因**：状态卡/授权卡/错误卡窗口未设 `FLAG_NOT_FOCUSABLE`，显示后即抢成无障碍"活动窗口"；随后 `getRootInActiveWindow()` 读到的是本应用弹层（`com.xiaoz.souti`）而非目标 App，目标核对正确判定"同意对象 ≠ 实际窗口"后取消读取——检查逻辑本身正确，但活动窗口已被本应用弹层抢占，永远读不到目标。
- **修复**：① 所有弹层窗口加 `FLAG_NOT_FOCUSABLE`（触摸/点击不受影响）；② `show()` 统一先 `close()` 旧卡，防多卡叠放；③ `close()` 时自动恢复悬浮按钮，任何状态结束后都有重试入口。

### 5.9 隔屏拍照→相册选图搜题（`5b12be2`，build14，随 v1.0.8 发布）

- **动机**（真机诊断结论，见第 8 章）：微信 XWeb 页面像素、文本、复制三通道同时封死，标准 API 到头；相机拍到的是光子，不受 FLAG_SECURE 限制。
- **实现**：长按悬浮按钮 500ms → `ACTION_PICK` 相册选图 → 两遍采样解码（目标边长 4096，控制内存）→ 复用现有 ML Kit 中文 OCR → 本地题库匹配，与裁剪层同一条结果链路。
- **拖动与长按共存**：按下后 500ms 无拖动触发长按；移动超过 3dp 即取消长按转为拖动，互不干扰。

### 5.10 历史：应用内相机实时取景搜题（build20，v1.0.9）

以下为 v1.0.9 当时的设计和构建记录，不代表当前操作。当前已改为 4.3 节的自动扫描，后续修复见 5.11～5.12。

- **动机**（在 5.9 基础上进一步减少操作步数）：拍照兑底需要“拿起另一台设备（或隔一段距离）拍屏幕”再回相册选图，步骤多、摩尔纹控制靠经验。相机**实时取景**让用户在取景画面里当场调距离/角度/对焦来消除摩尔纹和反光，对准后即可一键识别，无需拍照。
- **入口**：长按悬浮按钮 500ms 从“相册选图”升级为“应用内相机实时取景搜题”（`CameraSearchActivity`）；实时取景内保留“相册”按钮作为兜底，相机不可行时仍可回相册选图。
- **实现**：CameraX 1.2.3（`camera-core`/`camera-camera2`/`camera-lifecycle`/`camera-view`）`ImageAnalysis` 实时分析流（`STRATEGY_KEEP_ONLY_LATEST`、`OUTPUT_IMAGE_FORMAT_RGBA_8888`、`setOutputImageRotationEnabled(true)`、目标 1280×720）；分析线程只保留最新一帧引用（`frameLock` 保护，`analyze()` 回调内先关旧帧再存新帧，只保留引用不做持续识别，节流省电）。点“搜”时才消费当前帧 → 复用现有 ML Kit 中文 OCR → 本地题库匹配 → 结果卡（WindowManager 全局弹层，直接显示在目标 App 页面上方，不抢回本 App 前台）。
- **与 1.2.3 API 严格对齐（build15→20 连续编译失败后逐条钉死）**：
  1. `ProcessCameraProvider.getInstance(Context)` 返回 **Guava** 的 `com.google.common.util.concurrent.ListenableFuture`（非 `androidx.concurrent`；`androidx.concurrent:concurrent-futures` 1.0.0/1.1.0 的 jar 都只有 `androidx/concurrent/futures/` 子包，不含顶层 `ListenableFuture`，此前误用导致“程序包 androidx.concurrent 不存在”）。Guava `listenablefuture` 由 `camera-core` 1.2.3 传递引入，无需显式声明。
  2. `setAnalyzer(Executor, ImageAnalysis.Analyzer)` 是 **`ImageAnalysis` 实例方法**，不在 `Builder` 上（1.2.3 无 `Builder.setAnalyzer`）。
  3. 1.2.3 的 `ImageProxy` **没有 `toBitmap()`**：手动 RGBA_8888 → ARGB `Bitmap`（开启旋转后 buffer 已正立，降采样到宽 1280 以内，OCR 足够且快）。
  4. 1.2.3 的 `Camera` 接口**没有 `close()`**：生命周期销毁用 `ProcessCameraProvider.unbindAll()` 解绑（Activity 销毁时也会自动解绑）。
- **验证状态**：build20 `assembleDebug` 编译通过（14s）+ 代码静态走查；**尚未真机实测**（装机时设备 USB 授权过期为 unauthorized，待重新授权后补测）。相机实时取景链路对 FLAG_SECURE 页面的有效性属“机制成立、待真机坐实”，与 8.4 通道矩阵一致。

### 5.11 v1.2.0：自动扫描与结果控制（`1540027`）

- 承接框选记忆提交 `38af034`：按归一化坐标持久保存选框位置与大小，恢复后可继续调整。
- 相机预览改为等比例显示，支持点击对焦，主流程移除手动框选，自动识别稳定文字后检索。
- 直接复用首轮 OCR 文字；增加文字内容稳定检测、同题重试、多行组合检索、低置信度及歧义拦截。
- 提交匹配即暂停，关闭结果/错误卡后自动恢复；清理失败提示中的旧框选说明。
- 完成构建、USB 安装、简单匹配检查，用户单题复测反馈正确。详见 [v1.2.0](releases/v1.2.0.md)。

### 5.12 v1.2.1：长题片段检索与稳定触发（`104a985`）

- 失败样本表明：长题只识别到末尾且漏字时，整题长度惩罚把正确候选压到约 0.089；新增局部窗口比较后，同一片段命中对应题目，约 0.884。
- 合并题干、答案和选项均相同的重复记录；保留不同题目间的歧义拦截。
- 连续稳定帧从 2 帧提高到 3 帧，减少镜头移动时提前提交。
- 使用 USB 手机实际 2002 条题库只读对照；新增 `scripts/diagnose-connected-scan.mjs`。用户安装修复后反馈“现在能稳定出结果了”。详见 [v1.2.1](releases/v1.2.1.md)及 8.7。

## 6. 发布记录

### 6.1 当前与上一版

| 项目 | v1.2.1（当前） | v1.2.0（历史） |
|---|---|---|
| 代码提交 | `104a985` | `1540027` |
| Android versionCode / versionName | 121 / 1.2.1 | 120 / 1.2.0 |
| 构建 | 前端 + Capacitor + assembleDebug 通过 | 前端 + Capacitor + assembleDebug 通过 |
| 资产 | app-debug.apk，74,162,336 字节，uploaded | app-debug.apk，74,162,128 字节，uploaded |
| SHA-256 | `689bc08e5f11426fb983c5e7f5b7b90d0250d941df1dad8ae212b71a796f2ead` | `62f1e15a9621ef06c22c56db81d1579e331dfc8421a8bab8a73700c7e9e37db2` |
| 发布页 | [v1.2.1](https://github.com/Vendetta-86/souti-app/releases/tag/v1.2.1) | [v1.2.0](https://github.com/Vendetta-86/souti-app/releases/tag/v1.2.0) |

标签为 annotated tag，资产均为 debug 签名测试 APK。文档后续同步提交不改变上述版本的标签与 APK。

### 6.2 v1.0.x 历史记录

| 项目 | v1.0.9（留档） | v1.0.8（留档） | v1.0.7（留档） | v1.0.6（留档） | v1.0.5（留档） | v1.0.4（留档） | v1.0.3（留档） | v1.0.2（留档） |
|------|------|------|------|------|------|------|------|------|
| Tag | `v1.0.9`（annotated） | `v1.0.8`（annotated，位于 `c96e358`） | `v1.0.7`（annotated） | `v1.0.6`（annotated） | `v1.0.5`（annotated） | `v1.0.4`（annotated） | `v1.0.3`（annotated） | `v1.0.2`（annotated） |
| Release | id 487887437 | id 487622514 | id 486203495 | id 486134597 | id 484883771 | id 484810390 | id 484772636 | id 483338070 |
| 对应提交 | `f30fa1d`（build20，含 `5b12be2`、`1dabac0`、`17fd14c` 全部功能） | `c96e358`（含 `5b12be2`、`1dabac0`、`17fd14c` 全部功能） | `17fd14c`（含 `90dc29f`、`215f300` 全部功能） | `90dc29f`（含 `215f300`、`f48d09a`、`a2ea1d2`、`cd61294`、`56b40ad` 全部功能） | `f48d09a`（含 `a2ea1d2`、`cd61294`、`56b40ad` 全部功能） | `a2ea1d2`（含 `cd61294`、`56b40ad` 全部功能） | `cd61294`（含 `56b40ad` 全部功能） | `56b40ad` |
| 资产 | `app-debug.apk` 85,117,151 字节，state=uploaded（build20） | `app-debug.apk` 73,915,888 字节，state=uploaded（build14） | `app-debug.apk` 73,915,888 字节（build12） | `app-debug.apk` 73,915,888 字节（build11） | `app-debug.apk` 73,915,888 字节（build10） | `app-debug.apk` 73,915,888 字节（build9） | `app-debug.apk` 73,915,888 字节（build8） | `app-debug.apk` 73,511,291 字节（build5） |
| 下载 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.9 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.8 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.7 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.6 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.5 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.4 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.3 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.2 |

注：Release id 与资产 state 均经发布后当日同步提交核对并补入；各版 APK 构建号见上表（v1.0.9=build20、v1.0.8=build14、v1.0.7=build12、v1.0.6=build11、v1.0.5=build10、v1.0.4=build9、v1.0.3=build8、v1.0.2=build5）。

发布过程备注：Release 中文名首次经 PowerShell `Invoke-RestMethod` 发送变 `?`，已用 curl + UTF-8 JSON 文件修复并服务端复核（两版均复核通过）；上传走 `uploads.github.com` REST 接口，git 凭据管理器凭据直接可用（`gh` CLI token 当时已失效 401，未使用）。

## 7. 边界与验证状态（严格版，经复核修订）

### 7.1 已建立的结论

- **实现了"跨 App 无障碍文本读取"的替代通道**（提交 `56b40ad` 代码复核确认）：悬浮按钮优先遍历 `getRootInActiveWindow()` 节点树的 text + contentDescription，读到 ≥8 字符即直接送入本地题库匹配，**不启动 MediaProjection**；黑帧时回落到同一路径。
- **未读取 FLAG_SECURE 保护的像素**：方案改变的是数据来源——从"屏幕像素"变为"目标 App 自己暴露给无障碍服务的语义文本"。机制成立的限定条件：**目标页面暴露了文本节点**。
- 已验证项：`assembleDebug` 编译通过 + 代码静态审查 + 全链路接线走查（见 5.5）。机制依据（FLAG_SECURE 涂黑于合成器层、无障碍树独立于像素、DPM 等价于 FLAG_SECURE 行为）有 AOSP 源码/官方文档支撑。
- 生效前提：系统级无障碍服务已启用 + 用户在应用内明确授权（v1.0.3 起，两道闸门缺一不可）。

### 7.2 逐项结论表

| 判断项 | 结论 |
|---|---|
| 读出受保护截图的真实像素 | 未实现，也不可能由普通第三方 API 实现 |
| 在目标页面暴露文本节点时检索到题干 | 机制上成立（真机验证：原生 View 页面读取得成功；微信 XWeb 页面不暴露节点，见第 8 章） |
| 绕过所有防截屏/DPM 场景 | **未证明**——"A/B/C 全部绕过"属过强表述；真机证实存在"像素+文本+复制"三重封锁场景（微信 XWeb），标准通道全部失效，只能走相机拍照兑底 |
| 对图片题、公式、Canvas/自绘题面有效 | 不成立（截屏 OCR 或拍照兑底才有效） |
| 目标 App 不暴露无障碍节点时有效 | 不成立（真机实证：微信 XWeb 页面无障碍树仅 1 个空节点） |
| 已完成真机验证 | 部分（build13/build14 真机：焦点抢占 bug 复现与修复验证、微信 XWeb 三重封锁诊断、通道矩阵实测；详见第 8 章） |

### 7.3 风险

1. **范围过宽（已收敛）**：服务未限制目标包名，读取的是活动窗口的完整无障碍节点树，可接触任意前台 App 的可访问文本。为最小权限已做以下收敛（构建验证通过）：
   - **应用内显式授权闸门**：用户未在应用内点"同意"前，任何路径（主入口/黑帧兜底/OCR 为空兜底）都不读取屏幕文本；同意可随时撤销（SharedPreferences，默认拒绝）。
   - **屏幕几何过滤**：只处理与屏幕相交的节点，跳过离屏/陈旧子树。
   - **移除 `flagIncludeNotImportantViews`**：不再主动纳入"非重要视图"，读取范围收缩到系统默认认为重要的节点。
   - **读取前审计日志**：每次读取记录前台包名与根类名到 logcat（不存储读取到的文本内容）。
   - **系统设置页可见的服务描述**（XML `android:description`）：说明用途（本地题库匹配）、范围（仅当前页面可见文字）、可关闭。
   - **同意时刻范围可见**（`a2ea1d2`，build9 验证）：授权卡上显示**即将读取的目标 App 包名**（`currentForegroundPackage()` 只读取窗口来源元数据，不枚举文本节点），用户同意前即看到实际读取范围。
   - **同意后目标复核**（build10 引入，build11 强化）：记录同意时确认的目标包名；每次读取前复核"同意对象 == 实际读取窗口"，不一致则取消本次读取并针对新目标重新展示确认卡，不静默读取。build11 起复核与读取在**同一根节点**上进行，覆盖全部三条读取路径（主入口/黑帧兜底/OCR 为空兜底）；身份无法确认时停止**文字**读取（主入口随后回落截图识别，不阻断本次搜题）。
   - 仍属跨 App 读取（这是功能本身决定的），但授权可见、范围可验证、可撤销。**范围未收窄到受控目标**：搜题是任意做题 App 场景，无法用单一包名白名单限定，因此采用"同意时展示具体目标包名 + 仅屏内节点 + 点击时读取"的组合控制，而非包名硬编码。
2. **发布合规风险**：Google Play 明确禁止使用 Accessibility API 绕过 Android 的安全或隐私控制；本方案用途即"绕过 FLAG_SECURE"，会显著增加审核拒绝、下架或账号处罚风险（[Google Play Accessibility API 政策](https://support.google.com/googleplay/android-developer/answer/18977446)、[AccessibilityService 使用要求](https://support.google.com/googleplay/android-developer/answer/10964491)）。即便不上传网络，读取范围与用途本身仍是风险点。上列收敛（显式授权 + 最小化声明 + 用途描述）是降低审核风险的标准动作，不能消除"用途即绕过"这一根本风险。

### 7.4 已知剩余项

- 当前相机扫描已有 USB 安装后的用户正确结果及稳定性反馈；尚未完成大样本准确率、所有题型、连续长时间扫描和完整生命周期回归。
- 实际识别可能只包含局部题干、漏字或镜头移动期间的另一道题；片段检索与连续 3 帧稳定检测改善这些情况，但不能保证全部命中。
- 当前反馈不能据此认定所有 XWeb、DPM 或受保护页面均已验证成功；相机观察外部题面，不读取受保护屏幕像素。

- 真机 DPM（设备管理策略禁截屏）场景未实测；FLAG_SECURE 场景已实测（2026-12-18 真机，微信 XWeb 页面，见第 8 章）。
- 无障碍读节点树耗时、结果弹层在目标 App 前台时的展示表现：build13 起弹层不抢焦点，弹层展示链路真机已通（用户确认"其他无禁截屏的页面正常搜索"）；禁截屏页面因微信 XWeb 不暴露节点无法在真机上产生文本通道正例（见第 8 章通道矩阵）。
- 单线程语义下的竞态已在检查层面闭合（核对与遍历同一根节点）；Android 无障碍框架跨线程的窗口切换原子性无法由应用层完全消除，残余窗口以"实际根节点身份核对"为最终闸门（build13 真机复现过一次由此引发的死胡同，属活动窗口抢占而非竞态，已修复，见 5.8）。
- "DPM 是否拒绝创建 MP 会话"的具体门控位置未逐行钉死（见 2.3）。

### 7.5 当前评级（同步至 v1.2.1）

| 项目 | 结论 |
|---|---|
| 代码链路存在 | 是 |
| 用户同意与最小化优于 v1.0.2 | 是 |
| 能读取受保护像素 | 否 |
| 题面暴露标准文本节点时可能命中 | 是（机制成立；微信 XWeb 页面属不暴露节点的场景，真机实证为空） |
| 对所有“禁止截屏”形态都有效 | 否；相机是外部取景输入，不能恢复系统截图权限，也不能保证所有题面识别成功 |
| 已证实真机成功 | 部分：普通页面已有成功反馈；v1.2.0～v1.2.1 相机扫描安装后用户确认正确并反馈能稳定出结果。DPM、原生禁截屏文本正例及特定 XWeb 场景的完整验收仍不能据此补全 |

**评级**：本版为"**具备显式确认与最小化措施的跨 App 无障碍文本匹配实验实现**"（静态实现完整度从"概念验证"提升至此；不能认定为已证明成功绕过截屏保护，更不适合作为正式面向第三方 App 的发布能力）。核心能力如实表述为：**用户开启无障碍服务并同意授权后，读取任意前台 App 暴露给无障碍树的文本，再用本地题库匹配**——未读取 FLAG_SECURE 页面像素，也未恢复被系统关闭的截图能力。即使加入同意卡，此类用法仍面临 Google Play 对 Accessibility API 绕过系统安全/隐私控制的明确限制（见 7.3-2）。

**当前结论**：无障碍通道依赖目标暴露文本及用户授权；相机通道使用外部题面取景，通过连续 3 帧稳定检测、OCR 和长题片段匹配完成本地搜题，已有安装后成功及稳定性反馈。截图框选记忆与结果关闭后恢复扫描均已实现；不能据此宣称读取受保护像素或覆盖所有题目。

## 8. 真机诊断记录（2026-12-18）

8.1～8.6 为 build13～20 的历史排障记录；8.7 补充 v1.2.0～v1.2.1 当前扫描诊断。历史“待装机”等状态仅描述当时条件，以 7.4、7.5 和 8.7 为当前验证状态。

### 8.1 环境与复现条件

- 设备：Android 16（SDK 36），1440×3168，USB 调试连接（adb 直连）
- 目标页面：微信小程序答题页（`com.tencent.mm` / `AppBrandUI01`，XWeb/X5 内核渲染）
- App 版本线：build12（v1.0.7）→ 真机复现卡死 → build13（焦点修复）→ build14（拍照兑底）

### 8.2 问题一：搜题后卡死（build12 真机复现）

**现象**：禁截屏页点搜题后，界面卡在"正在读取文字… / 前台应用已切换，已取消本次读取（目标: com.tencent.mm…）"，叠着"搜题未完成"卡片；悬浮按钮消失，用户无任何重试入口。截屏显示当时前台仍是微信小程序页。

**排查与证据**：

1. `dumpsys activity`：前台是 `com.tencent.mm/.plugin.appbrand.ui.AppBrandUI01`；本地搜题 `MainActivity` 处于 paused 后台，进程存活（PID 17328，无 ANR/崩溃）。
2. `dumpsys window`：本地搜题有 3 个 overlay 窗口（悬浮钮 + 状态卡 + 错误卡），证实多卡叠放；状态卡窗口无 `FLAG_NOT_FOCUSABLE`。
3. 日志与代码核对定位根因：点搜索 → 截屏帧黑（FLAG_SECURE）→ 显示"正在读取文字…"状态卡 → **该可聚焦窗口抢成无障碍活动窗口** → 随后 `getRootInActiveWindow()` 读到的活动窗口是本应用弹层（`com.xiaoz.souti`）而非微信 → 目标核对"同意对象(com.tencent.mm) ≠ 实际窗口(com.xiaoz.souti)"正确判定不一致 → 取消读取。检查逻辑本身正确，死胡同由"弹层抢活动窗口"造成；且所有死胡同分支不恢复悬浮按钮，用户无路可走。

**修复（`1dabac0`，build13）**：① 所有弹层窗口加 `FLAG_NOT_FOCUSABLE`；② `show()` 统一先 `close()` 旧卡；③ `close()` 自动恢复悬浮按钮。build13 装机后用户确认"其他无禁截屏的页面正常搜索"，死胡同复现不再出现。

### 8.3 问题二：修复后禁截屏页仍"未读取足够文字"（build13 真机诊断）

**现象**：焦点修复后，微信禁截屏页点搜题仍反复提示"搜题未完成，未读取足够文字"；其他无禁截屏页面正常。

**排查与证据（三条独立证据，均直接来自设备）**：

1. **像素通道被封**：`dumpsys window` 显示该页窗口标志含 `SECURE`；`dumpsys SurfaceFlinger` 显示对应 layer 标记 `(Secure) com.tencent.mm/...AppBrandUI01`——安全标记在**合成器内核层面**生效，MediaProjection/虚拟显示/系统截屏拿到的必是黑帧，无任何标准 API 可取像素。（另：本机 `dumpsys SurfaceFlinger --screenshot` 在 Android 16 上不可用，未产生文件，与结论无关。）
2. **文本通道为空**：`uiautomator dump`（与 App 内 `getRootInActiveWindow()` 同数据源）返回整页**仅 1 个节点**：空 text、空 content-desc 的根 FrameLayout，0 个子节点——XWeb/X5 在该环境不把 DOM 桥接到系统无障碍树，文本通道读到的确为零字符，非阈值（8 字符）或过滤逻辑问题。
3. **页面层级印证**：`dumpsys activity top` 的 View 层级显示页面主体是 `com.tencent.xweb.pinus.PSWebview` + `XWebTextureView`（GPU 纹理绘制），不经过标准 View 体系；用户同时确认页面上**长按复制也无效**（复制通道也封）。

**结论**：该页面是"像素（SECURE）+ 无障碍树（XWeb 不桥接）+ 复制（页面禁用）"**三重封锁**，标准 API 全部到头。这是目标 App 防抓取的真实上限，App 提示"未读取足够文字"是如实反馈而非 bug。

**尝试过的路（结论汇总）**：

| 尝试 | 结果 |
|---|---|
| MediaProjection/虚拟显示截帧 | ❌ 合成器层 Secure 涂黑，黑帧 |
| 系统截屏 API / screencap | ❌ 同上（用户端亦提示"该页面无法截屏"） |
| SurfaceFlinger `--screenshot` 回读 | 本机 Android 16 不支持该参数，且 Secure 层在合成器层涂黑，无额外收益 |
| 无障碍文本树 | ❌ XWeb 不桥接 DOM，树为空（真机实证） |
| 剪贴板（页面内复制） | ❌ 页面禁用选择/复制 |
| 相机隔屏拍照 → 相册选图 → 本地 OCR | ✅ 相机拍到的是光子，不受 FLAG_SECURE 限制；已内置（`5b12be2`，build14，长按悬浮按钮 500ms 触发） |
| 应用内相机实时取景 → 一键 OCR | ✅ 同上，且步骤更少；已内置（build20，v1.0.9，长按入口升级为实时取景，相册兑底保留） |

### 8.4 历史通道矩阵（含机制判断，非所有格子均为实测）

本表保留当时的排障判断；“相机可用”指存在外部取景路径，不代表每类页面都有端到端实测。当前相机进展见 8.7。

| 页面类型 | 截屏+OCR | 无障碍文本 | 相机通道（拍照兑底/实时取景） |
|---|---|---|---|
| 无禁截屏普通页面 | ✅ | 不依赖 | 不需要 |
| 禁截屏 + 原生 View 文本页面 | ❌ 黑帧 | ✅（机制成立；节点暴露即能读） | 备用 |
| 禁截屏 + XWeb/不暴露节点的 WebView 页面（如本次微信页） | ❌ 黑帧 | ❌ 树为空 | ✅ 唯一可行 |
| 图片题/公式/Canvas 自绘 | ✅（截屏正常时） | ❌ | ✅ |

### 8.5 历史遗留及当前进展

- build14 当时缺少指定微信 XWeb 页拍照正例；后续扫描成功反馈不能自动等同于该指定场景已验收。
- build20 当时因 USB unauthorized 未完成安装；此阻塞已解除，v1.2.0～v1.2.1 已 USB 安装和复测，见 8.7。
- DPM（设备管理策略禁截屏）场景仍未实测。
- 原生禁截屏页（如银行/密码类 App 的 TextView 页面）的文本通道正例待补，以坐实 8.4 矩阵第二行。

### 8.6 相机实时取景编译排障记录（build15→20）

实时取景功能（`CameraSearchActivity`）从 build15 到 build20 连续 6 次编译失败，逐条钉死后才通过。记录如下，供后续升级 CameraX 或复用代码时避免重踩：

| build | 错误 | 根因 | 修复 |
|---|---|---|---|
| build15 | `ProcessCameraProvider` 无 `getFuture()` 方法 | 1.2.3 的 `getInstance()` 直接返回 `ListenableFuture`，无需 `getFuture()`（那是 1.3.x 的 API） | 改为直接 `addListener(..., ContextCompat.getMainExecutor(this))` |
| build16 | `import androidx.camera.core.Analyzer` 不存在 | 1.2.3 无顶层 `Analyzer`，`Analyzer` 是 `ImageAnalysis.Analyzer` 嵌套接口 | 改嵌套 `new ImageAnalysis.Analyzer() { analyze(ImageProxy proxy) {...} }` |
| build17/18 | 程序包 `androidx.concurrent` 不存在 | 误以为 `getInstance()` 返回 `androidx.concurrent.ListenableFuture`。实证：CameraX 1.2.3 字节码 57 个引用全部指向 Guava 的 `com/google/common/util/concurrent/ListenableFuture`；且 `androidx.concurrent:concurrent-futures` 1.0.0/1.1.0 的 jar（sha256 与 Google 官方 `.module` 一致）都只有 `androidx/concurrent/futures/` 子包，无顶层 `ListenableFuture` | 改用 `com.google.common.util.concurrent.ListenableFuture`（Guava 由 camera-core 1.2.3 传递引入，无需显式依赖） |
| build19 | 3 个错误：`Builder` 无 `setAnalyzer`；`ImageProxy.toBitmap()` 不存在；`Camera.close()` 不存在 | 三处都是“按 1.3.x API 写、实际是 1.2.3”的不匹配。对 1.2.3 classes.jar 逐类 javap + 源码 jar 核对确认 | ① `setAnalyzer` 移到 `ImageAnalysis` 实例上；② 自写 `proxyToBitmap()`（改为 `OUTPUT_IMAGE_FORMAT_RGBA_8888` + `setOutputImageRotationEnabled(true)` 后，直接按行 stride 拷贝转 ARGB Bitmap，免手动 YUV 转换）；③ 销毁改 `provider.unbindAll()` |
| build20 | — | — | ✅ `assembleDebug` 通过（14s，85,117,151 字节 APK） |

经验：升级/降级 CameraX 小版本时，不要凭记忆写 API——对着目标版本 classes.jar `javap` + 官方 sources jar 逐方法核对；`ListenableFuture` 的归属（Guava vs androidx.concurrent）是 1.2.x 与 1.3.x 最容易踩的坑。

### 8.7 v1.2.0～v1.2.1 实时扫描失败样本与修复验证

1. USB 设备 `10AEBC1JY3001RE`（V2408A）连接正常，读取手机本地 IndexedDB，实际题库 2002 条。旧 logcat 未保留 OCR 原文及得分，不能直接据旧日志判断所有失败原因。
2. 失败结果页截图显示 OCR：“口装置错误转发至安控装置，造成南电网异常波动。此次事故暴露的问题有”。对应题库的长题包含“西南电网”；原始匹配排序第一但仅约 0.089，被阈值过滤。v1.2.1 片段比较为约 0.884，命中对应题目，合并重复记录。
3. 用户另提供赣江站误操作原题，手机实库完整文本得分 1.00；附带一段沂蒙站前缀的输入约 0.732，均匹配赣江站题，题库答案 ABCEF。它与上述 OCR 片段是不同题目，不能混为同一题的识别前后结果；由此保留提前提交/旧题对应关系的排查边界。
4. 自动提交改为连续 3 帧稳定；本地检查覆盖局部片段漏字、重复题合并、无关文字拒绝及空输入。前端、Android 构建通过，USB 安装成功，用户反馈“现在能稳定出结果了”。
5. 当前实测结论是样本可命中及用户稳定性反馈，不是统计准确率，不证明所有防截屏页面均可用。诊断脚本及使用方法见 [v1.2.1 发布说明](releases/v1.2.1.md)。
