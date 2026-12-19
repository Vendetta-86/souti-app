package com.xiaoz.souti;

import android.content.Context;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/** 在其他 App 上方显示裁剪和结果，避免把用户带回本地搜题主界面。 */
public final class NativeSearchOverlay {
    private static WindowManager windowManager;
    private static View overlay;
    private static View notice;
    private static Bitmap currentBitmap;
    /** 最近一次点「搜索」时使用的完整画面（截图/相机帧），供结果页「重新框选」复用，不再依赖实时流。 */
    private static Bitmap lastSearchBitmap;
    private static final int BLUE = Color.rgb(47, 111, 237);

    /** 框选记忆：保存上一次框选的归一化位置/大小（0..1 相对屏幕），跨分辨率/旋转按比例自适应。 */
    private static final String CROP_PREFS = "souti_crop_memory";
    private static final String KEY_NL = "sel_norm_left";
    private static final String KEY_NT = "sel_norm_top";
    private static final String KEY_NR = "sel_norm_right";
    private static final String KEY_NB = "sel_norm_bottom";

    private static boolean hasSavedSelection(Context c) {
        try {
            SharedPreferences p = c.getSharedPreferences(CROP_PREFS, Context.MODE_PRIVATE);
            return p.contains(KEY_NL) && p.contains(KEY_NT) && p.contains(KEY_NR) && p.contains(KEY_NB);
        } catch (Exception e) { return false; }
    }

    /** @return 归一化 [left, top, right, bottom]（0..1），无效/无记忆时返回 null。 */
    private static float[] readSavedSelection(Context c) {
        try {
            SharedPreferences p = c.getSharedPreferences(CROP_PREFS, Context.MODE_PRIVATE);
            float l = p.getFloat(KEY_NL, -1f);
            float t = p.getFloat(KEY_NT, -1f);
            float r = p.getFloat(KEY_NR, -1f);
            float b = p.getFloat(KEY_NB, -1f);
            if (l < 0 || t < 0 || r <= l || b <= t) return null;
            return new float[]{l, t, r, b};
        } catch (Exception e) { return null; }
    }

    private static void saveSelectionNorm(Context c, float l, float t, float r, float b) {
        try {
            c.getSharedPreferences(CROP_PREFS, Context.MODE_PRIVATE).edit()
                    .putFloat(KEY_NL, l).putFloat(KEY_NT, t).putFloat(KEY_NR, r).putFloat(KEY_NB, b)
                    .apply();
        } catch (Exception ignored) {}
    }

    private NativeSearchOverlay() {}

    public static void showCrop(Context context, Bitmap bitmap) {
        close();
        currentBitmap = bitmap;
        windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) return;

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Color.BLACK);
        ImageView image = new ImageView(context);
        image.setImageBitmap(bitmap);
        image.setScaleType(ImageView.ScaleType.FIT_XY);
        root.addView(image, new FrameLayout.LayoutParams(-1, -1));

        CropSelectionView selection = new CropSelectionView(context);
        root.addView(selection, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8));
        bar.setBackgroundColor(0xeF172033);
        TextView tip = text(context, hasSavedSelection(context)
                ? "已恢复上次框选（可继续拖动/拉伸调整）· 框住题干后点击搜索"
                : "拖动或拉伸蓝色选框，框住题干后点击搜索", 14, Color.WHITE);
        bar.addView(tip, new LinearLayout.LayoutParams(0, -2, 1));
        Button cancel = button(context, "取消", Color.DKGRAY);
        Button search = button(context, "搜索", BLUE);
        bar.addView(cancel); bar.addView(search);
        FrameLayout.LayoutParams barParams = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(bar, barParams);
        cancel.setOnClickListener(v -> { close(); MainActivity.showFloatingButton(); });
        search.setOnClickListener(v -> {
            Bitmap crop = selection.crop(currentBitmap);
            if (crop == null) return;
            lastSearchBitmap = currentBitmap;
            search.setEnabled(false);
            tip.setText("正在识别并匹配本地题库…");
            close();
            showSearching(context);
            NativeOcr.recognize(context, crop);
        });
        show(context, root);
    }

    public static void showResults(String payload) {
        Context context = appContext();
        if (context == null) return;
        close();
        try {
            JSONObject data = new JSONObject(payload);
            JSONArray matches = data.optJSONArray("matches");
            FrameLayout root = new FrameLayout(context);
            root.setBackgroundColor(0x55000000);
            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 12));
            GradientDrawable bg = new GradientDrawable(); bg.setColor(Color.WHITE); bg.setCornerRadius(dp(context, 16));
            card.setBackground(bg);
            LinearLayout titleRow = new LinearLayout(context); titleRow.setGravity(Gravity.CENTER_VERTICAL);
            titleRow.addView(text(context, "搜题结果", 20, Color.rgb(25, 35, 58)), new LinearLayout.LayoutParams(0, -2, 1));
            Button close = button(context, "关闭", Color.DKGRAY); titleRow.addView(close);
            if (lastSearchBitmap != null) {
                Button recrop = button(context, "重新框选", BLUE);
                titleRow.addView(recrop);
                recrop.setOnClickListener(v -> showCrop(appContext(), lastSearchBitmap));
            }
            card.addView(titleRow);
            TextView recognized = text(context, "识别：" + data.optString("text", ""), 12, Color.DKGRAY);
            recognized.setMaxLines(2); card.addView(recognized);
            ScrollView scroll = new ScrollView(context);
            LinearLayout list = new LinearLayout(context); list.setOrientation(LinearLayout.VERTICAL);
            if (matches == null || matches.length() == 0) {
                list.addView(text(context, "没有找到足够接近的题目。实时扫描时请关闭结果，让题干清晰完整地进入画面，点击画面对焦后继续扫描；也请确认已导入对应题库。", 16, Color.DKGRAY));
            } else for (int i = 0; i < matches.length(); i++) {
                JSONObject item = matches.getJSONObject(i);
                LinearLayout row = new LinearLayout(context); row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(0, dp(context, 14), 0, dp(context, 10));
                String question = item.optString("question");
                String answer = item.optString("answer");
                row.addView(text(context, question, 16, Color.rgb(20, 28, 45)));
                LinearLayout answerRow = new LinearLayout(context);
                answerRow.setGravity(Gravity.CENTER_VERTICAL);
                answerRow.addView(text(context, "答案：" + answer, 17, Color.rgb(18, 126, 69)), new LinearLayout.LayoutParams(0, -2, 1));
                Button copyAnswer = compactButton(context, "复制答案");
                copyAnswer.setOnClickListener(v -> copy(context, answer, "复制成功"));
                answerRow.addView(copyAnswer);
                row.addView(answerRow);
                JSONArray options = item.optJSONArray("options");
                if (options != null) for (int j = 0; j < options.length(); j++) {
                    String option = options.optString(j).replaceFirst("^[A-Z][.．、:：\\-\\s]*", "");
                    row.addView(text(context, (char)('A' + j) + ". " + option, 14, Color.DKGRAY));
                }
                row.addView(text(context, "匹配度 " + Math.round(item.optDouble("score") * 100) + "%", 12, Color.GRAY));
                list.addView(row);
            }
            scroll.addView(list); card.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
            root.addView(card, new FrameLayout.LayoutParams(-1, dp(context, 620), Gravity.CENTER));
            close.setOnClickListener(v -> { close(); CameraSearchActivity.resumeAfterResult(); MainActivity.showFloatingButton(); });
            show(context, root);
        } catch (Exception error) { showError("结果显示失败：" + error.getMessage()); }
    }

    public static void clearPreviousCropForCamera() {
        lastSearchBitmap = null;
    }

    public static void showError(String message) {
        Context context = appContext(); if (context == null) return;
        close();
        LinearLayout root = new LinearLayout(context); root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(context, 20), dp(context, 20), dp(context, 20), dp(context, 20));
        GradientDrawable bg = new GradientDrawable(); bg.setColor(Color.WHITE); bg.setCornerRadius(dp(context, 16)); root.setBackground(bg);
        root.addView(text(context, "搜题未完成", 20, Color.rgb(25, 35, 58)));
        root.addView(text(context, message, 16, Color.DKGRAY));
        Button close = button(context, "关闭", BLUE); root.addView(close);
        close.setOnClickListener(v -> { close(); CameraSearchActivity.resumeAfterResult(); MainActivity.showFloatingButton(); }); show(context, root);
    }

    /** 悬浮窗环境中系统 Toast 常被厂商系统隐藏，改用自身的短暂提示条。 */
    public static void showNotice(Context context, String message) {
        if (context == null) return;
        if (windowManager == null) windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) return;
        dismissNotice();
        TextView label = text(context, message, 15, Color.WHITE);
        label.setGravity(Gravity.CENTER);
        label.setPadding(dp(context, 20), dp(context, 10), dp(context, 20), dp(context, 10));
        GradientDrawable bg = new GradientDrawable(); bg.setColor(0xdd202938); bg.setCornerRadius(dp(context, 22)); label.setBackground(bg);
        notice = label;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(dp(context, 210), dp(context, 52),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                android.graphics.PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = dp(context, 88);
        try {
            windowManager.addView(notice, params);
            new Handler(Looper.getMainLooper()).postDelayed(NativeSearchOverlay::dismissNotice, 1600);
        } catch (Exception ignored) { notice = null; }
    }

    private static void showSearching(Context context) {
        showStatusInternal(context, "正在识别题目…", "正在本地匹配答案，请稍候");
    }

    /** 状态提示卡片（如：截屏被拦截后改走无障碍读取）。 */
    public static void showStatus(Context context, String message) {
        showStatusInternal(context, "正在读取文字…", message);
    }

    /**
     * 无障碍读取授权卡：在用户明确同意后才允许读取屏幕文本。
     * 这是独立于系统设置的显式授权闸门，符合最小权限与可撤销原则。
     *
     * @param targetPackage 即将读取的前台 App 包名（可为 null：拿不到时不显示具体名称）
     */
    public static void showAccessibilityConsent(Context context, String targetPackage, Runnable onAgree, Runnable onLater) {
        if (context == null) return;
        if (windowManager == null) windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) return;

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(context, 20), dp(context, 16), dp(context, 20), dp(context, 16));
        GradientDrawable bg = new GradientDrawable(); bg.setColor(Color.WHITE); bg.setCornerRadius(dp(context, 16)); root.setBackground(bg);

        String target = (targetPackage == null || targetPackage.isEmpty())
                ? "当前页面对应的应用"
                : targetPackage;
        TextView title = text(context, "读取屏幕文字授权", 18, Color.rgb(25, 35, 58));
        TextView desc = text(context,
                "为了搜题，即将读取 " + target + " 当前页面的可见文字（仅在你在本 App 内主动点击搜题时发生）。\n你可随时在系统设置中关闭，或在这里撤销授权。文本仅用于本地题库匹配。", 13, Color.DKGRAY);
        LinearLayout btnRow = new LinearLayout(context);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        Button agree = button(context, "同意并开启", BLUE);
        Button later = button(context, "暂不", Color.DKGRAY);
        btnRow.addView(agree);
        btnRow.addView(later);
        btnRow.setPadding(0, dp(context, 10), 0, 0);

        root.addView(title);
        root.addView(desc);
        root.addView(btnRow);

        agree.setOnClickListener(v -> {
            close();
            if (onAgree != null) onAgree.run();
        });
        later.setOnClickListener(v -> {
            close();
            if (onLater != null) onLater.run();
        });

        show(context, root, dp(context, 320), dp(context, 236));
    }

    private static void showStatusInternal(Context context, String title, String sub) {
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(context, 20), dp(context, 16), dp(context, 20), dp(context, 16));
        GradientDrawable bg = new GradientDrawable(); bg.setColor(Color.WHITE); bg.setCornerRadius(dp(context, 16)); root.setBackground(bg);
        root.addView(text(context, title, 18, Color.rgb(25, 35, 58)));
        root.addView(text(context, sub, 14, Color.DKGRAY));
        show(context, root, dp(context, 300), dp(context, 112));
    }

    private static Context appContext() { return ScreenCaptureService.getAppContext(); }
    private static void show(Context context, View view) {
        show(context, view, -1, -1);
    }
    private static void show(Context context, View view, int width, int height) {
        if (windowManager == null) windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        close(); // 防止状态卡/授权卡/错误卡多张叠放（真机已出现三窗口叠放）
        overlay = view;
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(width, height,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY : WindowManager.LayoutParams.TYPE_PHONE,
                // NOT_FOCUSABLE 关键：弹层抢成"活动窗口"后，无障碍 getRootInActiveWindow() 会读到
                // 本应用而非目标 App，导致目标核对误判"前台已切换"；触摸/点击不受影响。
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                android.graphics.PixelFormat.TRANSLUCENT);
        if (width != -1 || height != -1) params.gravity = Gravity.CENTER;
        try { windowManager.addView(overlay, params); } catch (Exception ignored) { overlay = null; }
    }
    public static void close() {
        if (overlay != null && windowManager != null) try { windowManager.removeView(overlay); } catch (Exception ignored) {}
        overlay = null;
        // 任何卡片关闭/替换时恢复悬浮按钮，避免死胡同状态后用户没有重试入口（真机卡死场景）。
        MainActivity.showFloatingButton();
    }
    private static void dismissNotice() { if (notice != null && windowManager != null) try { windowManager.removeView(notice); } catch (Exception ignored) {} notice = null; }
    private static TextView text(Context c, String value, int sp, int color) {
        TextView v = new TextView(c);
        v.setText(value);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        v.setPadding(0, dp(c, 4), 0, dp(c, 4));
        // 悬浮结果中的题干、答案和选项均可长按选中，使用系统复制菜单。
        v.setTextIsSelectable(true);
        v.setLongClickable(true);
        v.setFocusable(true);
        v.setFocusableInTouchMode(true);
        return v;
    }
    private static Button button(Context c, String value, int color) { Button b = new Button(c); b.setText(value); b.setTextColor(Color.WHITE); b.setTextSize(14); GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(c, 8)); b.setBackground(g); LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(c, 72), dp(c, 44)); p.setMargins(dp(c, 6), 0, 0, 0); b.setLayoutParams(p); return b; }
    private static Button compactButton(Context c, String value) { Button b = button(c, value, BLUE); b.setTextSize(12); b.setMinWidth(0); b.setMinHeight(0); b.setMinimumWidth(0); b.setMinimumHeight(0); b.setLayoutParams(new LinearLayout.LayoutParams(dp(c, 116), dp(c, 38))); return b; }
    private static void copy(Context c, String value, String message) { ((ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("本地搜题", value)); showNotice(c, message); }
    private static int dp(Context c, int value) { return (int) (value * c.getResources().getDisplayMetrics().density + .5f); }

    private static final class CropSelectionView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG); private final RectF rect = new RectF(); private float lastX, lastY; private int mode; private boolean dirty;
        CropSelectionView(Context c) { super(c); paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(dp(c, 3)); paint.setColor(BLUE); }
        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            if (w <= 0 || h <= 0) return;
            // 框选记忆：有上一次框选则按比例恢复（跨分辨率自适应），否则用默认区域。
            float[] saved = readSavedSelection(getContext());
            if (saved != null) rect.set(saved[0] * w, saved[1] * h, saved[2] * w, saved[3] * h);
            else rect.set(w * .06f, h * .22f, w * .94f, h * .72f);
        }
        @Override protected void onDraw(Canvas c) { super.onDraw(c); Paint dim = new Paint(); dim.setColor(0x77000000); c.drawRect(0, 0, getWidth(), rect.top, dim); c.drawRect(0, rect.bottom, getWidth(), getHeight(), dim); c.drawRect(0, rect.top, rect.left, rect.bottom, dim); c.drawRect(rect.right, rect.top, getWidth(), rect.bottom, dim); c.drawRect(rect, paint); paint.setStyle(Paint.Style.FILL); c.drawCircle(rect.left, rect.top, 14, paint); c.drawCircle(rect.right, rect.bottom, 14, paint); paint.setStyle(Paint.Style.STROKE); }
        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY(), edge = dp(getContext(), 34);
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                lastX = x; lastY = y;
                mode = (Math.abs(x - rect.left) < edge ? 1 : 0) | (Math.abs(x - rect.right) < edge ? 2 : 0)
                     | (Math.abs(y - rect.top) < edge ? 4 : 0) | (Math.abs(y - rect.bottom) < edge ? 8 : 0);
                if (mode == 0 && rect.contains(x, y)) mode = 16;
                dirty = false;
                return true;
            }
            if (e.getAction() == MotionEvent.ACTION_MOVE) {
                float dx = x - lastX, dy = y - lastY;
                if (mode == 16) {
                    rect.offset(dx, dy);
                    if (rect.left < 0) rect.offset(-rect.left, 0);
                    if (rect.right > getWidth()) rect.offset(getWidth() - rect.right, 0);
                    if (rect.top < 0) rect.offset(0, -rect.top);
                    if (rect.bottom > getHeight()) rect.offset(0, getHeight() - rect.bottom);
                } else {
                    if ((mode & 1) != 0) rect.left = Math.min(x, rect.right - edge);
                    if ((mode & 2) != 0) rect.right = Math.max(x, rect.left + edge);
                    if ((mode & 4) != 0) rect.top = Math.min(y, rect.bottom - edge);
                    if ((mode & 8) != 0) rect.bottom = Math.max(y, rect.top + edge);
                }
                if (dx != 0 || dy != 0) dirty = true;
                lastX = x; lastY = y;
                invalidate();
                return true;
            }
            if (e.getAction() == MotionEvent.ACTION_UP) {
                // 框选记忆：用户调整过（拖动/拉伸）就记住新的归一化位置与大小，下次搜题自动恢复。
                if (dirty) {
                    int w = getWidth(), h = getHeight();
                    if (w > 0 && h > 0) saveSelectionNorm(getContext(), rect.left / w, rect.top / h, rect.right / w, rect.bottom / h);
                }
                mode = 0; dirty = false;
                invalidate();
            }
            return true;
        }
        Bitmap crop(Bitmap source) { if(source==null || getWidth()==0 || getHeight()==0)return null; int l=Math.max(0,Math.round(rect.left/getWidth()*source.getWidth())),t=Math.max(0,Math.round(rect.top/getHeight()*source.getHeight())),r=Math.min(source.getWidth(),Math.round(rect.right/getWidth()*source.getWidth())),b=Math.min(source.getHeight(),Math.round(rect.bottom/getHeight()*source.getHeight())); return Bitmap.createBitmap(source,l,t,Math.max(1,r-l),Math.max(1,b-t)); }
    }
}
