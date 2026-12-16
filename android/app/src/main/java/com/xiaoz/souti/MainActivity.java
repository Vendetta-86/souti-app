package com.xiaoz.souti;

import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONObject;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    private static final int FLOATING_PERMISSION_CODE = 1001;
    private static final String TAG = "SoutiMainActivity";
    private FloatingSearchView floatingSearchView;
    private static MainActivity instance;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        // 必须在 BridgeActivity 创建 bridge 前注册，才能从 Web 端调用自定义截图插件。
        registerPlugin(ExternalScreenCapturePlugin.class);
        super.onCreate(savedInstanceState);
        instance = this;
        // 无障碍文本优先路径不经过 ScreenCaptureService，结果卡片渲染仍需应用上下文。
        ScreenCaptureService.setAppContext(this);

        // 延迟初始化浮窗，确保 bridge 已就绪
        postInit();
    }

    private void postInit() {
        try {
            initFloatingSearch();
        } catch (Exception e) {
            // 浮窗初始化失败不影响主流程
            e.printStackTrace();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        // App 回到前台时，确保浮窗可见
        if (floatingSearchView != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    if (Settings.canDrawOverlays(this)) {
                        floatingSearchView.show();
                    }
                } else {
                    floatingSearchView.show();
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
    }

    private void initFloatingSearch() {
        // 无障碍兜底通道：目标 App 拦截截屏（FLAG_SECURE）时靠它读取题干文字。
        // 用户没开就给一次明确引导，不弹窗打断做题。
        if (!SoutiAccessibilityService.isRunning()) {
            NativeSearchOverlay.showNotice(this,
                    "提示：到 设置→无障碍 启用「本地搜题」，可读取禁止截屏的 App 文字");
        }
        floatingSearchView = new FloatingSearchView(this);
        floatingSearchView.setOnCaptureListener(() -> {
            floatingSearchView.hide();
            // 文本优先：无障碍读题不走 MediaProjection，不受 FLAG_SECURE/DPM 禁截屏影响；
            // 读不到足够文字再回落到截屏像素流（已授权则免弹窗直接取帧）。
            if (!tryAccessibilitySearch()) {
                // 已取得的 MediaProjection 在本次 App 会话内持续保留；后续点击无需重复授权。
                if (ScreenCaptureService.isRunning()) {
                    ScreenCaptureService.requestCapture(this);
                } else {
                    CaptureActivity.start(this);
                }
            }
        });

        // 检查悬浮权限
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (Settings.canDrawOverlays(this)) {
                    floatingSearchView.show();
                } else {
                    requestFloatingPermission();
                }
            } else {
                floatingSearchView.show();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * 文本优先搜题：用无障碍服务读取前台题干，不经过 MediaProjection 截屏链路。
     * 读取前需满足两道闸门：系统级无障碍服务已启用 + 用户在应用内明确授权。
     *
     * @return true 表示本条通道已处理（文本已送入匹配，或正在等待用户操作授权卡）；
     *         false 表示无障碍通道不可用，需回落截屏流。
     */
    private boolean tryAccessibilitySearch() {
        SoutiAccessibilityService svc = SoutiAccessibilityService.current();
        if (svc == null) {
            // 系统级无障碍服务未启用：给一次引导，同时不阻塞截屏回落
            NativeSearchOverlay.showNotice(this,
                    "提示：到 设置→无障碍 启用「本地搜题」后，可读取禁止截屏页面的文字（需同意授权）");
            return false;
        }
        if (!svc.hasUserConsent()) {
            // 应用内显式授权闸门（默认拒绝、可撤销）：未经用户同意不读取任何屏幕文本；
            // 授权卡上显示即将读取的目标 App，让用户在同意前看到实际范围。
            showConsentForTarget(svc);
            return true; // 等待用户操作，本点击不再回落截屏，避免双弹窗
        }
        // 已通过授权闸门，但读取前仍须核对"同意对象 == 当前前台"：
        // 卡片展示到点"同意"之间存在时间差，期间前台 App 可能切换；
        // 若同意时看到的目标与实际读取对象不一致，则取消本次读取并重新确认，不静默读取。
        String expected = svc.lastConfirmedPackage();
        String now = svc.currentForegroundPackage();
        boolean mismatch = (expected == null) != (now == null)
                || (expected != null && !expected.equals(now));
        if (mismatch) {
            Log.w(TAG, "MainActivity: foreground app changed after consent (expected="
                    + expected + ", now=" + now + "); re-confirming");
            NativeSearchOverlay.showStatus(this, "前台应用已切换，已取消本次读取，请重新确认目标应用");
            showConsentForTarget(svc);
            return true; // 等待重新确认，本点击不回落截屏、不读取
        }
        return proceedAccessibilitySearch(svc);
    }

    /**
     * 展示授权卡：卡片显示当前前台 App（即即将读取的对象）。
     * 用户点"同意"后记录确认对象；随后 tryAccessibilitySearch 的复核通过才读取。
     * 若期间前台 App 切换，卡片会针对新目标重新展示，
     * 避免"同意了 App A、实际读取 App B"。
     */
    private void showConsentForTarget(SoutiAccessibilityService svc) {
        final String target = svc.currentForegroundPackage();
        NativeSearchOverlay.showAccessibilityConsent(this, target,
                () -> {
                    svc.grantUserConsent();
                    svc.setLastConfirmedPackage(target);
                    tryAccessibilitySearch();
                },
                null);
    }

    /**
     * 已授权后的实际读取与匹配。读不到足够文字则回落截屏流。
     */
    private boolean proceedAccessibilitySearch(SoutiAccessibilityService svc) {
        String text = svc.readActiveWindowText();
        if (text == null) {
            return false;
        }
        String clean = text.trim();
        if (clean.length() < 8) {
            // 文字太少：题目可能是图片/公式，或目标 App 不暴露文本节点，走像素流。
            return false;
        }
        Log.i(TAG, "MainActivity: accessibility text first, " + clean.length() + " chars");
        NativeSearchOverlay.showStatus(this, "已读取 " + clean.length() + " 字，正在匹配本地题库…");
        searchTextFromOverlay(clean);
        return true;
    }

    private void requestFloatingPermission() {
        Intent intent = new Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName()));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivityForResult(intent, FLOATING_PERMISSION_CODE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FLOATING_PERMISSION_CODE) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    if (Settings.canDrawOverlays(this)) {
                        floatingSearchView.show();
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra(CaptureActivity.EXTRA_CAPTURE_READY, false)) {
            notifyWebCaptureReady();
        }
    }

    private void notifyWebCaptureReady() {
        if (bridge == null || bridge.getWebView() == null) return;
        bridge.getWebView().post(() -> bridge.getWebView().evaluateJavascript(
                "window.__souti_native_capture_ready && window.__souti_native_capture_ready();", null));
    }

    /** 原生裁剪层把图片交给后台 WebView 做本地 OCR 和题库匹配，不抢回前台。 */
    public static void searchFromOverlay(String base64) {
        MainActivity current = instance;
        if (current == null || current.bridge == null || current.bridge.getWebView() == null) {
            NativeSearchOverlay.showError("搜题引擎未就绪，请先打开一次本地搜题");
            return;
        }
        current.bridge.getWebView().post(() -> {
            // MainActivity 在用户做题时处于后台。部分 Android 系统会暂停后台 WebView 的 Worker/
            // timer；主动恢复它，避免“切回本 App 才突然出结果”。
            current.bridge.getWebView().onResume();
            current.bridge.getWebView().resumeTimers();
            Log.i("SoutiCapture", "MainActivity: resuming background WebView for overlay search");
            current.bridge.getWebView().evaluateJavascript(
                    "window.__souti_overlay_search && window.__souti_overlay_search(" + JSONObject.quote(base64) + ");", null);
        });
    }

    /** 原生 OCR 完成后，只把纯文本交给 WebView 做 IndexedDB 题库匹配。 */
    public static void searchTextFromOverlay(String text) {
        MainActivity current = instance;
        if (current == null || current.bridge == null || current.bridge.getWebView() == null) {
            NativeSearchOverlay.showError("题库引擎未就绪，请先打开一次本地搜题");
            return;
        }
        current.bridge.getWebView().post(() -> {
            current.bridge.getWebView().onResume();
            current.bridge.getWebView().resumeTimers();
            Log.i("SoutiCapture", "MainActivity: matching native OCR text in local bank");
            current.bridge.getWebView().evaluateJavascript(
                    "window.__souti_overlay_match && window.__souti_overlay_match(" + JSONObject.quote(text) + ");", null);
        });
    }

    public static void showFloatingButton() {
        MainActivity current = instance;
        if (current != null && current.floatingSearchView != null) {
            current.runOnUiThread(() -> current.floatingSearchView.show());
        }
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
