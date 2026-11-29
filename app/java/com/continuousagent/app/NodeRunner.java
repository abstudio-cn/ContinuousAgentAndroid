package com.continuousagent.app;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 在本 App 进程内启动内嵌 Node（nodejs-mobile 的 libnode.so），
 * 由它托管 ContinuousAgent 服务端，监听 127.0.0.1:7800，WebView 直接加载。
 *
 * 流程：解压 assets/nodeapp.zip → filesDir/app → 注入环境变量 → 后台线程 node::Start → 轮询就绪。
 */
public final class NodeRunner {

    private static final String TAG = "CANode";

    public static final int PORT = 7800;
    public static final String BASE_URL = "http://127.0.0.1:" + PORT;

    public static final String PHASE_IDLE = "idle";
    public static final String PHASE_EXTRACT = "解压内置程序";
    public static final String PHASE_START = "启动内置引擎";
    public static final String PHASE_WAIT = "等待服务就绪";
    public static final String PHASE_READY = "就绪";
    public static final String PHASE_FAILED = "启动失败";
    public static final String PHASE_EXITED = "引擎已退出";

    private static final long READY_TIMEOUT_MS = 120000L;

    private static volatile String phase = PHASE_IDLE;
    private static volatile String detail = "";
    private static volatile int exitCode = Integer.MIN_VALUE;
    private static volatile boolean launched = false;
    private static volatile long startedAt = 0L;
    private static volatile File logFile = null;
    private static volatile File mirrorFile = null;
    private static volatile String extractedNote = "";

    private NodeRunner() {
    }

    public static String phase() {
        return phase;
    }

    public static String detail() {
        return detail;
    }

    public static int exitCode() {
        return exitCode;
    }

    public static boolean launched() {
        return launched;
    }

    public static File logFile() {
        return logFile;
    }

    public static String extractedNote() {
        return extractedNote;
    }

    public static boolean isReady() {
        return PHASE_READY.equals(phase);
    }

    public static boolean isDead() {
        return PHASE_FAILED.equals(phase) || PHASE_EXITED.equals(phase);
    }

    /** 幂等：重复调用只会启动一轮。 */
    public static synchronized void ensureStarted(Context context) {
        if (launched) {
            return;
        }
        launched = true;
        startedAt = System.currentTimeMillis();
        final Context app = context.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    boot(app);
                } catch (Throwable e) {
                    setPhase(PHASE_FAILED, "启动异常：" + e + "\n" + tail(logFile, 1200));
                    Log.e(TAG, "boot failed", e);
                }
            }
        }, "ca-node-boot");
        t.setDaemon(true);
        t.start();
    }

    private static void boot(Context ctx) throws Exception {
        if (!NodeBridge.loaded()) {
            setPhase(PHASE_FAILED, "内置运行时加载失败：" + NodeBridge.loadError());
            return;
        }

        final File files = ctx.getFilesDir();
        final File appDir = new File(files, "app");
        final File dataDir = new File(files, "data");
        final File cacheDir = ctx.getCacheDir();
        if (!dataDir.exists() && !dataDir.mkdirs()) {
            throw new IOException("无法创建数据目录 " + dataDir);
        }
        logFile = new File(dataDir, "node.log");
        // 镜像一份到外部专属目录：正式包里没有 debuggable，拿不到 filesDir，但 adb 仍可读这里
        try {
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) {
                if (!ext.exists()) {
                    ext.mkdirs();
                }
                mirrorFile = new File(ext, "node.log");
            }
        } catch (Throwable ignored) {
        }

        setPhase(PHASE_EXTRACT, "正在解压内置程序到 " + appDir);
        final long t0 = System.currentTimeMillis();
        final int entries = extractZip(ctx, "nodeapp.zip", appDir);
        extractedNote = entries + " 个文件，用时 " + (System.currentTimeMillis() - t0) + " ms";

        setPhase(PHASE_START, "正在启动 Node（" + appDir + "）");
        NodeBridge.setEnv("CONTINUOUS_AGENT_DATA_DIR", dataDir.getAbsolutePath());
        NodeBridge.setEnv("HOME", files.getAbsolutePath());
        NodeBridge.setEnv("TMPDIR", cacheDir.getAbsolutePath());
        NodeBridge.setEnv("CA_LOG_DIR", dataDir.getAbsolutePath());
        NodeBridge.setEnv("PORT", String.valueOf(PORT));
        NodeBridge.setEnv("HOST", "127.0.0.1");
        NodeBridge.setEnv("NODE_ENV", "production");
        NodeBridge.setEnv("CA_NO_OPEN", "1");
        NodeBridge.setEnv("PATH", "/system/bin:/system/xbin");

        final File bootstrap = new File(appDir, "bootstrap.mjs");
        if (!bootstrap.exists()) {
            throw new IOException("缺少启动脚本 " + bootstrap);
        }

        final String[] argv = new String[]{"node", bootstrap.getAbsolutePath()};
        final String workDir = appDir.getAbsolutePath();

        Thread nodeThread = new Thread(new Runnable() {
            @Override
            public void run() {
                int rc;
                try {
                    rc = NodeBridge.runNode(argv, workDir);
                } catch (Throwable e) {
                    rc = -999;
                    Log.e(TAG, "runNode threw", e);
                }
                exitCode = rc;
                if (PHASE_READY.equals(phase)) {
                    setPhase(PHASE_EXITED, "内置引擎已退出，代码 " + rc + "\n" + tail(logFile, 2600));
                } else {
                    setPhase(PHASE_FAILED, "内置引擎启动失败，退出代码 " + rc + "\n" + tail(logFile, 2600));
                }
            }
        }, "ca-node-main");
        nodeThread.setDaemon(true);
        nodeThread.start();

        setPhase(PHASE_WAIT, "等待 " + BASE_URL + " 就绪…");
        final long deadline = System.currentTimeMillis() + READY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (!nodeThread.isAlive()) {
                return; // 线程已把 phase 置为 failed/exited
            }
            if (probe()) {
                setPhase(PHASE_READY, "内置引擎就绪：" + BASE_URL);
                return;
            }
            try {
                Thread.sleep(300L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        setPhase(PHASE_FAILED, "启动超时（" + (READY_TIMEOUT_MS / 1000) + "s）\n" + tail(logFile, 1500));
    }

    /** 探测服务是否已能应答（401/404 也算已起来，只看连接与响应）。 */
    public static boolean probe() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(BASE_URL + "/api/state");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(1200);
            conn.setReadTimeout(2500);
            conn.setRequestMethod("GET");
            conn.setUseCaches(false);
            int code = conn.getResponseCode();
            return code > 0 && code < 500;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static void setPhase(String p, String d) {
        phase = p;
        if (d != null) {
            detail = d;
        }
        mirrorLog();
        // logcat 单条有长度上限，长文本分块输出，方便直接把 node.log 尾巴取出来看
        String line = "[" + p + "] " + detail;
        int chunk = 1800;
        for (int i = 0; i < line.length(); i += chunk) {
            Log.i(TAG, line.substring(i, Math.min(line.length(), i + chunk)));
        }
    }

    /** 把 node.log 复制到 /sdcard/Android/data/<pkg>/files/node.log，方便 adb 在没有 root/run-as 时取证。 */
    private static void mirrorLog() {
        File src = logFile;
        File dst = mirrorFile;
        if (src == null || dst == null || !src.exists()) {
            return;
        }
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst, false);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (Throwable ignored) {
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** 读日志尾部，用于把失败原因直接显示在界面上。 */
    public static String tail(File file, int maxChars) {
        if (file == null || !file.exists()) {
            return "（暂无日志）";
        }
        InputStream in = null;
        try {
            long len = file.length();
            long skip = Math.max(0L, len - Math.max(maxChars * 2L, 4096L));
            in = new FileInputStream(file);
            long skipped = 0L;
            while (skipped < skip) {
                long n = in.skip(skip - skipped);
                if (n <= 0) {
                    break;
                }
                skipped += n;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int read;
            while ((read = in.read(buf)) > 0) {
                bos.write(buf, 0, read);
            }
            String s = new String(bos.toByteArray(), "UTF-8");
            if (s.length() > maxChars) {
                s = s.substring(s.length() - maxChars);
            }
            return s.trim();
        } catch (Exception e) {
            return "（读取日志失败：" + e + "）";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static int extractZip(Context ctx, String assetName, File destDir) throws IOException {
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("无法创建目录 " + destDir);
        }
        InputStream raw = ctx.getAssets().open(assetName);
        ZipInputStream zis = new ZipInputStream(raw);
        int count = 0;
        byte[] buf = new byte[16384];
        try {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name == null || name.length() == 0) {
                    continue;
                }
                // Windows 侧生成的 zip 条目可能用反斜杠：Linux 上反斜杠不是路径分隔符，
                // 不规范化会写出一堆叫 "dist\\server\\index.js" 的扁平文件，目录结构全部丢失
                name = name.replace('\\', '/');
                while (name.startsWith("/")) {
                    name = name.substring(1);
                }
                if (name.length() == 0) {
                    continue;
                }
                File out = new File(destDir, name);
                if (entry.isDirectory()) {
                    out.mkdirs();
                    zis.closeEntry();
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                FileOutputStream fos = new FileOutputStream(out);
                try {
                    int len;
                    while ((len = zis.read(buf)) > 0) {
                        fos.write(buf, 0, len);
                    }
                } finally {
                    fos.close();
                }
                zis.closeEntry();
                count++;
            }
        } finally {
            zis.close();
            raw.close();
        }
        return count;
    }
}
