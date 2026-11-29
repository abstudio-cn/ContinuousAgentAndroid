package com.continuousagent.app;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * 屏幕读取（MediaProjection）。
 *
 * <p>Android 上「看屏幕」只有这一条非 root 途径：用户在系统弹窗里点一次「开始」，我们拿到
 * MediaProjection，再用 VirtualDisplay + ImageReader 持续镜像屏幕，按需抓最新一帧。
 *
 * <p>尺寸策略：ImageReader 的缓冲很吃内存（1080x2340 RGBA ≈ 10MB/帧），所以像素数过大时按 1/2
 * 降采样建虚拟屏；但对外仍然报告**真实屏幕像素**，因为上层工具的点击坐标是真实屏幕坐标，
 * 截图只是「看」的缩放版。
 */
public final class ScreenCap {

    private static final String TAG = "CAScreen";

    /** 单帧像素超过这个值就按 1/2 建虚拟屏（1080x2340=2.5M，会走降采样）。 */
    private static final long DOWNSCALE_THRESHOLD = 2_200_000L;

    private static MediaProjection projection;
    private static VirtualDisplay display;
    private static ImageReader reader;
    private static HandlerThread thread;
    private static Handler handler;

    private static int screenW;
    private static int screenH;
    private static int imageW;
    private static int imageH;
    private static int densityDpi;

    private static volatile boolean ready = false;
    private static volatile String lastError = "";

    /** 最近一次抓到的画面。屏幕完全静止时 MediaProjection 不产新帧，此时只能复用它。 */
    private static Bitmap lastFrame;

    private ScreenCap() {
    }

    public static boolean isReady() {
        return ready;
    }

    public static String lastError() {
        return lastError;
    }

    public static int screenWidth() {
        return screenW;
    }

    public static int screenHeight() {
        return screenH;
    }

    public static int imageWidth() {
        return imageW;
    }

    public static int imageHeight() {
        return imageH;
    }

    /** 系统授权 Intent（由 Activity 用 startActivityForResult 发起）。 */
    public static Intent requestIntent(Context ctx) {
        MediaProjectionManager mpm =
                (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        return mpm.createScreenCaptureIntent();
    }

    /** 用户在系统弹窗里点了「开始」之后调用，resultCode 必须是 RESULT_OK。 */
    public static synchronized boolean init(Context ctx, int resultCode, Intent data) {
        release();
        lastError = "";
        // Android 10 起：持有 MediaProjection 的进程必须有 foregroundServiceType=mediaProjection
        // 的前台服务，否则 getMediaProjection() 抛 SecurityException（实测报错原文见 CaptureFgService 注释）
        if (!CaptureFgService.ensure(ctx)) {
            lastError = "屏幕读取需要前台服务（mediaProjection），启动失败或超时";
            return false;
        }
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            Point size = new Point();
            wm.getDefaultDisplay().getRealSize(size);
            screenW = Math.max(1, size.x);
            screenH = Math.max(1, size.y);
            densityDpi = Math.max(1, dm.densityDpi);

            int capW = screenW;
            int capH = screenH;
            int capDpi = densityDpi;
            if ((long) screenW * screenH > DOWNSCALE_THRESHOLD) {
                capW = Math.max(1, screenW / 2);
                capH = Math.max(1, screenH / 2);
                capDpi = Math.max(1, densityDpi / 2);
            }

            thread = new HandlerThread("ca-screen");
            thread.start();
            handler = new Handler(thread.getLooper());

            MediaProjectionManager mpm =
                    (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(resultCode, data);
            if (projection == null) {
                lastError = "系统未授予屏幕读取权限";
                return false;
            }
            // 必须先注册回调，Android 14+ 不注册会直接抛异常；Android 10 上注册也无害。
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    ready = false;
                    lastError = "屏幕读取授权已被系统收回";
                }
            }, handler);

            reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3);
            display = projection.createVirtualDisplay(
                    "ca-capture", capW, capH, capDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, handler);

            imageW = capW;
            imageH = capH;
            ready = true;
            Log.i(TAG, "screen capture ready " + screenW + "x" + screenH + " -> " + capW + "x" + capH);
            return true;
        } catch (Throwable t) {
            lastError = String.valueOf(t);
            Log.e(TAG, "init failed", t);
            release();
            return false;
        }
    }

    /**
     * 后台线程版本：主线程只负责投递，绝不在主线程里等前台服务。
     *
     * <p>踩过的坑：ensure() 在主线程等待时，前台服务的 onCreate 也在排队等主线程，
     * 两者互锁 → 系统判「Timeout executing service」直接杀掉进程（授权弹窗随之消失）。
     */
    public static void initAsync(final Context ctx, final int resultCode, final Intent data) {
        final Intent payload = data == null ? null : new Intent(data);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = init(ctx, resultCode, payload);
                Log.i(TAG, "initAsync ok=" + ok + " err=" + lastError);
            }
        }, "ca-screen-init");
        t.setDaemon(true);
        t.start();
    }

    public static synchronized void release() {
        ready = false;
        if (lastFrame != null) {
            try {
                lastFrame.recycle();
            } catch (Throwable ignored) {
            }
            lastFrame = null;
        }
        if (display != null) {
            try {
                display.release();
            } catch (Throwable ignored) {
            }
            display = null;
        }
        if (reader != null) {
            try {
                reader.close();
            } catch (Throwable ignored) {
            }
            reader = null;
        }
        if (projection != null) {
            try {
                projection.stop();
            } catch (Throwable ignored) {
            }
            projection = null;
        }
        if (thread != null) {
            try {
                thread.quitSafely();
            } catch (Throwable ignored) {
            }
            thread = null;
            handler = null;
        }
    }

    /** 记住本帧，供「屏幕静止无新帧」时复用（调用方仍可自由 recycle 传进来的位图）。 */
    private static void rememberFrame(Bitmap bmp) {
        if (bmp == null || bmp.isRecycled()) return;
        if (lastFrame != null) {
            try {
                lastFrame.recycle();
            } catch (Throwable ignored) {
            }
        }
        try {
            lastFrame = bmp.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable t) {
            lastFrame = null;
        }
    }

    /** 抓最新一帧（ARGB_8888）。没有新帧时短等最多 0.7s，仍没有就复用上一帧。 */
    public static synchronized Bitmap capture() {
        if (!ready || reader == null) {
            throw new IllegalStateException(lastError.isEmpty()
                    ? "屏幕读取未授权：请先在 App 里长按右上角齿轮 → 「屏幕读取授权」"
                    : lastError);
        }
        Image img = null;
        long deadline = System.currentTimeMillis() + 700L;
        while (img == null && System.currentTimeMillis() < deadline) {
            try {
                img = reader.acquireLatestImage();
            } catch (IllegalStateException e) {
                // 上一帧没 close 干净的极端情况：跳过这一轮
            }
            if (img == null) {
                try {
                    Thread.sleep(20L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (img == null) {
            // 屏幕内容没有变化时 MediaProjection 不会产生新帧——这是常态，不是故障。
            // 复用上一帧，否则「静止画面截图」会一直失败。
            if (lastFrame != null && !lastFrame.isRecycled()) {
                return lastFrame.copy(Bitmap.Config.ARGB_8888, false);
            }
            throw new IllegalStateException("还没抓到过任何画面：请让屏幕有显示内容后重试");
        }
        try {
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int rowStride = plane.getRowStride();
            int pixelStride = Math.max(1, plane.getPixelStride());
            // 每行像素数 = 行跨距 / 像素跨距。曾经写成 (rowStride - pixelStride) / pixelStride，
            // 对 RGBA_8888 会少算一列 → 缓冲按每行少 4 字节读取 → 整幅画面沿对角线错切并留黑边。
            int width = Math.max(1, rowStride / pixelStride);
            Bitmap raw = Bitmap.createBitmap(width, imageH, Bitmap.Config.ARGB_8888);
            buf.rewind();
            raw.copyPixelsFromBuffer(buf);
            if (width == imageW) {
                rememberFrame(raw);
                return raw;
            }
            Bitmap cropped = Bitmap.createBitmap(raw, 0, 0, Math.min(imageW, width), imageH);
            if (cropped != raw) {
                raw.recycle();
            }
            rememberFrame(cropped);
            return cropped;
        } finally {
            try {
                img.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 抓一张并按 maxWidth 缩放、编码成 PNG/JPEG。 */
    public static Shot captureEncoded(int maxWidth, String format, int quality) {
        Bitmap bmp = capture();
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            if (maxWidth > 0 && w > maxWidth) {
                int nw = maxWidth;
                int nh = Math.max(1, (int) Math.round(h * (maxWidth / (double) w)));
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                bmp.recycle();
                bmp = scaled;
                w = nw;
                h = nh;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
            boolean png = "png".equalsIgnoreCase(format);
            if (png) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            } else {
                int q = Math.max(30, Math.min(100, quality));
                bmp.compress(Bitmap.CompressFormat.JPEG, q, out);
            }
            Shot shot = new Shot();
            shot.data = out.toByteArray();
            shot.width = w;
            shot.height = h;
            shot.screenWidth = screenW;
            shot.screenHeight = screenH;
            shot.png = png;
            return shot;
        } finally {
            if (!bmp.isRecycled()) {
                bmp.recycle();
            }
        }
    }

    /** 一次截图结果。screenWidth/Height 是真实屏幕像素（点击坐标基准）。 */
    public static final class Shot {
        public byte[] data;
        public int width;
        public int height;
        public int screenWidth;
        public int screenHeight;
        public boolean png;
    }
}
