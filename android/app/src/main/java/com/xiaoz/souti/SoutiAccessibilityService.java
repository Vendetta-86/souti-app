package com.xiaoz.souti;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Point;
import android.graphics.Rect;
import android.util.Log;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 无障碍服务：绕过 FLAG_SECURE 截屏封锁的兜底通道。
 *
 * 目标 App 的“禁止截屏”本质是给自己的窗口加 FLAG_SECURE——
 * SurfaceFlinger 合成时把这部分像素涂黑，MediaProjection 拿到的就是黑帧。
 * 但 FLAG_SECURE 只屏蔽像素，不屏蔽无障碍文本树，
 * 所以这里直接遍历前台窗口的 AccessibilityNodeInfo 取出题干文本，
 * 再交给 MainActivity.searchTextFromOverlay 做本地题库匹配。
 *
 * 需要用户在系统设置 → 无障碍里启用本服务（应用内会引导）。
 */
public class SoutiAccessibilityService extends AccessibilityService {
    private static final String TAG = "SoutiCapture";
    private static final String KEY_ACCESSIBILITY_CONSENT = "accessibility_consent_v1";
    private static volatile SoutiAccessibilityService instance;
    private final Set<String> recentPackages = new LinkedHashSet<>();

    /** 内存中：同意卡上确认过的目标 App 包名（不持久化）。
     *  用于读取前检测"同意对象已变化"：当前前台与上次确认目标不一致时重新确认，不静默读取。 */
    private volatile String lastConfirmedPackage;

    public static boolean isRunning() {
        return instance != null;
    }

    /** 返回当前已连接的服务实例；用户未启用时为 null。 */
    public static SoutiAccessibilityService current() {
        return instance;
    }

    /**
     * 读取授权：用户在应用内明确同意后才允许读取屏幕文本。
     * 这是最小权限的显式闸门，独立于系统设置里的服务开关。
     */
    public boolean hasUserConsent() {
        return getSharedPreferences(KEY_ACCESSIBILITY_CONSENT, MODE_PRIVATE)
                .getBoolean("granted", false);
    }

    public void grantUserConsent() {
        getSharedPreferences(KEY_ACCESSIBILITY_CONSENT, MODE_PRIVATE)
                .edit().putBoolean("granted", true).apply();
    }

    /** 记录同意卡上确认过的目标 App（内存，随进程生命周期）。 */
    public void setLastConfirmedPackage(String pkg) {
        lastConfirmedPackage = pkg;
    }

    public String lastConfirmedPackage() {
        return lastConfirmedPackage;
    }

    public void revokeUserConsent() {
        getSharedPreferences(KEY_ACCESSIBILITY_CONSENT, MODE_PRIVATE)
                .edit().putBoolean("granted", false).apply();
    }

    /**
     * 读取前审计日志：记录当前前台窗口来源（包名/窗口标题），便于自查读取范围。
     * 不存储任何读取到的文本内容。
     */
    private void logActiveWindowSource(AccessibilityNodeInfo root) {
        try {
            StringBuilder sb = new StringBuilder();
            CharSequence pkg = root.getPackageName();
            if (pkg != null) {
                String p = pkg.toString();
                sb.append(" pkg=").append(p);
                recentPackages.add(p);
                if (recentPackages.size() > 8) recentPackages.remove(recentPackages.iterator().next());
            }
            CharSequence cls = root.getClassName();
            if (cls != null && cls.length() > 0) {
                sb.append(" rootClass=").append(cls);
            }
            if (sb.length() > 0) Log.i(TAG, "a11y read source:" + sb);
        } catch (Exception e) {
            Log.w(TAG, "logActiveWindowSource failed", e);
        }
    }

    /** 屏幕物理尺寸（dp 无关，仅用于几何过滤）。 */
    private Point displayMetrics() {
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            Point p = new Point();
            if (wm != null) wm.getDefaultDisplay().getRealSize(p);
            return p;
        } catch (Exception e) {
            return new Point(0, 0);
        }
    }

    /** 判断节点是否在屏幕几何范围内（过滤离屏/陈旧子树）。 */
    private boolean isOnScreen(AccessibilityNodeInfo node) {
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.isEmpty()) return false;
            Point screen = displayMetrics();
            if (screen.x <= 0 || screen.y <= 0) return true; // 拿不到屏幕尺寸时保守放行
            return r.right > 0 && r.bottom > 0 && r.left < screen.x && r.top < screen.y;
        } catch (Exception e) {
            return false; // 拿不到位置的节点不读
        }
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "SoutiAccessibilityService: connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 只做兜底文本读取，不主动干预用户操作
    }

    @Override
    public void onInterrupt() {
        // no-op
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    /** 当前前台窗口的来源包名（仅元数据，不读取文本内容；拿不到返回 null）。 */
    public String currentForegroundPackage() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return null;
            try {
                CharSequence pkg = root.getPackageName();
                return pkg == null ? null : pkg.toString();
            } finally {
                try { root.recycle(); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 读取当前前台窗口的可见文本（按节点树顺序，去重）。
     * 注意：必须在无障碍服务已启用时调用，否则返回 null。
     */
    public String readActiveWindowText() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) {
                Log.w(TAG, "readActiveWindowText: root is null");
                return null;
            }
            logActiveWindowSource(root);
            List<AccessibilityNodeInfo> toVisit = new ArrayList<>();
            toVisit.add(root);
            StringBuilder text = new StringBuilder();
            Set<String> seen = new LinkedHashSet<>();
            while (!toVisit.isEmpty()) {
                AccessibilityNodeInfo node = toVisit.remove(toVisit.size() - 1);
                if (node == null) continue;
                // 几何过滤：只处理可见区域内的节点，跳过离屏/陈旧子树
                if (!isOnScreen(node)) {
                    try { node.recycle(); } catch (Exception ignored) {}
                    continue;
                }
                try {
                    CharSequence t = node.getText();
                    if (t != null && t.length() > 0) {
                        String trimmed = t.toString().trim();
                        if (trimmed.length() > 0 && seen.add(trimmed)) {
                            if (text.length() > 0) text.append('\n');
                            text.append(trimmed);
                        }
                    }
                    CharSequence desc = node.getContentDescription();
                    if (desc != null && desc.length() > 0) {
                        String trimmed = desc.toString().trim();
                        if (trimmed.length() > 0 && seen.add(trimmed)) {
                            if (text.length() > 0) text.append('\n');
                            text.append(trimmed);
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "readActiveWindowText: node read error", e);
                }
                // 子节点先取出再倒序压栈，保证近似文档序
                int count = node.getChildCount();
                List<AccessibilityNodeInfo> children = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) children.add(child);
                }
                for (int i = children.size() - 1; i >= 0; i--) toVisit.add(children.get(i));
                try { node.recycle(); } catch (Exception ignored) {}
            }
            String result = text.toString().trim();
            Log.i(TAG, "readActiveWindowText: " + result.length() + " chars from active window");
            return result.isEmpty() ? null : result;
        } catch (Exception e) {
            Log.e(TAG, "readActiveWindowText failed", e);
            return null;
        }
    }
}
