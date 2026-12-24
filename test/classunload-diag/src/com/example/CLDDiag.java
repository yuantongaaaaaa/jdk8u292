package com.example;

/**
 * 类卸载诊断三接口的 JNI 声明。
 *
 * 实现见 src/native/cld_test.c：通过 dlsym 从进程内已加载的
 * libjvm.so 中解析定制导出的三个 JVM_* 符号并直接调用
 * （与 forcegc-test 相同的模式）。
 *
 * 调用约定（重要）：
 *   survivalCheck / unloadReasons / referenceChain 的参数允许传
 *   ClassLoader 对象本身，也允许传 java.lang.ref.WeakReference
 *   （推荐）。为什么推荐 WeakReference：Java 调用栈帧的局部变量
 *   也是 GC Root，直接传 loader 强引用会让功能一的 Full GC 判定
 *   永远 ALIVE、并让功能二误报 THREAD 类别。正确用法是：
 *       WeakReference<ClassLoader> ref = new WeakReference<>(loader);
 *       loader = null;                    // 释放强引用
 *       survivalCheck(ref, true);         // 只传弱引用包装
 */
public class CLDDiag {

    static {
        System.loadLibrary("cld_test");
    }

    /** 功能一：存活检测。0=UNREACHABLE 1=ALIVE -1=NOT_FOUND */
    public static native int survivalCheck(Object loaderOrWeakRef, boolean triggerFullGC);

    /** 功能二：卸载失败原因归类，返回原因位图 */
    public static native int unloadReasons(Object loaderOrWeakRef);

    /** 功能三：完整引用链分析，返回引用链文本 */
    public static native String referenceChain(Object loaderOrWeakRef, int maxDepth);

    /** 测试辅助：native 侧用 NewGlobalRef 持有对象（模拟 JNI 泄漏） */
    public static native void holdGlobalRef(Object o);

    /** 测试辅助：释放 native 侧的全局引用 */
    public static native void releaseGlobalRef();

    /* ------------------ 原因位图（与 jvm.h 保持一致） ------------------ */
    public static final int REASON_NONE             = 0;
    public static final int REASON_ALIVE_INSTANCE   = 1 << 0;
    public static final int REASON_OTHER_CLD        = 1 << 1;
    public static final int REASON_THREAD           = 1 << 2;
    public static final int REASON_JNI_GLOBAL       = 1 << 3;
    public static final int REASON_STATIC_FIELD     = 1 << 4;
    public static final int REASON_JVM_INTERNAL     = 1 << 5;

    /* ------------------ 存活检测返回值 ------------------ */
    public static final int UNREACHABLE = 0;
    public static final int ALIVE       = 1;
    public static final int NOT_FOUND   = -1;

    public static String reasonsToString(int reasons) {
        if (reasons == NOT_FOUND) {
            return "NOT_FOUND";
        }
        if (reasons == REASON_NONE) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        if ((reasons & REASON_ALIVE_INSTANCE) != 0) sb.append("ALIVE_INSTANCE ");
        if ((reasons & REASON_OTHER_CLD)      != 0) sb.append("OTHER_CLD ");
        if ((reasons & REASON_THREAD)         != 0) sb.append("THREAD ");
        if ((reasons & REASON_JNI_GLOBAL)     != 0) sb.append("JNI_GLOBAL ");
        if ((reasons & REASON_STATIC_FIELD)   != 0) sb.append("STATIC_FIELD ");
        if ((reasons & REASON_JVM_INTERNAL)   != 0) sb.append("JVM_INTERNAL ");
        return sb.toString().trim();
    }

    public static String survivalToString(int s) {
        switch (s) {
            case UNREACHABLE: return "UNREACHABLE";
            case ALIVE:       return "ALIVE";
            case NOT_FOUND:   return "NOT_FOUND";
            default:          return "?(" + s + ")";
        }
    }
}
