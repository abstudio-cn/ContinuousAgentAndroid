package com.continuousagent.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * ContinuousAgent 安卓端（独立运行版）。
 *
 * 默认模式 = 本机：APK 内置 nodejs-mobile 运行时，在本进程里把 ContinuousAgent 服务端跑起来
 * （监听 127.0.0.1:7800），WebView 直接加载它 —— 不需要电脑、不需要 Termux。
 *
 * 备选模式 = 远程：仍然可以连电脑上的服务（USB adb reverse 或局域网），便于调试或算力更强的场景。
 */
public class MainActivity extends Activity {

    private static final String TAG = "ContinuousAgent";
    private static final String PREFS = "ca_prefs";
    private static final String KEY_URL = "server_url";
    private static final String KEY_MODE = "run_mode";
    private static final String MODE_LOCAL = "local";
    private static final String MODE_REMOTE = "remote";
    private static final String DEFAULT_REMOTE_URL = "http://127.0.0.1:7800";
    private static final int REQ_FILE = 1001;
    private static final int REQ_PROJECTION = 2002;
    private static final int MAX_POLL_TICKS = 900;

    private WebView web;
    private View setupPanel;
    private EditText urlInput;
    private TextView setupMsg;
    private ProgressBar progress;
    private View spinner;
    private Button connectBtn;
    private Button localBtn;
    private ValueCallback<Uri[]> fileCallback;
    private String serverUrl = "";
    private String lastLoadedUrl = "";
    private boolean localMode = true;
    private int pollTicks = 0;
    /** 初始化时自动申请权限只触发一次（避免每次 resume 反复弹框）。 */
    private boolean permsRequested = false;

    // ---- 设置面板「初始化」分区（原原生初始化页能力，合并进设置第一条） ----
    private static final String KEY_CONTROL_MODE = "control_mode";
    private static final String MODE_A11Y = "a11y";
    private static final String MODE_ADB = "adb";
    /** ADB 探测状态：-1 未探测 / 0 探测中 / 1 未监听 / 2 监听未授权 / 3 已接通 */
    private int adbState = -1;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            renderLocalProgress();
            if (NodeRunner.isReady()) {
                hideSetup();
                load(NodeRunner.BASE_URL);
                return;
            }
            if (NodeRunner.isDead()) {
                setupMsg.setText("❌ " + NodeRunner.phase() + "\n\n" + NodeRunner.detail());
                return;
            }
            pollTicks++;
            if (pollTicks > MAX_POLL_TICKS) {
                setupMsg.setText("启动时间过长，点「重新加载」再试一次；也可以长按标题查看日志位置。");
                return;
            }
            ui.postDelayed(this, 500L);
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        // 切换输入法需要 Activity 的窗口 token（用户点输入框要弹系统键盘，见 ImeSwitcher）
        ImeSwitcher.attach(this);

        web = (WebView) findViewById(R.id.web);
        setupPanel = findViewById(R.id.setupPanel);
        urlInput = (EditText) findViewById(R.id.urlInput);
        setupMsg = (TextView) findViewById(R.id.setupMsg);
        progress = (ProgressBar) findViewById(R.id.progress);
        spinner = findViewById(R.id.spinner);
        connectBtn = (Button) findViewById(R.id.connectBtn);
        localBtn = (Button) findViewById(R.id.localBtn);
        View settingsBtn = findViewById(R.id.settingsBtn);

        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        serverUrl = sp.getString(KEY_URL, "");
        urlInput.setText(serverUrl.isEmpty() ? DEFAULT_REMOTE_URL : serverUrl);
        urlInput.setSelection(urlInput.getText().length());

        // 标题长按：显示内置引擎的状态与日志尾部，方便排查
        findViewById(R.id.setupPanel).setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                showEngineInfo();
                return true;
            }
        });

        // 启动 Java↔Node 本地桥（127.0.0.1:7801）：截图 / 点界面 / 读控件树都走它
        NativeApi.start(getApplicationContext());

        // 常驻前台服务：让本进程在切到后台后不被系统回收（走后台线程，避免阻塞 onCreate）
        ensureKeepAlive();

        configureWebView();

        // adb 自动化入口：am start -n ... --es ca.mode remote --es ca.url http://ip:7800
        String intentMode = getIntent() != null ? getIntent().getStringExtra("ca.mode") : null;
        String fromIntent = getIntent() != null ? getIntent().getStringExtra("ca.url") : null;
        if (fromIntent != null && fromIntent.trim().length() > 0) {
            serverUrl = normalizeUrl(fromIntent);
            sp.edit().putString(KEY_URL, serverUrl).apply();
            urlInput.setText(serverUrl);
        }

        // 与 UI 同源的 adb 入口：am start -n ... --es ca.action projection|a11y|control
        applyIntentAction(getIntent());

        connectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (localMode) {
                    if (NodeRunner.isReady()) {
                        hideSetup();
                        load(NodeRunner.BASE_URL);
                    } else {
                        startLocalPolling();
                    }
                    return;
                }
                String u = normalizeUrl(urlInput.getText().toString());
                if (u == null) {
                    setupMsg.setText("地址格式不对，示例：http://192.168.1.10:7800");
                    return;
                }
                saveAndLoad(u);
            }
        });

        localBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startLocalMode();
            }
        });

        // 右上角浮层只剩齿轮：打开网页设置面板（「初始化」已并入设置面板第一条）
        settingsBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSettingsInWeb();
            }
        });

        String mode = intentMode != null && intentMode.length() > 0
                ? intentMode : sp.getString(KEY_MODE, MODE_LOCAL);
        if (MODE_REMOTE.equals(mode)) {
            if (serverUrl.isEmpty()) {
                showSetup("远程模式：填写运行 ContinuousAgent 的电脑地址（USB 连接请先在电脑执行 adb reverse）。");
                prepareRemoteUi();
            } else {
                prepareRemoteUi();
                load(serverUrl);
            }
        } else {
            startLocalMode();
        }
    }

    // ---------------- 本机模式 ----------------

    private void startLocalMode() {
        localMode = true;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_MODE, MODE_LOCAL).apply();
        hideWebContent();
        setupPanel.setVisibility(View.VISIBLE);
        urlInput.setVisibility(View.GONE);
        localBtn.setVisibility(View.GONE);
        connectBtn.setText("重新加载");
        NodeRunner.ensureStarted(this);
        startLocalPolling();
    }

    private void startLocalPolling() {
        pollTicks = 0;
        ui.removeCallbacks(pollTask);
        renderLocalProgress();
        ui.postDelayed(pollTask, 300L);
    }

    private void renderLocalProgress() {
        StringBuilder sb = new StringBuilder();
        sb.append("· ").append(NodeRunner.phase());
        if (NodeRunner.detail().length() > 0) {
            sb.append('\n').append(NodeRunner.detail());
        }
        String note = NodeRunner.extractedNote();
        if (note.length() > 0) {
            sb.append("\n· 解包：").append(note);
        }
        setupMsg.setText(sb.toString());
    }

    private void hideWebContent() {
        spinner.setVisibility(View.VISIBLE);
    }

    private void showEngineInfo() {
        StringBuilder sb = new StringBuilder();
        sb.append("模式：").append(localMode ? "本机内置引擎" : "远程连接").append('\n');
        sb.append("状态：").append(NodeRunner.phase()).append('\n');
        sb.append("详情：").append(NodeRunner.detail()).append('\n');
        sb.append("地址：").append(NodeRunner.BASE_URL).append('\n');
        if (NodeRunner.exitCode() != Integer.MIN_VALUE) {
            sb.append("退出码：").append(NodeRunner.exitCode()).append('\n');
        }
        sb.append('\n').append(NodeRunner.tail(NodeRunner.logFile(), 1400));
        new AlertDialog.Builder(this)
                .setTitle("内置引擎状态")
                .setMessage(sb.toString())
                .setPositiveButton("关闭", null)
                .show();
    }

    // ---------------- 远程模式 ----------------

    private void prepareRemoteUi() {
        localMode = false;
        spinner.setVisibility(View.GONE);
        urlInput.setVisibility(View.VISIBLE);
        localBtn.setVisibility(View.VISIBLE);
        localBtn.setText("用本机引擎运行");
        connectBtn.setText("连接");
    }

    // ---------------- 设置面板「初始化」分区 ----------------

    private String adbStateName() {
        switch (adbState) {
            case 0:
                return "probing";
            case 1:
                return "closed";
            case 2:
                return "open";
            case 3:
                return "ready";
            default:
                return "unknown";
        }
    }

    private void saveControlMode(String mode) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_CONTROL_MODE, mode).apply();
    }

    /** 本 App 的输入法是否已在系统里启用（启用 ≠ 选中：选中时 CaImeService.isCurrent 为真）。 */
    private boolean imeEnabled() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm == null) {
                return false;
            }
            List<InputMethodInfo> list = imm.getEnabledInputMethodList();
            for (int i = 0; list != null && i < list.size(); i++) {
                InputMethodInfo info = list.get(i);
                if (info != null && getPackageName().equals(info.getPackageName())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 网页点「输入法」行：未启用 → 跳系统设置；已启用未选中 → 弹系统选择器；已选中 → 提示就绪。 */
    private void pickIme() {
        if (CaImeService.isCurrent(this)) {
            Toast.makeText(this, "输入法已就绪：agent 可以写入文字了", Toast.LENGTH_SHORT).show();
            refreshInitPanel();
            return;
        }
        if (!imeEnabled()) {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS));
                Toast.makeText(this, "打开「ContinuousAgent 输入法」的开关，然后返回这里再点一次", Toast.LENGTH_LONG).show();
            } catch (Throwable t) {
                Toast.makeText(this, "无法打开输入法设置：" + t, Toast.LENGTH_LONG).show();
            }
            return;
        }
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showInputMethodPicker();
                Toast.makeText(this, "在列表里选「ContinuousAgent 输入法」（无键盘，写入完可切回）", Toast.LENGTH_LONG).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "无法切换输入法：" + t, Toast.LENGTH_LONG).show();
        }
    }

    /** 网页点「无线 ADB」行：后台真握手（CNXN → AUTH 签名），完成后回刷网页。 */
    private void probeAdb() {
        adbState = 0;
        refreshInitPanel();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    AdbClient.init(getApplicationContext());
                    AdbClient.probe(0);
                } catch (Throwable t) {
                    Log.w(TAG, "adb 探测失败：" + t);
                }
                final boolean listening = AdbClient.isListening();
                final boolean authorized = AdbClient.isAuthorized();
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        adbState = authorized ? 3 : (listening ? 2 : 1);
                        if (authorized) {
                            saveControlMode(MODE_ADB);
                        }
                        refreshInitPanel();
                    }
                });
            }
        }, "ca-adb-probe").start();
    }

    /** 网页「初始化」各行点击的动作分发（UI 线程）。 */
    private void handleInitAction(String what) {
        if (what == null) {
            return;
        }
        if ("a11y".equals(what)) {
            saveControlMode(MODE_A11Y);
            if (CAAccessibilityService.isReady()) {
                Toast.makeText(this, "已选用无障碍模式", Toast.LENGTH_SHORT).show();
                refreshInitPanel();
            } else {
                openAccessibilitySettings();
            }
            return;
        }
        if ("cap".equals(what)) {
            requestProjection();
            return;
        }
        if ("perms".equals(what)) {
            boolean requested = Permissions.requestRuntimeIfNeeded(this);
            if (!requested) {
                if (Permissions.shouldPromptAllFiles()) {
                    Permissions.promptAllFiles(this);
                } else {
                    Toast.makeText(this, "应用权限已全部授予", Toast.LENGTH_SHORT).show();
                }
            }
            return;
        }
        if ("ime".equals(what)) {
            pickIme();
            return;
        }
        if ("adb".equals(what)) {
            probeAdb();
            return;
        }
        if ("local".equals(what)) {
            startLocalMode();
            return;
        }
        if ("remote".equals(what)) {
            setupPanel.setVisibility(View.VISIBLE);
            prepareRemoteUi();
            setupMsg.setText("远程模式：填写电脑地址；USB 连接请先在电脑执行 adb reverse tcp:7800 tcp:7800。");
        }
    }

    /** 原生侧状态变化后通知网页重绘「初始化」分区（网页未加载 / 旧版前端时静默忽略）。 */
    private void refreshInitPanel() {
        try {
            if (web != null) {
                web.evaluateJavascript(
                        "(function(){try{if(window.__caInitRefresh)window.__caInitRefresh();}catch(e){}})()", null);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 设置齿轮（原生浮层 → 网页设置面板） ----------------

    /**
     * 齿轮按钮走 JS 桥调网页里的 openSettings()：设置面板、字段与事件全在网页，原生不再复制一份。
     * 网页还没加载好（或跑的是不含 __caOpenSettings 的旧版前端）时只提示「稍后再点一次」。
     * 原生初始化页已移除：控制方式 / 权限 / 运行位置都收在网页「设置 → 初始化」分区里。
     */
    private void openSettingsInWeb() {
        try {
            web.evaluateJavascript(
                    "(function(){try{if(window.__caOpenSettings){window.__caOpenSettings();return 'ok';}}catch(e){}return 'no';})()",
                    new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            if (value == null || value.indexOf("ok") < 0) {
                                Toast.makeText(MainActivity.this, "网页还没准备好，请稍后再点一次", Toast.LENGTH_SHORT).show();
                            }
                        }
                    });
        } catch (Throwable t) {
            Toast.makeText(MainActivity.this, "打开设置失败：" + t, Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------- adb 自动化入口（与控制面板同一套动作） ----------------

    private void applyIntentAction(android.content.Intent intent) {
        if (intent == null) {
            return;
        }
        String raw = intent.getStringExtra("ca.action");
        if (raw == null || raw.trim().length() == 0) {
            return;
        }
        final String act = raw.trim();
        // 自子屏蔽：旋转/重建不会重复触发
        try {
            intent.removeExtra("ca.action");
        } catch (Throwable ignored) {
        }
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if ("projection".equals(act)) {
                    requestProjection();
                } else if ("a11y".equals(act)) {
                    openAccessibilitySettings();
                } else if ("control".equals(act)) {
                    openSettingsInWeb();
                }
            }
        }, 1200L);
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyIntentAction(intent);
    }

    private void requestProjection() {
        try {
            if (ScreenCap.isReady()) {
                Toast.makeText(this, "屏幕读取已经是开启状态", Toast.LENGTH_SHORT).show();
                return;
            }
            startActivityForResult(ScreenCap.requestIntent(this), REQ_PROJECTION);
        } catch (Throwable t) {
            Toast.makeText(this, "无法请求屏幕读取：" + t, Toast.LENGTH_LONG).show();
        }
    }

    private void openAccessibilitySettings() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Toast.makeText(this, "在列表里找到 ContinuousAgent 并打开开关", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开无障碍设置：" + t, Toast.LENGTH_LONG).show();
        }
    }

    private void showControlStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("无障碍服务（看控件 / 点界面）：").append(CAAccessibilityService.isReady() ? "已开启" : "未开启");
        sb.append("\n屏幕读取（截图）：").append(ScreenCap.isReady() ? "已开启" : "未开启");
        if (!ScreenCap.isReady() && ScreenCap.lastError() != null && ScreenCap.lastError().length() > 0) {
            sb.append("\n  ").append(ScreenCap.lastError());
        }
        sb.append("\n本地桥 127.0.0.1:").append(NativeApi.PORT).append(NativeApi.isRunning() ? " 已监听" : " 未监听");
        sb.append("\n屏幕尺寸：").append(ScreenCap.screenWidth()).append("x").append(ScreenCap.screenHeight());
        sb.append("\n\n提示：屏幕读取在 App 重装或系统重启后需要重新授权；无障碍开关长期有效。");
        new AlertDialog.Builder(this)
                .setTitle("手机控制状态")
                .setMessage(sb.toString())
                .setPositiveButton("知道了", null)
                .setNeutralButton("引擎状态", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        showEngineInfo();
                    }
                })
                .show();
    }
    private void showModeDialog() {
        new AlertDialog.Builder(this)
                .setTitle("运行模式")
                .setItems(new String[]{"本机运行（APK 内置 Node，不依赖电脑）", "连接电脑上的服务"}, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        if (which == 0) {
                            startLocalMode();
                        } else {
                            setupPanel.setVisibility(View.VISIBLE);
                            prepareRemoteUi();
                            setupMsg.setText("远程模式：填写电脑地址；USB 连接请先在电脑执行 adb reverse tcp:7800 tcp:7800。");
                        }
                    }
                })
                .setNeutralButton("查看引擎状态", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        showEngineInfo();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showUrlDialog() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setSingleLine(true);
        input.setText(serverUrl.isEmpty() ? DEFAULT_REMOTE_URL : serverUrl);
        input.setSelection(input.getText().length());
        input.setHint(DEFAULT_REMOTE_URL);

        new AlertDialog.Builder(this)
                .setTitle("连接远程服务")
                .setView(input)
                .setPositiveButton("连接", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        String u = normalizeUrl(input.getText().toString());
                        if (u == null) {
                            Toast.makeText(MainActivity.this, "地址格式不对", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        localMode = false;
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_MODE, MODE_REMOTE).apply();
                        saveAndLoad(u);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------- WebView ----------------

    /** 网页 → 原生：设置面板开合时同步右上角浮层按钮的可见性（面板全屏会盖住它） */
    private class OverlayBridge {
        @android.webkit.JavascriptInterface
        public void setOpen(final boolean open) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    View btn = findViewById(R.id.overlayBtns);
                    if (btn != null) {
                        btn.setVisibility(open ? View.INVISIBLE : View.VISIBLE);
                    }
                }
            });
        }

        /** 网页输入框获得焦点：若当前是本 App 的隐形输入法（没有键盘 UI），弹一次系统输入法选择器 */
        @android.webkit.JavascriptInterface
        public void inputFocused() {
            ImeSwitcher.promptPickerIfOwnIme(MainActivity.this);
        }

        /** 设置面板「初始化」分区的状态快照：只回事实字段，文案全部在网页（多语言）。 */
        @android.webkit.JavascriptInterface
        public String initState() {
            boolean capReady = ScreenCap.isReady();
            int ime = CaImeService.isCurrent(MainActivity.this) ? 2 : (imeEnabled() ? 1 : 0);
            String capError = ScreenCap.lastError();
            StringBuilder sb = new StringBuilder(320);
            sb.append('{');
            sb.append("\"a11y\":").append(CAAccessibilityService.isReady()).append(',');
            sb.append("\"cap\":").append(capReady).append(',');
            sb.append("\"capW\":").append(capReady ? ScreenCap.screenWidth() : 0).append(',');
            sb.append("\"capH\":").append(capReady ? ScreenCap.screenHeight() : 0).append(',');
            sb.append("\"permOk\":").append(Permissions.allDone(MainActivity.this)).append(',');
            sb.append("\"ime\":").append(ime).append(',');
            sb.append("\"adb\":\"").append(adbStateName()).append("\",");
            sb.append("\"remote\":").append(!localMode).append(',');
            sb.append("\"engineReady\":").append(NodeRunner.isReady()).append(',');
            sb.append("\"bridgeRunning\":").append(NativeApi.isRunning()).append(',');
            sb.append("\"url\":");
            NativeApi.appendJsonStringStatic(sb, localMode ? NodeRunner.BASE_URL : serverUrl);
            sb.append(",\"capError\":");
            NativeApi.appendJsonStringStatic(sb, capError == null ? "" : capError);
            sb.append('}');
            return sb.toString();
        }

        /** 设置面板「初始化」各行点击：动作名由网页给，原生只负责执行。 */
        @android.webkit.JavascriptInterface
        public void initAction(final String what) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        handleInitAction(what);
                    } catch (Throwable t) {
                        Log.w(TAG, "initAction(" + what + ") 失败：" + t);
                    }
                }
            });
        }
    }


    private void configureWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + " ContinuousAgentApp/2.0.0");
        // 设置面板是全屏的，会盖住右上角浮层按钮：由网页回调本桥临时隐藏，避免误触关闭键
        web.addJavascriptInterface(new OverlayBridge(), "CAOverlay");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }

        web.setBackgroundColor(0xFF0D1017);
        CookieManager.getInstance().setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return openExternally(url);
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                lastLoadedUrl = url;
                spinner.setVisibility(View.VISIBLE);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                spinner.setVisibility(View.GONE);
                progress.setVisibility(View.GONE);
            }

            @Override
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                Log.w(TAG, "onReceivedError " + errorCode + " " + description + " " + failingUrl);
                spinner.setVisibility(View.GONE);
                progress.setVisibility(View.GONE);
                if (failingUrl != null && failingUrl.equals(lastLoadedUrl)) {
                    if (localMode) {
                        // 内嵌引擎可能还没起：回到进度面板并继续轮询
                        setupPanel.setVisibility(View.VISIBLE);
                        startLocalPolling();
                    } else {
                        showSetup("连不上 " + serverUrl + "\n（" + description + "）\n请确认电脑上的服务已启动，USB 连接请先在电脑执行 adb reverse。");
                    }
                }
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (newProgress < 100) {
                    progress.setVisibility(View.VISIBLE);
                    progress.setProgress(newProgress);
                } else {
                    progress.setVisibility(View.GONE);
                }
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                Log.d(TAG, "console: " + cm.message() + " @" + cm.sourceId() + ":" + cm.lineNumber());
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = callback;
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    startActivityForResult(Intent.createChooser(intent, "选择文件"), REQ_FILE);
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
            }
        });
    }

    /** 只在自己这台服务器内导航；其它链接交给系统浏览器。 */
    private boolean openExternally(String url) {
        if (url == null) {
            return false;
        }
        String origin = originOf(lastLoadedUrl);
        if (url.startsWith("http://") || url.startsWith("https://")) {
            if (origin != null && url.startsWith(origin)) {
                return false;
            }
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception ignored) {
            }
            return true;
        }
        if (url.startsWith("tel:") || url.startsWith("mailto:")) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception ignored) {
            }
            return true;
        }
        return false;
    }

    private static String originOf(String url) {
        if (url == null) {
            return null;
        }
        int i = url.indexOf("://");
        if (i < 0) {
            return null;
        }
        int start = i + 3;
        int slash = url.indexOf('/', start);
        return slash < 0 ? url : url.substring(0, slash);
    }

    private static String normalizeUrl(String raw) {
        if (raw == null) {
            return null;
        }
        String u = raw.trim();
        if (u.length() == 0) {
            return null;
        }
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            u = "http://" + u;
        }
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        if (u.length() <= 7) {
            return null;
        }
        return u;
    }

    private void saveAndLoad(String url) {
        serverUrl = url;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_URL, url)
                .putString(KEY_MODE, MODE_REMOTE)
                .apply();
        urlInput.setText(url);
        hideSetup();
        load(url);
    }

    private void load(String url) {
        hideSetup();
        spinner.setVisibility(View.VISIBLE);
        web.loadUrl(url);
    }

    private void showSetup(String hint) {
        setupPanel.setVisibility(View.VISIBLE);
        if (hint != null) {
            setupMsg.setText(hint);
        }
        if (serverUrl != null && serverUrl.length() > 0) {
            urlInput.setText(serverUrl);
        }
    }

    private void hideSetup() {
        setupPanel.setVisibility(View.GONE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE) {
            if (fileCallback == null) {
                super.onActivityResult(requestCode, resultCode, data);
                return;
            }
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    List<Uri> list = new ArrayList<Uri>();
                    for (int i = 0; i < n; i++) {
                        list.add(data.getClipData().getItemAt(i).getUri());
                    }
                    results = list.toArray(new Uri[0]);
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
            return;
        }
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                // 必须走后台线程：init 内部要等前台服务起来，占住主线程会与服务 onCreate 互锁 → ANR
                ScreenCap.initAsync(this, resultCode, data);
                Toast.makeText(this, "正在开启屏幕读取…稍等几秒即可", Toast.LENGTH_SHORT).show();
                // 授权是异步完成的（要等前台服务起来），分两次回刷网页状态
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refreshInitPanel();
                    }
                }, 1500L);
                ui.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refreshInitPanel();
                    }
                }, 4000L);
            } else {
                Toast.makeText(this, "已取消屏幕读取授权", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        if (setupPanel.getVisibility() == View.VISIBLE) {
            if (!localMode && serverUrl.length() > 0) {
                hideSetup();
                return;
            }
            if (localMode && NodeRunner.isDead()) {
                super.onBackPressed();
                return;
            }
            if (!localMode) {
                super.onBackPressed();
                return;
            }
            return;
        }
        if (web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            // 窗口真正拿到焦点后才切得动输入法：onResume 时 WebView 还没链接输入法客户端，
            // 此时 setInputMethod 会被系统拒绝（ColorOS 甚至直接回退绑原 IME）。
            ImeSwitcher.restoreSystemImeOnce(this);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ensureKeepAlive();
        // 首次 resume：若默认输入法还是本 App 的隐形输入法，自动切回系统输入法，
        // 让用户点输入框就能看到键盘（agent 写文字时再自动临时切回来）
        ImeSwitcher.restoreSystemImeOnce(this);
        if (web != null) {
            web.onResume();
        }
        if (!permsRequested) {
            permsRequested = true;
            autoRequestPermissions();
        }
        refreshInitPanel();
    }

    /** 在后台线程拉起常驻前台服务：让本进程在切到后台后不被系统回收（幂等，可反复调用）。 */
    private void ensureKeepAlive() {
        try {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    KeepAliveService.ensure(getApplicationContext());
                }
            }, "ca-keepalive").start();
        } catch (Throwable t) {
            Log.w(TAG, "keep-alive 启动失败：" + t);
        }
    }

    /** 初始化时自动申请权限：运行时批量申请 + 「所有文件访问」特殊权限引导（仅首次 resume 触发）。 */
    private void autoRequestPermissions() {
        try {
            Permissions.autoRequestOnLaunch(this);
        } catch (Throwable t) {
            Log.w(TAG, "申请权限失败：" + t);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == Permissions.REQ_RUNTIME) {
            // 运行时权限处理完，接续「所有文件访问」特殊权限引导
            Permissions.maybePromptAllFilesOnce(this);
            refreshInitPanel();
        }
    }

    @Override
    protected void onPause() {
        if (web != null) {
            web.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(pollTask);
        if (web != null) {
            web.loadUrl("about:blank");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
