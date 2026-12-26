import com.example.TenantContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * openjdk8u292 多租户内存硬隔离（TLAB / G1 / CMS）测试程序。
 *
 * 本程序用测试代码模拟“tomcat + 租户框架 + openjdk”三方协同方案：
 *   - TenantExecutor   == Tomcat：每个租户一个线程池，请求进入时把执行线程
 *                         绑定到租户（对应 StandardContext.invoke 的绑定动作）；
 *   - TenantContainer  == 租户框架（ali-jvm Tenant 框架）：应用的增删、配额、
 *                         占用查询与线程绑定，最终通过 JNI 落到 libjvm.so 的
 *                         六个导出接口上；
 *   - libjvm.so        == OpenJDK：多租户硬隔离的真正实现（TLAB 隔离、
 *                         G1 region 记账、CMS 字节记账 + 配额检查）。
 *
 * 验证点（与参考实现文档一一对应）：
 *   S1 租户配额硬隔离     —— 租户内分配受配额限制，超配额 OOM；默认租户不受影响
 *   S2 大对象配额        —— 大对象（G1 humongous / CMS 老年代大块）同样受配额约束
 *   S3 运行时调整配额    —— 扩容后租户可继续分配
 *   S4 租户删除          —— 删除后占用查询返回 -1、已绑定线程被自动解绑、
 *                          再绑定被拒绝
 *   S5 GC 回收后的记账   —— G1：region 回收归还计数；CMS：Full GC 冲销账目
 *
 * 说明：G1 下 1MB 字节数组（1MB + 16B 对象头）会跨越 2 个 region，
 * 因此 S1 用 24MB 存活内存（24 数组 * 2 region = 48 region）作为“配额内”
 * 的基线，确保超配额部分必然触发 OOM。
 *
 * 运行方式见同目录 run.sh（G1 与 CMS 两种收集器各跑一遍）。
 */
public class TenantIsolationMain {

    private static final AtomicInteger PASS = new AtomicInteger(0);
    private static final AtomicInteger FAIL = new AtomicInteger(0);

    private static void log(String fmt, Object... args) {
        System.out.println(String.format(fmt, args));
    }

    private static void check(boolean cond, String name, String detail) {
        if (cond) {
            PASS.incrementAndGet();
            log("  [PASS] %s", name);
        } else {
            FAIL.incrementAndGet();
            log("  [FAIL] %s —— %s", name, detail);
        }
    }

    /**
     * 模拟 Tomcat 的租户执行器：每个租户一个线程池，任务执行前绑定租户
     * （StandardContext.invoke），执行后解绑（防止线程复用时上下文漂移，
     * 对应参考文档中“任务执行前二次校验”的诉求）。
     */
    static class TenantExecutor {
        private final int tenantId;
        private final ExecutorService pool = Executors.newFixedThreadPool(2);

        TenantExecutor(int tenantId) {
            this.tenantId = tenantId;
        }

        <T> Future<T> submit(final Callable<T> task) {
            return pool.submit(new Callable<T>() {
                public T call() throws Exception {
                    if (!TenantContainer.setThreadTenantContext(tenantId)) {
                        throw new IllegalStateException("bind tenant " + tenantId + " failed");
                    }
                    try {
                        return task.call();
                    } finally {
                        TenantContainer.setThreadTenantContext(0); // 解绑回默认租户
                    }
                }
            });
        }

        void shutdown() {
            pool.shutdown();
        }
    }

    /** 在租户线程内分配 mb 兆字节并保持存活（1MB 一块，G1 下每块跨 2 个 region）。 */
    private static List<byte[]> allocateAndHold(int mb) {
        List<byte[]> list = new ArrayList<byte[]>();
        for (int i = 0; i < mb; i++) {
            list.add(new byte[1024 * 1024]); // 1MB 一块
        }
        return list;
    }

    public static void main(String[] args) throws Exception {
        System.out.println(System.getProperty("java.library.path"));

        log("== JVM 信息 ==");
        log("java.version = %s", System.getProperty("java.version"));
        log("vm.name      = %s", System.getProperty("java.vm.name"));
        Runtime rt = Runtime.getRuntime();
        log("heap.max     = %d MB", rt.maxMemory() / 1024 / 1024);

        // ============ S1 租户配额硬隔离（默认租户不受影响） ============
        log("%n== S1 租户配额硬隔离 ==");
        final int tenantA = TenantContainer.addTenant(64L * 1024 * 1024); // 配额 64MB
        check(tenantA > 0, "S1-1 创建租户A(64MB)", "addTenant 返回 " + tenantA);

        TenantExecutor execA = new TenantExecutor(tenantA);
        // 租户 A 的“业务请求”：持有 16MB 存活内存（配额内）。
        // 为什么不用更大的存活量：G1 下每个 1MB 数组跨 2 个 region，
        // 加上 TLAB 换租户产生的 region 损耗，太接近配额会让基线分配
        // 本身触发 OOM，无法区分“基线”与“超额”两个阶段。
        final CountDownLatch holdDone = new CountDownLatch(1);
        Future<List<byte[]>> fHold = execA.submit(new Callable<List<byte[]>>() {
            public List<byte[]> call() throws Exception {
                List<byte[]> hold = allocateAndHold(16);
                long occupied = TenantContainer.getTenantOccupiedMemory(tenantA);
                log("  租户A 持有 16MB 后占用 = %d MB", occupied / 1024 / 1024);
                holdDone.countDown();
                Thread.sleep(2000); // 保持存活，让主线程观察
                return hold;
            }
        });
        holdDone.await();
        Thread.sleep(500); // 让分配充分完成
        long occA = TenantContainer.getTenantOccupiedMemory(tenantA);
        log("  租户A 占用 = %d MB（配额 64MB）", occA / 1024 / 1024);

        // 线程绑定状态可见：租户 A 的执行线程在任务内已绑定
        // 为什么把绑定检查放在超额分配之前：超额分配会把租户 A 的账目
        // 推到配额上限，之后任何绑定租户 A 的线程都会立刻 OOM，无法再
        // 观察绑定状态。
        Future<Integer> fCtx = execA.submit(new Callable<Integer>() {
            public Integer call() throws Exception {
                return Integer.valueOf(TenantContainer.getThreadTenantContext());
            }
        });
        check(fCtx.get().intValue() == tenantA, "S1-4 请求线程已绑定租户A", "getThreadTenantContext 不匹配");
        check(TenantContainer.getThreadTenantContext() == 0, "S1-5 主线程处于默认租户", "主线程被误绑定");

        // 主线程（默认租户）分配 48MB：不受任何租户配额限制
        try {
            List<byte[]> def = allocateAndHold(48);
            check(true, "S1-3 默认租户分配 48MB 成功", "");
            def.clear();
        } catch (OutOfMemoryError e) {
            check(false, "S1-3 默认租户分配 48MB 成功", "默认租户被误伤：" + e);
        }

        // 租户 A 再分配 64MB：16MB 基线 + 64MB > 64MB 配额，必须被拒绝（OOM）
        Future<Boolean> fOver = execA.submit(new Callable<Boolean>() {
            public Boolean call() throws Exception {
                try {
                    allocateAndHold(64);
                    return Boolean.FALSE; // 没 OOM，说明配额失效
                } catch (OutOfMemoryError e) {
                    return Boolean.TRUE;  // 预期：配额拒绝
                }
            }
        });
        check(fOver.get().booleanValue(), "S1-2 租户A 超配额分配被拒绝(OOM)",
                "租户A 超额分配未被拦截，硬隔离失效");

        fHold.get(); // 让持有任务结束，16MB 变为垃圾
        execA.shutdown();

        // ============ S2 大对象配额（G1 humongous / CMS 老年代大块） ============
        log("%n== S2 大对象配额 ==");
        final int tenantB = TenantContainer.addTenant(16L * 1024 * 1024); // 配额 16MB
        check(tenantB > 0, "S2-1 创建租户B(16MB)", "addTenant 返回 " + tenantB);
        TenantExecutor execB = new TenantExecutor(tenantB);
        Future<Boolean> fBigOk = execB.submit(new Callable<Boolean>() {
            public Boolean call() throws Exception {
                byte[] big = new byte[10 * 1024 * 1024]; // 10MB 大对象（G1 下 10 个 region）
                return Boolean.valueOf(big != null);
            }
        });
        check(fBigOk.get().booleanValue(), "S2-2 租户B 分配 10MB 大对象成功", "10MB 分配失败");
        Future<Boolean> fBigOom = execB.submit(new Callable<Boolean>() {
            public Boolean call() throws Exception {
                try {
                    byte[] big = new byte[10 * 1024 * 1024]; // 再要 10MB：10+10>16
                    return Boolean.FALSE;
                } catch (OutOfMemoryError e) {
                    return Boolean.TRUE;
                }
            }
        });
        check(fBigOom.get().booleanValue(), "S2-3 租户B 第二个 10MB 大对象被拒绝(OOM)",
                "大对象绕过了配额检查");

        // ============ S3 运行时调整配额（扩容） ============
        log("%n== S3 运行时调整配额 ==");
        boolean setOk = TenantContainer.setTenantHeapLimit(tenantB, 32L * 1024 * 1024);
        check(setOk, "S3-1 租户B 配额扩容到 32MB", "setTenantHeapLimit 返回 false");
        Future<Boolean> fBig2 = execB.submit(new Callable<Boolean>() {
            public Boolean call() throws Exception {
                byte[] big = new byte[10 * 1024 * 1024]; // 扩容后 10MB 可分配
                return Boolean.valueOf(big != null);
            }
        });
        check(fBig2.get().booleanValue(), "S3-2 扩容后租户B 再分配 10MB 成功", "扩容未生效");

        // ============ S4 租户删除 ============
        log("%n== S4 租户删除 ==");
        // 先让一个执行线程绑定租户B 并“挂住”（模拟长请求），删除时它应被自动解绑
        final CountDownLatch bound = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Future<Integer> fSticky = execB.submit(new Callable<Integer>() {
            public Integer call() throws Exception {
                int ctxBefore = TenantContainer.getThreadTenantContext();
                bound.countDown();
                release.await(10, TimeUnit.SECONDS);
                return Integer.valueOf(TenantContainer.getThreadTenantContext()); // 删除后应为 0
            }
        });
        bound.await();
        boolean delOk = TenantContainer.deleteTenant(tenantB);
        check(delOk, "S4-1 删除租户B", "deleteTenant 返回 false");
        check(TenantContainer.getTenantOccupiedMemory(tenantB) == -1, "S4-2 删除后占用查询返回 -1",
                "已删除租户仍可查询");
        release.countDown();
        check(fSticky.get().intValue() == 0, "S4-3 删除后已绑定线程被自动解绑",
                "线程仍绑定已删除租户");
        check(!TenantContainer.setThreadTenantContext(tenantB), "S4-4 再绑定已删除租户被拒绝",
                "绑定已删除租户竟然成功");
        execB.shutdown();

        // ============ S5 GC 回收后的记账 ============
        log("%n== S5 GC 回收后的记账 ==");
        long occABefore = TenantContainer.getTenantOccupiedMemory(tenantA);
        System.gc(); // Full GC：租户A 的 16MB 垃圾应被回收并归还记账
        Thread.sleep(500);
        long occAAfter = TenantContainer.getTenantOccupiedMemory(tenantA);
        log("  租户A 占用：GC 前 %d MB -> GC 后 %d MB",
                occABefore / 1024 / 1024, occAAfter / 1024 / 1024);
        // G1：region 回收归还计数；CMS：Full GC 冲销账目。都应收敛到很小。
        check(occAAfter < occABefore, "S5-1 GC 后租户A 占用显著下降",
                "occABefore=" + occABefore + ", occAAfter=" + occAAfter);

        // 收尾：删除租户A
        check(TenantContainer.deleteTenant(tenantA), "S5-2 删除租户A 收尾", "deleteTenant 失败");

        log("%n== 完成：PASS=%d FAIL=%d ==", PASS.get(), FAIL.get());
        if (FAIL.get() > 0) {
            System.exit(1);
        }
    }
}
