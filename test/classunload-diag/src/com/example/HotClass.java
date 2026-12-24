package com.example;

/**
 * 类卸载诊断测试的"目标类"。
 *
 * 为什么这个类必须由独立的 FileClassLoader 从磁盘加载，而不能放在
 * 测试的 classpath 中：测试要模拟 OSGi Bundle 的类由独立的
 * BundleClassLoader 加载，只有这样才能观察"该 ClassLoader 卸载后
 * 其类元数据是否被 JVM 回收"。若在 classpath 中，HotClass 会被
 * AppClassLoader 加载，而 AppClassLoader 永不卸载，测试无意义。
 *
 * 静态字段 BLOB（1MB）让该类的元数据/镜像在 Metaspace 中占可观的
 * 空间，配合 -XX:+TraceClassLoaderUnloadingDiag 可以观察卸载时
 * "unloading N classes" 的监控输出。
 */
public class HotClass {

    /** 静态大对象：让镜像与元数据体积显著，便于观察卸载效果 */
    public static byte[] BLOB = new byte[1 << 20];

    /** 场景 2b 用：本类自身的静态字段持有外部对象（可选泄漏点） */
    public static Object LEAK;

    /** 实例字段：被线程/实例引用时构成泄漏链的一环 */
    public byte[] payload = new byte[64 * 1024];

    public String tag() {
        return "HotClass(loaded by " + getClass().getClassLoader() + ")";
    }
}
