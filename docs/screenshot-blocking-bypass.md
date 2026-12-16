# souti-app 截屏封锁绕过方案 — 技术备查文档

- **仓库**: `https://github.com/Vendetta-86/souti-app`
- **基线提交**: `d0d87b0` (feat: polish mobile search interface)
- **本次提交**: `56b40ad` (feat: bypass FLAG_SECURE screenshot blocking via accessibility text-first search, 7 文件, +269/-10)
- **版本**: `v1.0.2`（Release id 483338070，含 `app-debug.apk` 资产）
- **构建验证**: `assembleDebug` BUILD SUCCESSFUL（build5）
- **文档日期**: 2026-12-16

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
   - 落点在"无障碍文本树"（本方案）→ 只要**题干是文字**，A/B/C 三种形态全部绕过；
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

- **文本腿与像素腿完全解耦**：DPM 卡会话、整屏全黑、局部黑帧，均不阻断文字题。
- 像素腿保留：允许截屏的 App、图片/公式题仍走原路径。

### 4.2 关键实现点

- `SoutiAccessibilityService`：AccessibilityService，`canRetrieveWindowContent="true"`；遍历前台窗口节点树收集 text + contentDescription，去重拼接；静态 `isRunning()` / `current()` 供外部探测。
- 黑帧启发式：采样均值亮度 <22 且亮像素占比 <2% 判黑（防纯白/正常页误判）。
- `ScreenCaptureService.setAppContext(Context)`：文本优先路径不启动 Service，但结果卡片渲染依赖应用上下文，由 MainActivity `onCreate` 注入。
- 匹配/展示全部复用既有 `MainActivity.searchTextFromOverlay(text)` → WebView `__souti_overlay_match` 通道，不引入新依赖。

## 5. 代码变更清单（提交 `56b40ad`）

| 文件 | 变更 |
|------|------|
| `android/app/src/main/java/com/xiaoz/souti/SoutiAccessibilityService.java` | **新增**：无障碍服务 + 前台窗口文本树读取 |
| `android/app/src/main/res/xml/souti_accessibility_service.xml` | **新增**：服务配置（canRetrieveWindowContent=true） |
| `android/app/src/main/java/com/xiaoz/souti/MainActivity.java` | 悬浮按钮改 `tryAccessibilitySearch()` 文本优先；onCreate 注入 App 上下文；`TAG` 常量 |
| `android/app/src/main/java/com/xiaoz/souti/ScreenCaptureService.java` | `isBlackFrame` 黑帧检测 → 文本兜底；`readActiveWindowText()` 公开静态入口；`setAppContext` |
| `android/app/src/main/java/com/xiaoz/souti/NativeSearchOverlay.java` | `showStatus(Context, ...)` 支持无服务上下文渲染状态/结果卡片 |
| `android/app/src/main/java/com/xiaoz/souti/NativeOcr.java` | OCR 空结果 → 无障碍文本兜底（覆盖局部黑/裁剪落空） |
| `android/app/src/main/AndroidManifest.xml` | 注册无障碍服务（BIND_ACCESSIBILITY_SERVICE + intent-filter + meta-data） |

构建过程备注：build4 因 `MainActivity` 缺 `TAG` 常量编译失败（1 error），补常量后 build5 `BUILD SUCCESSFUL`；`capacitor.build.gradle`/`capacitor.settings.gradle` 的换行符差异已还原，未混入提交。

## 6. 发布记录

| 项目 | 状态 |
|------|------|
| 推送 `main` | `d0d87b0..56b40ad` 成功 |
| Tag | `v1.0.2`（annotated）已推送 |
| Release | id 483338070，中文名（首次用 PowerShell `Invoke-RestMethod` 创建导致中文变 `?`，已用 curl + UTF-8 JSON PATCH 修复并服务端复核） |
| 资产 | `app-debug.apk` 73,511,291 字节，state=uploaded |
| 下载 | https://github.com/Vendetta-86/souti-app/releases/tag/v1.0.2 |

## 7. 诚实边界与验证状态

**已验证**
- 编译验证：`assembleDebug` 通过；代码路径静态审查完成。
- 机制核实：FLAG_SECURE 涂黑位置（合成器）、无障碍树独立于像素、DPM 等价于 FLAG_SECURE 行为，均有 AOSP 源码/官方文档支撑。

**未验证（已知剩余风险）**
1. **真机运行时行为**：DPM 开启状态下实机装测（含无障碍服务读取目标 App 的节点树耗时、结果弹层在目标 App 前台时的展示）尚未执行。验收步骤见 Release 说明。
2. **DPM 是否拒绝创建 MP 会话**的具体门控位置未逐行钉死（见 2.3）。
3. 目标 App 若自绘渲染且不暴露标准文本节点（罕见），文字腿读不到——此时图片题、公式题、纯黑帧场景均无解，属系统级限制而非方案缺陷。

**结论**：对 FLAG_SECURE 与 DPM 两类系统级禁屏形态，题干为文字时方案在机制上成立；FLAG_SECURE 的像素对任何第三方 API 都不可读，本方案的全部收益来自文本树通道，不依赖、不声称能读像素。
