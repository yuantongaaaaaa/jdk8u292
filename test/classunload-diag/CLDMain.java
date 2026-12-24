import com.example.CLDDiag;

import java.io.File;
import java.io.FileInputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * openjdk8u292 类卸载诊断三接口（OSGi 热部署监控）测试程序。
 *
 * 三个功能依次验证（与需求一一对应）：
 *   功能一 存活检测      —— ClassLoader 卸载后是否真的可回收（泄漏判定）
 *   功能二 失败原因归类  —— 泄漏时是哪一类引用卡住了卸载
 *   功能三 完整引用链    —— 从 GC Root 到 ClassLoader 的完整引用链
 *
 * 测试场景：
 *   S1 clean-unload   干净卸载：期望 UNREACHABLE + NOT_FOUND
 *   S2 static-leak    静态字段持 loader：期望 ALIVE + OTHER_CLD + 链含 static field
 *   S3 thread-leak    线程持 loader：期望 ALIVE + THREAD + 链含线程名
 *   S4 jni-leak       JNI NewGlobalRef 持 loader：期望 ALIVE + JNI_GLOBAL
 *   S5 alive-instance 静态字段持目标类的实例：观察性场景（loader 本身无引用）
 *
 * 运行方式见 run.sh。要点：
 *   - 必须使用重新构建的 libjvm.so（含三个 JVM_* 导出符号）
 *   - 目标类 HotClass 从 loaded-classes/ 目录由 FileClassLoader 加载，
 *     不在 classpath 中（模拟 BundleClassLoader）
 *   - 所有诊断调用都以 WeakReference 传参（见 CLDDiag 注释）
 */
public class CLDMain {

    /** 场景 S2 用：静态字段持有 ClassLoader（跨 CLD 静态泄漏） */
    static ClassLoader HOLDER;

    private static int passed = 0, failed = 0;

    private static void log(String fmt, Object... args) {
        System.out.println(String.format(fmt, args));
    }

    private static void check(boolean cond, String what) {
        if (cond) {
            passed++;
            log("  [PASS] %s", what);
        } else {
            failed++;
            log("  [FAIL] %s", what);
        }
    }

    /** 从磁盘目录加载 HotClass（独立 CLD，模拟 BundleClassLoader） */
    static ClassLoader newLoader(String dir) throws Exception {
        return new FileClassLoader(new File(dir));
    }

    /** 通过反射触发一次 HotClass 的加载与实例化，返回后所有强引用失效 */
    static void touchHotClass(ClassLoader loader) throws Exception {
        Class<?> c = Class.forName("com.example.HotClass", true, loader);
        Object o = c.newInstance();
        Method m = c.getMethod("tag");
        m.invoke(o); // 确保 <clinit>（BLOB 分配）已执行
        // 方法返回后 c/o/m 局部引用失效
    }

    /** 功能一：存活检测 + 辅助断言。
     *  只传 WeakReference（不传 loader 强引用），避免调用栈帧把 loader
     *  钃住导致 THREAD 误报；场景方法也必须先把自己的 loader 局部
     *  变量置 null 再进入本方法（见各 scenario 的注释）。 */
    static void runSurvival(String name, WeakReference<ClassLoader> ref,
                            int expectSurvival, String expectNote) {
        int s = CLDDiag.survivalCheck(ref, true);
        log("  survivalCheck(trigger_full_gc=true) = %d (%s), expect %s",
                s, CLDDiag.survivalToString(s), expectNote);
        check(s == expectSurvival, name + ": survivalCheck");
        if (s == CLDDiag.ALIVE) {
            int r = CLDDiag.unloadReasons(ref);
            log("  unloadReasons = 0x%x [%s]", r, CLDDiag.reasonsToString(r));
            String chain = CLDDiag.referenceChain(ref, 64);
            if (chain != null) {
                log("%s", chain);
            }
        } else if (s == CLDDiag.UNREACHABLE) {
            // 已回收：功能二应报 NOT_FOUND（CLD 已被 purge）
            int r = CLDDiag.unloadReasons(ref);
            log("  unloadReasons(after unload) = %d (%s)", r,
                    CLDDiag.reasonsToString(r));
            check(r == CLDDiag.NOT_FOUND, name + ": reasons==NOT_FOUND after unload");
        }
    }

    // ---------------- S1: 干净卸载 ----------------
    static void scenario1CleanUnload(String dir) throws Exception {
        log("== S1 干净卸载：加载后释放全部引用，期望 UNREACHABLE ==");
        WeakReference<ClassLoader> ref = loadAndRelease(dir);
        runSurvival("S1", ref, CLDDiag.UNREACHABLE, "UNREACHABLE");
    }

    /** 加载 HotClass 后释放全部强引用（独立方法确保栈帧销毁） */
    static WeakReference<ClassLoader> loadAndRelease(String dir) throws Exception {
        ClassLoader loader = newLoader(dir);
        touchHotClass(loader);
        WeakReference<ClassLoader> ref = new WeakReference<ClassLoader>(loader);
        loader = null; // 覆盖局部槽：此方法栈帧不再强引用 loader
        return ref;
    }

    // ---------------- S2: 静态字段泄漏 ----------------
    static void scenario2StaticLeak(String dir) throws Exception {
        log("== S2 静态字段泄漏：CLDMain.HOLDER 持有 loader，期望 ALIVE + OTHER_CLD ==");
        ClassLoader loader = newLoader(dir);
        touchHotClass(loader);
        HOLDER = loader; // 泄漏点：静态字段
        WeakReference<ClassLoader> ref = new WeakReference<ClassLoader>(loader);
        loader = null;   // 释放本栈帧强引用，只留 HOLDER（静态）与 ref（弱）
        runSurvival("S2", ref, CLDDiag.ALIVE, "ALIVE");
        HOLDER = null;   // 清理，避免影响后续场景
    }

    // ---------------- S3: 线程泄漏 ----------------
    static void scenario3ThreadLeak(String dir) throws Exception {
        log("== S3 线程泄漏：LeakThread.held 持有 loader，期望 ALIVE + THREAD ==");
        ClassLoader loader = newLoader(dir);
        touchHotClass(loader);
        final CountDownLatch ready = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        LeakThread lt = new LeakThread(loader, ready, release);
        lt.start();
        ready.await(10, TimeUnit.SECONDS);
        WeakReference<ClassLoader> ref = new WeakReference<ClassLoader>(loader);
        loader = null;   // 释放本栈帧强引用，只留 lt.held（线程字段）与 ref（弱）
        runSurvival("S3", ref, CLDDiag.ALIVE, "ALIVE");
        release.countDown(); // 释放线程引用
        lt.join(10000);
    }

    // ---------------- S4: JNI 全局引用泄漏 ----------------
    static void scenario4JniLeak(String dir) throws Exception {
        log("== S4 JNI 全局引用泄漏：native NewGlobalRef(loader)，期望 ALIVE + JNI_GLOBAL ==");
        ClassLoader loader = newLoader(dir);
        touchHotClass(loader);
        CLDDiag.holdGlobalRef(loader); // 泄漏点：native 全局引用
        WeakReference<ClassLoader> ref = new WeakReference<ClassLoader>(loader);
        loader = null;   // 释放本栈帧强引用，只留 native 全局引用与 ref（弱）
        runSurvival("S4", ref, CLDDiag.ALIVE, "ALIVE");
        CLDDiag.releaseGlobalRef();
    }

    // ---------------- S5: 存活实例（观察性） ----------------
    static void scenario5AliveInstance(String dir) throws Exception {
        log("== S5 存活实例：HotClass.LEAK 静态持有自身实例（观察性场景） ==");
        ClassLoader loader = newLoader(dir);
        Class<?> c = Class.forName("com.example.HotClass", true, loader);
        Object o = c.newInstance();
        // 目标类自己的静态字段持有实例（loader 本身无强引用）
        java.lang.reflect.Field leak = c.getField("LEAK");
        leak.set(null, o);
        WeakReference<ClassLoader> ref = new WeakReference<ClassLoader>(loader);
        // 释放局部强引用（反射对象与实例）
        leak = null; o = null; c = null; loader = null;
        int s = CLDDiag.survivalCheck(ref, true);
        log("  survivalCheck = %d (%s) —— 观察：loader 无强引用时实例是否影响判定",
                s, CLDDiag.survivalToString(s));
        // 注意：若类已卸载，LEAK 指向的实例随 mirror 清理一并消亡；此场景
        // 仅观察 HotSpot 对"loader 不可达但实例仍存活"的真实行为，不做断言。
    }

    public static void main(String[] args) throws Exception {
        String dir = args.length > 0 ? args[0] : "loaded-classes";
        log("== 类卸载诊断测试开始（HotClass 加载目录: %s） ==",
                new File(dir).getAbsolutePath());

        scenario1CleanUnload(dir);
        scenario2StaticLeak(dir);
        scenario3ThreadLeak(dir);
        scenario4JniLeak(dir);
        scenario5AliveInstance(dir);

        log("== 结果: PASS=%d FAIL=%d ==", passed, failed);
        System.exit(failed == 0 ? 0 : 1);
    }

    /** 从磁盘目录加载类的自定义 ClassLoader（模拟 BundleClassLoader） */
    static class FileClassLoader extends ClassLoader {
        private final File dir;

        FileClassLoader(File dir) {
            super(ClassLoader.getSystemClassLoader()); // 双亲=系统加载器，模拟 OSGi 委派
            this.dir = dir;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            String path = name.replace('.', '/') + ".class";
            File f = new File(dir, path);
            if (!f.exists()) {
                throw new ClassNotFoundException(name);
            }
            try {
                byte[] bytes = new byte[(int) f.length()];
                FileInputStream in = new FileInputStream(f);
                int off = 0, n;
                while (off < bytes.length && (n = in.read(bytes, off, bytes.length - off)) > 0) {
                    off += n;
                }
                in.close();
                return defineClass(name, bytes, 0, bytes.length);
            } catch (Exception e) {
                throw new ClassNotFoundException(name, e);
            }
        }
    }

    /** 线程泄漏：thread 栈持有的 LeakThread 对象其字段 held 引用 loader */
    static class LeakThread extends Thread {
        final Object held;
        final CountDownLatch ready;
        final CountDownLatch release;

        LeakThread(Object held, CountDownLatch ready, CountDownLatch release) {
            super("cld-diag-leak-thread");
            this.held = held;
            this.ready = ready;
            this.release = release;
        }

        @Override
        public void run() {
            ready.countDown();
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        }
    }
}
