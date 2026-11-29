package com.continuousagent.app;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.Charset;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;

/**
 * 手机内的 adb 协议客户端：直连本机 adbd（127.0.0.1:5555）执行 shell。
 *
 * <p>为什么要自己实现协议：Android 10 上 adbd 是唯一能拿到 shell 身份的通道，
 * 有了它才能做 {@code input tap/swipe/text}、{@code screencap}、{@code uiautomator dump}
 * 这些无障碍之外的原生动件。App 进程自身的 uid 没有 INJECT_EVENTS，跑不了这些命令。
 *
 * <p>握手流程（与 adb 官方 host 端一致）：
 * CNXN → adbd 回 AUTH(TOKEN) → 我用 RSA 私钥签 token 发 AUTH(SIGNATURE) →
 * adbd 认这把钥匙就直接回 CNXN；不认就再发 TOKEN，我改发 AUTH(RSAPUBLICKEY)，
 * 用户在手机弹窗里点「允许」后 adbd 回 CNXN。
 *
 * <p>密钥是本 App 自己生成并存在私有目录里的（不读取电脑上的 ~/.android/adbkey），
 * 所以手机弹窗只需授权一次，之后每次握手都走签名分支。
 */
public final class AdbClient {

    private static final String TAG = "CAAdb";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /** adbd 的 TCP 端口（adb tcpip 5555 之后才监听）。 */
    public static final int PORT = 5555;

    private static final int A_CNXN = 0x4e584e43; // "CNXN"
    private static final int A_AUTH = 0x48545541; // "AUTH"
    private static final int A_OPEN = 0x4e45504f; // "OPEN"
    private static final int A_OKAY = 0x59414b4f; // "OKAY"
    private static final int A_CLSE = 0x45534c43; // "CLSE"
    private static final int A_WRTE = 0x45545257; // "WRTE"
    private static final int A_STLS = 0x534c5453; // "STLS"

    private static final int A_VERSION = 0x01000001;
    private static final int MAX_DATA = 4096;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;

    private static Context appCtx;
    private static String lastError = "";
    private static boolean authorized = false;
    private static long statusAt = 0;
    /** 正在探测中：并发 /adb/status 不要叠加建连（会打爆 adbd 连接池）。 */
    private static boolean probing = false;
    private static boolean listening = false;
    private static int nextLocalId = 1;

    private AdbClient() {
    }

    public static synchronized void init(Context ctx) {
        if (ctx != null) {
            appCtx = ctx.getApplicationContext();
        }
    }

    // ---------------- 状态 ----------------

    public static synchronized boolean isAuthorized() {
        return authorized;
    }

    public static synchronized boolean isListening() {
        return listening;
    }

    public static synchronized String lastError() {
        return lastError;
    }

    /**
     * 探一次通道：先看 5555 是否在监听，再真握手。
     *
     * @param maxAgeMs 缓存时间；探测要建连+签名，别每次 UI 刷新都跑一遍
     */
    public static void probe(long maxAgeMs) {
        synchronized (AdbClient.class) {
            if (statusAt != 0 && System.currentTimeMillis() - statusAt < maxAgeMs) {
                return;
            }
            if (probing) {
                // 已经有一轮在跑：直接回缓存，绝不再建连（否则并发请求会把 adbd
                // 的连接池压垮，连 PC 的 adb 都拿不到响应）
                return;
            }
            probing = true;
            statusAt = System.currentTimeMillis();
        }
        // 握手放在锁外：一次慢握手（首次授权最长 30s 等用户点弹窗）绝不能把高频的
        // /status 查询和 /adb/status 一起卡死（旧实现全部 synchronized 在同一把类锁上）。
        try {
            boolean lst = tcpListening();
            boolean auth = false;
            String err = "";
            if (!lst) {
                err = "adbd 没在 127.0.0.1:" + PORT + " 监听：先在电脑上执行 adb tcpip " + PORT;
            } else {
                try {
                    handshakeOnly();
                    auth = true;
                } catch (Throwable t) {
                    err = String.valueOf(t.getMessage() == null ? t : t.getMessage());
                }
            }
            synchronized (AdbClient.class) {
                listening = lst;
                authorized = auth;
                lastError = err;
            }
        } finally {
            synchronized (AdbClient.class) {
                probing = false;
            }
        }
    }

    /** 清掉缓存，强制下一次 probe 真连一次（用户点「重新握手」时用）。 */
    public static synchronized void invalidate() {
        statusAt = 0;
    }

    /** 状态 JSON（给 Node 侧的 /adb/status 用）：会真探一次（带 4s 缓存）。 */
    public static String statusJson() {
        probe(15000);
        synchronized (AdbClient.class) {
            return buildStatusJson();
        }
    }

    /** 只读缓存状态：给被高频调用的 /status 用，绝不建连。 */
    public static String statusJsonCached() {
        synchronized (AdbClient.class) {
            return buildStatusJson();
        }
    }

    private static String buildStatusJson() {
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"ok\":").append(authorized);
        sb.append(",\"listening\":").append(listening);
        sb.append(",\"authorized\":").append(authorized);
        sb.append(",\"port\":").append(PORT);
        if (!authorized && lastError != null && lastError.length() > 0) {
            sb.append(",\"error\":");
            NativeApi.appendJsonStringStatic(sb, lastError);
        }
        sb.append('}');
        return sb.toString();
    }

    private static boolean tcpListening() {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 600);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------- 对外能力 ----------------

    /** 执行一条 shell 命令，返回合并后的 stdout/stderr。 */
    public static String shell(String cmd, long timeoutMs) throws IOException {
        if (cmd == null || cmd.trim().length() == 0) {
            throw new IOException("命令为空");
        }
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 1500);
            s.setTcpNoDelay(true);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            if (!handshake(s, in, out, false)) {
                throw new IOException("ADB 未授权：请先在手机上允许 USB 调试");
            }
            synchronized (AdbClient.class) {
                if (nextLocalId >= 0x7FFFFFF0) {
                    nextLocalId = 1;
                }
            }
            int localId;
            synchronized (AdbClient.class) {
                localId = nextLocalId++;
            }
            String svc = cmd.startsWith("shell:") ? cmd : ("shell:" + cmd);
            writePacket(out, A_OPEN, localId, 0, (svc + "\u0000").getBytes(UTF8), true);

            ByteArrayOutputStream buf = new ByteArrayOutputStream(1024);
            long deadline = System.currentTimeMillis() + Math.max(1000, timeoutMs);
            int remoteId = 0;
            boolean opened = false;
            while (true) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    buf.write(("\n[超时 " + timeoutMs + "ms，命令可能仍在跑]").getBytes(UTF8));
                    break;
                }
                s.setSoTimeout((int) Math.min(left, 5000));
                int[] h;
                try {
                    h = readHeader(in);
                } catch (java.net.SocketTimeoutException te) {
                    // 命令暂无输出：不是错误，继续等（总时长由 deadline 控制）
                    continue;
                }
                if (h == null) {
                    break;
                }
                int command = h[0];
                int arg0 = h[1];
                int dataLength = h[3];
                if (command == A_OKAY) {
                    if (arg0 > 0) {
                        remoteId = arg0;
                    }
                    opened = true;
                    continue;
                }
                if (command == A_WRTE) {
                    byte[] data = readData(in, dataLength);
                    if (data.length > 0) {
                        buf.write(data, 0, data.length);
                    }
                    if (arg0 > 0) {
                        remoteId = arg0;
                    }
                    if (remoteId > 0) {
                        writePacket(out, A_OKAY, localId, remoteId, new byte[0], false);
                    }
                    continue;
                }
                if (command == A_CLSE) {
                    if (arg0 > 0) {
                        remoteId = arg0;
                    }
                    break;
                }
                if (command == A_CNXN) {
                    continue;
                }
                // 其它控制包：把负载读掉，避免错帧
                if (dataLength > 0) {
                    readData(in, dataLength);
                }
            }
            if (!opened && buf.size() == 0) {
                throw new IOException("adbd 没有接受 shell 请求（可能未授权或服务被禁用）");
            }
            // 礼貌关闭：通知对端流结束（失败也无妨）
            try {
                if (remoteId > 0) {
                    writePacket(out, A_CLSE, localId, remoteId, new byte[0], false);
                }
            } catch (Throwable ignored) {
            }
            return buf.toString("UTF-8");
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------- 握手 ----------------

    /**
     * 探一次授权：先静默试（已授权时一条连接就拿到 CNXN），失败才走交互式
     * （发公钥触发手机弹窗并等用户点「允许」），最后重连几次——ColorOS 的 adbd
     * 在用户确认后并不会把 CNXN 回给原来那条连接，只能靠新连接拿到。
     */
    private static void handshakeOnly() throws IOException {
        if (tryHandshake(false)) {
            return;
        }
        if (tryHandshake(true)) {
            return;
        }
        // 只重连两轮：用户点「允许」后 ColorOS 的 adbd 不会把 CNXN 回给原连接，
        // 只能新连一次看；但每多一条连接都会占 adbd 一个 transport，连多了会把
        // 整个 adbd 压垮（实测会把 PC 的 adb 也拖成 offline）
        for (int i = 0; i < 2; i++) {
            try {
                Thread.sleep(1200);
            } catch (InterruptedException ignored) {
            }
            if (tryHandshake(false)) {
                return;
            }
        }
        throw new IOException("ADB 未授权：请在手机上点「允许」（点完会自动重试）");
    }

    private static boolean tryHandshake(boolean allowPrompt) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", PORT), 1500);
            s.setTcpNoDelay(true);
            return handshake(s, s.getInputStream(), s.getOutputStream(), allowPrompt);
        } catch (Throwable t) {
            Log.i(TAG, "hs: fail " + t);
            return false;
        } finally {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------- 握手 ----------------

    /**
     * 返回 true = 已授权（收到 CNXN(device)），false = 未授权或超时。
     *
     * @param allowPrompt true 时允许在签名被拒后申请公钥，并等用户点「允许」
     */
    private static boolean handshake(Socket s, InputStream in, OutputStream out, boolean allowPrompt)
            throws IOException {
        s.setSoTimeout(allowPrompt ? 6000 : 2500);
        writePacket(out, A_CNXN, A_VERSION, MAX_DATA, "host::\u0000".getBytes(UTF8), true);
        Log.i(TAG, "hs: send CNXN allowPrompt=" + allowPrompt);
        int tokenRounds = 0;
        boolean sentPubKey = false;
        long deadline = System.currentTimeMillis() + 30000;
        while (true) {
            int[] h;
            try {
                h = readHeader(in);
            } catch (java.net.SocketTimeoutException te) {
                // 发过公钥后安静等用户点「允许」。绝不在这里重发 CNXN：
                // 实测 adbd 收到重复 CNXN 会把 transport 重置为 offline 并重新
                // send_auth_request，连已授权状态一起丢。
                if (allowPrompt && sentPubKey && System.currentTimeMillis() < deadline) {
                    continue;
                }
                Log.i(TAG, "hs: read timeout");
                return false;
            }
            if (h == null) {
                return false;
            }
            int command = h[0];
            int arg0 = h[1];
            int dataLength = h[3];
            Log.i(TAG, "hs: recv cmd=0x" + Integer.toHexString(command) + " arg0=" + arg0 + " len=" + dataLength);
            if (command == A_CNXN) {
                if (dataLength > 0) {
                    readData(in, dataLength);
                }
                Log.i(TAG, "hs: CNXN ok, authorized");
                return true;
            }
            if (command == A_AUTH) {
                if (arg0 == AUTH_TOKEN) {
                    byte[] token = readData(in, dataLength);
                    tokenRounds++;
                    if (sentPubKey) {
                        // 申请过公钥后，后续 TOKEN 都是 adbd 对「签名被拒」的重试，
                        // 官方 host 同样忽略；再签名只会形成无限循环。
                        continue;
                    }
                    if (!allowPrompt && tokenRounds > 2) {
                        // 静默模式（/adb/status 探活、shell 前置握手）：adbd 连续拒签说明
                        // 未授权，必须果断放弃。绝不能在静默模式下无限重签——实测会一直签到
                        // round 360+，让 /adb/status 与 /adb/shell 永久挂死（HTTP 20s 都等不到）。
                        // 放弃后 handshakeOnly 会转到 allowPrompt=true 那条路去触发授权弹窗。
                        Log.i(TAG, "hs: silent rejected, give up at round=" + tokenRounds);
                        return false;
                    }
                    if (allowPrompt && tokenRounds >= 2) {
                        sentPubKey = true;
                        byte[] pkPayload;
                        try {
                            pkPayload = publicKeyPayload();
                        } catch (Throwable t) {
                            throw new IOException("无法生成 ADB 公钥：" + t);
                        }
                        writePacket(out, A_AUTH, AUTH_RSAPUBLICKEY, 0, pkPayload, false);
                        Log.i(TAG, "hs: sent public key, waiting for user confirm");
                        s.setSoTimeout(6000);
                    } else {
                        byte[] sig;
                        try {
                            sig = signToken(token);
                        } catch (Throwable t) {
                            throw new IOException("签名失败：" + t);
                        }
                        Log.i(TAG, "hs: sent signature round=" + tokenRounds);
                        writePacket(out, A_AUTH, AUTH_SIGNATURE, 0, sig, false);
                    }
                    continue;
                }
                if (dataLength > 0) {
                    readData(in, dataLength);
                }
                continue;
            }
            if (command == A_STLS) {
                throw new IOException("adbd 要求 TLS（本机 adbd 开启了加密传输）");
            }
            if (dataLength > 0) {
                readData(in, dataLength);
            }
        }
    }

    /**
     * 签 adbd 发来的 20 字节 token。
     *
     * <p>关键：adbd 侧是 {@code RSA_verify(NID_sha1, token, 20, sig)}，把 token
     * 当作「已经算好的 SHA-1 摘要」，签名内容应是
     * {@code PKCS#1 v1.5(DigestInfo(SHA1) || token)}。
     *
     * <p>绝不能用 {@code Signature.getInstance("SHA1withRSA")}：那会对 token 再
     * 哈希一次，变成 {@code DigestInfo || SHA1(token)}，adbd 永远验不过（实测三轮
     * 静默拒绝）。这里直接用 BigInteger 做原始 RSA 私钥运算，逐字节等价于 adb 官方
     * {@code RSA_sign(NID_sha1, token, 20)}。
     */
    private static byte[] signToken(byte[] token) throws Exception {
        PrivateKey pk = privateKey();
        if (!(pk instanceof java.security.interfaces.RSAPrivateKey)) {
            throw new IOException("adb 私钥不是 RSA 私钥，无法签名");
        }
        java.security.interfaces.RSAPrivateKey rk = (java.security.interfaces.RSAPrivateKey) pk;
        BigInteger n = rk.getModulus();
        BigInteger d = rk.getPrivateExponent();
        if (n == null || d == null) {
            throw new IOException("无法取得 RSA 私钥分量");
        }
        // SHA-1 DigestInfo 前缀：30 21 30 09 06 05 2b 0e 03 02 1a 05 00 04 14
        byte[] digestInfo = new byte[]{0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
                0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};
        int tLen = digestInfo.length + token.length;   // 15 + 20 = 35
        int k = (n.bitLength() + 7) / 8;                // 2048 位 = 256
        if (k < tLen + 11) {
            throw new IOException("RSA 密钥长度不足");
        }
        // EM = 00 01 FF…FF 00 || DigestInfo || token
        byte[] em = new byte[k];
        em[0] = 0x00;
        em[1] = 0x01;
        int ffLen = k - 3 - tLen;
        for (int i = 0; i < ffLen; i++) {
            em[2 + i] = (byte) 0xff;
        }
        em[2 + ffLen] = 0x00;
        System.arraycopy(digestInfo, 0, em, 3 + ffLen, digestInfo.length);
        System.arraycopy(token, 0, em, 3 + ffLen + digestInfo.length, token.length);
        // s = EM^d mod n，结果右对齐到 k 字节
        BigInteger s = new BigInteger(1, em).modPow(d, n);
        byte[] out = new byte[k];
        byte[] sb = s.toByteArray();
        int copy = Math.min(sb.length, k);
        System.arraycopy(sb, sb.length - copy, out, k - copy, copy);
        return out;
    }

    private static PrivateKey cachedKey;
    private static BigInteger cachedN;
    private static BigInteger cachedE;

    /**
     * 加载（或首次生成）adb 私钥，并同时备好公钥分量 n/e。
     * 部分 Android 实现把 PKCS#8 写盘时会裁掉 CRT 参数（p/q/dp/dq/qi），
     * 读回来只是 RSAPrivateKey，所以这里不依赖 RSAPrivateCrtKey，改为直接从 DER 取 n/e。
     */
    private static synchronized PrivateKey privateKey() throws Exception {
        if (cachedKey != null) {
            return cachedKey;
        }
        File f = new File(appCtx.getFilesDir(), "adbkey.pk8");
        if (f.exists()) {
            byte[] raw = readAll(f);
            try {
                PrivateKey k = KeyFactory.getInstance("RSA")
                        .generatePrivate(new PKCS8EncodedKeySpec(raw));
                BigInteger[] ne = extractPublicNumbers(raw);
                if (ne == null && k instanceof RSAPrivateCrtKey) {
                    RSAPrivateCrtKey c = (RSAPrivateCrtKey) k;
                    ne = new BigInteger[]{c.getModulus(), c.getPublicExponent()};
                }
                if (ne == null) {
                    throw new IOException("adbkey.pk8 里找不到公钥分量");
                }
                cachedKey = k;
                cachedN = ne[0];
                cachedE = ne[1];
                return cachedKey;
            } catch (Throwable t) {
                Log.w(TAG, "adbkey.pk8 不可用，重新生成", t);
                cachedKey = null;
                cachedN = null;
                cachedE = null;
                f.delete();
            }
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair kp = gen.generateKeyPair();
        FileOutputStream fo = new FileOutputStream(f);
        try {
            fo.write(kp.getPrivate().getEncoded());
        } finally {
            fo.close();
        }
        cachedKey = kp.getPrivate();
        // 生成时直接从公钥取分量，最可靠（不依赖私钥编码里是否带 CRT 参数）
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        cachedN = pub.getModulus();
        cachedE = pub.getPublicExponent();
        Log.i(TAG, "已生成 adb 密钥：" + f.getAbsolutePath());
        return cachedKey;
    }

    /**
     * 直接从 PKCS#8 DER 取 RSAPrivateKey 的 n/e（跳过 version 与 AlgorithmIdentifier）。
     * 解析失败返回 null，交给调用方兜底。
     */
    private static BigInteger[] extractPublicNumbers(byte[] der) {
        try {
            int[] p = {0};
            if ((der[p[0]] & 0xFF) != 0x30) return null;
            p[0]++;
            derLength(der, p);
            skipTlv(der, p);                     // version
            skipTlv(der, p);                     // AlgorithmIdentifier
            if ((der[p[0]] & 0xFF) != 0x04) return null;
            p[0]++;
            derLength(der, p);                   // OCTET STRING，内容即 RSAPrivateKey
            if ((der[p[0]] & 0xFF) != 0x30) return null;
            p[0]++;
            derLength(der, p);
            skipTlv(der, p);                     // version
            BigInteger n = readDerInt(der, p);
            BigInteger e = readDerInt(der, p);
            if (n == null || e == null || n.signum() <= 0 || e.signum() <= 0) return null;
            return new BigInteger[]{n, e};
        } catch (Throwable t) {
            return null;
        }
    }

    private static int derLength(byte[] b, int[] p) {
        int v = b[p[0]++] & 0xFF;
        if (v < 0x80) return v;
        int cnt = v & 0x7F;
        int len = 0;
        for (int i = 0; i < cnt; i++) {
            len = (len << 8) | (b[p[0]++] & 0xFF);
        }
        return len;
    }

    private static void skipTlv(byte[] b, int[] p) {
        p[0]++;                     // tag
        int len = derLength(b, p);
        p[0] += len;
    }

    private static BigInteger readDerInt(byte[] b, int[] p) {
        if ((b[p[0]] & 0xFF) != 0x02) return null;
        p[0]++;
        int len = derLength(b, p);
        byte[] v = new byte[len];
        System.arraycopy(b, p[0], v, 0, len);
        p[0] += len;
        return new BigInteger(v);
    }

    /**
     * adb 的 AUTH(RSAPUBLICKEY) 负载：base64(mincrypt 公钥结构) + 空格 + 标识。
     * 结构（小端）：len = 密钥位数/32（2048 位 = 64）| n0inv | n[256B LE] | rr[256B LE] | exponent，共 524 字节。
     */
    private static byte[] publicKeyPayload() throws Exception {
        privateKey();
        BigInteger n = cachedN;
        BigInteger e = cachedE;
        if (n == null || e == null) {
            throw new IOException("无法取得 ADB 公钥分量");
        }
        byte[] struct = new byte[524];
        putInt(struct, 0, n.bitLength() / 32);
        BigInteger two32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = n.modInverse(two32).negate().mod(two32);
        putInt(struct, 4, n0inv.intValue());
        byte[] nBytes = leFixed(n, 256);
        System.arraycopy(nBytes, 0, struct, 8, 256);
        byte[] rr = leFixed(BigInteger.ONE.shiftLeft(4096).mod(n), 256);
        System.arraycopy(rr, 0, struct, 264, 256);
        putInt(struct, 520, e.intValue());
        String b64 = Base64.encodeToString(struct, Base64.NO_WRAP);
        return (b64 + " ContinuousAgent@Android\u0000").getBytes(UTF8);
    }

    /** BigInteger → 定长小端字节。 */
    private static byte[] leFixed(BigInteger v, int size) {
        byte[] out = new byte[size];
        byte[] be = v.toByteArray(); // 大端补码
        int n = Math.min(be.length, size);
        for (int i = 0; i < n; i++) {
            out[i] = be[be.length - 1 - i];
        }
        return out;
    }

    // ---------------- 协议底层 ----------------

    private static void putInt(byte[] buf, int off, int v) {
        buf[off] = (byte) (v & 0xFF);
        buf[off + 1] = (byte) ((v >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((v >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static int getInt(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
                | ((buf[off + 2] & 0xFF) << 16) | ((buf[off + 3] & 0xFF) << 24);
    }

    private static void writePacket(OutputStream out, int command, int arg0, int arg1,
                                   byte[] data, boolean checksum) throws IOException {
        byte[] payload = data == null ? new byte[0] : data;
        int sum = 0;
        if (checksum) {
            for (int i = 0; i < payload.length; i++) {
                sum += (payload[i] & 0xFF);
            }
        }
        byte[] head = new byte[24];
        putInt(head, 0, command);
        putInt(head, 4, arg0);
        putInt(head, 8, arg1);
        putInt(head, 12, payload.length);
        putInt(head, 16, sum);
        putInt(head, 20, command ^ 0xFFFFFFFF);
        out.write(head);
        if (payload.length > 0) {
            out.write(payload);
        }
        out.flush();
    }

    /** 读一个 24 字节头，返回 [command, arg0, arg1, dataLength, checksum]；EOF 返回 null。 */
    private static int[] readHeader(InputStream in) throws IOException {
        byte[] h = new byte[24];
        int read = 0;
        while (read < 24) {
            int r = in.read(h, read, 24 - read);
            if (r <= 0) {
                if (read == 0) {
                    return null;
                }
                throw new IOException("adb 包头被截断");
            }
            read += r;
        }
        int command = getInt(h, 0);
        int magic = getInt(h, 20);
        if ((command ^ 0xFFFFFFFF) != magic) {
            throw new IOException("adb 包头校验失败（magic 不匹配）");
        }
        return new int[]{command, getInt(h, 4), getInt(h, 8), getInt(h, 12), getInt(h, 16)};
    }

    private static byte[] readData(InputStream in, int length) throws IOException {
        if (length <= 0) {
            return new byte[0];
        }
        byte[] buf = new byte[length];
        int read = 0;
        while (read < length) {
            int r = in.read(buf, read, length - read);
            if (r <= 0) {
                throw new IOException("adb 数据被截断");
            }
            read += r;
        }
        return buf;
    }

    private static byte[] readAll(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(64, f.length()));
            byte[] buf = new byte[4096];
            int r;
            while ((r = in.read(buf)) > 0) {
                out.write(buf, 0, r);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }
}
