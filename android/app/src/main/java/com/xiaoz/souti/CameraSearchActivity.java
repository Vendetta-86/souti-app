package com.xiaoz.souti;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 应用内相机实时取景搜题（隔屏对屏，无需拍照、无需手动框选）。
 *
 * <p>动机：FLAG_SECURE 页面截屏黑帧、页内复制禁用时，标准像素通道全部被目标 App 封锁，
 * 但相机拍到的是光子，不受 FLAG_SECURE 限制。实时流自动检测让用户把摄像头对准答题页
 * 保持不动，App 周期性地从帧中检测题面文字区域，连续多帧稳定后自动裁剪 → OCR →
 * 本地题库匹配 → 结果卡，全程无需点按。
 *
 * <p>检测流程：帧循环（约 1 帧/秒，忙时丢帧）→ ML Kit 中文文字识别 → 取字符数最多的
 * 文字块聚合成候选区域 → 与上一帧候选比较（区域 IoU + 字数比例），连续 2 帧一致
 * 判定"稳定" → 自动裁剪候选区（留边距）→ NativeOcr（保留放大+对比度拉伸预处理）→
 * 本地匹配。手动「框选」与「相册」保留为兜底入口，不再是主路径。
 */
public class CameraSearchActivity extends AppCompatActivity {

    private static final String TAG = "SoutiCapture";
    private static final int PERM_REQUEST = 2001;
    private static final int REQUEST_GALLERY = 1002;

    /** 帧分析最小间隔：约 1 帧/秒，兼顾识别率与耗电。 */
    private static final long MIN_ANALYZE_INTERVAL_MS = 800;
    /** 触发搜索后的冷却时间：避免同一题面反复触发。 */
    private static final long TRIGGER_COOLDOWN_MS = 10000;
    /** 连续多少帧检测结果一致才自动搜索。 */
    private static final int STABLE_FRAMES_REQUIRED = 3;

    private PreviewView previewView;
    private TextView statusView;
    private Camera camera;
    private ProcessCameraProvider provider;
    private final ExecutorService analysisExecutor = Executors.newSingleThreadExecutor();
    private final com.google.mlkit.vision.text.TextRecognizer recognizer =
            TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build());

    /** 上一帧候选状态（仅分析线程读写）。 */
    private RectF prevRegion;
    private int prevChars;
    private String previousText = "";
    private String lastSubmittedText = "";
    private long lastSubmittedAt;
    private volatile boolean paused;
    private volatile boolean waitingForResult;
    private static CameraSearchActivity activeScanner;

    public static void resumeAfterResult() {
        CameraSearchActivity scanner = activeScanner;
        if (scanner == null || scanner.isDestroyed()) return;
        scanner.waitingForResult = false;
        scanner.stableCount = 0;
        scanner.prevRegion = null;
        scanner.previousText = "";
        scanner.lastSubmittedText = "";
        scanner.triggerCooldownUntil = SystemClock.elapsedRealtime() + 1200;
        scanner.updateStatus(scanner.paused ? "扫描已暂停" : "已恢复扫描 · 对准题目并保持清晰");
        Log.i(TAG, "live scan: resumed after result dismissed");
    }
    private int stableCount;
    private long lastAnalyzeAt;
    private long triggerCooldownUntil;
    private final AtomicBoolean analyzing = new AtomicBoolean(false);
    /** 手动兜底「框选」：置位后下一帧直接转交框选层。 */
    private final AtomicBoolean capturePending = new AtomicBoolean(false);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeScanner = this;
        NativeSearchOverlay.clearPreviousCropForCamera();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, PERM_REQUEST);
            return;
        }
        buildUi();
        startCamera();
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        previewView = new PreviewView(this);
        previewView.setScaleType(PreviewView.ScaleType.FIT_CENTER);
        previewView.setOnTouchListener((v, event) -> {
            if (event.getAction() == android.view.MotionEvent.ACTION_UP && camera != null) {
                androidx.camera.core.MeteringPoint point = previewView.getMeteringPointFactory()
                        .createPoint(event.getX(), event.getY());
                camera.getCameraControl().startFocusAndMetering(
                        new androidx.camera.core.FocusMeteringAction.Builder(point)
                                .setAutoCancelDuration(3, TimeUnit.SECONDS).build());
                updateStatus("正在对焦 · 请保持题目清晰完整");
                v.performClick();
            }
            return true;
        });
        root.addView(previewView, new FrameLayout.LayoutParams(-1, -1));

        TextView hint = new TextView(this);
        hint.setText("把摄像头对准答题页 · 保持不动约 1~2 秒自动检测\n隔一段距离、稍倾斜可避免摩尔纹与反光");
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(14);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(24, 10, 24, 10);
        hint.setBackgroundColor(0x99202938);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(-2, FrameLayout.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = 64;
        hintLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        root.addView(hint, hintLp);

        statusView = new TextView(this);
        statusView.setText("正在启动相机…");
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(16);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(24, 12, 24, 12);
        statusView.setBackgroundColor(0xCC202938);
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(-2, -2);
        statusLp.bottomMargin = 160;
        statusLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        root.addView(statusView, statusLp);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(24, 16, 24, 24);
        bar.setBackgroundColor(0x66000000);

        ImageButton back = new ImageButton(this);
        back.setImageResource(android.R.drawable.ic_menu_close_clear_cancel);
        back.setPadding(16, 16, 16, 16);
        bar.addView(back);
        back.setOnClickListener(v -> finish());

        TextView crop = new TextView(this);
        crop.setText("暂停扫描");
        crop.setTextColor(Color.WHITE);
        crop.setTextSize(16);
        crop.setGravity(Gravity.CENTER);
        crop.setPadding(32, 14, 32, 14);
        GradientDrawable cropBg = new GradientDrawable();
        cropBg.setColor(0x99202938);
        cropBg.setCornerRadius(28);
        crop.setBackground(cropBg);
        crop.setOnClickListener(v -> {
            paused = !paused;
            crop.setText(paused ? "继续扫描" : "暂停扫描");
            updateStatus(paused ? "扫描已暂停，可查看答案" : "正在扫描 · 点击画面对焦");
        });
        bar.addView(crop);

        TextView gallery = new TextView(this);
        gallery.setText("相册");
        gallery.setTextColor(Color.WHITE);
        gallery.setTextSize(16);
        gallery.setGravity(Gravity.CENTER);
        gallery.setPadding(32, 14, 32, 14);
        GradientDrawable galleryBg = new GradientDrawable();
        galleryBg.setColor(0x99202938);
        galleryBg.setCornerRadius(28);
        gallery.setBackground(galleryBg);
        gallery.setOnClickListener(v -> openGallery());
        bar.addView(gallery);

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(-1, -2);
        barLp.gravity = Gravity.BOTTOM;
        root.addView(bar, barLp);

        setContentView(root);
    }

    private void updateStatus(final String text) {
        runOnUiThread(() -> {
            if (statusView != null && !isFinishing() && !isDestroyed()) {
                statusView.setText(text);
            }
        });
    }

    private void startCamera() {
        // CameraX 1.2.3 的 getInstance() 返回 Guava 的 ListenableFuture（com.google.common.util.concurrent），
        // 不是 androidx.concurrent；Guava listenablefuture 由 camera-core 传递引入，无需额外依赖。
        final com.google.common.util.concurrent.ListenableFuture<ProcessCameraProvider> future =
                ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                ProcessCameraProvider provider = future.get();
                bindCamera(provider);
            } catch (Exception e) {
                Log.e(TAG, "camera provider failed", e);
                showError("相机初始化失败：" + e.getMessage());
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void bindCamera(ProcessCameraProvider provider) {
        this.provider = provider;
        try {
            // 实时分析：帧循环驱动自动检测；忙时丢帧（KEEP_ONLY_LATEST 兜底）。
            ImageAnalysis analysis = new ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setOutputImageRotationEnabled(true)
                    .setTargetResolution(new Size(1920, 1080))
                    .build();
            // 1.2.3：setAnalyzer(Executor, Analyzer) 是 ImageAnalysis 实例方法，不在 Builder 上。
            analysis.setAnalyzer(analysisExecutor, this::analyzeFrame);
            Preview preview = new Preview.Builder().build();
            preview.setSurfaceProvider(previewView.getSurfaceProvider());
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis);
            updateStatus("正在检测题面… 请对准答题页保持不动");
        } catch (Exception e) {
            Log.e(TAG, "bindCamera failed", e);
            showError("无法启动相机：" + e.getMessage());
        }
    }

    /**
     * 帧循环入口（分析线程）：
     * 1) 手动兜底「框选」挂起时，当前帧直接转交框选层；
     * 2) 冷却/忙时丢帧；
     * 3) 否则转 Bitmap → ML Kit 文字识别 → 稳定性判定 → 自动触发搜索。
     */
    private void analyzeFrame(ImageProxy proxy) {
        if (capturePending.getAndSet(false)) {
            Bitmap bmp = proxyToBitmap(proxy);
            proxy.close();
            if (bmp != null) {
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) NativeSearchOverlay.showCrop(this, bmp);
                });
            } else {
                runOnUiThread(() -> NativeSearchOverlay.showError("未能读取当前画面，请重试"));
            }
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (paused || waitingForResult || !getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                || analyzing.get() || now < triggerCooldownUntil || now - lastAnalyzeAt < MIN_ANALYZE_INTERVAL_MS) {
            proxy.close();
            return;
        }
        analyzing.set(true);
        lastAnalyzeAt = now;
        Bitmap bmp = proxyToBitmap(proxy);
        proxy.close();
        if (bmp == null) {
            analyzing.set(false);
            updateStatus("未能读取相机画面，请重试");
            return;
        }
        try {
            recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener(result -> onFrameAnalyzed(result, bmp))
                    .addOnFailureListener(error -> {
                        Log.e(TAG, "frame recognition failed", error);
                        bmp.recycle();
                        analyzing.set(false);
                        updateStatus("识别失败，请重试：" + error.getMessage());
                    });
        } catch (Exception e) {
            Log.e(TAG, "recognition start failed", e);
            bmp.recycle();
            analyzing.set(false);
            updateStatus("识别启动失败：" + e.getMessage());
        }
    }

    /**
     * 单帧识别结果 → 候选文字区域 + 稳定性判定。稳定（连续 STABLE_FRAMES_REQUIRED 帧
     * 区域 IoU ≥ 0.55 且字数比例在 ±40% 内）即自动裁剪并送 NativeOcr 搜索。
     */
    private void onFrameAnalyzed(Text result, Bitmap frame) {
        try {
            if (isFinishing() || isDestroyed() || paused || waitingForResult
                    || !getLifecycle().getCurrentState().isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return;
            List<Text.TextBlock> blocks = result.getTextBlocks();
            int maxChars = 0;
            for (Text.TextBlock b : blocks) {
                if (b.getText() != null) maxChars = Math.max(maxChars, b.getText().length());
            }
            if (maxChars == 0 || blocks.isEmpty()) {
                stableCount = 0;
                prevRegion = null;
                prevChars = 0;
                updateStatus("未检测到文字 · 请对准答题页，调大字体或靠近一些");
                return;
            }
            // 候选区域：字符数达到最大值 8%（至少 3 字）且高度不小于帧高 1% 的文字块的并集，
            // 过滤状态栏碎片、时间电量等小字干扰。
            float frameW = frame.getWidth();
            float frameH = frame.getHeight();
            float minChars = 3f;
            float minHeight = 4f;
            RectF union = null;
            StringBuilder candidate = new StringBuilder();
            int chars = 0;
            for (Text.TextBlock b : blocks) {
                String text = b.getText();
                android.graphics.Rect rb = b.getBoundingBox();
                if (text == null || rb == null) continue;
                if (text.length() < minChars || rb.height() < minHeight) continue;
                RectF box = new RectF(rb.left, rb.top, rb.right, rb.bottom);
                if (union == null) union = new RectF(box);
                else union.union(box);
                chars += text.length();
                candidate.append(text).append('\n');
            }
            if (union == null || chars == 0) {
                stableCount = 0;
                prevRegion = null;
                updateStatus("检测到的文字太碎 · 请靠近题面或调大字号");
                return;
            }
            // 稳定性：与上一帧候选比较。
            boolean stable = false;
            String recognized = candidate.toString().trim();
            String normalized = recognized.replaceAll("[^\\p{L}\\p{N}]", "");
            if (prevRegion != null) {
                float iou = iou(prevRegion, union);
                float ratio = prevChars > 0 ? (float) chars / prevChars : 0;
                stable = iou >= 0.55f && ratio >= 0.6f && ratio <= 1.4f
                        && textSimilarity(previousText, normalized) >= 0.72f;
            }
            previousText = normalized;
            stableCount = stable ? stableCount + 1 : 1;
            prevRegion = union;
            prevChars = chars;
            if (!stable) {
                updateStatus("正在检测… 已识别 " + chars + " 字 · 请保持不动");
                return;
            }
            if (stableCount < STABLE_FRAMES_REQUIRED) {
                updateStatus("检测到文字已稳定 · 再保持一会儿");
                return;
            }
            if (normalized.length() < 12) {
                updateStatus("文字太少 · 请靠近题目或点击画面对焦");
                return;
            }
            if (!lastSubmittedText.isEmpty() && textSimilarity(lastSubmittedText, normalized) >= 0.85f
                    && SystemClock.elapsedRealtime() - lastSubmittedAt < 8000) {
                updateStatus("保持题目清晰 · 稍后自动重新识别，也可对准下一题");
                return;
            }
            // 稳定：自动裁剪候选区（留 5% 边距）→ NativeOcr（含预处理）→ 本地匹配。
            RectF margin = new RectF(union);
            float padX = 0.05f * frameW;
            float padY = 0.05f * frameH;
            margin.inset(-padX, -padY);
            margin.left = Math.max(0, margin.left);
            margin.top = Math.max(0, margin.top);
            margin.right = Math.min(frameW, margin.right);
            margin.bottom = Math.min(frameH, margin.bottom);
            int left = (int) margin.left, top = (int) margin.top;
            int right = (int) Math.ceil(margin.right), bottom = (int) Math.ceil(margin.bottom);
            if (right - left < 80 || bottom - top < 60 || left >= right || top >= bottom) {
                stableCount = 0;
                updateStatus("检测区域异常 · 请重新对准题面");
                return;
            }
            triggerCooldownUntil = SystemClock.elapsedRealtime() + 2500;
            lastSubmittedText = normalized;
            lastSubmittedAt = SystemClock.elapsedRealtime();
            stableCount = 0;
            prevRegion = null;
            updateStatus("题面检测稳定 · 正在识别搜索…");
            Log.i(TAG, "live scan: stable text chars=" + chars);
            if (getApplicationInfo() != null && (getApplicationInfo().flags
                    & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                Log.i(TAG, "live scan OCR=" + recognized.replace('\n', '|'));
            }
            waitingForResult = true;
            updateStatus("正在匹配 · 扫描已暂停，关闭结果后继续");
            MainActivity.searchTextFromOverlay(recognized);
        } finally {
            frame.recycle();
            analyzing.set(false);
        }
    }

    /** Character bigram overlap tolerates occasional OCR errors without accepting unrelated text. */
    private static float textSimilarity(String a, String b) {
        if (a.equals(b)) return 1f;
        if (a.length() < 2 || b.length() < 2) return 0f;
        java.util.Set<String> left = new java.util.HashSet<>();
        java.util.Set<String> right = new java.util.HashSet<>();
        for (int i = 0; i < a.length() - 1; i++) left.add(a.substring(i, i + 2));
        for (int i = 0; i < b.length() - 1; i++) right.add(b.substring(i, i + 2));
        int total = left.size() + right.size();
        left.retainAll(right);
        return 2f * left.size() / total;
    }

    /** 两个矩形的交并比（IoU），用于候选区域稳定性比较。 */
    private static float iou(RectF a, RectF b) {
        float ix = Math.max(0, Math.min(a.right, b.right) - Math.max(a.left, b.left));
        float iy = Math.max(0, Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top));
        float inter = ix * iy;
        float unionArea = a.width() * a.height() + b.width() * b.height() - inter;
        return unionArea <= 0 ? 0 : inter / unionArea;
    }

    /**
     * 1.2.3 的 ImageProxy 没有 toBitmap()：RGBA_8888 → ARGB Bitmap。
     * 开启 setOutputImageRotationEnabled(true) 后，交付的 buffer 已是正立（竖屏、无需再旋转）。
     * 注意：相机交付的 plane buffer 通常是 direct ByteBuffer，不能调 .array()（会抛
     * UnsupportedOperationException），改用 get() 把原始字节读到堆数组，两种 buffer 都兼容。
     * 保持原始分辨率（1080p）：隔屏拍摄题面字小，再降采样会进一步降低识别率。
     */
    private Bitmap proxyToBitmap(ImageProxy proxy) {
        int width = proxy.getWidth();
        int height = proxy.getHeight();
        ImageProxy.PlaneProxy plane = proxy.getPlanes()[0];
        java.nio.ByteBuffer buffer = plane.getBuffer();
        int bufLen = buffer.remaining();
        byte[] buf = new byte[bufLen];
        buffer.duplicate().get(buf); // 不区分 direct/heap，按原始字节读
        int rowStride = plane.getRowStride();
        int[] pixels = new int[width * height];
        for (int row = 0; row < height; row++) {
            int base = row * rowStride;
            for (int col = 0; col < width; col++) {
                int p = base + col * 4;
                if (p + 3 >= bufLen) return null; // buffer 异常时如实返回，交给上层提示重试
                int r = buf[p] & 0xFF;
                int g = buf[p + 1] & 0xFF;
                int b = buf[p + 2] & 0xFF;
                pixels[row * width + col] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888);
    }

    /** 兜底：自动检测不行时，手动框选当前帧。 */
    private void openGallery() {
        try {
            Intent pick = new Intent(Intent.ACTION_PICK);
            pick.setType("image/*");
            startActivityForResult(pick, REQUEST_GALLERY);
        } catch (Exception e) {
            showError("无法打开相册：" + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_GALLERY) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                // 复用 MainActivity 的选图处理：采样解码 → NativeOcr → 本地匹配。
                MainActivity.handlePickedPhotoFromCameraActivity(data.getData());
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERM_REQUEST) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                buildUi();
                startCamera();
            } else {
                showError("需要相机权限才能实时取景搜题。可在系统设置中授予后重试。");
            }
        }
    }

    private void showError(String message) {
        if (isFinishing() || isDestroyed()) return;
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) {
                NativeSearchOverlay.showError(message);
                finish();
            }
        });
    }

    @Override
    protected void onDestroy() {
        if (activeScanner == this) activeScanner = null;
        // 1.2.3 的 Camera 接口没有 close()；用 provider.unbindAll() 解绑（生命周期销毁时也会自动解绑）。
        if (provider != null) {
            try {
                provider.unbindAll();
            } catch (Exception ignored) {}
        }
        camera = null;
        analysisExecutor.shutdown();
        recognizer.close();
        super.onDestroy();
    }
}
