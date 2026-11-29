package com.continuousagent.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * 屏幕读取专用前台服务。
 *
 * Android 10（API 29）起，系统要求「持有 MediaProjection 的进程必须有一个
 * foregroundServiceType=mediaProjection 的前台服务」，否则 getMediaProjection()
 * 会抛：
 *   SecurityException: Media projections require a foreground service of type
 *   ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
 *
 * 所以截图前先调 ensure() 把本服务拉起来；startForeground 是同步 Binder 调用，
 * 返回后系统侧状态即已生效，随后再取 MediaProjection 就不会被拒。
 */
public final class CaptureFgService extends Service {

    private static final String CHANNEL_ID = "ca_capture";
    private static final int NOTIF_ID = 0xCA01;

    private static volatile boolean running = false;
    /** 已有一次 startForegroundService 在途：并发 ensure 复用同一次拉起，避免互相覆盖等待信号。 */
    private static volatile boolean starting = false;

    /** 等待上限。App 刚启动时主线程常被 Node/WebView 初始化占住数秒，3 秒会误判成失败（adb logcat 的 ANR_LOG 实测卡 3s+）。 */
    private static final long ENSURE_TIMEOUT_MS = 20_000L;

    /** 确保前台服务已启动并完成 startForeground；返回 false 表示启动失败/超时。 */
    public static boolean ensure(Context ctx) {
        if (running) return true;
        Context app = ctx.getApplicationContext();
        synchronized (CaptureFgService.class) {
            if (running) return true;
            if (!starting) {
                starting = true;
                try {
                    Intent i = new Intent(app, CaptureFgService.class);
                    boolean sent = false;
                    try {
                        // 优先 startService：App 在前台时合法，且没有「5 秒内必须 startForeground」的硬约束
                        // （那条 RemoteServiceException 只针对 startForegroundService，主线程一忙就直接杀进程）。
                        app.startService(i);
                        sent = true;
                    } catch (Throwable ignored) {
                        sent = false;
                    }
                    if (!sent && Build.VERSION.SDK_INT >= 26) {
                        app.startForegroundService(i);
                    }
                } catch (Throwable t) {
                    starting = false;
                    return false;
                }
            }
        }
        // 轮询而不是单次 latch：主线程排队 CreateServiceData 期间 running 迟迟不置位，
        // 轮询既能等到它转 true，也能在服务真起不来时干净超时。
        long deadline = System.currentTimeMillis() + ENSURE_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (running) return true;
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        synchronized (CaptureFgService.class) {
            starting = false;
        }
        return running;
    }

    public static boolean isRunning() {
        return running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "屏幕读取", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b
                .setContentTitle("ContinuousAgent 屏幕读取服务")
                .setContentText("用于截图查看界面，仅在本机使用")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            // 保持 running=false，ensure() 会因等待超时而返回 false，由调用方给出文案
            starting = false;
            return;
        }
        running = true;
        starting = false;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
