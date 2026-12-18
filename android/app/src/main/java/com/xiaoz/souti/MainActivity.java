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
    private static final int REQUEST_PHOTO_PICK = 1002;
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
                fallbackToCapture();
            }
        });
        // 长按悬浮按钮：隔屏拍照→相册选图→本地 OCR。
        // 用于截屏被 SECURE 涂黑且无障碍树不暴露文本（如微信 XWeb 页面）的极限场景：
        // 相机拍到的是光子，不受 FLAG_SECURE 限制。
        floatingSearchView.setOnLongCaptureListener(this::startPhotoSearch);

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
     * 统一读取入口：授权闸门与"同意对象 == 实际根节点"核对都在服务内
     * **实际准备遍历的同一根节点**上进行，消除检查与读取之间的窗口切换竞态。
     *
     * @return true 表示本条通道已处理（文本已送入匹配，或正在等待用户操作授权卡）；
     *         false 表示无障碍通道不可用/未读到足够文字，需回落截屏流。
     */
    private boolean tryAccessibilitySearch() {
        SoutiAccessibilityService svc = SoutiAccessibilityService.current();
        if (svc == null) {
            // 系统级无障碍服务未启用：给一次引导，同时不阻塞截屏回落
            NativeSearchOverlay.showNotice(this,
                    "提示：到 设置→无障碍 启用「本地搜题」后，可读取禁止截屏页面的文字（需同意授权）");
            return false;
        }
        SoutiAccessibilityService.ReadResult r = svc.readActiveWindowTextChecked();
        switch (r.reason) {
            case SoutiAccessibilityService.ReadResult.REASON_OK:
                if (r.text.trim().length() < 8) {
                    // 文字太少：题目可能是图片/公式，或目标 App 不暴露文本节点，走像素流。
                    NativeSearchOverlay.showStatus(this, "文字读取不足，改用截图识别…");
                    return false;
                }
                Log.i(TAG, "MainActivity: accessibility text first, " + r.text.length() + " chars");
                NativeSearchOverlay.showStatus(this, "已读取 " + r.text.length() + " 字，正在匹配本地题库…");
                searchTextFromOverlay(r.text);
                return true;
            case SoutiAccessibilityService.ReadResult.REASON_NO_CONSENT:
                // 应用内显式授权闸门：未经用户同意不读取任何屏幕文本；
                // 授权卡上显示即将读取的目标 App，让用户在同意前看到实际范围。
                showConsentForTarget(svc, r.actualPackage);
                return true; // 等待用户操作，本点击不再回落截屏，避免双弹窗
            case SoutiAccessibilityService.ReadResult.REASON_TARGET_CHANGED:
                // 同意时确认的目标与实际准备读取的窗口不一致：取消本次读取，
                // 针对当前目标重新确认，不静默读取。
                Log.w(TAG, "MainActivity: target changed (confirmed=" + r.expectedPackage
                        + ", actual=" + r.actualPackage + "); re-confirming");
                NativeSearchOverlay.showStatus(this, "前台应用已切换，已取消本次读取，请重新确认目标应用");
                showConsentForTarget(svc, r.actualPackage);
                return true; // 等待重新确认
            case SoutiAccessibilityService.ReadResult.REASON_IDENTITY_UNCONFIRMED:
                // 返回 false 会触发截屏回落：文字通道停止不等于整个操作结束，文案如实说明
                NativeSearchOverlay.showError("无法确认当前页面的来源应用，已停止文字读取，改用截图识别");
                return false;
            default:
                NativeSearchOverlay.showError("无障碍读取暂不可用，已停止文字读取，改用截图识别");
                return false;
        }
    }

    /**
     * 展示授权卡：卡片显示当前目标 App（即即将读取的对象）。
     * 用户点"同意"后持久化确认对象（仅包名元数据）；随后统一读取入口
     * 会在实际根节点上复核"确认对象 == 当前前台"，一致才读取。
     */
    private void showConsentForTarget(SoutiAccessibilityService svc, String target) {
        NativeSearchOverlay.showAccessibilityConsent(this, target,
                () -> {
                    svc.grantUserConsent();
                    svc.setLastConfirmedPackage(target);
                    // 不忽略返回值：若读取文本不足（图片题等），继续截屏回落，
                    // 避免"同意后没反应"。
                    if (!tryAccessibilitySearch()) {
                        fallbackToCapture();
                    }
                },
                null);
    }

    /** 回落截屏流：已取得的 MediaProjection 会话内持续保留，后续点击免重复授权。 */
    private void fallbackToCapture() {
        if (ScreenCaptureService.isRunning()) {
            ScreenCaptureService.requestCapture(this);
        } else {
            CaptureActivity.start(this);
        }
    }

    /**
     * 长按入口：打开应用内相机实时取景搜题（隔屏对屏，对准即可搜）。
     * 相机拍到的是光子，不受 FLAG_SECURE/系统截屏禁用限制；这是像素与文本两条标准通道
     * 都被目标 App 封死时的最后一道实际可用通道。识别中仍可取景，不满意可微调后重试；
     * 相机不可行时页内有「相册」兑底（选图→采样解码→OCR→匹配）。
     */
    private void startPhotoSearch() {
        try {
            Intent camera = new Intent(this, CameraSearchActivity.class);
            startActivity(camera);
        } catch (Exception e) {
            NativeSearchOverlay.showError("无法打开相机：" + e.getMessage());
        }
    }

    /** 相机页内「相册」兑底：复用本类的选图处理（采样解码 → NativeOcr → 本地匹配）。 */
    public static void handlePickedPhotoFromCameraActivity(Uri uri) {
        MainActivity current = instance;
        if (current == null) {
            NativeSearchOverlay.showError("搜题引擎未就绪，请先打开一次本地搜题");
            return;
        }
        current.handlePickedPhoto(uri);
    }

    /** 相册选图结果：解码后走与裁剪层相同的本地 OCR → 题库匹配通道。 */
    private void handlePickedPhoto(Uri uri) {
        try {
            // 先取宽高再按目标尺寸采样解码，控制内存（选图可能是原图 12MP+）。
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            java.io.InputStream boundsStream = getContentResolver().openInputStream(uri);
            if (boundsStream != null) {
                try { android.graphics.BitmapFactory.decodeStream(boundsStream, null, bounds); }
                finally { try { boundsStream.close(); } catch (Exception ignored) {} }
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                NativeSearchOverlay.showError("图片解码失败，请换一张照片");
                return;
            }
            int sample = 1;
            int target = 4096;
            while ((bounds.outWidth / sample) > target || (bounds.outHeight / sample) > target) sample *= 2;
            android.graphics.Bitmap bitmap = null;
            java.io.InputStream is = getContentResolver().openInputStream(uri);
            if (is != null) {
                try {
                    android.graphics.BitmapFactory.Options full = new android.graphics.BitmapFactory.Options();
                    full.inSampleSize = sample;
                    bitmap = android.graphics.BitmapFactory.decodeStream(is, null, full);
                } finally {
                    try { is.close(); } catch (Exception ignored) {}
                }
            }
            if (bitmap == null) {
                NativeSearchOverlay.showError("图片解码失败，请换一张照片");
                return;
            }
            Log.i(TAG, "MainActivity: photo picked " + bitmap.getWidth() + "x" + bitmap.getHeight() + " sample=" + sample);
            NativeSearchOverlay.showStatus(this, "正在识别照片中的题目…");
            NativeOcr.recognize(this, bitmap);
        } catch (Exception e) {
            Log.e(TAG, "handlePickedPhoto failed", e);
            NativeSearchOverlay.showError("读取照片失败：" + e.getMessage());
        }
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
        if (requestCode == REQUEST_PHOTO_PICK) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                handlePickedPhoto(data.getData());
            } else {
                NativeSearchOverlay.showNotice(this, "已取消选图");
            }
            return;
        }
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
