package com.continuousagent.app;

/**
 * libnode.so（nodejs-mobile 运行时）+ libca_node.so（我们自编的 JNI 桥）的 Java 门面。
 *
 * 只做两件事：按正确顺序加载原生库、声明 native 方法。
 * 加载顺序不能颠倒 —— libca_node.so 依赖 libnode.so 里的 node::Start，先加载 libnode 更稳。
 */
public final class NodeBridge {

    private static volatile boolean loaded = false;
    private static volatile String loadError = "";

    static {
        try {
            System.loadLibrary("node");
            System.loadLibrary("ca_node");
            loaded = true;
        } catch (Throwable t) {
            loadError = String.valueOf(t);
            loaded = false;
        }
    }

    private NodeBridge() {
    }

    public static boolean loaded() {
        return loaded;
    }

    public static String loadError() {
        return loadError;
    }

    /** 在 node::Start 之前调用，Node 侧 process.env 即带上该值。 */
    public static native void setEnv(String key, String value);

    /** 阻塞：在调用线程里跑 Node，直到脚本结束/退出。 */
    public static native int runNode(String[] argv, String workDir);

    /** 探针：确认桥已正确加载（不启 Node）。 */
    public static native int bridgeVersion();
}
