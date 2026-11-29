package com.continuousagent.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * 权限申请辅助（安卓端初始化时自动申请）。
 *
 * 分三类，别混为一谈：
 *  1) 运行时危险权限：相机 / 麦克风 / 通讯录 / 短信 / 存储 / 通知 / 媒体 —— 走 requestPermissions 批量弹系统框；
 *  2) 「所有文件访问」特殊权限（API 30+ 的 MANAGE_EXTERNAL_STORAGE）：系统不允许运行期弹框，
 *     只能跳到设置页让用户手动开；API ≤ 29 由 READ/WRITE_EXTERNAL_STORAGE 覆盖（已含在运行时清单里）；
 *  3) 读取应用列表（QUERY_ALL_PACKAGES）：仅在清单声明即可，没有运行期请求。
 *
 * 说明：Android 没有「读取剪贴板」这种运行时权限（前台应用可直接读剪贴板），
 * 所以这里不含剪贴板项，也无法「申请」——不是漏写。
 */
public final class Permissions {

    /** 运行时权限请求码（调用方在 onRequestPermissionsResult 里比对）。 */
    public static final int REQ_RUNTIME = 4100;

    private static final String PREFS = "ca_prefs";
    private static final String KEY_ALLFILES_PROMPTED = "perm_allfiles_prompted";

    private Permissions() {
    }

    /**
     * 需要运行期申请的权限清单（按 SDK 精确裁剪，避免申请清单里不存在的权限被永久拒绝而反复弹框）。
     * API<23 无运行时权限，返回空。
     */
    public static String[] runtimeList() {
        if (Build.VERSION.SDK_INT < 23) {
            return new String[0];
        }
        List<String> ps = new ArrayList<String>();
        // 相机 / 麦克风
        ps.add(Manifest.permission.CAMERA);
        ps.add(Manifest.permission.RECORD_AUDIO);
        // 通讯录
        ps.add(Manifest.permission.READ_CONTACTS);
        ps.add(Manifest.permission.WRITE_CONTACTS);
        // 短信
        ps.add(Manifest.permission.READ_SMS);
        ps.add(Manifest.permission.RECEIVE_SMS);
        ps.add(Manifest.permission.SEND_SMS);
        if (Build.VERSION.SDK_INT >= 33) {
            // Android 13+：通知 + 媒体读取（所有文件访问另有特殊权限，见 shouldPromptAllFiles）
            ps.add(Manifest.permission.POST_NOTIFICATIONS);
            ps.add(Manifest.permission.READ_MEDIA_IMAGES);
            ps.add(Manifest.permission.READ_MEDIA_VIDEO);
            ps.add(Manifest.permission.READ_MEDIA_AUDIO);
        } else if (Build.VERSION.SDK_INT >= 30) {
            // Android 11/12：外部存储读取（写由 MANAGE_EXTERNAL_STORAGE 覆盖，不再申请 WRITE）
            ps.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        } else {
            // Android 6~10：外部存储读写
            ps.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            ps.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        return ps.toArray(new String[0]);
    }

    /** 尚未授予的运行时权限。 */
    public static String[] missingRuntime(Context ctx) {
        String[] all = runtimeList();
        if (all.length == 0) {
            return all;
        }
        List<String> miss = new ArrayList<String>();
        for (String p : all) {
            if (ctx.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                miss.add(p);
            }
        }
        return miss.toArray(new String[0]);
    }

    /**
     * 若还有未授予的运行时权限，则发起批量申请并返回 true（结果走 onRequestPermissionsResult）；
     * 全部已授予或 API<23 时返回 false。
     */
    public static boolean requestRuntimeIfNeeded(Activity a) {
        if (Build.VERSION.SDK_INT < 23) {
            return false;
        }
        String[] miss = missingRuntime(a);
        if (miss.length == 0) {
            return false;
        }
        a.requestPermissions(miss, REQ_RUNTIME);
        return true;
    }

    /** 「所有文件访问」是否已就绪（API30+ 判 MANAGE_EXTERNAL_STORAGE；更低版本由存储权限覆盖，恒 true）。 */
    public static boolean isAllFilesGranted() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                return Environment.isExternalStorageManager();
            } catch (Throwable t) {
                return false;
            }
        }
        return true;
    }

    /** 是否应该提示用户去开「所有文件访问」特殊权限。 */
    public static boolean shouldPromptAllFiles() {
        return Build.VERSION.SDK_INT >= 30 && !isAllFilesGranted();
    }

    /**
     * 初始化时调用：先批量申请运行时权限；若已无缺项，则尝试一次「所有文件访问」引导。
     * 返回 true 表示已发起运行时申请（回调里会再次接续 all-files 引导）。
     */
    public static boolean autoRequestOnLaunch(Activity a) {
        if (requestRuntimeIfNeeded(a)) {
            return true;
        }
        maybePromptAllFilesOnce(a);
        return false;
    }

    /** 「所有文件访问」引导只主动弹一次，避免每次启动都骚扰（用户可去初始化页手动再申请）。 */
    public static void maybePromptAllFilesOnce(Activity a) {
        if (!shouldPromptAllFiles()) {
            return;
        }
        SharedPreferences sp = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (sp.getBoolean(KEY_ALLFILES_PROMPTED, false)) {
            return;
        }
        sp.edit().putBoolean(KEY_ALLFILES_PROMPTED, true).apply();
        promptAllFiles(a);
    }

    /** 弹一个说明框，引导去系统设置页开「所有文件访问」。 */
    public static void promptAllFiles(final Activity a) {
        if (!shouldPromptAllFiles()) {
            return;
        }
        new AlertDialog.Builder(a)
                .setTitle("需要「所有文件访问」权限")
                .setMessage("读写任意文件（不限相册/下载目录）需要系统级的「所有文件访问」权限。\n\n"
                        + "系统不允许直接弹框授予，需要到设置页手动打开开关。点「去设置」后，"
                        + "在下一页找到「ContinuousAgent」打开「允许访问所有文件」即可。")
                .setPositiveButton("去设置", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        openAllFilesSettings(a);
                    }
                })
                .setNegativeButton("暂不", null)
                .show();
    }

    /** 跳到本应用的「所有文件访问」设置页（30+）。 */
    public static void openAllFilesSettings(Activity a) {
        if (Build.VERSION.SDK_INT < 30) {
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Throwable t) {
            try {
                a.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Throwable t2) {
                Toast.makeText(a, "无法打开所有文件访问设置：" + t2, Toast.LENGTH_LONG).show();
            }
        }
    }

    /** 一行状态摘要，给初始化页用。 */
    public static String summary(Activity a) {
        int total = runtimeList().length;
        int miss = missingRuntime(a).length;
        int ok = total - miss;
        StringBuilder sb = new StringBuilder();
        if (total == 0) {
            sb.append("运行时权限：安装时授予");
        } else {
            sb.append("运行时权限 ").append(ok).append("/").append(total).append(" 已授权");
        }
        if (Build.VERSION.SDK_INT >= 30) {
            sb.append(" · 所有文件 ").append(isAllFilesGranted() ? "已授权" : "未授权");
        }
        return sb.toString();
    }

    /** 是否全部运行时权限 + 所有文件访问都就绪。 */
    public static boolean allDone(Activity a) {
        return missingRuntime(a).length == 0 && isAllFilesGranted();
    }
}
