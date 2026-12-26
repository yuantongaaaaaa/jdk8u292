package com.example;

/**
 * 多租户内存硬隔离 JNI 接口的 Java 封装 —— 模拟“租户框架”（ali-jvm Tenant 框架）。
 *
 * 底层对应 libjvm.so 中新增导出的六个符号：
 *   JVM_AddTenant(heap_size_limit)    —— 创建租户（应用部署时调用），返回租户 ID
 *   JVM_DeleteTenant(id)              —— 删除租户（应用卸载时调用）
 *   JVM_SetTenantHeapLimit(id, limit) —— 运行时调整租户内存配额（扩容/缩容）
 *   JVM_GetTenantOccupiedMemory(id)   —— 查询租户当前占用内存（监控/告警）
 *   JVM_SetThreadTenantContext(id)    —— 把当前线程绑定到租户（请求链路调用）
 *   JVM_GetThreadTenantContext()      —— 查询当前线程绑定的租户 ID
 *
 * 绑定方式：本类 native 方法由 libtenant_test.so 实现，该动态库内部通过
 * dlsym(RTLD_DEFAULT, "JVM_AddTenant") 等直接调用 libjvm.so 导出的符号。
 * 好处：完全不需要修改 JDK 标准库，只要换了带定制代码的 libjvm.so 即可生效。
 *
 * 对应参考实现文档中的分层：
 *   本类               == TenantHeapThrottling / TenantLifeCycleListener（Java 层）
 *   TenantExecutor     == Tomcat StandardContext.invoke 绑定租户（见 Main）
 *   libjvm.so 内部     == G1TenantAllocationContext / CmsTenantAllocationContext
 */
public final class TenantContainer {

    static {
        System.loadLibrary("tenant_test"); // so 文件通过 -Djava.library.path 定位
    }

    private TenantContainer() {
    }

    /**
     * 创建租户：应用部署（Tomcat Context 启动）时调用。
     *
     * @param heapSizeLimit 该租户的内存配额（字节）。超过该配额后，
     *                      该租户线程的堆分配将被拒绝（表现为 OOM），
     *                      而其他租户与默认租户不受影响。
     * @return 租户 ID（正整数）；失败（注册表已满/配额非法）返回 -1
     */
    public static native int addTenant(long heapSizeLimit);

    /**
     * 删除租户：应用卸载（Tomcat Context 停止）时调用。
     * 内部在 safepoint 中解绑所有线程、退役 TLAB、摘除 region 标签。
     *
     * @param id 租户 ID
     * @return true 表示删除流程已完成
     */
    public static native boolean deleteTenant(int id);

    /**
     * 运行时调整租户内存配额（应用扩容/缩容）。
     *
     * @return true 表示配额已更新；false 表示租户不存在或配额非法
     */
    public static native boolean setTenantHeapLimit(int id, long heapSizeLimit);

    /**
     * 查询租户当前占用内存（字节）。
     * G1：占用 region 数 * region 大小；CMS：字节记账（GC 后按代冲销）。
     *
     * @return 占用字节数；租户不存在返回 -1
     */
    public static native long getTenantOccupiedMemory(int id);

    /**
     * 把当前线程绑定到租户。
     * 对应 Tomcat 请求链路：StandardContext.invoke 进入应用时绑定，
     * 退出时解绑（id=0）。切换时自动退役当前 TLAB，保证 TLAB 不跨租户。
     *
     * @param id 租户 ID；<= 0 表示解绑回默认租户
     * @return true 表示切换成功；false 表示目标租户不存在
     */
    public static native boolean setThreadTenantContext(int id);

    /**
     * 查询当前线程绑定的租户 ID（0 = 默认租户/未绑定）。
     */
    public static native int getThreadTenantContext();
}
