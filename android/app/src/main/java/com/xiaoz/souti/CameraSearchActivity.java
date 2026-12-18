package com.xiaoz.souti;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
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
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 应用内相机实时取景搜题（隔屏对屏，无需拍照）。
 *
 * <p>动机：FLAG_SECURE 页面截屏黑帧、页内复制禁用时，标准像素通道全部被目标 App 封锁，
 * 但相机拍到的是光子，不受 FLAG_SECURE 限制。相比"拍照→相册选图"，实时取景让用户能
 * 当场调距离/角度/对焦来消除摩尔纹和反光，对准后即可一键识别。
 *
 * <p>识别管线与裁剪层、相册选图完全一致：取当前帧 → ML Kit 中文 OCR → 本地题库匹配 →
 * 结果卡（WindowManager 全局弹层，直接显示在目标 App 页面上方，不抢回本 App 前台）。
 * 识别在取景中随时可做，重试无需重新对准。
 */
public class CameraSearchActivity extends AppCompatActivity {

    private static final String TAG = "SoutiCapture";
    private static final int PERM_REQUEST = 2001;
    private static final int REQUEST_GALLERY = 1002;

    private PreviewView previewView;
    private Camera camera;
    private ProcessCameraProvider provider;
    private final ExecutorService analysisExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService ocrExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean recognizing = new AtomicBoolean(false);
    /** 最新一帧分析图（只保留引用；点「搜」时才消费它）。 */
    private final Object frameLock = new Object();
    private ImageProxy latestProxy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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
        previewView.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        root.addView(previewView, new FrameLayout.LayoutParams(-1, -1));

        TextView hint = new TextView(this);
        hint.setText("把摄像头对准题目页 · 调好距离和角度后点下方「搜」\n（隔一段距离、稍倾斜可避免摩尔纹）");
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(14);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(24, 10, 24, 10);
        hint.setBackgroundColor(0x99202938);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(-2, FrameLayout.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = 64;
        hintLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        root.addView(hint, hintLp);

        TextView title = new TextView(this);
        title.setText("对准题目页后识别 · 本地匹配");
        title.setTextColor(Color.WHITE);
        title.setTextSize(16);
        title.setGravity(Gravity.CENTER);
        title.setPadding(24, 16, 24, 16);
        FrameLayout.LayoutParams titleLp = new FrameLayout.LayoutParams(-2, -2);
        titleLp.bottomMargin = 96;
        titleLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        root.addView(title, titleLp);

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

        TextView search = new TextView(this);
        search.setText("搜");
        search.setTextColor(Color.WHITE);
        search.setTextSize(20);
        search.setGravity(Gravity.CENTER);
        search.setPadding(48, 16, 48, 16);
        GradientDrawable searchBg = new GradientDrawable();
        searchBg.setColor(Color.rgb(47, 111, 237));
        searchBg.setCornerRadius(28);
        search.setBackground(searchBg);
        search.setOnClickListener(v -> searchNow());
        bar.addView(search);

        TextView gallery = new TextView(this);
        gallery.setText("相册");
        gallery.setTextColor(Color.WHITE);
        gallery.setTextSize(16);
        gallery.setGravity(Gravity.CENTER);
        gallery.setPadding(24, 16, 24, 16);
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
        try {
            // 实时分析：只保留最新帧；点「搜」时才消费它，不做持续识别（节流、省电）。
            ImageAnalysis analysis = new ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setOutputImageRotationEnabled(true)
                    .setTargetResolution(new Size(1280, 720))
                    .build();
            // 1.2.3：setAnalyzer(Executor, Analyzer) 是 ImageAnalysis 实例方法，不在 Builder 上。
            analysis.setAnalyzer(analysisExecutor, new ImageAnalysis.Analyzer() {
                @Override
                public void analyze(ImageProxy proxy) {
                    synchronized (frameLock) {
                        ImageProxy old = latestProxy;
                        if (old != null) old.close();
                        latestProxy = proxy;
                    }
                }
            });

            Preview preview = new Preview.Builder().build();
            preview.setSurfaceProvider(previewView.getSurfaceProvider());

            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis);
        } catch (Exception e) {
            Log.e(TAG, "bindCamera failed", e);
            showError("无法启动相机：" + e.getMessage());
        }
    }

    /** 点「搜」：取当前帧 → ML Kit 中文 OCR → 本地题库匹配（与裁剪/选图同一出口）。 */
    private void searchNow() {
        if (!recognizing.compareAndSet(false, true)) {
            NativeSearchOverlay.showStatus(this, "正在识别中，请稍候…");
            return;
        }
        ImageProxy proxy;
        synchronized (frameLock) {
            proxy = latestProxy;
            latestProxy = null;
        }
        if (proxy == null) {
            recognizing.set(false);
            showError("还没拿到相机画面，请稍后再试");
            return;
        }
        Bitmap converted;
        try {
            converted = proxyToBitmap(proxy);
        } catch (Exception e) {
            Log.e(TAG, "frame convert failed", e);
            converted = null;
        }
        proxy.close();
        if (converted == null) {
            recognizing.set(false);
            showError("未能读取当前画面，请重试");
            return;
        }
        final Bitmap bitmap = converted;
        recognizing.set(false);

        ocrExecutor.execute(() -> {
            try {
                InputImage image = InputImage.fromBitmap(bitmap, 0);
                TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build())
                        .process(image)
                        .addOnSuccessListener(result -> {
                            String text = result.getText() == null ? "" : result.getText().trim();
                            Log.i(TAG, "CameraSearch: OCR complete " + text.length() + " chars");
                            runOnUiThread(() -> {
                                if (text.length() < 8) {
                                    showError("未读取足够文字（" + text.length() + " 字符）。\n请调远一点、正对屏幕、减少反光后重试；也可点「相册」选一张更清楚的照片。");
                                } else {
                                    MainActivity.searchTextFromOverlay(text);
                                }
                            });
                        })
                        .addOnFailureListener(error -> {
                            Log.e(TAG, "CameraSearch: OCR failed", error);
                            runOnUiThread(() -> showError("识别失败：" + error.getMessage()));
                        });
            } catch (Exception e) {
                Log.e(TAG, "CameraSearch: recognize failed", e);
                runOnUiThread(() -> showError("识别失败：" + e.getMessage()));
            }
        });
    }

    /**
     * 1.2.3 的 ImageProxy 没有 toBitmap()：RGBA_8888 → ARGB Bitmap。
     * 开启 setOutputImageRotationEnabled(true) 后，交付的 buffer 已是正立（竖屏、无需再旋转）。
     * 注意：相机交付的 plane buffer 通常是 direct ByteBuffer，不能调 .array()（会抛
     * UnsupportedOperationException），改用 get() 把原始字节读到堆数组，两种 buffer 都兼容。
     * 降采样到宽 1280 以内，OCR 足够且快。
     */
    private Bitmap proxyToBitmap(ImageProxy proxy) {
        int width = proxy.getWidth();
        int height = proxy.getHeight();
        int targetW = Math.min(width, 1280);
        int scale = Math.max(1, width / targetW);
        int targetH = Math.min(height / scale, 720);
        if (targetH < 160) targetH = Math.min(height, 160);
        ImageProxy.PlaneProxy plane = proxy.getPlanes()[0];
        java.nio.ByteBuffer buffer = plane.getBuffer();
        int bufLen = buffer.remaining();
        byte[] buf = new byte[bufLen];
        buffer.duplicate().get(buf); // 不区分 direct/heap，按原始字节读
        int rowStride = plane.getRowStride();
        int[] pixels = new int[targetW * targetH];
        for (int row = 0; row < targetH; row++) {
            int srcRow = row * scale;
            int base = srcRow * rowStride;
            for (int col = 0; col < targetW; col++) {
                int srcCol = col * scale;
                int p = base + srcCol * 4;
                if (p + 3 >= bufLen) return null; // buffer 异常时如实返回，交给上层提示重试
                int r = buf[p] & 0xFF;
                int g = buf[p + 1] & 0xFF;
                int b = buf[p + 2] & 0xFF;
                pixels[row * targetW + col] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        return Bitmap.createBitmap(pixels, targetW, targetH, Bitmap.Config.ARGB_8888);
    }

    /** 兜底：应用内相机不行时，回相册选一张已有的照片。 */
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
        synchronized (frameLock) {
            if (latestProxy != null) latestProxy.close();
            latestProxy = null;
        }
        // 1.2.3 的 Camera 接口没有 close()；用 provider.unbindAll() 解绑（生命周期销毁时也会自动解绑）。
        if (provider != null) {
            try {
                provider.unbindAll();
            } catch (Exception ignored) {}
        }
        camera = null;
        analysisExecutor.shutdown();
        ocrExecutor.shutdown();
        try {
            analysisExecutor.awaitTermination(3, TimeUnit.SECONDS);
            ocrExecutor.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {}
        super.onDestroy();
    }
}
