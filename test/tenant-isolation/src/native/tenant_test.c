/*
 * libtenant_test.so
 *
 * com.example.TenantContainer 的 JNI 实现：通过 dlsym 从已加载的 libjvm.so 中
 * 解析多租户内存硬隔离的六个导出符号（JVM_AddTenant / JVM_DeleteTenant /
 * JVM_SetTenantHeapLimit / JVM_GetTenantOccupiedMemory /
 * JVM_SetThreadTenantContext / JVM_GetThreadTenantContext）并直接调用。
 *
 * 编译（见 run.sh）：
 *   gcc -shared -fPIC -O2 -I$JAVA_HOME/include -I$JAVA_HOME/include/linux \
 *       src/native/tenant_test.c -o libtenant_test.so -ldl
 */
#define _GNU_SOURCE /* RTLD_DEFAULT */
#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>

/* 与 jvm.h 中声明的导出函数签名保持一致 */
typedef jint     (*jvm_add_tenant_fn)              (JNIEnv*, jclass, jlong);
typedef jboolean (*jvm_delete_tenant_fn)           (JNIEnv*, jclass, jint);
typedef jboolean (*jvm_set_tenant_heap_limit_fn)   (JNIEnv*, jclass, jint, jlong);
typedef jlong    (*jvm_get_tenant_occupied_mem_fn) (JNIEnv*, jclass, jint);
typedef jboolean (*jvm_set_thread_tenant_ctx_fn)   (JNIEnv*, jclass, jint);
typedef jint     (*jvm_get_thread_tenant_ctx_fn)   (JNIEnv*, jclass);

/* libjvm.so 一定已经加载进进程，RTLD_DEFAULT 即可查到其导出符号 */
static void* resolve_jvm_symbol(const char* name) {
    void* sym = dlsym(RTLD_DEFAULT, name);
    if (sym == NULL) {
        fprintf(stderr, "tenant_test: cannot resolve %s from libjvm.so: %s\n"
                        "  (确认你使用的是带多租户内存隔离代码重新构建的 libjvm.so)\n",
                name, dlerror());
    }
    return sym;
}

JNIEXPORT jint JNICALL
Java_com_example_TenantContainer_addTenant(JNIEnv* env, jclass cls, jlong heapSizeLimit) {
    jvm_add_tenant_fn fn = (jvm_add_tenant_fn) resolve_jvm_symbol("JVM_AddTenant");
    return fn != NULL ? fn(env, NULL, heapSizeLimit) : -1;
}

JNIEXPORT jboolean JNICALL
Java_com_example_TenantContainer_deleteTenant(JNIEnv* env, jclass cls, jint id) {
    jvm_delete_tenant_fn fn = (jvm_delete_tenant_fn) resolve_jvm_symbol("JVM_DeleteTenant");
    return fn != NULL ? fn(env, NULL, id) : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_example_TenantContainer_setTenantHeapLimit(JNIEnv* env, jclass cls,
                                                    jint id, jlong heapSizeLimit) {
    jvm_set_tenant_heap_limit_fn fn =
        (jvm_set_tenant_heap_limit_fn) resolve_jvm_symbol("JVM_SetTenantHeapLimit");
    return fn != NULL ? fn(env, NULL, id, heapSizeLimit) : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_example_TenantContainer_getTenantOccupiedMemory(JNIEnv* env, jclass cls, jint id) {
    jvm_get_tenant_occupied_mem_fn fn =
        (jvm_get_tenant_occupied_mem_fn) resolve_jvm_symbol("JVM_GetTenantOccupiedMemory");
    return fn != NULL ? fn(env, NULL, id) : -1;
}

JNIEXPORT jboolean JNICALL
Java_com_example_TenantContainer_setThreadTenantContext(JNIEnv* env, jclass cls, jint id) {
    jvm_set_thread_tenant_ctx_fn fn =
        (jvm_set_thread_tenant_ctx_fn) resolve_jvm_symbol("JVM_SetThreadTenantContext");
    return fn != NULL ? fn(env, NULL, id) : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_example_TenantContainer_getThreadTenantContext(JNIEnv* env, jclass cls) {
    jvm_get_thread_tenant_ctx_fn fn =
        (jvm_get_thread_tenant_ctx_fn) resolve_jvm_symbol("JVM_GetThreadTenantContext");
    return fn != NULL ? fn(env, NULL) : -1;
}
