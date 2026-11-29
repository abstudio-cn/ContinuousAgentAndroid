package com.continuousagent.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Process;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Java / Node 之间的本地桥（127.0.0.1:7801）。
 *
 * <p>为什么不用 JNI 反向调用：Node 跑在独立线程里，要回调 Java 得 AttachCurrentThread + 处理
 * classloader，还要在 C++ 里维护大量全局引用。改成「Java 起一个只监听回环的小 HTTP 服务」后，
 * Node 侧用现成的 http 模块发请求即可，协议直观、日志好查、出错好定位。
 *
 * <p>协议刻意做得很土：GET + query 参数，需要传文本时用 POST 原始 UTF-8 body（不解析 JSON），
 * 免得在 Java 里手写 JSON 转义解析器出错。
 */
public final class NativeApi {

    public static final int PORT = 7801;
    private static final String TAG = "CANativeApi";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_BODY = 64 * 1024;

    private static volatile ServerSocket server;
    private static volatile Thread acceptThread;
    private static volatile boolean running = false;
    private static volatile String lastError = "";
    private static Context appCtx;

    private NativeApi() {
    }

    public static boolean isRunning() {
        return running;
    }

    public static String lastError() {
        return lastError;
    }

    /** 幂等启动。失败只记录原因，不抛（Node 侧会通过 /status 探测到不可用）。 */
    public static synchronized void start(Context ctx) {
        if (running) {
            return;
        }
        appCtx = ctx.getApplicationContext();
        try {
            server = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"));
        } catch (IOException e) {
            lastError = "端口 " + PORT + " 绑定失败：" + e;
            Log.e(TAG, "bind failed", e);
            server = null;
            return;
        }
        running = true;
        lastError = "";
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "ca-native-api");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "native api listening on 127.0.0.1:" + PORT);
    }

    public static synchronized void stop() {
        running = false;
        ServerSocket s = server;
        server = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        acceptThread = null;
    }

    private static void acceptLoop() {
        while (running) {
            final ServerSocket s = server;
            if (s == null) {
                break;
            }
            Socket client = null;
            try {
                client = s.accept();
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "accept failed", e);
                }
                continue;
            }
            final Socket c = client;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    handle(c);
                }
            }, "ca-native-api-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void handle(Socket socket) {
        OutputStream out = null;
        try {
            socket.setSoTimeout(20000);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            out = new BufferedOutputStream(socket.getOutputStream());

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.length() == 0) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeJson(out, 400, "{\"ok\":false,\"error\":\"bad request line\"}");
                return;
            }
            String method = parts[0].toUpperCase();
            String target = parts[1];

            int contentLength = 0;
            String line;
            while ((line = readLine(in)) != null && line.length() > 0) {
                int c = line.indexOf(':');
                if (c > 0) {
                    String k = line.substring(0, c).trim().toLowerCase();
                    if ("content-length".equals(k)) {
                        contentLength = parseInt(line.substring(c + 1).trim(), 0);
                    }
                }
            }

            byte[] body = new byte[0];
            if (contentLength > 0) {
                int n = Math.min(contentLength, MAX_BODY);
                body = new byte[n];
                int read = 0;
                while (read < n) {
                    int r = in.read(body, read, n - read);
                    if (r <= 0) {
                        break;
                    }
                    read += r;
                }
            }

            String path = target;
            Map<String, String> query = new HashMap<String, String>();
            int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                query = parseQuery(target.substring(qi + 1));
            }

            route(out, method, path, query, body);
        } catch (Throwable t) {
            Log.w(TAG, "handle failed", t);
            try {
                if (out != null) {
                    writeJson(out, 500, errorJson(t));
                }
            } catch (Throwable ignored) {
            }
        } finally {
            try {
                if (out != null) {
                    out.flush();
                }
            } catch (Throwable ignored) {
            }
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void route(OutputStream out, String method, String path,
                              Map<String, String> query, byte[] body) throws IOException {
        if ("/ping".equals(path)) {
            writeJson(out, 200, "{\"ok\":true}");
            return;
        }
        if ("/status".equals(path)) {
            CAAccessibilityService svc = CAAccessibilityService.get();
            StringBuilder sb = new StringBuilder(256);
            sb.append("{\"ok\":true");
            sb.append(",\"accessibility\":").append(svc != null);
            sb.append(",\"projection\":").append(ScreenCap.isReady());
            sb.append(",\"screenWidth\":").append(ScreenCap.screenWidth());
            sb.append(",\"screenHeight\":").append(ScreenCap.screenHeight());
            sb.append(",\"imageWidth\":").append(ScreenCap.imageWidth());
            sb.append(",\"imageHeight\":").append(ScreenCap.imageHeight());
            sb.append(",\"pid\":").append(Process.myPid());
            sb.append(",\"package\":\"").append(appCtx == null ? "" : appCtx.getPackageName()).append('"');
            // adb 通道状态：只读缓存，避免 /status 被高频调用时反复建连
            AdbClient.init(appCtx);
            sb.append(",\"adbListening\":").append(AdbClient.isListening());
            sb.append(",\"adbAuthorized\":").append(AdbClient.isAuthorized());
            String capErr = ScreenCap.lastError();
            if (!ScreenCap.isReady() && capErr != null && capErr.length() > 0) {
                sb.append(",\"projectionError\":");
                appendJsonString(sb, capErr);
            }
            sb.append('}');
            writeJson(out, 200, sb.toString());
            return;
        }
        if ("/window".equals(path)) {
            int w = ScreenCap.screenWidth();
            int h = ScreenCap.screenHeight();
            if (w <= 0 || h <= 0) {
                android.util.DisplayMetrics dm = appCtx.getResources().getDisplayMetrics();
                w = dm.widthPixels;
                h = dm.heightPixels;
            }
            String pkg = appCtx == null ? "android" : appCtx.getPackageName();
            StringBuilder sb = new StringBuilder(256);
            sb.append("{\"hwnd\":\"screen\",\"pid\":").append(Process.myPid())
                    .append(",\"processName\":\"").append(pkg).append('"')
                    .append(",\"title\":\"手机屏幕 ").append(w).append('x').append(h).append('"')
                    .append(",\"width\":").append(w)
                    .append(",\"height\":").append(h)
                    .append(",\"isForeground\":true}");
            writeJson(out, 200, sb.toString());
            return;
        }
        if ("/shot".equals(path)) {
            int max = parseInt(get(query, "max"), 1280);
            String format = get(query, "format");
            int quality = parseInt(get(query, "quality"), 82);
            ScreenCap.Shot shot = ScreenCap.captureEncoded(max, format, quality);
            StringBuilder head = new StringBuilder(256);
            head.append("HTTP/1.1 200 OK\r\n");
            head.append("Content-Type: ").append(shot.png ? "image/png" : "image/jpeg").append("\r\n");
            head.append("Content-Length: ").append(shot.data.length).append("\r\n");
            head.append("X-Image-Width: ").append(shot.width).append("\r\n");
            head.append("X-Image-Height: ").append(shot.height).append("\r\n");
            head.append("X-Screen-Width: ").append(shot.screenWidth).append("\r\n");
            head.append("X-Screen-Height: ").append(shot.screenHeight).append("\r\n");
            head.append("Connection: close\r\n\r\n");
            out.write(head.toString().getBytes(UTF8));
            out.write(shot.data);
            out.flush();
            return;
        }
        if ("/ui".equals(path)) {
            CAAccessibilityService svc = CAAccessibilityService.get();
            if (svc == null) {
                writeJson(out, 200, "{\"ok\":false,\"error\":\"无障碍服务未开启：请在系统设置 → 无障碍 里打开 ContinuousAgent\"}");
                return;
            }
            int max = parseInt(get(query, "max"), 200);
            writeJson(out, 200, svc.describeUi(max));
            return;
        }
        if ("/tap".equals(path)) {
            CAAccessibilityService svc = requireA11y(out);
            if (svc == null) {
                return;
            }
            int x = parseInt(get(query, "x"), 0);
            int y = parseInt(get(query, "y"), 0);
            long dur = (long) parseInt(get(query, "duration"), 60);
            boolean ok = svc.tap(x, y, dur);
            StringBuilder tapJson = new StringBuilder();
            tapJson.append("{\"ok\":").append(ok).append(",\"mode\":");
            appendJsonString(tapJson, svc.getLastTapMode());
            tapJson.append('}');
            writeJson(out, 200, tapJson.toString());
            return;
        }
        if ("/longpress".equals(path)) {
            CAAccessibilityService svc = requireA11y(out);
            if (svc == null) {
                return;
            }
            int lx = parseInt(get(query, "x"), 0);
            int ly = parseInt(get(query, "y"), 0);
            long ldur = (long) parseInt(get(query, "duration"), 800);
            boolean lok = svc.longPress(lx, ly, ldur);
            StringBuilder lpJson = new StringBuilder();
            lpJson.append("{\"ok\":").append(lok).append(",\"mode\":");
            appendJsonString(lpJson, svc.getLastTapMode());
            lpJson.append('}');
            writeJson(out, 200, lpJson.toString());
            return;
        }
        if ("/swipe".equals(path)) {
            CAAccessibilityService svc = requireA11y(out);
            if (svc == null) {
                return;
            }
            int x1 = parseInt(get(query, "x1"), 0);
            int y1 = parseInt(get(query, "y1"), 0);
            int x2 = parseInt(get(query, "x2"), 0);
            int y2 = parseInt(get(query, "y2"), 0);
            long dur = (long) parseInt(get(query, "duration"), 300);
            boolean ok = svc.swipe(x1, y1, x2, y2, dur);
            writeJson(out, 200, "{\"ok\":" + ok + "}");
            return;
        }
        if ("/text".equals(path)) {
            CAAccessibilityService svc = requireA11y(out);
            if (svc == null) {
                return;
            }
            String text = new String(body, UTF8);
            String mode = svc.setText(text);
            boolean ok = !"failed".equals(mode) && !"no-target".equals(mode);
            StringBuilder sb = new StringBuilder(160);
            sb.append("{\"ok\":").append(ok).append(",\"mode\":");
            appendJsonString(sb, mode);
            sb.append(",\"length\":").append(text.length());
            if (!ok) {
                sb.append(",\"hint\":");
                appendJsonString(sb, CaImeService.isCurrent(appCtx)
                        ? "目标输入框没拿到输入焦点，或该控件拒绝写入：先 mouse_click 点一下输入框，再重试"
                        : "这个控件只认输入法通道，而「ContinuousAgent 输入法」还不是当前输入法："
                        + "请用户在手机「设置 → 其他设置 → 键盘与输入法」里选中它（或点 App 初始化页的「输入法」一行）");
            }
            sb.append('}');
            writeJson(out, 200, sb.toString());
            return;
        }
        if ("/ime/switch".equals(path)) {
            // 调试/兜底路由：显式把默认输入法切到 system（任意一个非本 App 的输入法）或 own（隐形输入法）。
            // 返回 from/now，便于外部（CDP 探针、curl、网页桥）判定这次切换到底有没有生效。
            String to = get(query, "to");
            String from = ImeSwitcher.currentImeId(appCtx);
            String target = null;
            if ("system".equals(to)) {
                target = ImeSwitcher.otherImeId(appCtx);
            } else if ("own".equals(to)) {
                target = ImeSwitcher.OWN_IME_ID;
            }
            boolean ok = target != null && ImeSwitcher.switchTo(appCtx, target, 3000L);
            StringBuilder sb = new StringBuilder(220);
            sb.append("{\"ok\":").append(ok).append(",\"to\":");
            appendJsonString(sb, target == null ? "" : target);
            sb.append(",\"from\":");
            appendJsonString(sb, from == null ? "" : from);
            sb.append(",\"now\":");
            appendJsonString(sb, ImeSwitcher.currentImeId(appCtx));
            sb.append('}');
            writeJson(out, 200, sb.toString());
            return;
        }
        if ("/ime".equals(path)) {
            // 无界面输入法的状态与提交通道。GET 回状态；POST（body=原文）直接提交文字。
            boolean imeReady = CaImeService.isReady();
            boolean imeCurrent = CaImeService.isCurrent(appCtx);
            if ("POST".equals(method)) {
                String text = new String(body, UTF8);
                // 自动往返：用户点输入框看到的是系统键盘（本 App 隐形输入法没有键盘 UI）。
                // 要写字时先把默认输入法临时切成隐形输入法，提交完立刻切回系统输入法，
                // 这样 agent 能拿到 InputConnection、用户下次点输入框也还能弹键盘。
                boolean switched = false;
                if (!imeCurrent) {
                    switched = ImeSwitcher.switchTo(appCtx, ImeSwitcher.OWN_IME_ID, 2000L);
                }
                boolean connected = imeCurrent || CaImeService.waitForConnection(2000L);
                boolean imeOk = connected && CaImeService.commitText(text);
                String restoredIme = null;
                if (switched) {
                    String sysIme = ImeSwitcher.otherImeId(appCtx);
                    if (sysIme != null && ImeSwitcher.switchTo(appCtx, sysIme, 2000L)) {
                        restoredIme = sysIme;
                    }
                }
                boolean nowCurrent = CaImeService.isCurrent(appCtx);
                String mode;
                if (imeOk) {
                    mode = switched ? "ime-switched-commit" : "ime-commit";
                } else if (!imeCurrent && !connected) {
                    mode = "ime-switch-timeout";
                } else {
                    mode = nowCurrent ? "no-connection" : "ime-not-current";
                }
                StringBuilder sb = new StringBuilder(320);
                sb.append("{\"ok\":").append(imeOk).append(",\"mode\":");
                appendJsonString(sb, mode);
                sb.append(",\"length\":").append(text.length());
                sb.append(",\"ready\":").append(CaImeService.isReady());
                sb.append(",\"current\":").append(nowCurrent);
                sb.append(",\"switched\":").append(switched);
                if (restoredIme != null) {
                    sb.append(",\"restored\":");
                    appendJsonString(sb, restoredIme);
                }
                if (!imeOk) {
                    sb.append(",\"hint\":");
                    appendJsonString(sb, "no-connection".equals(mode)
                            ? "输入法已就绪，但当前没有输入框持有焦点：先 mouse_click 点一下目标输入框，再重试"
                            : "ime-switch-timeout".equals(mode)
                            ? "自动切换输入法没有生效（系统可能弹了「切换输入法」确认框，或该 ROM 限制切换）：请在手机「设置 → 其他设置 → 键盘与输入法」里选中「ContinuousAgent 输入法」再重试"
                            : "自动切换输入法失败：请在 App 初始化页点「输入法」一行手动选中「ContinuousAgent 输入法」再重试");
                }
                sb.append('}');
                writeJson(out, 200, sb.toString());
                return;
            }
            StringBuilder sb = new StringBuilder(96);
            sb.append("{\"ok\":true,\"ready\":").append(imeReady)
                    .append(",\"current\":").append(imeCurrent).append('}');
            writeJson(out, 200, sb.toString());
            return;
        }
        if ("/key".equals(path)) {
            CAAccessibilityService svc = requireA11y(out);
            if (svc == null) {
                return;
            }
            String name = get(query, "name");
            boolean ok = svc.globalAction(name);
            StringBuilder sb = new StringBuilder(96);
            sb.append("{\"ok\":").append(ok);
            if (!ok) {
                sb.append(",\"error\":\"不支持的系统按键：");
                appendJsonString(sb, name == null ? "" : name);
                sb.append('"');
            }
            sb.append('}');
            writeJson(out, 200, sb.toString());
            return;
        }
        if ("/scroll".equals(path)) {
            CAAccessibilityService svc = requireA11y(out);
            if (svc == null) {
                return;
            }
            // delta > 0 = 内容向上滚（手指自上往下划）；屏幕坐标取屏幕中心附近
            int delta = parseInt(get(query, "delta"), 3);
            int w = Math.max(1, ScreenCap.screenWidth());
            int h = Math.max(1, ScreenCap.screenHeight());
            int cx = parseInt(get(query, "x"), w / 2);
            int cy = parseInt(get(query, "y"), h / 2);
            int span = Math.min(h / 3, 300 * Math.max(1, Math.abs(delta)) / 3 + 120);
            int fromY = delta > 0 ? cy - span / 2 : cy + span / 2;
            int toY = delta > 0 ? cy + span / 2 : cy - span / 2;
            boolean ok = svc.swipe(cx, fromY, cx, toY, 260L);
            writeJson(out, 200, "{\"ok\":" + ok + "}");
            return;
        }
        if ("/apps".equals(path)) {
            // 列出可启动应用：模型不必猜包名（猜错就会陷入反复重试）
            writeJson(out, 200, listApps(get(query, "q"), parseInt(get(query, "max"), 40)));
            return;
        }
        if ("/launch".equals(path)) {
            writeJson(out, 200, launchAppByPackage(get(query, "pkg"), get(query, "activity")));
            return;
        }
        if ("/projection".equals(path)) {
            // 授权必须由 Activity 发起，这里只回引导文案
            writeJson(out, 200, "{\"ok\":false,\"error\":\"屏幕读取授权需要你在手机上确认："
                    + "长按 App 右上角齿轮 → 「屏幕读取授权」，在系统弹窗里点「开始」\"}");
            return;
        }
        if ("/adb/status".equals(path)) {
            AdbClient.init(appCtx);
            writeJson(out, 200, AdbClient.statusJson());
            return;
        }
        if ("/adb/shell".equals(path)) {
            AdbClient.init(appCtx);
            String adbCmd = get(query, "cmd");
            if (adbCmd.length() == 0 && body.length > 0) {
                adbCmd = new String(body, UTF8);
            }
            if (adbCmd.trim().length() == 0) {
                writeJson(out, 200, "{\"ok\":false,\"error\":\"cmd 为空\"}");
                return;
            }
            int adbTimeout = parseInt(get(query, "timeout"), 15000);
            try {
                String adbOut = AdbClient.shell(adbCmd, adbTimeout);
                StringBuilder asb = new StringBuilder(adbOut.length() + 64);
                asb.append("{\"ok\":true,\"output\":");
                appendJsonString(asb, adbOut);
                asb.append('}');
                writeJson(out, 200, asb.toString());
            } catch (Throwable t) {
                String msg = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
                StringBuilder asb = new StringBuilder(160);
                asb.append("{\"ok\":false,\"error\":");
                appendJsonString(asb, msg);
                asb.append('}');
                writeJson(out, 200, asb.toString());
            }
            return;
        }
        writeJson(out, 404, "{\"ok\":false,\"error\":\"unknown path\"}");
    }

    /**
     * 列出「可启动」应用（label + 包名），q 为大小写不敏感关键字（匹配 label 或包名）。
     *
     * <p>只保留 getLaunchIntentForPackage 非空的包：没有启动页的应用列出来，模型选了也必然失败。
     */
    private static String listApps(String q, int max) {
        if (max <= 0) {
            max = Integer.MAX_VALUE; // max=0 / 负数 = 不限制；否则循环一次都不进，模型会误判「手机里没有应用」
        }
        String kw = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        List<String[]> rows = new ArrayList<String[]>();
        Set<String> seen = new HashSet<String>();
        try {
            PackageManager pm = appCtx.getPackageManager();
            Intent probe = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> infos = pm.queryIntentActivities(probe, 0);
            String self = appCtx.getPackageName();
            for (int i = 0; infos != null && i < infos.size(); i++) {
                ResolveInfo ri = infos.get(i);
                if (ri == null || ri.activityInfo == null) {
                    continue;
                }
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || pkg.equals(self) || !seen.add(pkg)) {
                    continue;
                }
                if (pm.getLaunchIntentForPackage(pkg) == null) {
                    continue;
                }
                CharSequence cs = ri.loadLabel(pm);
                String label = cs == null ? "" : cs.toString();
                if (kw.length() > 0 && label.toLowerCase(Locale.ROOT).indexOf(kw) < 0
                        && pkg.toLowerCase(Locale.ROOT).indexOf(kw) < 0) {
                    continue;
                }
                rows.add(new String[]{label, pkg});
            }
        } catch (Throwable t) {
            return bridgeErrorJson(t);
        }
        Collections.sort(rows, new Comparator<String[]>() {
            @Override
            public int compare(String[] a, String[] b) {
                return a[0].compareToIgnoreCase(b[0]);
            }
        });
        StringBuilder sb = new StringBuilder(128 + rows.size() * 64);
        sb.append("{\"ok\":true,\"apps\":[");
        int n = 0;
        for (int i = 0; i < rows.size() && n < max; i++, n++) {
            if (n > 0) {
                sb.append(',');
            }
            sb.append("{\"label\":");
            appendJsonString(sb, rows.get(i)[0]);
            sb.append(",\"package\":");
            appendJsonString(sb, rows.get(i)[1]);
            sb.append('}');
        }
        sb.append("],\"count\":").append(n).append(",\"matched\":").append(rows.size()).append('}');
        return sb.toString();
    }

    /** 按包名启动应用：用 PackageManager 解析启动页，不依赖 shell / root 权限。 */
    private static String launchAppByPackage(String pkg, String activity) {
        String name = pkg == null ? "" : pkg.trim();
        if (name.length() == 0) {
            return "{\"ok\":false,\"error\":\"pkg 为空\"}";
        }
        try {
            Intent intent;
            if (activity != null && activity.trim().length() > 0) {
                intent = new Intent();
                intent.setClassName(name, activity.trim());
            } else {
                intent = appCtx.getPackageManager().getLaunchIntentForPackage(name);
            }
            if (intent == null) {
                StringBuilder miss = new StringBuilder(160);
                miss.append("{\"ok\":false,\"error\":");
                appendJsonString(miss, "包 " + name + " 没有可启动的界面（包名可能写错，或该应用没有启动页）；可先用 app_list 查真实包名");
                miss.append('}');
                return miss.toString();
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            appCtx.startActivity(intent);
            StringBuilder okJson = new StringBuilder(200);
            okJson.append("{\"ok\":true,\"package\":");
            appendJsonString(okJson, name);
            okJson.append(",\"activity\":");
            appendJsonString(okJson, intent.getComponent() == null ? "" : intent.getComponent().flattenToShortString());
            okJson.append('}');
            return okJson.toString();
        } catch (Throwable t) {
            return bridgeErrorJson(t);
        }
    }

    /** 桥内部错误统一成 {ok:false,error}，HTTP 仍回 200，让 Node 侧读 error 文案。 */
    private static String bridgeErrorJson(Throwable t) {
        String msg = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
        StringBuilder sb = new StringBuilder(msg.length() + 40);
        sb.append("{\"ok\":false,\"error\":");
        appendJsonString(sb, msg);
        sb.append('}');
        return sb.toString();
    }

    private static CAAccessibilityService requireA11y(OutputStream out) throws IOException {
        CAAccessibilityService svc = CAAccessibilityService.get();
        if (svc == null) {
            writeJson(out, 200, "{\"ok\":false,\"error\":\"无障碍服务未开启：请在系统设置 → 无障碍 里"
                    + "打开 ContinuousAgent，开启后重试\"}");
            return null;
        }
        return svc;
    }

    // ---------------- HTTP 工具 ----------------

    private static void writeJson(OutputStream out, int status, String json) throws IOException {
        byte[] data = json.getBytes(UTF8);
        StringBuilder head = new StringBuilder(160);
        head.append("HTTP/1.1 ").append(status).append(status == 200 ? " OK" : " ERR").append("\r\n");
        head.append("Content-Type: application/json; charset=utf-8\r\n");
        head.append("Content-Length: ").append(data.length).append("\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(UTF8));
        out.write(data);
        out.flush();
    }

    private static String errorJson(Throwable t) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"ok\":false,\"error\":");
        appendJsonString(sb, String.valueOf(t));
        sb.append('}');
        return sb.toString();
    }

    public static void appendJsonString(StringBuilder sb, String s) {
        if (s == null) {
            sb.append("\"\"");
            return;
        }
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c < 0x20) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
    }

    /** 其它类（如 AdbClient）复用同一个 JSON 转义实现，避免两套转义规则。 */
    public static void appendJsonStringStatic(StringBuilder sb, String s) {
        appendJsonString(sb, s);
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(64);
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                sb.append((char) c);
            }
            if (sb.length() > 8192) {
                break;
            }
        }
        if (!any && sb.length() == 0) {
            return null;
        }
        return sb.toString();
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new HashMap<String, String>();
        if (raw == null || raw.length() == 0) {
            return map;
        }
        for (String pair : raw.split("&")) {
            if (pair.length() == 0) {
                continue;
            }
            int eq = pair.indexOf('=');
            if (eq < 0) {
                map.put(urlDecode(pair), "");
            } else {
                map.put(urlDecode(pair.substring(0, eq)), urlDecode(pair.substring(eq + 1)));
            }
        }
        return map;
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static String get(Map<String, String> map, String key) {
        String v = map.get(key);
        return v == null ? "" : v;
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.length() == 0) {
            return def;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }
}
