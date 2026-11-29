package com.continuousagent.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * 常驻前台服务：让本 App 的进程在切到后台后不被系统冻结 / 回收。
 *
 * 为什么需要它：
 *  - Node 服务（127.0.0.1:7800）与原生桥（127.0.0.1:7801）都跑在本 App 进程里，
 *    进程一旦被 Android 的低内存回收或厂商「后台冻结」机制挂起，模型就再也调不到工具，
 *    表现为「手机端工具突然全失效」。
 *  - Android 对「有前台服务的进程」几乎不会做后台回收，这是唯一能由 App 自己控制的手段。
 *
 * 与 CaptureFgService 的分工：那个只在「屏幕读取（MediaProjection）」时按需拉起、
 * 类型固定为 mediaProjection；本服务不依赖任何授权，App 启动即常驻。
 */
public final class KeepAliveService extends Service {

    private static final String CHANNEL_ID = "ca_keepalive";
    private static final int NOTIF_ID = 0xCA02;
    /** API 34 起前台服务必须声明 type；这里用 specialUse（子类型见 manifest 的 property）。 */
    private static final int FGS_TYPE_SPECIAL_USE = 0x40000000;
    private static final long ENSURE_TIMEOUT_MS = 8_000L;

    private static volatile boolean running = false;
    private static volatile boolean starting = false;
    private static volatile boolean stopRequested = false;
    private static PowerManager.WakeLock wakeLock;

    /** 幂等拉起：已在运行则立刻返回 true；并发调用复用同一次启动。 */
    public static boolean ensure(Context ctx) {
        if (running) return true;
        Context app = ctx.getApplicationContext();
        synchronized (KeepAliveService.class) {
            if (running) return true;
            if (!starting) {
                starting = true;
                stopRequested = false;
                Intent i = new Intent(app, KeepAliveService.class);
                try {
                    app.startService(i);
                } catch (Throwable t) {
                    starting = false;
                    return false;
                }
            }
        }
        long deadline = System.currentTimeMillis() + ENSURE_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (running) return true;
            try {
                Thread.sleep(60L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        starting = false;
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
                    CHANNEL_ID, "后台运行", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                Build.VERSION.SDK_INT >= 23
                        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                        : PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b
                .setContentTitle("ContinuousAgent 后台运行中")
                .setContentText("保持本机服务与工具通道存活，点按返回应用")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, FGS_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            // 失败时保持 running=false，由 ensure() 超时返回 false 交给调用方降级
            starting = false;
            return;
        }
        acquireWakeLock();
        running = true;
        starting = false;
    }

    /**
     * PARTIAL_WAKE_LOCK：只保 CPU 不睡（不亮屏），让 Node 的定时器与 socket 存活。
     * 不带超时，由服务生命周期兜住；destroy 时一定释放，避免泄漏。
     */
    private void acquireWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) return;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "ContinuousAgent:keepalive");
            wl.setReferenceCounted(false);
            wl.acquire();
            wakeLock = wl;
        } catch (Throwable ignored) {
            // 没有 WAKE_LOCK 权限或系统拒绝时不影响前台服务本身
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (stopRequested) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // 被杀后由系统按 sticky 语义重启；onCreate 会重新走 startForeground + WakeLock
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
            // 忽略
        }
        wakeLock = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
