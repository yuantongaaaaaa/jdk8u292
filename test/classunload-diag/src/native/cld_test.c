/*
 * libcld_test.so
 *
 * com.example.CLDDiag 的 JNI 实现：通过 dlsym 从进程内已加载的
 * libjvm.so 中解析定制导出的三个 JVM_* 符号并直接调用
 * （与 forcegc-test 相同的模式，不经过 Java native 方法命名约定）。
 *
 * 编译（见 run.sh）：
 *   gcc -shared -fPIC -O2 -I$JAVA_HOME/include -I$JAVA_HOME/include/linux \
 *       src/native/cld_test.c -o libcld_test.so -ldl
 *
 * 为什么走 dlsym 而不是标准的 Java_xxx 命名映射：三个 JVM_* 接口是
 * 从 libjvm.so 显式导出的诊断入口（与 JVM_ForceCompaction 同一风格），
 * 测试同时验证了 mapfile 符号导出是否生效——若未正确导出，这里
 * dlsym 失败并给出明确提示。
 */
#define _GNU_SOURCE /* RTLD_DEFAULT */
#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>

typedef jint    (*jvm_survival_fn)(JNIEnv*, jclass, jobject, jboolean);
typedef jint    (*jvm_reasons_fn)(JNIEnv*, jclass, jobject);
typedef jstring (*jvm_chain_fn)(JNIEnv*, jclass, jobject, jint);

/* libjvm.so 一定已经加载进进程，RTLD_DEFAULT 即可查到其导出符号 */
static void* resolve_jvm_symbol(const char* name) {
    void* sym = dlsym(RTLD_DEFAULT, name);
    if (sym == NULL) {
        fprintf(stderr, "cld_test: cannot resolve %s from libjvm.so: %s\n"
                        "  (确认你使用的是带类卸载诊断代码重新构建的 libjvm.so)\n",
                name, dlerror());
    }
    return sym;
}

/* 功能一：存活检测 */
JNIEXPORT jint JNICALL
Java_com_example_CLDDiag_survivalCheck(JNIEnv* env, jclass cls,
                                       jobject loaderOrRef, jboolean fullgc) {
    jvm_survival_fn fn =
        (jvm_survival_fn) resolve_jvm_symbol("JVM_ClassLoaderSurvivalCheck");
    if (fn == NULL) return -1;
    return fn(env, cls, loaderOrRef, fullgc);
}

/* 功能二：卸载失败原因归类 */
JNIEXPORT jint JNICALL
Java_com_example_CLDDiag_unloadReasons(JNIEnv* env, jclass cls,
                                       jobject loaderOrRef) {
    jvm_reasons_fn fn =
        (jvm_reasons_fn) resolve_jvm_symbol("JVM_ClassLoaderUnloadReasons");
    if (fn == NULL) return -1;
    return fn(env, cls, loaderOrRef);
}

/* 功能三：完整引用链分析 */
JNIEXPORT jstring JNICALL
Java_com_example_CLDDiag_referenceChain(JNIEnv* env, jclass cls,
                                        jobject loaderOrRef, jint maxDepth) {
    jvm_chain_fn fn =
        (jvm_chain_fn) resolve_jvm_symbol("JVM_ClassLoaderReferenceChain");
    if (fn == NULL) return NULL;
    return fn(env, cls, loaderOrRef, maxDepth);
}

/* ---------------- 测试辅助：模拟 JNI 全局引用泄漏 ---------------- */

static jobject g_held = NULL; /* 泄漏的全局引用 */

JNIEXPORT void JNICALL
Java_com_example_CLDDiag_holdGlobalRef(JNIEnv* env, jclass cls, jobject o) {
    if (g_held != NULL) {
        (*env)->DeleteGlobalRef(env, g_held);
    }
    g_held = (*env)->NewGlobalRef(env, o); /* 泄漏点：永不被释放的全局引用 */
}

JNIEXPORT void JNICALL
Java_com_example_CLDDiag_releaseGlobalRef(JNIEnv* env, jclass cls) {
    if (g_held != NULL) {
        (*env)->DeleteGlobalRef(env, g_held);
        g_held = NULL;
    }
}
