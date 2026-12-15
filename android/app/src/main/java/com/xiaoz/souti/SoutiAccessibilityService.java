package com.xiaoz.souti;

import android.accessibilityservice.AccessibilityService;
import android.util.Log;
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
    private static volatile SoutiAccessibilityService instance;

    public static boolean isRunning() {
        return instance != null;
    }

    /** 返回当前已连接的服务实例；用户未启用时为 null。 */
    public static SoutiAccessibilityService current() {
        return instance;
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
            List<AccessibilityNodeInfo> toVisit = new ArrayList<>();
            toVisit.add(root);
            StringBuilder text = new StringBuilder();
            Set<String> seen = new LinkedHashSet<>();
            while (!toVisit.isEmpty()) {
                AccessibilityNodeInfo node = toVisit.remove(toVisit.size() - 1);
                if (node == null) continue;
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
