# ContinuousAgent for Android（单 APK 内嵌 Node）

把 ContinuousAgent 的服务端（Node 18.20.4）与 Web UI 一并打进一个 APK，**在手机上独立运行**：不需要电脑、不需要 Termux、不需要云端。

- 包名：`com.continuousagent.app`
- 架构：仅 `arm64-v8a`（libnode 59.6 MiB，为控制体积未打 armeabi-v7a）
- 产物：`out/ContinuousAgent-2.0.1.apk`（66 873 200 B ≈ 63.8 MiB；版本常量在 `build.mjs` 第 25～26 行）
- 最低系统：Android 5.0（minSdk 21，targetSdk 34）；实测机 Android 10 / ColorOS 7
- 版本号规则：**每交付一个功能 patch 位 +1**（`2.0.0` → … → `2.0.9` → `2.1.0`），`versionCode` 同步 +1；`build.mjs` 与 `app/AndroidManifest.xml` 两处必须一起改

## 它是怎么跑起来的

```
APK 启动
 └─ MainActivity（Java，加载 WebView）
     └─ NodeRunner（Java，后台线程）
         └─ libca_node.so ──JNI──> libnode.so（Node 18.20.4）
             └─ node_files/index.js（从 assets 解压到 files/app/）
                 └─ HTTP 服务监听 127.0.0.1:7800
                     └─ WebView 加载 http://127.0.0.1:7800
```

宿主进程内直接跑 Node（`node::Start`），不是 fork 子进程，因此没有「Android 执行 App 私有目录二进制」的权限问题。

### 目录速览

| 路径 | 作用 |
| --- | --- |
| `build.mjs` | 一键构建：编译上游 → 适配 → 打 nodeapp.zip → 组 APK → zipalign（版本常量在第 25～26 行） |
| `build-jni.ps1` | 用 NDK 编译 `bridge.cpp` → `libca_node.so` |
| `app/jni/bridge.cpp` | JNI 桥：`Java_..._MainActivity_startNode` → `node::Start` |
| `app/jniLibs/arm64-v8a/` | `libnode.so`（59.6 MiB，nodejs-mobile 预编译 v18.20.4）、`libca_node.so`（本桥）、`libc++_shared.so` |
| `app/java/.../MainActivity.java` | WebView 宿主、右上浮层齿轮、`CAOverlay` JS 桥（面板开关 / 初始化状态 / 输入框聚焦） |
| `app/java/.../NodeRunner.java` | 解压 assets、注入环境变量、轮询 `/api/state` 判就绪 |
| `app/java/.../NativeApi.java` | App 内本地 HTTP 桥 `127.0.0.1:7801`：状态 / 截图 / UI 树 / 手势 / 输入 / 应用列表 / 启动 / ADB |
| `app/java/.../CAAccessibilityService.java` | 无障碍：UI 树、按节点点击与长按、手势、全局按键、文本输入 |
| `app/java/.../ScreenCap.java`、`CaptureFgService.java` | MediaProjection 截图 + 保持前台服务 |
| `app/java/.../CaImeService.java`、`ImeSwitcher.java` | 无界面输入法（`/ime` 直写通道）+ 输入法切换提示 |
| `app/java/.../AdbClient.java` | App 内自实现 adb 协议客户端（无线 ADB 模式） |
| `app/java/.../KeepAliveService.java` | 前台服务 + `PARTIAL_WAKE_LOCK`，退桌面后仍可被工具驱动 |
| `app/java/.../Permissions.java` | 初始化时批量申请运行时权限 + 特殊权限引导 |
| `app/res/` | `drawable/`（含浮层 `ic_gear.xml`）、`layout/activity_main.xml`、`values/`、`xml/`（无障碍、输入法、网络安全配置） |
| `app/nodeapp/` | 打包进 APK 的 Node 程序（`bootstrap.mjs` + `dist/` + `public/`） |
| `toolchain/` | 离线工具链（aapt2 / d8 / zipalign / apksigner / android.jar / JDK / NDK） |
| `out/` | 构建产物（APK） |

## 构建

前置：Node ≥ 20（构建机）、JDK、Android build-tools、Android NDK（仅首次编 JNI 时需要）。

```powershell
# 1) 编 native 桥（改了 bridge.cpp 才需要）
.\build-jni.ps1

# 2) 一键构建 APK（会自动 npm run build 上游并同步 dist/public）
node build.mjs

# 3) 安装
adb install -r -d out\ContinuousAgent-2.0.1.apk
```

`build.mjs` 会做四件容易漏的事，改动时别绕开它：
1. 从上游 `C:\...\ContinuousAgent` 跑 `npm run build`，并**额外拷贝 `dist/shared`**（客户端产物目录结构容易漏）；
2. 对 `dist/server/tips.js` 做 **ICU 兼容改写**（见下文），改动命中次数必须恰为 1，否则报错退出；
3. 组装 `nodeapp.zip` 时把路径分隔符规范成 `/`；
4. 用 `zipalign -p 4` 对齐（`.so` 未对齐会导致加载失败）。

## 运行时环境（NodeRunner 注入）

| 变量 | 值 |
| --- | --- |
| `CONTINUOUS_AGENT_DATA_DIR` | `files/data`（设置、会话索引、审计、插件） |
| `HOME` / `TMPDIR` | `files/home` / `files/tmp` |
| `CA_LOG_DIR` | `files/data`（`node.log` 在此） |
| `PORT` / `HOST` | `7800` / `127.0.0.1` |

工作空间默认 `files/Documents/ContinuousAgentWorkspace`，可在「设置 → 工作空间」改成其他可写目录（如 `/sdcard/Download/CA`，首次写入会弹存储授权）。

## 排障

```powershell
# Node 日志（服务端自己的输出，含启动早期错误）
adb shell run-as com.continuousagent.app tail -n 50 files/data/node.log

# Java 侧日志（解压/启动/就绪）
adb logcat -d -s NodeRunner NodeBridge MainActivity

# 从电脑访问手机上的服务（调试用）
adb forward tcp:17800 tcp:7800
curl http://127.0.0.1:17800/api/state

# 证书/连接都不需要：只监听 127.0.0.1，局域网访问不到
```

常见现象：
- **界面一直转圈、`node.log` 里没有「已启动」** → 多半是解压不完整或 libnode 加载失败，先看 `logcat -s NodeRunner`。
- **`listen EADDRINUSE`** → 曾经 `adb reverse tcp:7800` 过，执行 `adb reverse --remove-all`。
- **页面能开但聊天报 500** → 看 `node.log`；多数是模型配置/网络问题。

## 手机端界面：设置分层、初始化分区与原生浮层齿轮

WebView 里跑的是上游同一套 UI（`src/client/main.ts` + `public/`），手机端只做「窄屏适配 + 一个初始化分区 + 一个原生浮层齿轮」，桌面宽屏不受影响：

### 1) 设置面板：窄屏改多层级列表（≤640px）
- 宽屏（>640px）：仍是「左侧分区 + 右侧字段」双栏。
- 窄屏（≤640px）：进设置只显示**一级分区列表**（账户 / 模型 / 场景 / 安全 …，每行右侧带 `›`），点某一行进**二级页**（只在顶部留「‹ 返回」+ 分区标题，字段列表整宽铺开），返回回一级。
- 状态全在 `main.ts` 的 `activeSection` + 容器上的 `data-view`（`list` / `detail`）+ `applyView()`；CSS 只在 `@media (max-width: 640px)` 内生效。
- `›` 用绝对定位贴右侧垂直居中（`top:50%` + `transform:translateY(-50%)`），不要靠 `line-height` 居中——行内有两行文字时会偏。

### 2) 右上浮层：一个齿轮（原生）
- `activity_main.xml` 里只有一组 `overlayBtns`，内含**一个**齿轮按钮 `settingsBtn`（图标是自绘 vector `res/drawable/ic_gear.xml`），竖直居中贴右。
- 点击不打开原生页面，而是通过 `OverlayBridge` 调网页的 `window.__caOpenSettings()`，直接打开 WebView 里的设置面板（与桌面同一套面板）。
- **原生初始化页已删除**：`InitActivity.java`、`activity_init.xml`、`init_title` 与 Manifest 里的声明全部移除，全项目检索这些名字应当是 0 命中。
- 设置面板打开时网页调 `window.CAOverlay.setOpen(true)`，原生把整组按钮 `setVisibility(INVISIBLE)`（否则齿轮会压在面板上）；关闭时恢复。
- 按钮的 `content-desc` 必须是「设置」（uiautomator 读到的描述要与行为一致，否则辅助功能用户被误导）。

### 3) 「初始化」分区（设置面板第一项）
| 行 | 内容 | 状态徽标 |
| --- | --- | --- |
| 无障碍服务 | 读 UI 树 / 点按 / 输入，跳系统设置 | 未开启 / 已开启 |
| 屏幕读取 | MediaProjection 截图授权 | 未授权 / 已授权 |
| 应用权限 | 运行时权限批量申请 + 全盘存储特殊权限引导 | 已全部授予 / 部分缺失 |
| 输入法 | 切到 App 内置的无界面输入法 | 未启用 / 已启用未选中 |
| 无线 ADB | 本机 adb 通道（需电脑先 `adb tcpip 5555`） | 未检测 / 已接通 |
| 运行位置 | 内置引擎（App 内 Node）/ 外部服务（局域网 URL） | 本机运行 / 外部 |
| 诊断 | 桥 `/status` 与关键状态 | 实时 |
| 刷新状态 | 重新拉一次上述状态 | — |

- 数据来源：原生 `OverlayBridge.initState()` 返回快照 JSON；点击任一行走 `initAction(what)`；原生侧状态变化后用 `evaluateJavascript` 调网页的 `window.__caInitRefresh()` 回刷。
- 该分区与欢迎向导共用同一套 `initState` / `initAction`，改了任一侧都要回归另一侧。

### 4) 欢迎向导（安卓多两步）
- 桌面 8 步；安卓在末尾追加「无障碍服务」「无线 ADB」两步，共 **10** 步。
- 每步两个按钮：「去开启」（跳系统设置）与「暂不启用」（只在前端置位，不写盘），下方实时显示当前状态。
- 从系统设置返回时监听 `visibilitychange` / `pageshow` 重取状态，否则状态会一直停在「未开启」。

### 5) 两种控制模式的区别（当前实现边界）
| | 无障碍模式 | 无线 ADB 模式 |
| --- | --- | --- |
| 通道 | `AccessibilityService`（`CAAccessibilityService`） | adb 协议客户端 `AdbClient`（CNXN → AUTH 签名 → OPEN → WRTE） |
| 能力 | UI 树读取、按节点点击、全局按键、文本输入 | `input` / `screencap` / `uiautomator` / `dumpsys`，统一走 `adb_shell` 工具 |
| 启用方式 | 设置 → 无障碍 → 开服务开关（ColorOS 拒绝 adb 改 secure settings，只能手动） | 电脑上执行一次 `adb tcpip 5555`；**本机 Android 10 无无线调试配对 UI** |
| 当前状态 | 可用（`/status` 的 `accessibility:true`） | **已接通真 adbd 并实机验证**：`adb tcpip 5555` 后 `/adb/status` 返回 `ok:true,authorized:true`，`/adb/shell?cmd=` 真执行（回显 / 写读文件 / `getprop` 取机型均通过） |

> 为什么 App 不自动执行 `adb tcpip`：切到 tcpip 后 USB 通道与既有 `adb forward` 会一起断，若电脑连不回来，手机上没路恢复（只能重启手机）。所以这一步留给用户在电脑上决定。
>
> App 用自己的密钥（私有目录 `adbkey.pk8`，2048 位 RSA），不读电脑上的 `~/.android/adbkey`。该密钥公钥一旦进了设备 `/data/misc/adb/adb_keys`（首次弹「允许 USB 调试」点允许即写入），之后握手全走签名分支、静默通过；重装 App 不会丢这个文件（`adb install -r` 保留 `files/`）。
>
> **签名算法是关键（实测坑）**：adbd 侧验证的是 `RSA_verify(NID_sha1, token, 20, sig)`，即把 20 字节 token 当作**已经算好的 SHA-1 摘要**，签名内容必须是 `PKCS#1 v1.5(DigestInfo(SHA1) ‖ token)`。Java 若用 `Signature("SHA1withRSA").update(token).sign()`，会对 token **再哈希一次**（变成 `DigestInfo ‖ SHA1(token)`），adbd 永远验不过（表现为静默拒绝/反复弹窗）。正确做法是直接用 `RSAPrivateKey` 的 `(n,d)` 做原始 RSA 私钥运算（`BigInteger.modPow`），逐字节等价于 adb 的 `RSA_sign(NID_sha1, token, 20)`。
>
> 自检接口：`GET 127.0.0.1:7801/adb/status`（真握手探测）、`GET /adb/shell?cmd=…`。探测结果**缓存 15 秒**，且「已在探测中」时直接回缓存、不叠加建连 —— 早期缓存窗口极短、每次探测还要多连重连，会把手机 adbd 压垮，表现为 `adb devices` 掉成 `offline`、PC 侧 `adb shell` 卡死。

### 6) 网页 ↔ 原生的桥（`CAOverlay`）
设置面板全屏时会盖住浮层按钮、压住右上角关闭按钮，所以 `MainActivity` 给 WebView 注册了 `CAOverlay` 接口（方法必须写在 `OverlayBridge` 内部类里：写进 `MainActivity` 本身时 JS 侧取不到、也不报错）：
- `setOpen(true/false)`：面板开合时同步浮层可见性；
- `initState()`：返回初始化分区所需的快照 JSON；
- `initAction(what)`：初始化分区每一行的点击分发；
- `inputFocused()`：输入框获得焦点或被点按时上报 → 若当前是 App 内置输入法就弹一次系统输入法选择器（否则用户打不出字）。

### 7) 内置输入法（`CaImeService`）
- 目的：给 agent 一条「只依赖输入法、不依赖无障碍」的写字通道。桥路由 `POST 127.0.0.1:7801/ime`（body = 纯文本 UTF-8），返回 `mode`：`ime-commit` / `no-connection` / `ime-not-current`。
- 连续两次 commit 之间必须先重新点一下输入框：InputConnection 会失效，第二次仍回 `ok:true` 但文本不会追加。
- 设备把本 App 输入法设为当前时，点输入框**不会弹可见键盘**（无界面输入法的必然结果）；用户要手打需在「设置 → 初始化 → 输入法」切回系统输入法。
- 曾经的坑：`onCreateInputView` 返回裸 `View` 时，其 `onMeasure` 在 `AT_MOST` 下直接取父给的整屏尺寸 → 输入法窗口占满全屏，而 Activity 是 `adjustResize`，WebView 高度被压成 0（表现为「点输入框整屏黑屏」）。修法是重写 `onMeasure` 固定 1px 高，并让 `onEvaluateFullscreenMode()` 返回 `false`。

## 与上游的差异（移植补丁）

上游仓库：`C:\Users\abstudio\Documents\ContinuousAgent`。Android 版在以下位置做了改动：

1. **`src/server/paths.ts`（上游，通用修复）**：`isInsideWorkspace` 现在把 target 与 workspace **两侧都归一到真实路径**（`realPathish`：存在则 realpath，不存在则解析最近已存在祖先再拼回）。原因：Android 上 `/data/user/0` 与 `/data/data` 是同一目录的两条路径，只对一侧做 realpath 会让前缀比较必然失败，表现为「工作记录路径不在工作空间内」——手机上 `update_work_record` 完全不可用。
2. **`dist/server/tips.js` 的 ICU 改写（构建期，非源码）**：nodejs-mobile 的 libnode **未编译 ICU**，`/[\s\p{P}\p{S}]+/gu` 会在**模块加载时**抛 `SyntaxError: Invalid or unexpected token`，整个服务起不来。构建脚本把它改写成等价的逐字符判断。
3. **`app/nodeapp/package.json` = `{"type":"module"}`**：否则 Node 18 会把 `.js` 当 CommonJS，`import` 语法报错。
4. **`NodeRunner` 解压路径规范化**：Java 的 `ZipEntry` 在 Windows 上可能给出反斜杠，Linux 下会变成扁平文件名（`dist\server\index.js`），导致 `ERR_MODULE_NOT_FOUND`。
5. **`tsconfig.client.json` 的 `target` 为 ES2019**（上游仓库内）：手机 WebView 是 Chrome 77，按 ES2022 编出的可选链会让整个前端 `SyntaxError`、直接白屏。
6. **`repeat-guard.ts` 的 `EXEMPT_BY_PLATFORM`**（上游仓库内）：安卓端 `screenshot` 不进熔断滑窗（前后对比本来就要连拍多次），Windows 排除集为空、行为不变。
7. **工具清单按平台裁剪**（上游仓库内）：`buildToolCatalog(platform)` 在安卓剔掉 `ocr`/剪贴板/`powershell`/`start_program`、保留 `ui_snapshot`/`app_list`/`adb_shell`，并把桌面语义的工具描述换成手机语义；`STATIC_SYSTEM_PROMPT` 一个字节未改，以保住前缀缓存。

## Android 上的能力边界

**可用**：多轮 agent 循环、流式输出、思考区、工具卡片、成本统计、会话管理、工作记录/笔记、历史检索、多模型、8 语种界面、`web_fetch`、文件类工具（`read_file`/`write_file`/`edit_file`/`apply_patch`/`search_files`/`list_directory`）、`exec_command`（走 `/system/bin/sh -lc`，命令限 toybox）、子会话与多会话并发、插件、访问密码与多因子登录。

**手机专属能力**（工具名与桌面一致，或仅安卓可见）：
- `screenshot` / `screenshot_background`：MediaProjection 抓屏（都走同一路，不激活窗口）；
- `mouse_click` / `mouse_drag` / `long_press` / `scroll` / `key_press` / `type_text`：无障碍节点动作与手势，`long_press` 优先 `ACTION_LONG_CLICK`、命中不到才退回长按手势；
- `ui_snapshot`：直接读系统控件树（文字 / 类名 / bounds / 可点击中心点），手机上看界面优先用它，比 OCR 与看图猜坐标都准；
- `app_list`：列出应用名与包名，避免猜包名；`launch_app` 支持包名或模糊应用名；
- `adb_shell`：走 App 内 `AdbClient`（无线 ADB 模式，需电脑先 `adb tcpip 5555`）执行 shell；
- `screenshot` 不受重复调用熔断约束（前后对比常要连拍），其它工具照旧。

**不可用（会给出明确文案）**：
- `ocr`、`clipboard_read` / `clipboard_write`、`powershell` / `start_program` —— 这些是 Windows 专属，安卓工具清单里直接不出现（`buildToolCatalog('android')` 51 个 vs Windows 53 个）。剪贴板还多一层限制：Android 10+ 只有前台 App 能读剪贴板，且没有可申请的运行时权限。
- `exec_command` 可用的命令仅限 Android 自带 toybox（无 `git`/`python`/`npm`/`curl`）；需要更强的 shell 环境可以另装 Termux 并把工作空间指到共享目录。

**已知限制**：
- MediaProjection 是**一次性令牌**：进程被杀、重装 APK、重启手机后都要重新授权（入口在「设置 → 初始化 → 屏幕读取」）。
- `FLAG_SECURE` 界面截不到内容（黑屏）；屏幕旋转后虚拟显示尺寸不跟随，需重新授权。
- 手机 WebView 只有 **Chrome 77**：客户端必须编到 ES2019（`tsconfig.client.json` 的 target），临时探针脚本也不能用 `?.` / `??`。
- 无障碍服务只能手动在系统设置里开（ColorOS 拒绝 adb 改 secure settings）；重装 APK 后常被系统移出已启用列表，需要再开一次。
- 内置输入法与系统输入法**互斥**：同一时间只能有一个当前输入法，切走后 `/ime` 通道回 `ime-not-current`。
- libnode 无 ICU：设置密码链路里的 `normalize('NFKC')` 与带 locale 的 `localeCompare` 行为退化（不报错，只是不做完整规范化）。
- Node 进程与 App 同生共死：Node 侧未捕获异常会带走整个 App（日志已落 `node.log`）。
- 单实例：服务固定 7800 端口，重复启动会因端口占用失败。
- 首启需等约 3~8 秒（解压 + Node 启动），期间界面显示启动遮罩。

## 卸载与数据

数据都在 App 私有目录（`files/`），卸载即清空。想保留会话与工作空间内容，先把 `files/Documents/ContinuousAgentWorkspace` 导出：

```powershell
adb exec-out run-as com.continuousagent.app tar -cf - files/Documents/ContinuousAgentWorkspace > ws.tar
```
