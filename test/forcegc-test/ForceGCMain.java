import com.example.ForceGC;

import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * openjdk8u292 GC 深度定制 JNI 接口测试程序。
 *
 * 三个场景依次演示：
 *   场景3  JVM_ForceConcurrentGC  —— 并发 GC，低峰例行规整（几乎无感）
 *   场景2  JVM_ForceClearSoftRefs —— 强制清软引用，下线/发布/缩容前收尾
 *   场景1  JVM_ForceCompaction    —— 强制压缩，消除老年代碎片，防高峰晋升失败
 *
 * 运行方式见同目录 run.sh，要点：
 *   - 使用重新构建的 libjvm.so（内含三个新增 JVM_* 导出符号）
 *   - -XX:+UseConcMarkSweepGC -XX:-UseCMSCompactAtFullCollection
 *     让"只有 forceCompaction 会压缩"的对比更明显
 *   - -XX:+DisableExplicitGC -XX:+PrintGCDetails -XX:+PrintGCCause
 *     日志中可看到：System.gc() 被拦截（无日志行），而三个 JNI 接口的 GC
 *     分别带 "JNI Force Full GC" / "JNI Force Full GC (Clear Soft Refs)" /
 *     "JNI Force Concurrent GC" 的 cause；forceCompaction 的 Full GC 还会
 *     打印 "[JNI Force Compaction] ..." 提示本次做了压缩。
 */
public class ForceGCMain {

    private static void log(String fmt, Object... args) {
        System.out.println(String.format(fmt, args));
    }

    // 制造指定量的可回收垃圾（老年代晋升用）
    private static void allocateGarbage(int mb) {
        List<byte[]> garbage = new ArrayList<byte[]>();
        final int chunk = 1024 * 1024; // 1MB
        for (int i = 0; i < mb; i++) {
            garbage.add(new byte[chunk]);
        }
        // 立即丢弃，等待回收
        log("  已制造 %d MB 垃圾", mb);
    }

    // 制造老年代碎片：一半大对象存活、一半死亡（隔位释放），
    // 使老年代空闲内存呈"筛子"状
    private static List<byte[]> makeFragmentation(int mb) {
        List<byte[]> live = new ArrayList<byte[]>();
        final int chunk = 256 * 1024; // 256KB
        final int count = (mb * 1024 * 1024) / chunk;
        for (int i = 0; i < count; i++) {
            if (i % 2 == 0) {
                live.add(new byte[chunk]);        // 存活
            } else {
                @SuppressWarnings("unused")
                byte[] dead = new byte[chunk];    // 分配后立刻变成垃圾
            }
        }
        // 先把存活对象压进老年代（先 Full GC 一下，让它们晋升）
        System.gc(); // 若开了 DisableExplicitGC 这里会被忽略，无妨
        log("  已构造 %d 个 256KB 对象，其中一半为死亡碎片", count);
        return live;
    }

    // 观察世界是否在长时间停顿：后台线程持续计数，测试窗口内计数增量越大
    // 说明业务线程运行越顺畅
    private static class PauseProbe {
        private final AtomicLong counter = new AtomicLong(0);
        private volatile boolean running = true;
        private Thread t;

        PauseProbe start() {
            t = new Thread(new Runnable() {
                public void run() {
                    while (running) {
                        counter.incrementAndGet();
                        Thread.yield();
                    }
                }
            }, "pause-probe");
            t.setDaemon(true);
            t.start();
            return this;
        }

        long stop() {
            running = false;
            try {
                t.join(1000);
            } catch (InterruptedException ignored) {
            }
            return counter.get();
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println(System.getProperty("java.library.path"));//注意so文件路径要放到usr/lib中，否则找不到
        //so文件操作
        //1.sudo cp libforcegc_test.so /usr/lib/-拷贝到usr/lib
        //2.sudo ldconfig-刷新缓存
        //3.ldconfig -p | grep forcegc_test-验证你的库是否在库中了


        log("== JVM 信息 ==");
        log("java.version  = %s", System.getProperty("java.version"));
        log("vm.name       = %s", System.getProperty("java.vm.name"));
        Runtime rt = Runtime.getRuntime();
        log("heap.max      = %d MB", rt.maxMemory() / 1024 / 1024);
        log("heap.used     = %d MB", rt.totalMemory() / 1024 / 1024);

        // ================= 场景3：并发 GC（低峰例行规整） =================
        log("%n== 场景3：JVM_ForceConcurrentGC（并发回收，几乎无感） ==");
        allocateGarbage(64);              // 制造一批待回收对象
        PauseProbe probe3 = new PauseProbe().start();
        long t0 = System.currentTimeMillis();
        boolean ok = ForceGC.forceConcurrentGC();
        long elapsed = System.currentTimeMillis() - t0;
        long ticks = probe3.stop();
        log("  forceConcurrentGC() -> %s, 墙钟 %d ms, 期间业务线程计数 %d 次",
                ok, elapsed, ticks);

        // ================= 场景2：强制清软引用 =================
        log("%n== 场景2：JVM_ForceClearSoftRefs（清软引用收尾） ==");
        SoftReference<byte[]> soft = new SoftReference<byte[]>(new byte[16 * 1024 * 1024]);
        System.gc(); // 普通 Full GC：内存充足，软引用应存活（DisableExplicitGC 下会被忽略）
        log("  普通 System.gc() 后软引用: %s",
                soft.get() != null ? "存活（预期：软引用受保护）" : "被清除（说明内存紧张或 System.gc 未生效）");
        ok = ForceGC.forceClearSoftRefs();
        log("  forceClearSoftRefs() -> %s, 之后软引用: %s",
                ok, soft.get() != null ? "仍存活（意外）" : "已清除（预期：全部软引用被强制清理）");

        // ================= 场景1：强制压缩 =================
        log("%n== 场景1：JVM_ForceCompaction（消除老年代碎片） ==");
        List<byte[]> live = makeFragmentation(64); // 老年代碎片化
        log("  压缩前: used=%d MB, free=%d MB",
                (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024,
                rt.freeMemory() / 1024 / 1024);
        long t1 = System.currentTimeMillis();
        ok = ForceGC.forceCompaction();
        log("  forceCompaction() -> %s, 本次 Full GC 墙钟 %d ms（STW，低峰期可接受）",
                ok, System.currentTimeMillis() - t1);
        log("  压缩后: used=%d MB, free=%d MB（空闲块已被合并为连续大块）",
                (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024,
                rt.freeMemory() / 1024 / 1024);
        // 试着分配一个大对象：碎片被压平后更容易成功
        byte[] big = new byte[32 * 1024 * 1024];
        log("  压缩后分配 32MB 大对象: %s", big != null ? "成功" : "失败");
        live.size(); // 保持 live 引用，避免提前回收

        log("%n== 完成 ==");
    }
}
