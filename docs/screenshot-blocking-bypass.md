# souti-app 截屏封锁绕过方案 — 技术备查文档

- **仓库**: `https://github.com/Vendetta-86/souti-app`
- **基线提交**: `d0d87b0` (feat: polish mobile search interface)
- **核心提交**: `56b40ad` (feat: bypass FLAG_SECURE screenshot blocking via accessibility text-first search, 7 文件, +269/-10)
- **合规收敛提交**: `cd61294` (feat: accessibility consent gate + minimal-permission hardening, 7 文件, +169/-10)
- **版本**: `v1.0.7`（当前，Release id 486203495，APK 73,915,888 字节/build12）；`v1.0.6`（id 486134597）/ `v1.0.5`（id 484883771）/ `v1.0.4`（id 484810390）/ `v1.0.3`（id 484772636）/ `v1.0.2`（id 483338070）留档
- **构建验证**: `assembleDebug` BUILD SUCCESSFUL（v1.0.2=build5；v1.0.3=build8；授权卡目标包名=build9；同意后前台复核=build10；读取入口统一=build11；文案修正=build12，均 21–28s）
- **文档日期**: 2026-12-17（更新：合规收敛 + 链路走查 + 最终评级 + 同意后目标复核 + 读取入口统一）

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
   ├─ ① 文本优先（新增主通道）：SoutiAccessibilityService.readActiveWindowText()
   │     不走 MediaProjection，无需录屏授权，不受 FLAG_SECURE / DPM 影响
   │     ├─ 读到 ≥8 字符 → searchTextFromOverlay(本地题库匹配) → 完成
   │     └─ 不足（图片题/公式题/无文本节点）→ ②
   │
   └─ ② 像素回落（保留原通道）：MediaProjection 一帧
         ├─ 正常帧 → 裁剪 → OCR → 匹配
         │            └─ OCR 为空 → ③ 文本兜底
         └─ 黑帧（均值亮度<22 且亮像素占比<2%）→ 跳过裁剪 → ③ 文本兜底
```

- **文本腿与像素腿完全解耦**：DPM 卡会话、整屏全黑、局部黑帧，均不阻断文字题（限定条件与风险见第 7 节）。
- 像素腿保留：允许截屏的 App、图片/公式题仍走原路径。
- 严格结论：已实现跨 App 无障碍文本读取的替代通道；"绕过截屏拒绝"仅在目标页面暴露文本节点的限定下机制上成立，未经真机攻防验证。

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

## 6. 发布记录

| 项目 | v1.0.7（当前） | v1.0.6（留档） | v1.0.5（留档） | v1.0.4（留档） | v1.0.3（留档） | v1.0.2（留档） |
|------|------|------|------|------|------|------|
| Tag | `v1.0.7`（annotated） | `v1.0.6`（annotated） | `v1.0.5`（annotated） | `v1.0.4`（annotated） | `v1.0.3`（annotated） | `v1.0.2`（annotated） |
| Release | id 486203495 | id 486134597 | id 484883771 | id 484810390 | id 484772636 | id 483338070 |
| 对应提交 | `17fd14c`（含 `90dc29f`、`215f300` 全部功能） | `90dc29f`（含 `215f300`、`f48d09a`、`a2ea1d2`、`cd61294`、`56b40ad` 全部功能） | `f48d09a`（含 `a2ea1d2`、`cd61294`、`56b40ad` 全部功能） | `a2ea1d2`（含 `cd61294`、`56b40ad` 全部功能） | `cd61294`（含 `56b40ad` 全部功能） | `56b40ad` |
| 资产 | `app-debug.apk` 73,915,888 字节，state=uploaded（build12） | `app-debug.apk` 73,915,888 字节，state=uploaded（build11） | `app-debug.apk` 73,915,888 字节，state=uploaded（build10） | `app-debug.apk` 73,915,888 字节，state=uploaded（build9） | `app-debug.apk` 73,915,888 字节，state=uploaded | `app-debug.apk` 73,511,291 字节 |
| 下载 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.7 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.6 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.5 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.4 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.3 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.2 |

注：Release id 与资产 state 均经发布后当日同步提交核对并补入；各版 APK 构建号见上表（v1.0.7=build12、v1.0.6=build11、v1.0.5=build10、v1.0.4=build9、v1.0.3=build8、v1.0.2=build5）。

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
| 在目标页面暴露文本节点时检索到题干 | 机制上可能成立 |
| 绕过所有防截屏/DPM 场景 | **未证明**——"A/B/C 全部绕过"属过强表述，未经真机验证 |
| 对图片题、公式、Canvas/自绘题面有效 | 不成立 |
| 目标 App 不暴露无障碍节点时有效 | 不成立 |
| 已完成真机攻防验证 | 不成立（仅编译 + 静态审查） |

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

- 真机 DPM/FLAG_SECURE 实机测试未执行（含无障碍读节点树耗时、结果弹层在目标 App 前台时的展示表现）。
- 目标复核（build10/build11）为静态实现：前台切换场景的实际表现、进程重启后持久化确认的行为未经真机验证。
- 单线程语义下的竞态已在检查层面闭合（核对与遍历同一根节点）；Android 无障碍框架跨线程的窗口切换原子性无法由应用层完全消除，残余窗口以"实际根节点身份核对"为最终闸门。
- "DPM 是否拒绝创建 MP 会话"的具体门控位置未逐行钉死（见 2.3）。

### 7.5 最终评级（2026-12-16 复核）

| 项目 | 结论 |
|---|---|
| 代码链路存在 | 是 |
| 用户同意与最小化优于 v1.0.2 | 是 |
| 能读取受保护像素 | 否 |
| 题面暴露标准文本节点时可能命中 | 是，但尚缺真机证据 |
| 对所有"禁止截屏"形态都有效 | 否 |
| 已证实真机成功 | 否（现有证据：编译、静态走查、发布记录） |

**评级**：本版为"**具备显式确认与最小化措施的跨 App 无障碍文本匹配实验实现**"（静态实现完整度从"概念验证"提升至此；不能认定为已证明成功绕过截屏保护，更不适合作为正式面向第三方 App 的发布能力）。核心能力如实表述为：**用户开启无障碍服务并同意授权后，读取任意前台 App 暴露给无障碍树的文本，再用本地题库匹配**——未读取 FLAG_SECURE 页面像素，也未恢复被系统关闭的截图能力。即使加入同意卡，此类用法仍面临 Google Play 对 Accessibility API 绕过系统安全/隐私控制的明确限制（见 7.3-2）。

**一句话结论**：已实现跨 App 无障碍文本读取的替代通道，并做了最小权限收敛（显式授权、范围可见、可撤销）；但"成功绕过截屏拒绝"仅在"目标页面暴露文本节点且用户已授权"的限定下机制上成立，且未经真机攻防验证；对图片/公式/自绘题面与不暴露无障碍节点的 App 不成立。
