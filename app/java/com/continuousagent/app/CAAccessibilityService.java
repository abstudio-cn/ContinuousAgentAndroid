package com.continuousagent.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 「看界面 + 点界面」的执行体。
 *
 * <p>Android 上不 root 只有无障碍服务能做到：读出当前窗口的控件树（文本 + 坐标 + 是否可点），
 * 用 dispatchGesture 派发真实手势（单击/长按/滑动），用 ACTION_SET_TEXT 填输入框，
 * 用 performGlobalAction 发系统级按键（返回/主页/最近任务）。
 *
 * <p>服务与 App 同进程，所以 {@link #get()} 拿到的实例可以直接被 NativeApi 使用。
 * 服务是否开启由用户在系统设置里决定，没开启时 {@link #get()} 返回 null。
 */
public class CAAccessibilityService extends AccessibilityService {

    private static final String TAG = "CAA11y";

    /** 全选动作 id（= android.R.id.accessibilityActionSelectAll，API 21+）；用数值避免常量可见性差异。 */
    private static final int ACTION_SELECT_ALL_ID = 0x00020000;
    private static volatile CAAccessibilityService instance;

    /** 单次 dump 最多返回的节点条数（防止巨大界面把输出撑爆）。 */
    private static final int HARD_MAX_NODES = 600;
    /** 遍历上限（含被过滤掉的节点），防止遍历本身卡死。 */
    private static final int WALK_LIMIT = 4000;

    public static CAAccessibilityService get() {
        return instance;
    }

    public static boolean isReady() {
        return instance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                        | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                setServiceInfo(info);
            }
        } catch (Throwable t) {
            Log.w(TAG, "setServiceInfo failed", t);
        }
        Log.i(TAG, "accessibility service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 不需要事件流：所有能力都是「按需查询」
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        Log.i(TAG, "accessibility service unbound");
        return super.onUnbind(intent);
    }

    // ---------------- 读界面 ----------------

    /**
     * 把当前窗口的控件树导成 JSON：{ok, package, nodes:[{i,depth,cls,text,desc,id,clickable,editable,
     * scrollable,checked,enabled,bounds:[l,t,r,b]}], nodeCount, truncated}
     */
    public String describeUi(int maxNodes) {
        // maxNodes<=0 表示「不限制」，用硬上限兜底（旧值 200 会让模型以为长树「不暴露正文」）
        int limit = Math.max(20, Math.min(HARD_MAX_NODES, maxNodes <= 0 ? HARD_MAX_NODES : maxNodes));
        StringBuilder sb = new StringBuilder(4096);
        int emitted = 0;
        int visited = 0;
        boolean truncated = false;
        String pkg = "";

        AccessibilityNodeInfo root = resolveRoot();

        sb.append("{\"ok\":true,\"package\":");
        if (root == null) {
            sb.append("\"\"");
        } else {
            CharSequence p = root.getPackageName();
            pkg = p == null ? "" : p.toString();
            appendJsonString(sb, pkg);
        }
        sb.append(",\"nodes\":[");

        if (root != null) {
            // 显式栈：每项 [node, depth]
            Deque<Object[]> stack = new ArrayDeque<Object[]>();
            stack.push(new Object[]{root, Integer.valueOf(0)});
            while (!stack.isEmpty()) {
                Object[] item = stack.pop();
                AccessibilityNodeInfo node = (AccessibilityNodeInfo) item[0];
                int depth = ((Integer) item[1]).intValue();
                if (node == null) {
                    continue;
                }
                if (++visited > WALK_LIMIT) {
                    truncated = true;
                    break;
                }
                boolean keep = isInteresting(node);
                if (keep) {
                    if (emitted >= limit) {
                        truncated = true;
                        // 继续压栈没有意义了，但要把 already 弹出来的子节点处理完 —— 直接跳出
                        stack.clear();
                        break;
                    }
                    if (emitted > 0) {
                        sb.append(',');
                    }
                    appendNode(sb, node, depth);
                    emitted++;
                }
                int n = 0;
                try {
                    n = node.getChildCount();
                } catch (Throwable ignored) {
                }
                for (int i = n - 1; i >= 0; i--) {
                    AccessibilityNodeInfo child = null;
                    try {
                        child = node.getChild(i);
                    } catch (Throwable ignored) {
                    }
                    if (child != null) {
                        stack.push(new Object[]{child, Integer.valueOf(depth + 1)});
                    }
                }
            }
        }

        sb.append("],\"nodeCount\":").append(emitted)
                .append(",\"truncated\":").append(truncated ? "true" : "false")
                .append('}');
        return sb.toString();
    }

    /** 只有「有文字 / 可交互」的节点才值得回报，否则输出会被布局容器淹没。 */
    private static boolean isInteresting(AccessibilityNodeInfo node) {
        try {
            if (!node.isVisibleToUser()) {
                return false;
            }
            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            if ((text != null && text.length() > 0) || (desc != null && desc.length() > 0)) {
                return true;
            }
            return node.isClickable() || node.isEditable() || node.isScrollable() || node.isCheckable();
        } catch (Throwable t) {
            return false;
        }
    }

    private static void appendNode(StringBuilder sb, AccessibilityNodeInfo node, int depth) {
        Rect r = new Rect();
        try {
            node.getBoundsInScreen(r);
        } catch (Throwable ignored) {
        }
        String cls = shortName(node.getClassName());
        sb.append("{\"depth\":").append(depth).append(",\"cls\":");
        appendJsonString(sb, cls);
        sb.append(",\"text\":");
        appendJsonString(sb, str(node.getText()));
        sb.append(",\"desc\":");
        appendJsonString(sb, str(node.getContentDescription()));
        sb.append(",\"id\":");
        String viewId = "";
        try {
            viewId = shortId(node.getViewIdResourceName());
        } catch (Throwable ignored) {
        }
        appendJsonString(sb, viewId);
        sb.append(",\"clickable\":").append(bool(node.isClickable()));
        sb.append(",\"editable\":").append(bool(node.isEditable()));
        sb.append(",\"scrollable\":").append(bool(node.isScrollable()));
        sb.append(",\"checked\":").append(bool(node.isChecked()));
        sb.append(",\"enabled\":").append(bool(node.isEnabled()));
        sb.append(",\"bounds\":[").append(r.left).append(',').append(r.top).append(',')
                .append(r.right).append(',').append(r.bottom).append("]}");
    }

    private static String str(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }

    private static String bool(boolean v) {
        return v ? "true" : "false";
    }

    private static String shortName(CharSequence cls) {
        if (cls == null) {
            return "";
        }
        String s = cls.toString();
        int dot = s.lastIndexOf('.');
        return dot >= 0 ? s.substring(dot + 1) : s;
    }

    private static String shortId(String id) {
        if (id == null) {
            return "";
        }
        int slash = id.indexOf('/');
        return slash >= 0 ? id.substring(slash + 1) : id;
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        if (s == null) {
            sb.append("\"\"");
            return;
        }
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20 || c > 0x7e) {
                        // 中文等直接输出（UTF-8 传输），只转义控制字符
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    // ---------------- 点界面 ----------------

    /** 最近一次 tap 的生效方式：node:<标签> / gesture / failed；随 /tap 一起回传，便于诊断。 */
    private volatile String lastTapMode = "";

    public String getLastTapMode() {
        return lastTapMode;
    }

    /**
     * 点击坐标 (x, y)。
     *
     * <p>优先走无障碍 ACTION_CLICK：WebView 里的 DOM 按钮（Chromium）只认这个，
     * 单击手势会被当成「聚焦/悬浮」而不触发 click（实测点 CA 自己的「⚙ 设置」只出橙色焦点框、
     * 面板不打开）。命中不到可点击节点时再退回真实手势，保持对自绘控件（Canvas/游戏）的兼容。
     */
    public boolean tap(int x, int y, long durationMs) {
        AccessibilityNodeInfo hit = findClickableAt(x, y);
        if (hit != null) {
            boolean clicked = false;
            try {
                clicked = hit.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            } catch (Throwable t) {
                Log.w(TAG, "performAction(ACTION_CLICK) failed", t);
            }
            if (clicked) {
                lastTapMode = "node:" + labelOf(hit);
                return true;
            }
        }
        Path path = new Path();
        path.moveTo(x, y);
        boolean ok = dispatchPath(path, Math.max(1L, durationMs));
        lastTapMode = ok ? "gesture" : "failed";
        return ok;
    }

    /**
     * 长按坐标 (x, y)。
     *
     * <p>与 tap 不同：ACTION_CLICK 不会触发长按菜单，必须走 ACTION_LONG_CLICK；
     * 命中不到可长按的节点（Canvas/游戏等自绘控件）时回退真实手势，按住 durationMs。
     */
    public boolean longPress(int x, int y, long durationMs) {
        long hold = Math.max(600L, durationMs);
        AccessibilityNodeInfo hit = findClickableAt(x, y);
        if (hit != null) {
            boolean longClicked = false;
            try {
                longClicked = hit.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK);
            } catch (Throwable t) {
                Log.w(TAG, "performAction(ACTION_LONG_CLICK) failed", t);
            }
            if (longClicked) {
                lastTapMode = "node-longclick:" + labelOf(hit);
                return true;
            }
        }
        Path path = new Path();
        path.moveTo(x, y);
        boolean ok = dispatchPath(path, hold);
        lastTapMode = ok ? "gesture-long" : "failed";
        return ok;
    }

    /**
     * 取当前界面根节点；getRootInActiveWindow() 给出空树时，回退遍历所有应用窗口挑节点最多的根。
     * 实测 Notesnook 刚启动时前者会返回「有包名但无子节点」的树，回退后即可正常读到界面。
     */
    private AccessibilityNodeInfo resolveRoot() {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
        } catch (Throwable t) {
            Log.w(TAG, "getRootInActiveWindow failed", t);
        }
        if (childCount(root) > 0) {
            return root;
        }
        AccessibilityNodeInfo best = root;
        int bestCount = childCount(root);
        List<AccessibilityWindowInfo> windows = null;
        try {
            windows = getWindows();
        } catch (Throwable t) {
            Log.w(TAG, "getWindows failed", t);
        }
        if (windows != null) {
            for (int i = 0; i < windows.size(); i++) {
                AccessibilityWindowInfo w = windows.get(i);
                if (w == null) {
                    continue;
                }
                try {
                    if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                        continue;
                    }
                    AccessibilityNodeInfo wr = w.getRoot();
                    if (wr == null) {
                        continue;
                    }
                    try {
                        wr.refresh();
                    } catch (Throwable ignored) {
                    }
                    int c = childCount(wr);
                    if (c > bestCount) {
                        bestCount = c;
                        best = wr;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return best;
    }

    private static int childCount(AccessibilityNodeInfo n) {
        if (n == null) {
            return -1;
        }
        try {
            return n.getChildCount();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 找出 (x, y) 命中的最内层可点击节点；没有则返回 null。 */
    private AccessibilityNodeInfo findClickableAt(int x, int y) {
        AccessibilityNodeInfo root = resolveRoot();
        return findClickableIn(root, x, y, 0);
    }

    private AccessibilityNodeInfo findClickableIn(AccessibilityNodeInfo node, int x, int y, int depth) {
        if (node == null || depth > 60) {
            return null;
        }
        boolean inside = false;
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            inside = node.isVisibleToUser() && r.contains(x, y);
        } catch (Throwable ignored) {
        }
        if (!inside) {
            return null;
        }
        int count = 0;
        try {
            count = node.getChildCount();
        } catch (Throwable ignored) {
        }
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
            } catch (Throwable ignored) {
            }
            AccessibilityNodeInfo found = findClickableIn(child, x, y, depth + 1);
            if (found != null) {
                return found;
            }
        }
        boolean clickable = false;
        try {
            clickable = node.isClickable() && node.isEnabled();
        } catch (Throwable ignored) {
        }
        return clickable ? node : null;
    }

    /** 节点的可读标签（文本优先、其次描述），截断后用于回传诊断信息。 */
    private String labelOf(AccessibilityNodeInfo node) {
        try {
            CharSequence t = node.getText();
            if (t == null || t.length() == 0) {
                t = node.getContentDescription();
            }
            String s = t == null ? "" : t.toString().replace('\n', ' ').trim();
            return s.length() > 30 ? s.substring(0, 30) : s;
        } catch (Throwable ignored) {
            return "";
        }
    }

    public boolean swipe(int x1, int y1, int x2, int y2, long durationMs) {
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        return dispatchPath(path, Math.max(20L, durationMs));
    }

    private boolean dispatchPath(Path path, long duration) {
        CountDownLatch latch = new CountDownLatch(1);
        final boolean[] done = new boolean[]{false};
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0L, duration);
        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(stroke);
        boolean sent;
        try {
            sent = dispatchGesture(builder.build(), new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription gestureDescription) {
                    done[0] = true;
                    latch.countDown();
                }

                @Override
                public void onCancelled(GestureDescription gestureDescription) {
                    done[0] = false;
                    latch.countDown();
                }
            }, null);
        } catch (Throwable t) {
            Log.w(TAG, "dispatchGesture failed", t);
            return false;
        }
        if (!sent) {
            return false;
        }
        try {
            latch.await(Math.max(800L, duration + 1500L), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return done[0];
    }

    /**
     * 往当前焦点输入框写文本，返回实际生效的方式：
     * set-text / select-all+paste / paste / no-target / failed。
     *
     * <p>为什么要多级兜底：原生 EditText 认 ACTION_SET_TEXT，但 WebView 里的
     * contenteditable 通常把它当噪音忽略（performAction 直接返回 false），只认剪贴板粘贴。
     * 所以先试直写并核对结果，失败再走「写剪贴板 + 全选 + 粘贴」。
     */
    public String setText(String text) {
        AccessibilityNodeInfo target = focusTarget();
        if (target == null) {
            // 连可编辑节点都找不到（例如焦点在自绘控件上）：仍试一次输入法通道
            return CaImeService.commitText(text) ? "ime-commit" : "no-target";
        }
        // 0) 先要输入焦点。实测（Notesnook/RN）：无障碍的 ACTION_CLICK 只触发点击回调，
        //    整棵控件树里 focused 全为 false，而没有输入焦点时 SET_TEXT / PASTE 一律返回 false。
        forceFocus(target);
        // 1) 直写（原生控件）
        if (trySetText(target, text)) {
            return "set-text";
        }
        // 2) 派发真实触摸拿输入焦点（这是唯一能让输入框真正获得焦点、弹出输入法的方式），再直写
        if (tapCenter(target)) {
            sleepQuietly(360L);
            AccessibilityNodeInfo again = focusTarget();
            AccessibilityNodeInfo node = again != null ? again : target;
            forceFocus(node);
            if (trySetText(node, text)) {
                return "tap+set-text";
            }
            target = node;
        }
        // 3) 剪贴板 + 全选 + 粘贴（WebView contenteditable 只认这条）
        if (copyToClipboard(text)) {
            boolean selected = false;
            try {
                selected = target.performAction(ACTION_SELECT_ALL_ID);
            } catch (Throwable ignored) {
            }
            try {
                if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE) && verifyText(target, text)) {
                    return selected ? "select-all+paste" : "paste";
                }
            } catch (Throwable t) {
                Log.w(TAG, "ACTION_PASTE failed", t);
            }
        }
        // 4) 自带输入法提交：Notesnook 这类 WebView 富文本对 ACTION_SET_TEXT / ACTION_PASTE
        //    一律不响应（PC 侧 `adb shell input keyevent 279` 却能写进去），只有走
        //    InputConnection.commitText —— 也就是 IME 的标准输入路径 —— 才可靠。
        //    代价是用户要在系统里把「ContinuousAgent 输入法」选为当前输入法（一次性）。
        if (CaImeService.commitText(text)) {
            sleepQuietly(280L);
            return verifyText(target, text) ? "ime-commit" : "ime-commit-unverified";
        }
        return "failed";
    }

    /** 先找输入焦点，再退化成「第一个可编辑控件」，最后按类名兜底（WebView 的 isEditable 未必为真）。 */
    private AccessibilityNodeInfo focusTarget() {
        AccessibilityNodeInfo target = null;
        try {
            target = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        } catch (Throwable ignored) {
        }
        if (target != null) {
            return target;
        }
        AccessibilityNodeInfo root = resolveRoot();
        target = findEditable(root, 0);
        if (target != null) {
            return target;
        }
        return findEditClass(root, 0);
    }

    /** 按类名找 EditText：WebView 内的输入框在部分机型上 isEditable() 为 false。 */
    private AccessibilityNodeInfo findEditClass(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) {
            return null;
        }
        try {
            CharSequence cls = node.getClassName();
            String n = cls == null ? "" : cls.toString();
            if (n.contains("EditText") && node.isVisibleToUser() && node.isEnabled()) {
                return node;
            }
        } catch (Throwable ignored) {
        }
        int count = 0;
        try {
            count = node.getChildCount();
        } catch (Throwable ignored) {
        }
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
            } catch (Throwable ignored) {
            }
            AccessibilityNodeInfo found = findEditClass(child, depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private boolean copyToClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                return false;
            }
            cm.setPrimaryClip(ClipData.newPlainText("continuous-agent", text));
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "setPrimaryClip failed", t);
            return false;
        }
    }

    /**
     * 主动把输入焦点交给目标节点。
     *
     * <p>为什么不靠 ACTION_CLICK：它只让控件收到点击回调，不会让它成为输入焦点（实测点击后
     * 全树 focused=false），而 SET_TEXT / PASTE 在没有输入焦点时直接返回 false。
     */
    private void forceFocus(AccessibilityNodeInfo node) {
        if (node == null) {
            return;
        }
        try {
            if (node.isFocused()) {
                return;
            }
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            sleepQuietly(120L);
        } catch (Throwable ignored) {
        }
    }

    /** 在节点中心派发一次真实触摸：只有真实触摸才让输入框获得输入焦点并唤起输入法。 */
    private boolean tapCenter(AccessibilityNodeInfo node) {
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() <= 0 || r.height() <= 0) {
                return false;
            }
            float cx = r.exactCenterX();
            float cy = r.exactCenterY();
            Path path = new Path();
            path.moveTo(cx, cy);
            path.lineTo(cx + 1f, cy + 1f);
            return dispatchPath(path, 40L);
        } catch (Throwable t) {
            Log.w(TAG, "tapCenter failed", t);
            return false;
        }
    }

    /** 直写一次并核对；WebView/RN 的虚拟节点要 refresh 后才看得到真实值，所以写完等一会儿再读。 */
    private boolean trySetText(AccessibilityNodeInfo node, String text) {
        if (node == null) {
            return false;
        }
        try {
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
            if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return false;
            }
            sleepQuietly(140L);
            return verifyText(node, text);
        } catch (Throwable t) {
            Log.w(TAG, "ACTION_SET_TEXT failed", t);
            return false;
        }
    }

    /** 校验写入结果：控件可能自己补换行/去首尾空白，两侧统一归一化再比。 */
    private boolean verifyText(AccessibilityNodeInfo node, String text) {
        try {
            node.refresh();
            CharSequence cur = node.getText();
            if (cur == null) {
                return false;
            }
            String a = cur.toString().replace("\r", "").trim();
            String b = text.replace("\r", "").trim();
            return a.equals(b);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 40) {
            return null;
        }
        try {
            if (node.isEditable() && node.isVisibleToUser()) {
                return node;
            }
        } catch (Throwable ignored) {
        }
        int n = 0;
        try {
            n = node.getChildCount();
        } catch (Throwable ignored) {
        }
        for (int i = 0; i < n; i++) {
            AccessibilityNodeInfo child = null;
            try {
                child = node.getChild(i);
            } catch (Throwable ignored) {
            }
            AccessibilityNodeInfo found = findEditable(child, depth + 1);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** back / home / recents / notifications / quicksettings */
    public boolean globalAction(String name) {
        String n = name == null ? "" : name.trim().toLowerCase();
        int action;
        if ("back".equals(n)) {
            action = GLOBAL_ACTION_BACK;
        } else if ("home".equals(n)) {
            action = GLOBAL_ACTION_HOME;
        } else if ("recents".equals(n) || "recent".equals(n)) {
            action = GLOBAL_ACTION_RECENTS;
        } else if ("notifications".equals(n) || "notification".equals(n)) {
            action = GLOBAL_ACTION_NOTIFICATIONS;
        } else if ("quicksettings".equals(n) || "quick".equals(n)) {
            action = GLOBAL_ACTION_QUICK_SETTINGS;
        } else {
            return false;
        }
        try {
            return performGlobalAction(action);
        } catch (Throwable t) {
            return false;
        }
    }
}
