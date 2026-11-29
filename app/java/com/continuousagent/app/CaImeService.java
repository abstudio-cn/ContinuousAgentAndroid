package com.continuousagent.app;

import android.content.Context;
import android.inputmethodservice.InputMethodService;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

/**
 * 无界面输入法（IME）：唯一能把文字真正「打」进别的 App 输入框的合法途径。
 *
 * <p>为什么非要这么绕：Notesnook 这类 WebView + 富文本（ProseMirror / TipTap）编辑器
 * 不响应无障碍的 ACTION_SET_TEXT，也不响应 ACTION_PASTE（实测两者 performAction 都返回
 * false），但 PC 上 `adb shell input keyevent 279` 粘贴却能成功 —— 说明它的输入只认
 * InputConnection。Android 里普通应用拿不到别的进程的 InputConnection，拿到它的唯一
 * 正路就是自己成为输入法。
 *
 * <p>所以本类不提供任何键盘 UI（onCreateInputView 返回 1px 空视图，几乎不占屏），
 * 用户默认不选中它；需要 agent 写文字时才切过来，写完可以切回原来的输入法。
 *
 * <p>与 App 同进程，因此 {@link #commitText} 这类静态方法可以被 NativeApi 的
 * `/ime` 路由直接调用。
 */
public class CaImeService extends InputMethodService {

    private static final String TAG = "CACaIme";

    private static volatile CaImeService instance;

    /** IME 服务是否已被系统创建（= 用户已在系统设置里启用本输入法）。 */
    public static boolean isReady() {
        return instance != null;
    }

    /** 当前系统默认输入法是否就是本服务（用户是否已把它选为当前输入法）。 */
    public static boolean isCurrent(Context ctx) {
        if (ctx == null) {
            return false;
        }
        try {
            String cur = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD);
            return cur != null && cur.startsWith(ctx.getPackageName() + "/");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把文字提交给当前聚焦的输入框。
     *
     * <p>返回 false 的两种常见原因：本输入法没被选为当前输入法（服务未创建、取不到
     * InputConnection），或当前根本没有输入框持有焦点（用户还没点输入框）。
     */
    /** 当前是否已经拿到输入连接（输入法被系统选中且目标输入框持有焦点时为真）。 */
    public static boolean hasConnection() {
        CaImeService svc = instance;
        if (svc == null) {
            return false;
        }
        try {
            return svc.getCurrentInputConnection() != null;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 等系统把输入连接交过来（切换输入法后需要一段时间重建）。
     *
     * <p>返回值只表示「拿到连接了」，不代表提交一定成功。
     */
    public static boolean waitForConnection(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(200L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (hasConnection()) {
                return true;
            }
            try {
                Thread.sleep(60L);
            } catch (InterruptedException e) {
                return hasConnection();
            }
        }
        return hasConnection();
    }

    public static boolean commitText(String text) {
        CaImeService svc = instance;
        if (svc == null || text == null) {
            return false;
        }
        try {
            InputConnection ic = svc.getCurrentInputConnection();
            if (ic == null) {
                return false;
            }
            ic.commitText(text, 1);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "commitText failed", t);
            return false;
        }
    }

    /** 通过输入连接发一个按键（回车 / 退格 / 粘贴等）；同样要求有输入连接。 */
    public static boolean sendKey(int keyCode) {
        CaImeService svc = instance;
        if (svc == null) {
            return false;
        }
        try {
            InputConnection ic = svc.getCurrentInputConnection();
            if (ic == null) {
                return false;
            }
            ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
            ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "sendKey failed", t);
            return false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Log.i(TAG, "ime created");
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    /**
     * 不提供键盘：返回一个 1px 高的透明视图。
     *
     * <p>不能直接返回 null —— 部分 ROM 会把「没有输入视图」的输入法当成不可用而回退到
     * 其它输入法；给个 1px 视图既保持被识别为可用，又几乎不遮挡目标界面。
     */
    @Override
    public View onCreateInputView() {
        // 必须自己把高度「按死」成 1px：裸 View 的默认 onMeasure 在 AT_MOST 测量下会取父容器
        // 给的尺寸（=整屏），输入法窗口就变成满屏高（实测 Requested h=2340、mFrame=[0,96][1080,2340]），
        // 而 Activity 是 adjustResize → WebView 被压成 0 高度，整屏只剩 web 背景色（表现为「点输入框黑屏」）。
        // setMinimumHeight(1) 无效：它只是 suggested minimum，压不住 AT_MOST。
        View v = new View(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                setMeasuredDimension(View.MeasureSpec.getSize(widthMeasureSpec), 1);
            }
        };
        v.setMinimumHeight(1);
        return v;
    }

    /**
     * 禁用全屏提取（extract）模式。
     *
     * <p>横屏或小屏时系统可能把输入法切到「全屏编辑」模式：此时它会隐藏应用界面并在自己的
     * 窗口里画一个编辑框 —— 对本 App（输入法只是给 agent 用的隐形通道）而言同样是「界面没了」。
     * 一律返回 false，永远不要全屏编辑器。
     */
    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        Log.i(TAG, "startInput pkg=" + (attribute == null ? "" : attribute.packageName));
    }
}
