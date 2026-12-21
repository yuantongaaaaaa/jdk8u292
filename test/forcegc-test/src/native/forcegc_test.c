/*
 * libforcegc_test.so
 *
 * com.example.ForceGC 的 JNI 实现：通过 dlsym 从已加载的 libjvm.so 中
 * 解析定制导出的 JVM_ForceCompaction / JVM_ForceClearSoftRefs /
 * JVM_ForceConcurrentGC 符号并直接调用。
 *
 * 编译（见 run.sh）：
 *   gcc -shared -fPIC -O2 -I$JAVA_HOME/include -I$JAVA_HOME/include/linux \
 *       src/native/forcegc_test.c -o libforcegc_test.so -ldl
 */
#define _GNU_SOURCE /* RTLD_DEFAULT */
#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>

typedef jboolean (*jvm_force_compaction_fn)(void);
typedef jboolean (*jvm_force_clear_soft_refs_fn)(void);
typedef jboolean (*jvm_force_concurrent_gc_fn)(void);

/* libjvm.so 一定已经加载进进程，RTLD_DEFAULT 即可查到其导出符号 */
static void* resolve_jvm_symbol(const char* name) {
    void* sym = dlsym(RTLD_DEFAULT, name);
    if (sym == NULL) {
        fprintf(stderr, "forcegc_test: cannot resolve %s from libjvm.so: %s\n"
                        "  (确认你使用的是带 GC 定制代码重新构建的 libjvm.so)\n",
                name, dlerror());
    }
    return sym;
}

JNIEXPORT jboolean JNICALL
Java_com_example_ForceGC_forceCompaction(JNIEnv* env, jclass cls) {
    jvm_force_compaction_fn fn =
        (jvm_force_compaction_fn) resolve_jvm_symbol("JVM_ForceCompaction");
    return fn != NULL ? fn() : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_example_ForceGC_forceClearSoftRefs(JNIEnv* env, jclass cls) {
    jvm_force_clear_soft_refs_fn fn =
        (jvm_force_clear_soft_refs_fn) resolve_jvm_symbol("JVM_ForceClearSoftRefs");
    return fn != NULL ? fn() : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_example_ForceGC_forceConcurrentGC(JNIEnv* env, jclass cls) {
    jvm_force_concurrent_gc_fn fn =
        (jvm_force_concurrent_gc_fn) resolve_jvm_symbol("JVM_ForceConcurrentGC");
    return fn != NULL ? fn() : JNI_FALSE;
}
