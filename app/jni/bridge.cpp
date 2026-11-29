// ContinuousAgent Android JNI 桥：把 nodejs-mobile 的 libnode.so 暴露给 Java。
//
// libnode.so 只导出 C++ 符号 `node::Start(int, char**)`（mangled _ZN4node5StartEiPPc），
// 没有 node_start、没有 JNI 入口 —— 所以必须自带这一层。
//
// 刻意不 include <node.h>：node.h 会拉进整套 v8 头并逼出 libc++ 依赖，而 libnode.so 自己
// 已经链接了 libc++_shared.so。这里只手动声明那一个符号，编译产物只依赖 libnode.so/libc/log，
// 不会出现两套 libc++ 混用。

#include <jni.h>

#include <android/log.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

namespace node {
// 与 libnode.so 的导出符号 _ZN4node5StartEiPPc 对应
extern int Start(int argc, char* argv[]);
}

#define LOG_TAG "CABridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" {

// 在 node::Start 之前调用，Node 启动时 process.env 里就会带上这些值。
JNIEXPORT void JNICALL
Java_com_continuousagent_app_NodeBridge_setEnv(JNIEnv* env, jclass clazz, jstring key, jstring value) {
  (void) clazz;
  if (key == NULL) return;
  const char* k = env->GetStringUTFChars(key, NULL);
  const char* v = (value == NULL) ? "" : env->GetStringUTFChars(value, NULL);
  if (k != NULL) {
    setenv(k, v == NULL ? "" : v, 1);
    LOGI("setEnv %s=%s", k, v == NULL ? "" : v);
  }
  if (k != NULL) env->ReleaseStringUTFChars(key, k);
  if (v != NULL) env->ReleaseStringUTFChars(value, v);
}

// 阻塞调用：Node 的事件循环会一直跑到退出。
JNIEXPORT jint JNICALL
Java_com_continuousagent_app_NodeBridge_runNode(JNIEnv* env, jclass clazz, jobjectArray args,
                                                jstring workDir) {
  (void) clazz;
  if (workDir != NULL) {
    const char* wd = env->GetStringUTFChars(workDir, NULL);
    if (wd != NULL) {
      if (chdir(wd) == 0) {
        LOGI("cwd -> %s", wd);
      } else {
        LOGE("chdir failed: %s", wd);
      }
      env->ReleaseStringUTFChars(workDir, wd);
    }
  }

  const jsize argc = (args == NULL) ? 0 : env->GetArrayLength(args);
  char** argv = (char**) calloc((size_t) argc + 1, sizeof(char*));
  if (argv == NULL) {
    LOGE("calloc failed for argc=%d", (int) argc);
    return -1;
  }

  for (jsize i = 0; i < argc; i++) {
    jstring item = (jstring) env->GetObjectArrayElement(args, i);
    if (item == NULL) {
      argv[i] = strdup("");
      continue;
    }
    const char* c = env->GetStringUTFChars(item, NULL);
    argv[i] = strdup(c == NULL ? "" : c);
    if (c != NULL) env->ReleaseStringUTFChars(item, c);
    env->DeleteLocalRef(item);
  }
  argv[argc] = NULL;

  LOGI("node::Start argc=%d argv0=%s", (int) argc, argc > 0 ? argv[0] : "");
  const int rc = node::Start((int) argc, argv);
  LOGI("node::Start returned %d", rc);

  for (jsize i = 0; i < argc; i++) free(argv[i]);
  free(argv);
  return rc;
}

// 探针：Java 侧可用它确认桥已加载（不必启 Node）。
JNIEXPORT jint JNICALL
Java_com_continuousagent_app_NodeBridge_bridgeVersion(JNIEnv* env, jclass clazz) {
  (void) env;
  (void) clazz;
  return 2;
}

}  // extern "C"
