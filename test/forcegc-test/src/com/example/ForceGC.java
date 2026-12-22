package com.example;

/**
 * 基于 openjdk8u292 深度定制的 GC JNI 接口的 Java 封装。
 *
 * 底层对应 libjvm.so 中新增导出的三个符号：
 *   JVM_ForceCompaction()   —— 强制压缩（STW Full GC，CMS 下本次必然压缩）
 *   JVM_ForceClearSoftRefs()—— 强制清软引用（STW Full GC，无视内存余量全清 SoftReference）
 *   JVM_ForceConcurrentGC() —— 并发 GC（触发 CMS/G1 并发回收周期，几乎无长停顿）
 *
 * 这三个接口都绕过 -XX:+DisableExplicitGC（运维受控入口，不是业务乱调 System.gc）。
 *
 * 绑定方式：本类 native 方法由 libforcegc_test.so 实现，该动态库内部通过
 * dlsym(RTLD_DEFAULT, "JVM_ForceCompaction") 等直接调用 libjvm.so 导出的符号。
 * 好处：完全不需要修改 JDK 标准库（不用动 java.lang.Runtime / sun.misc.Unsafe），
 * 只要换了带定制代码的 libjvm.so 即可生效。
 */
public final class ForceGC {

    static {
        System.loadLibrary("forcegc_test");//so文件需要在/usr/lib/中
    }

    private ForceGC() {
    }

    /**
     * 场景1：强制压缩。
     *
     * 用法：监控到老年代碎片率过高、最大连续空闲块不足时，在业务低峰期调用。
     * CMS 下本次 Full GC 必然执行 Mark-Sweep-Compact（无视
     * UseCMSCompactAtFullCollection / CMSFullGCsBeforeCompaction）；
     * Serial/Parallel/G1 的 Full GC 天然就是压缩型，直接全量 Full GC。
     *
     * 停顿：STW，且 CMS 压缩是单线程，老年代大时停顿可达秒级——务必低峰调用。
     *
     * @return true 表示已发起一次带压缩的 Full GC
     */
    public static native boolean forceCompaction();

    /**
     * 场景2：强制清软引用。
     *
     * 用法：服务下线切流后、发布前、缩容前调用，一次性清空 SoftReference 缓存，
     * 最大化释放内存。普通 System.gc() 在内存充足时不会清软引用，本接口会。
     *
     * 停顿：STW Full GC。注意 CMS 下默认 CMSCompactWhenClearAllSoftRefs=true，
     * 清软引用的这次 Full GC 同时会压缩——对"干净收尾"反而是好事。
     *
     * @return true 表示已发起一次清软引用的 Full GC
     */
    public static native boolean forceClearSoftRefs();

    /**
     * 场景3：并发 GC。
     *
     * 用法：日常低峰期例行规整，不想有长停顿时调用。
     * CMS 下触发一轮并发 Mark-Sweep 周期（等价于单次生效的
     * -XX:+ExplicitGCInvokesConcurrent）；G1 下触发并发标记周期。
     * 业务线程全程基本无感，只有 initial-mark / remark 两个短 safepoint。
     *
     * 注意：CMS 并发周期只回收、不压缩，碎片不会消失；需要消除碎片用场景1。
     *
     * @return true 表示已发起并发回收周期；Serial/Parallel 收集器无并发模式，返回 false
     */
    public static native boolean forceConcurrentGC();
}
