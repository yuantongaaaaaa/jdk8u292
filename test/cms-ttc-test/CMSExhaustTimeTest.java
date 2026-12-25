/*
 * CMS 老年代预计耗尽时间（CMSTimeToExhaust）功能测试。
 *
 * 本项目（OpenJDK 8u292 定制版）测试用例：
 *   1) 通过 ManagementFactory.getPlatformMXBean(CMSDiagnosticMXBean.class)
 *      在 JVM 内直接获取 MXBean（进程内调用路径）；
 *   2) 通过平台 MBeanServer 按 ObjectName
 *      "com.sun.management:type=CMSDiagnostic" 读取 CMSTimeToExhaust 属性
 *      （模拟 nginx 网关侧 jmx exporter 的 JMX 查询路径）；
 *   3) 持续分配并晋升对象制造老年代压力，观察预计耗尽时间从
 *      -1.0（统计未就绪）变为正数、随压力增大而缩短，
 *      验证值 < 30 秒时“网关应该启动限流”的联动条件可被触发。
 *
 * 运行方式：见同目录 run.sh（必须使用 -XX:+UseConcMarkSweepGC）。
 */

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

import javax.management.MBeanServer;
import javax.management.ObjectName;

import com.sun.management.CMSDiagnosticMXBean;

public class CMSExhaustTimeTest {

    // 每轮分配的字节数：2MB，足以触发晋升，又不会瞬间打满老年代
    private static final int CHUNK_BYTES = 2 * 1024 * 1024;
    // 保留最近 N 个 chunk 作为“存活对象”，其余丢弃等待回收
    private static final int KEEP_CHUNKS = 32;

    // 网关联动阈值（秒）：低于该值网关应启动 10%~20% 限流削峰
    private static final double GATEWAY_LIMIT_SECONDS = 30.0;

    private static final String MBEAN_NAME =
        "com.sun.management:type=CMSDiagnostic";

    public static void main(String[] args) throws Exception {
        System.out.println("=== CMS CMSTimeToExhaust 功能测试 ===");

        // ---------- 路径 1：进程内获取平台 MXBean ----------
        CMSDiagnosticMXBean bean =
            ManagementFactory.getPlatformMXBean(CMSDiagnosticMXBean.class);
        System.out.println("[路径1] getPlatformMXBean(CMSDiagnosticMXBean.class)"
            + " -> " + bean);
        System.out.println("[路径1] ObjectName = " + bean.getObjectName());

        // ---------- 路径 2：JMX 属性查询（nginx 侧网关的访问方式） ----------
        MBeanServer server = ManagementFactory.getPlatformMBeanServer();
        ObjectName on = new ObjectName(MBEAN_NAME);
        System.out.println("[路径2] MBeanServer.isRegistered(" + MBEAN_NAME
            + ") = " + server.isRegistered(on));

        // 第一次读取：JVM 刚启动、CMS 统计未就绪，预期返回 -1.0
        double v = bean.getCMSTimeToExhaust();
        Object jmxV = server.getAttribute(on, "CMSTimeToExhaust");
        System.out.println("[初始] 进程内 = " + v
            + " , JMX 属性 = " + jmxV
            + "  (统计未就绪时预期均为 -1.0)");
        if (v != -1.0) {
            System.out.println("[警告] 统计未就绪时返回值应为 -1.0，实际 " + v);
        }

        // ---------- 制造老年代晋升压力，观察指标变化 ----------
        List<byte[]> keep = new ArrayList<byte[]>(KEEP_CHUNKS);
        int rounds = 0;
        double minSeen = Double.MAX_VALUE;
        boolean sawReady = false;   // 是否观察到统计就绪（非 -1.0）
        boolean sawLimitHit = false;// 是否观察到 < 30s 的限流触发条件

        // 最多 120 轮，每轮 sleep 100ms，总时长约 12 秒
        while (rounds < 120) {
            byte[] chunk = new byte[CHUNK_BYTES];
            // 触摸内存，确保真正占用物理页并被晋升
            for (int i = 0; i < chunk.length; i += 4096) {
                chunk[i] = (byte) i;
            }
            keep.add(chunk);
            if (keep.size() > KEEP_CHUNKS) {
                keep.remove(0); // 丢弃最老的 chunk，让它可以被回收
            }

            if (rounds % 5 == 0) {
                v = bean.getCMSTimeToExhaust();
                double jmx = (Double) server.getAttribute(on, "CMSTimeToExhaust");
                if (v >= 0.0) {
                    sawReady = true;
                    if (v < minSeen) minSeen = v;
                    if (v < GATEWAY_LIMIT_SECONDS) sawLimitHit = true;
                    String gate = v < GATEWAY_LIMIT_SECONDS
                        ? " <-- 网关应启动 10%~20% 限流削峰！" : "";
                    System.out.printf("[round %3d] CMSTimeToExhaust = %8.3f s"
                        + " (JMX=%8.3f)%s%n",
                        rounds, v, jmx, gate);
                } else {
                    System.out.printf("[round %3d] CMSTimeToExhaust = -1.0"
                        + " (CMS 统计尚未就绪)%n", rounds);
                }
            }
            Thread.sleep(100);
            rounds++;
        }

        // ---------- 汇总判定 ----------
        System.out.println("----------------------------------------");
        System.out.println("统计就绪(sawReady)      = " + sawReady);
        System.out.println("观测到的最小耗尽时间    = "
            + (minSeen == Double.MAX_VALUE ? "N/A" : minSeen + " s"));
        System.out.println("触发网关限流条件(<30s)  = " + sawLimitHit);

        boolean pass = sawReady; // 核心验证点：指标能被计算并读取
        System.out.println(pass ? "TEST RESULT: PASS" : "TEST RESULT: FAIL");
        System.exit(pass ? 0 : 1);
    }
}
