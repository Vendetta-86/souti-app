package com.xiaoz.souti;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.Log;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

/** 用 Android 原生任务执行中文文字识别，避免后台 WebView/WASM Worker 被冻结。 */
public final class NativeOcr {
    private static final String TAG = "SoutiCapture";
    private NativeOcr() {}

    public static void recognize(Context context, Bitmap bitmap) {
        try {
            Bitmap prepared = preprocess(bitmap);
            InputImage image = InputImage.fromBitmap(prepared, 0);
            TextRecognition.getClient(new ChineseTextRecognizerOptions.Builder().build())
                    .process(image)
                    .addOnSuccessListener(result -> {
                        String text = result.getText() == null ? "" : result.getText().trim();
                        Log.i(TAG, "NativeOcr: complete " + text.length() + " chars");
                        if (text.isEmpty()) {
                            // OCR 为空：题干可能在 FLAG_SECURE 被涂黑区域（含入口阶段被拦的情况）。
                            // 改走无障碍读取前台文本树兜底，仍读不到再提示。
                            Log.i(TAG, "NativeOcr: empty text, falling back to accessibility text");
                            ScreenCaptureService.readActiveWindowText(context);
                        } else {
                            MainActivity.searchTextFromOverlay(text);
                        }
                    })
                    .addOnFailureListener(error -> {
                        Log.e(TAG, "NativeOcr: failed", error);
                        NativeSearchOverlay.showError("原生识别失败：" + error.getMessage());
                    });
        } catch (Exception error) {
            Log.e(TAG, "NativeOcr: start failed", error);
            NativeSearchOverlay.showError("无法启动原生识别：" + error.getMessage());
        }
    }

    /**
     * OCR 前预处理：隔屏拍摄的小字裁片往往短边只有几百 px，ML Kit 对这种尺寸识别率很低。
     * 1) 短边 <1000 时放大 2~2.2 倍（双线性）；2) 转灰度 + 直方图 1%~99% 百分位对比度拉伸，
     * 压低隔屏反光/曝光不均的干扰。失败时原图兜底，不阻塞识别。
     */
    private static Bitmap preprocess(Bitmap in) {
        try {
            int w = in.getWidth(), h = in.getHeight();
            float scale = Math.min(2.2f, 1000f / Math.max(16, Math.min(w, h)));
            Bitmap scaled = in;
            if (scale > 1.05f) {
                scaled = Bitmap.createScaledBitmap(in, (int) (w * scale), (int) (h * scale), true);
            }
            int sw = scaled.getWidth(), sh = scaled.getHeight();
            int[] pixels = new int[sw * sh];
            scaled.getPixels(pixels, 0, sw, 0, 0, sw, sh);
            int[] hist = new int[256];
            int[] lums = new int[sw * sh];
            for (int i = 0; i < pixels.length; i++) {
                int c = pixels[i];
                int lum = (int) (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c));
                lums[i] = lum;
                hist[lum]++;
            }
            int total = sw * sh;
            int lo = 0, hi = 255, acc = 0, hiAcc = 0;
            while (lo < 255 && acc < total / 100) { acc += hist[lo]; lo++; }
            while (hi > lo && hiAcc < total / 100) { hiAcc += hist[hi]; hi--; }
            if (hi - lo < 8) { lo = Math.max(0, hi - 16); hi = Math.min(255, lo + 16); }
            float range = hi - lo;
            int[] out = new int[sw * sh];
            for (int i = 0; i < out.length; i++) {
                int v = (int) ((lums[i] - lo) * 255.0 / range);
                v = Math.max(0, Math.min(255, v));
                out[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
            Bitmap gray = Bitmap.createBitmap(out, sw, sh, Bitmap.Config.ARGB_8888);
            if (scaled != in) scaled.recycle();
            return gray;
        } catch (Exception e) {
            Log.w(TAG, "preprocess failed, use raw bitmap", e);
            return in;
        }
    }
}
