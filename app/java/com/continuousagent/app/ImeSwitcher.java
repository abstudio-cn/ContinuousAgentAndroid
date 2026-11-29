package com.continuousagent.app;

import android.app.Activity;
import android.content.Context;
import android.provider.Settings;
import android.util.Log;
import android.view.inputmethod.InputMethodManager;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 输入法自动切换。
 *
 * <p>背景：本 App 自带一个「无界面输入法」{@link CaImeService}，只用它的 InputConnection 给
 * agent 写字。它一旦是系统默认输入法，用户点网页输入框时不会有可见键盘（它没有键盘 UI），
 * 只能看到界面被顶起一点点 —— 用户无法手打。
 *
 * <p>所以这里做「自动往返」：
 * <ul>
 *   <li>App 启动后第一次 onResume：若默认输入法还是本 App 的隐形输入法，自动切回系统输入法，
 *       用户点输入框即可正常弹键盘；</li>
 *   <li>agent 写文字（/ime）时：临时切到隐形输入法 → 写到输入框 → 立刻切回系统输入法。</li>
 * </ul>
 *
 * <p>切换只能在 App 内用 {@link InputMethodManager#setInputMethod} 完成：ColorOS 上
 * 连 adb shell 都没有 WRITE_SECURE_SETTINGS，`ime set` 会被拒。
 */
public final class ImeSwitcher {

    private static final String TAG = "CAImeSwitch";

    /** 本 App 隐形输入法的完整 id（AndroidManifest 里注册的就是这个）。 */
    public static final String OWN_IME_ID = "com.continuousagent.app/.CaImeService";

    private static WeakReference<Activity> activityRef = new WeakReference<Activity>(null);
    private static final AtomicBoolean restoreTried = new AtomicBoolean(false);

    private ImeSwitcher() {
    }

    /** 记下当前 Activity，切换输入法需要它的窗口 token。 */
    public static void attach(Activity a) {
        if (a != null) {
            activityRef = new WeakReference<Activity>(a);
        }
    }

    /** 系统当前默认输入法 id。 */
    public static String currentImeId(Context ctx) {
        if (ctx == null) {
            return null;
        }
        try {
            return Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当前默认输入法是否就是本 App 的隐形输入法。 */
    public static boolean isOwnCurrent(Context ctx) {
        String cur = currentImeId(ctx);
        return cur != null && ctx != null && cur.startsWith(ctx.getPackageName() + "/");
    }

    /**
     * 系统里已启用、且不是本 App 的输入法（按系统顺序取第一个）。
     *
     * <p>返回 null 表示这台机器上除了本 App 没有别的输入法 —— 此时无法自动切回，只能提示用户。
     */
    public static String otherImeId(Context ctx) {
        if (ctx == null) {
            return null;
        }
        try {
            String enabled = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_INPUT_METHODS);
            if (enabled == null || enabled.length() == 0) {
                return null;
            }
            String[] items = enabled.split(":");
            for (String raw : items) {
                String id = raw == null ? "" : raw.trim();
                if (id.length() == 0) {
                    continue;
                }
                if (id.startsWith(ctx.getPackageName() + "/")) {
                    continue;
                }
                return id;
            }
        } catch (Throwable t) {
            Log.w(TAG, "read enabled input methods failed", t);
        }
        return null;
    }

    /**
     * 切到指定输入法并等它生效（轮询系统设置里的 DEFAULT_INPUT_METHOD）。
     *
     * <p>{@code setInputMethod} 是异步的：系统要重建输入连接，所以这里必须轮询而不是立即判成功。
     */
    public static boolean switchTo(final Context ctx, final String imeId, final long timeoutMs) {
        if (ctx == null || imeId == null || imeId.length() == 0) {
            return false;
        }
        final Activity act = activityRef.get();
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
                        if (imm == null) {
                            return;
                        }
                        imm.setInputMethod(act.getWindow() == null ? null : act.getWindow().getDecorView().getWindowToken(), imeId);
                        Log.i(TAG, "setInputMethod -> " + imeId);
                    } catch (Throwable t) {
                        Log.w(TAG, "setInputMethod failed: " + imeId, t);
                    }
                }
            });
        }
        long deadline = System.currentTimeMillis() + Math.max(400L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (imeId.equals(currentImeId(ctx))) {
                return true;
            }
            try {
                Thread.sleep(80L);
            } catch (InterruptedException e) {
                return imeId.equals(currentImeId(ctx));
            }
        }
        return imeId.equals(currentImeId(ctx));
    }

    /** 保证当前不是隐形输入法（用户手打时能看到系统键盘）。本来就是系统输入法 → 直接 true。 */
    public static boolean ensureSystemIme(Context ctx, long timeoutMs) {
        if (!isOwnCurrent(ctx)) {
            return true;
        }
        String other = otherImeId(ctx);
        if (other == null) {
            Log.w(TAG, "没有可切回的系统输入法");
            return false;
        }
        return switchTo(ctx, other, timeoutMs);
    }

    /**
     * App 启动后调用一次：把默认输入法从隐形输入法纠正回系统输入法（异步，不阻塞 UI）。
     *
     * <p>只在第一次调用时动作 —— agent 写入期间会临时把默认输入法改成隐形输入法，
     * 若每次 onResume 都纠正，会和写入互相打架。
     */
    public static void restoreSystemImeOnce(final Context ctx) {
        if (ctx == null || !restoreTried.compareAndSet(false, true)) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                // 窗口焦点 / WebView 输入法客户端就绪都需要时间：连试 4 次（每次等 1.5s），
                // 任一次成功即停；全失败说明这台 ROM 不允许 App 静默切换输入法。
                for (int attempt = 1; attempt <= 4; attempt++) {
                    try {
                        if (!isOwnCurrent(ctx)) {
                            Log.i(TAG, "默认输入法不是隐形输入法，无需纠正");
                            return;
                        }
                        if (ensureSystemIme(ctx, 1500L)) {
                            Log.i(TAG, "默认输入法已切回系统输入法（第 " + attempt + " 次尝试）");
                            return;
                        }
                        Log.w(TAG, "第 " + attempt + " 次切回系统输入法失败，稍后重试");
                        Thread.sleep(700L);
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable t) {
                        Log.w(TAG, "restoreSystemImeOnce failed", t);
                        return;
                    }
                }
                Log.w(TAG, "4 次尝试后仍是隐形输入法：该 ROM 可能禁止 App 静默切换默认输入法");
            }
        }, "ca-ime-restore").start();
    }

    /** 上次弹出输入法选择器的时间（毫秒），用于去抖：连续 focus 不要连弹。 */
    private static long lastPickerAt;

    /**
     * 用户点输入框时调用：只有「当前默认输入法就是本 App 的隐形输入法」时才弹系统输入法选择器。
     *
     * <p>原因：隐形输入法没有键盘 UI，用户点输入框只会看到界面被顶起一点、打不了字。而 ColorOS
     * 禁止 App 静默切换默认输入法（{@link #switchTo} 实测被拒），所以退一步：弹一次系统选择器，
     * 让用户点一下把键盘切回来。已经是系统键盘时什么都不做，不打扰用户。
     */
    public static void promptPickerIfOwnIme(final Activity act) {
        if (act == null || !isOwnCurrent(act)) {
            return;
        }
        synchronized (ImeSwitcher.class) {
            long now = System.currentTimeMillis();
            if (now - lastPickerAt < 3000L) {
                return;
            }
            lastPickerAt = now;
        }
        act.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) {
                        imm.showInputMethodPicker();
                        Log.i(TAG, "已弹出输入法选择器（当前是本 App 隐形输入法）");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "showInputMethodPicker failed", t);
                }
            }
        });
    }
}
