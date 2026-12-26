import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 堆外内存四级水位 + GC 风暴消除 功能测试（main 测试例子）
 *
 * 【测试原理】
 *   1. 通过 -XX:MaxDirectMemorySize 设置较小的堆外内存配额；
 *   2. 启动 N 个线程并发循环分配 DirectByteBuffer，每个线程只保留最近
 *      keepWindow 个引用，其余交给 Cleaner 回收，人为制造"配额打满 ->
 *      大量线程同时分配失败"的高并发压力场景（这正是线上 GC 风暴的
 *      触发条件：多个线程同时进入 Bits.reserveMemory 失败兜底路径）；
 *   3. 统计 Full GC 次数（GC MXBean 中老年代收集器的 collectionCount）
 *      与分配延迟分布，量化改造效果。
 *
 * 【预期结果】
 *   - 原生 JDK：每个失败线程各自触发 System.gc()，Full GC 次数与失败
 *     轮数成正比，出现 GC 风暴，分配延迟出现几百毫秒级毛刺；
 *   - 改造后 JDK：Full GC 请求被合并，同一时刻最多 1 次，Full GC 次数
 *     大幅下降（通常 <= 2），低水位区间只做 Cleaner 清理、不触发 Full GC，
 *     P99 分配延迟显著降低。
 *
 * 【如何调用】（在 test/bits-watermark 目录下）
 *   1. 编译：$JDK_HOME/bin/javac -encoding UTF-8 -d classes DirectMemoryStormTest.java
 *   2. 运行：
 *      $JDK_HOME/bin/java -Xms256m -Xmx256m -XX:MaxDirectMemorySize=32m \
 *          -cp classes DirectMemoryStormTest [线程数] [每线程轮数] [块大小] [保留窗口]
 *      默认参数：8 线程 x 200 轮 x 256KB，每线程保留 2 个引用
 *   3. 或直接执行：./run.sh run        （改造后 JDK）
 *                   ./run.sh compare    （改造后 JDK vs 原生 JDK 对比）
 *
 * 【可选系统属性】（仅改造后的 JDK 生效）
 *   -Djdk.nio.bits.watermark.safe=0.70   安全水位（默认 0.70）
 *   -Djdk.nio.bits.watermark.warn=0.85   预警水位（默认 0.85）
 *   -Djdk.nio.bits.watermark.alert=0.95  超限水位（默认 0.95）
 *   -Djdk.nio.bits.fullgc.interval.ms=500  两次 Full GC 最小间隔毫秒（默认 500）
 */
public class DirectMemoryStormTest {

    // ===== 运行参数（可通过 main 参数覆盖） =====
    static int threadCount = 8;              // 并发分配线程数
    static int roundsPerThread = 200;        // 每线程分配轮数
    static int blockSize = 256 * 1024;       // 每次分配块大小（字节）
    static int keepWindow = 2;               // 每线程保留最近分配的引用个数

    // ===== 全局统计 =====
    static final AtomicLong successCount = new AtomicLong();   // 成功分配次数
    static final AtomicLong oomCount = new AtomicLong();       // OOM 次数
    // 每次成功分配的耗时（纳秒），用于计算 P50/P99 等
    static final List<Long> latencyNanos =
            Collections.synchronizedList(new ArrayList<Long>());

    public static void main(String[] args) throws Exception {
        parseArgs(args);
        printHeader();

        long fullGcStart = fullGcCount();
        long startMs = System.currentTimeMillis();

        // 启动 threadCount 个分配线程并发压测
        Thread[] ts = new Thread[threadCount];
        for (int i = 0; i < threadCount; i++) {
            ts[i] = new Thread(new Runnable() {
                @Override
                public void run() {
                    allocWorker();
                }
            }, "alloc-worker-" + i);
            ts[i].start();
        }
        for (Thread t : ts) {
            t.join();
        }

        long fullGcEnd = fullGcCount();
        long elapsedMs = System.currentTimeMillis() - startMs;

        printResult(fullGcEnd - fullGcStart, elapsedMs);
        printWaterLevelProbe();
    }

    /**
     * 单线程分配逻辑：循环分配 DirectByteBuffer，只保留最近 keepWindow 个
     * 引用，旧的交给 Cleaner 回收，模拟线上"高频分配 + 快速死亡"的
     * DirectBuffer 使用模式。
     */
    static void allocWorker() {
        List<ByteBuffer> window = new ArrayList<ByteBuffer>();
        for (int i = 0; i < roundsPerThread; i++) {
            long t0 = System.nanoTime();
            try {
                ByteBuffer bb = ByteBuffer.allocateDirect(blockSize);
                bb.put(0, (byte) i);              // 触碰内存，确保真实分配
                long dt = System.nanoTime() - t0;
                successCount.incrementAndGet();
                latencyNanos.add(dt);
                window.add(bb);
                if (window.size() > keepWindow) {
                    window.remove(0);             // 旧引用失效，等待 GC+Cleaner 回收
                }
            } catch (OutOfMemoryError e) {
                // 配额彻底耗尽且兜底回收失败：记录并退出本线程
                oomCount.incrementAndGet();
                window.clear();
                break;
            }
        }
        window.clear();
    }

    /**
     * 统计 Full GC 次数：遍历 GC MXBean，累加老年代收集器的 collectionCount。
     * System.gc() 触发一次 Full GC 时老年代收集器计数 +1，因此该指标
     * 基本等于"System.gc() 的有效触发次数"，是量化 GC 风暴的核心指标。
     * 各收集器老年代 Bean 名称：PS MarkSweep（ParallelGC 默认）、
     * ConcurrentMarkSweep（CMS）、G1 Old Generation（G1）。
     */
    static long fullGcCount() {
        long sum = 0;
        for (GarbageCollectorMXBean bean :
                ManagementFactory.getGarbageCollectorMXBeans()) {
            String name = bean.getName();
            if (name.contains("MarkSweep")
                    || name.contains("ConcurrentMarkSweep")
                    || name.contains("G1 Old")
                    || name.contains("complete")) {
                sum += bean.getCollectionCount();
            }
        }
        return sum;
    }

    /**
     * 反射自检：确认运行中的 JDK 是否包含四级水位改造。
     * 【为什么用反射】java.nio.Bits 是包私有类，测试程序无法直接引用；
     * JDK 8 无模块系统，反射可以读取其私有字段。读取失败说明是原生 JDK。
     */
    static void printWaterLevelProbe() {
        try {
            Class<?> bits = Class.forName("java.nio.Bits");
            java.lang.reflect.Field capField = bits.getDeclaredField("totalCapacity");
            java.lang.reflect.Field maxField = bits.getDeclaredField("maxMemory");
            java.lang.reflect.Field safeField = bits.getDeclaredField("WATERMARK_SAFE");
            java.lang.reflect.Field warnField = bits.getDeclaredField("WATERMARK_WARN");
            java.lang.reflect.Field alertField = bits.getDeclaredField("WATERMARK_ALERT");
            capField.setAccessible(true);
            maxField.setAccessible(true);
            safeField.setAccessible(true);
            warnField.setAccessible(true);
            alertField.setAccessible(true);
            java.util.concurrent.atomic.AtomicLong cap =
                    (java.util.concurrent.atomic.AtomicLong) capField.get(null);
            long max = maxField.getLong(null);
            float safe = safeField.getFloat(null);
            float warn = warnField.getFloat(null);
            float alert = alertField.getFloat(null);
            // 反射调用 getCurrentWaterLevel() 观测当前水位等级
            java.lang.reflect.Method m = bits.getDeclaredMethod("getCurrentWaterLevel");
            m.setAccessible(true);
            int level = (Integer) m.invoke(null);
            String[] names = {"LEVEL_SAFE(安全区)", "LEVEL_WARN(预警区)",
                    "LEVEL_ALERT(警戒区)", "LEVEL_OVER(超限区)"};
            System.out.println();
            System.out.println("[水位改造自检] 检测到四级水位改造字段：");
            System.out.println("  当前堆外使用 totalCapacity = " + cap.get()
                    + " / max = " + max
                    + " (使用率 " + percent(cap.get(), max) + ")");
            System.out.println("  水位阈值: safe=" + safe
                    + ", warn=" + warn
                    + ", alert=" + alert);
            System.out.println("  当前水位等级 = " + names[level]);
        } catch (Throwable t) {
            System.out.println();
            System.out.println("[水位改造自检] 未检测到水位字段，"
                    + "当前运行的可能是原生 JDK（未包含本次改造）: " + t);
        }
    }

    static String percent(long used, long max) {
        if (max <= 0) {
            return "N/A";
        }
        return String.format("%.1f%%", used * 100.0 / max);
    }

    static void printHeader() {
        System.out.println("================ 堆外内存四级水位 + GC 风暴消除 测试 ================");
        System.out.println("参数: 线程数=" + threadCount
                + ", 每线程轮数=" + roundsPerThread
                + ", 块大小=" + blockSize + "B"
                + ", 保留窗口=" + keepWindow);
        System.out.println("JVM: " + System.getProperty("java.version")
                + " (" + System.getProperty("java.vm.name")
                + ", " + System.getProperty("java.vm.version") + ")");
        System.out.println("提示: 请配合 -XX:MaxDirectMemorySize 小配额运行，"
                + "不要加 -XX:+DisableExplicitGC（否则 System.gc 被禁用）");
        System.out.println("--------------------------------------------------------------------");
    }

    static void printResult(long fullGcs, long elapsedMs) {
        long success = successCount.get();
        long oom = oomCount.get();
        System.out.println("--------------------------------------------------------------------");
        System.out.println("测试完成: 耗时=" + elapsedMs + "ms"
                + ", 成功分配=" + success + " 次"
                + ", OOM=" + oom + " 次");
        System.out.println("Full GC 次数 = " + fullGcs);
        printLatency();
        System.out.println();
        System.out.println("================ 测试结论 ================");
        if (fullGcs <= 2) {
            System.out.println("Full GC 次数 <= 2   => GC 请求已被合并，风暴消除（改造生效）");
        } else {
            System.out.println("Full GC 次数 > 2    => GC 次数较多；是否为风暴需结合 GC 日志"
                    + "相邻 Full GC 时间戳间隔判断（风暴特征：<20ms 密集叠加；"
                    + "改造后受控特征：间隔 >= 32ms 且同一时刻最多 1 次）。"
                    + "可对比本目录 gc-*.log 或运行 ./run.sh compare 与原生 JDK 对照。");
        }
        System.out.println("==========================================");
    }

    static void printLatency() {
        List<Long> lat = new ArrayList<Long>(latencyNanos);
        Collections.sort(lat);
        if (lat.isEmpty()) {
            System.out.println("分配延迟: 无成功分配记录");
            return;
        }
        long min = lat.get(0);
        long max = lat.get(lat.size() - 1);
        long sum = 0;
        for (long v : lat) {
            sum += v;
        }
        long p50 = lat.get(lat.size() / 2);
        long p99 = lat.get((int) (lat.size() * 0.99));
        System.out.println("分配延迟(ms): min=" + min / 1000000.0
                + ", avg=" + (sum / lat.size()) / 1000000.0
                + ", p50=" + p50 / 1000000.0
                + ", p99=" + p99 / 1000000.0
                + ", max=" + max / 1000000.0);
        if (p99 < 100_000_000L) {
            System.out.println("P99 < 100ms     => 无分配毛刺");
        } else {
            System.out.println("P99 >= 100ms    => 存在百毫秒级分配毛刺"
                    + "（debug 版 JVM 或 Full GC 等待所致，请与原生基线对比）");
        }
    }

    static void parseArgs(String[] args) {
        if (args.length >= 1) {
            threadCount = Integer.parseInt(args[0]);
        }
        if (args.length >= 2) {
            roundsPerThread = Integer.parseInt(args[1]);
        }
        if (args.length >= 3) {
            blockSize = Integer.parseInt(args[2]);
        }
        if (args.length >= 4) {
            keepWindow = Integer.parseInt(args[3]);
        }
        if (threadCount < 1 || roundsPerThread < 1 || blockSize < 1 || keepWindow < 1) {
            System.err.println("非法参数：线程数/轮数/块大小/保留窗口必须 >= 1");
            System.exit(1);
        }
    }
}
