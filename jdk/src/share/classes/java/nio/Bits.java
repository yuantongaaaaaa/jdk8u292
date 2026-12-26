/*
 * Copyright (c) 2000, 2018, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Oracle designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Oracle in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */

package java.nio;

import java.security.AccessController;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

import sun.misc.JavaLangRefAccess;
import sun.misc.SharedSecrets;
import sun.misc.Unsafe;
import sun.misc.VM;

/**
 * Access to bits, native and otherwise.
 */

class Bits {                            // package-private

    private Bits() { }


    // -- Swapping --

    static short swap(short x) {
        return Short.reverseBytes(x);
    }

    static char swap(char x) {
        return Character.reverseBytes(x);
    }

    static int swap(int x) {
        return Integer.reverseBytes(x);
    }

    static long swap(long x) {
        return Long.reverseBytes(x);
    }


    // -- get/put char --

    static private char makeChar(byte b1, byte b0) {
        return (char)((b1 << 8) | (b0 & 0xff));
    }

    static char getCharL(ByteBuffer bb, int bi) {
        return makeChar(bb._get(bi + 1),
                        bb._get(bi    ));
    }

    static char getCharL(long a) {
        return makeChar(_get(a + 1),
                        _get(a    ));
    }

    static char getCharB(ByteBuffer bb, int bi) {
        return makeChar(bb._get(bi    ),
                        bb._get(bi + 1));
    }

    static char getCharB(long a) {
        return makeChar(_get(a    ),
                        _get(a + 1));
    }

    static char getChar(ByteBuffer bb, int bi, boolean bigEndian) {
        return bigEndian ? getCharB(bb, bi) : getCharL(bb, bi);
    }

    static char getChar(long a, boolean bigEndian) {
        return bigEndian ? getCharB(a) : getCharL(a);
    }

    private static byte char1(char x) { return (byte)(x >> 8); }
    private static byte char0(char x) { return (byte)(x     ); }

    static void putCharL(ByteBuffer bb, int bi, char x) {
        bb._put(bi    , char0(x));
        bb._put(bi + 1, char1(x));
    }

    static void putCharL(long a, char x) {
        _put(a    , char0(x));
        _put(a + 1, char1(x));
    }

    static void putCharB(ByteBuffer bb, int bi, char x) {
        bb._put(bi    , char1(x));
        bb._put(bi + 1, char0(x));
    }

    static void putCharB(long a, char x) {
        _put(a    , char1(x));
        _put(a + 1, char0(x));
    }

    static void putChar(ByteBuffer bb, int bi, char x, boolean bigEndian) {
        if (bigEndian)
            putCharB(bb, bi, x);
        else
            putCharL(bb, bi, x);
    }

    static void putChar(long a, char x, boolean bigEndian) {
        if (bigEndian)
            putCharB(a, x);
        else
            putCharL(a, x);
    }


    // -- get/put short --

    static private short makeShort(byte b1, byte b0) {
        return (short)((b1 << 8) | (b0 & 0xff));
    }

    static short getShortL(ByteBuffer bb, int bi) {
        return makeShort(bb._get(bi + 1),
                         bb._get(bi    ));
    }

    static short getShortL(long a) {
        return makeShort(_get(a + 1),
                         _get(a    ));
    }

    static short getShortB(ByteBuffer bb, int bi) {
        return makeShort(bb._get(bi    ),
                         bb._get(bi + 1));
    }

    static short getShortB(long a) {
        return makeShort(_get(a    ),
                         _get(a + 1));
    }

    static short getShort(ByteBuffer bb, int bi, boolean bigEndian) {
        return bigEndian ? getShortB(bb, bi) : getShortL(bb, bi);
    }

    static short getShort(long a, boolean bigEndian) {
        return bigEndian ? getShortB(a) : getShortL(a);
    }

    private static byte short1(short x) { return (byte)(x >> 8); }
    private static byte short0(short x) { return (byte)(x     ); }

    static void putShortL(ByteBuffer bb, int bi, short x) {
        bb._put(bi    , short0(x));
        bb._put(bi + 1, short1(x));
    }

    static void putShortL(long a, short x) {
        _put(a    , short0(x));
        _put(a + 1, short1(x));
    }

    static void putShortB(ByteBuffer bb, int bi, short x) {
        bb._put(bi    , short1(x));
        bb._put(bi + 1, short0(x));
    }

    static void putShortB(long a, short x) {
        _put(a    , short1(x));
        _put(a + 1, short0(x));
    }

    static void putShort(ByteBuffer bb, int bi, short x, boolean bigEndian) {
        if (bigEndian)
            putShortB(bb, bi, x);
        else
            putShortL(bb, bi, x);
    }

    static void putShort(long a, short x, boolean bigEndian) {
        if (bigEndian)
            putShortB(a, x);
        else
            putShortL(a, x);
    }


    // -- get/put int --

    static private int makeInt(byte b3, byte b2, byte b1, byte b0) {
        return (((b3       ) << 24) |
                ((b2 & 0xff) << 16) |
                ((b1 & 0xff) <<  8) |
                ((b0 & 0xff)      ));
    }

    static int getIntL(ByteBuffer bb, int bi) {
        return makeInt(bb._get(bi + 3),
                       bb._get(bi + 2),
                       bb._get(bi + 1),
                       bb._get(bi    ));
    }

    static int getIntL(long a) {
        return makeInt(_get(a + 3),
                       _get(a + 2),
                       _get(a + 1),
                       _get(a    ));
    }

    static int getIntB(ByteBuffer bb, int bi) {
        return makeInt(bb._get(bi    ),
                       bb._get(bi + 1),
                       bb._get(bi + 2),
                       bb._get(bi + 3));
    }

    static int getIntB(long a) {
        return makeInt(_get(a    ),
                       _get(a + 1),
                       _get(a + 2),
                       _get(a + 3));
    }

    static int getInt(ByteBuffer bb, int bi, boolean bigEndian) {
        return bigEndian ? getIntB(bb, bi) : getIntL(bb, bi) ;
    }

    static int getInt(long a, boolean bigEndian) {
        return bigEndian ? getIntB(a) : getIntL(a) ;
    }

    private static byte int3(int x) { return (byte)(x >> 24); }
    private static byte int2(int x) { return (byte)(x >> 16); }
    private static byte int1(int x) { return (byte)(x >>  8); }
    private static byte int0(int x) { return (byte)(x      ); }

    static void putIntL(ByteBuffer bb, int bi, int x) {
        bb._put(bi + 3, int3(x));
        bb._put(bi + 2, int2(x));
        bb._put(bi + 1, int1(x));
        bb._put(bi    , int0(x));
    }

    static void putIntL(long a, int x) {
        _put(a + 3, int3(x));
        _put(a + 2, int2(x));
        _put(a + 1, int1(x));
        _put(a    , int0(x));
    }

    static void putIntB(ByteBuffer bb, int bi, int x) {
        bb._put(bi    , int3(x));
        bb._put(bi + 1, int2(x));
        bb._put(bi + 2, int1(x));
        bb._put(bi + 3, int0(x));
    }

    static void putIntB(long a, int x) {
        _put(a    , int3(x));
        _put(a + 1, int2(x));
        _put(a + 2, int1(x));
        _put(a + 3, int0(x));
    }

    static void putInt(ByteBuffer bb, int bi, int x, boolean bigEndian) {
        if (bigEndian)
            putIntB(bb, bi, x);
        else
            putIntL(bb, bi, x);
    }

    static void putInt(long a, int x, boolean bigEndian) {
        if (bigEndian)
            putIntB(a, x);
        else
            putIntL(a, x);
    }


    // -- get/put long --

    static private long makeLong(byte b7, byte b6, byte b5, byte b4,
                                 byte b3, byte b2, byte b1, byte b0)
    {
        return ((((long)b7       ) << 56) |
                (((long)b6 & 0xff) << 48) |
                (((long)b5 & 0xff) << 40) |
                (((long)b4 & 0xff) << 32) |
                (((long)b3 & 0xff) << 24) |
                (((long)b2 & 0xff) << 16) |
                (((long)b1 & 0xff) <<  8) |
                (((long)b0 & 0xff)      ));
    }

    static long getLongL(ByteBuffer bb, int bi) {
        return makeLong(bb._get(bi + 7),
                        bb._get(bi + 6),
                        bb._get(bi + 5),
                        bb._get(bi + 4),
                        bb._get(bi + 3),
                        bb._get(bi + 2),
                        bb._get(bi + 1),
                        bb._get(bi    ));
    }

    static long getLongL(long a) {
        return makeLong(_get(a + 7),
                        _get(a + 6),
                        _get(a + 5),
                        _get(a + 4),
                        _get(a + 3),
                        _get(a + 2),
                        _get(a + 1),
                        _get(a    ));
    }

    static long getLongB(ByteBuffer bb, int bi) {
        return makeLong(bb._get(bi    ),
                        bb._get(bi + 1),
                        bb._get(bi + 2),
                        bb._get(bi + 3),
                        bb._get(bi + 4),
                        bb._get(bi + 5),
                        bb._get(bi + 6),
                        bb._get(bi + 7));
    }

    static long getLongB(long a) {
        return makeLong(_get(a    ),
                        _get(a + 1),
                        _get(a + 2),
                        _get(a + 3),
                        _get(a + 4),
                        _get(a + 5),
                        _get(a + 6),
                        _get(a + 7));
    }

    static long getLong(ByteBuffer bb, int bi, boolean bigEndian) {
        return bigEndian ? getLongB(bb, bi) : getLongL(bb, bi);
    }

    static long getLong(long a, boolean bigEndian) {
        return bigEndian ? getLongB(a) : getLongL(a);
    }

    private static byte long7(long x) { return (byte)(x >> 56); }
    private static byte long6(long x) { return (byte)(x >> 48); }
    private static byte long5(long x) { return (byte)(x >> 40); }
    private static byte long4(long x) { return (byte)(x >> 32); }
    private static byte long3(long x) { return (byte)(x >> 24); }
    private static byte long2(long x) { return (byte)(x >> 16); }
    private static byte long1(long x) { return (byte)(x >>  8); }
    private static byte long0(long x) { return (byte)(x      ); }

    static void putLongL(ByteBuffer bb, int bi, long x) {
        bb._put(bi + 7, long7(x));
        bb._put(bi + 6, long6(x));
        bb._put(bi + 5, long5(x));
        bb._put(bi + 4, long4(x));
        bb._put(bi + 3, long3(x));
        bb._put(bi + 2, long2(x));
        bb._put(bi + 1, long1(x));
        bb._put(bi    , long0(x));
    }

    static void putLongL(long a, long x) {
        _put(a + 7, long7(x));
        _put(a + 6, long6(x));
        _put(a + 5, long5(x));
        _put(a + 4, long4(x));
        _put(a + 3, long3(x));
        _put(a + 2, long2(x));
        _put(a + 1, long1(x));
        _put(a    , long0(x));
    }

    static void putLongB(ByteBuffer bb, int bi, long x) {
        bb._put(bi    , long7(x));
        bb._put(bi + 1, long6(x));
        bb._put(bi + 2, long5(x));
        bb._put(bi + 3, long4(x));
        bb._put(bi + 4, long3(x));
        bb._put(bi + 5, long2(x));
        bb._put(bi + 6, long1(x));
        bb._put(bi + 7, long0(x));
    }

    static void putLongB(long a, long x) {
        _put(a    , long7(x));
        _put(a + 1, long6(x));
        _put(a + 2, long5(x));
        _put(a + 3, long4(x));
        _put(a + 4, long3(x));
        _put(a + 5, long2(x));
        _put(a + 6, long1(x));
        _put(a + 7, long0(x));
    }

    static void putLong(ByteBuffer bb, int bi, long x, boolean bigEndian) {
        if (bigEndian)
            putLongB(bb, bi, x);
        else
            putLongL(bb, bi, x);
    }

    static void putLong(long a, long x, boolean bigEndian) {
        if (bigEndian)
            putLongB(a, x);
        else
            putLongL(a, x);
    }


    // -- get/put float --

    static float getFloatL(ByteBuffer bb, int bi) {
        return Float.intBitsToFloat(getIntL(bb, bi));
    }

    static float getFloatL(long a) {
        return Float.intBitsToFloat(getIntL(a));
    }

    static float getFloatB(ByteBuffer bb, int bi) {
        return Float.intBitsToFloat(getIntB(bb, bi));
    }

    static float getFloatB(long a) {
        return Float.intBitsToFloat(getIntB(a));
    }

    static float getFloat(ByteBuffer bb, int bi, boolean bigEndian) {
        return bigEndian ? getFloatB(bb, bi) : getFloatL(bb, bi);
    }

    static float getFloat(long a, boolean bigEndian) {
        return bigEndian ? getFloatB(a) : getFloatL(a);
    }

    static void putFloatL(ByteBuffer bb, int bi, float x) {
        putIntL(bb, bi, Float.floatToRawIntBits(x));
    }

    static void putFloatL(long a, float x) {
        putIntL(a, Float.floatToRawIntBits(x));
    }

    static void putFloatB(ByteBuffer bb, int bi, float x) {
        putIntB(bb, bi, Float.floatToRawIntBits(x));
    }

    static void putFloatB(long a, float x) {
        putIntB(a, Float.floatToRawIntBits(x));
    }

    static void putFloat(ByteBuffer bb, int bi, float x, boolean bigEndian) {
        if (bigEndian)
            putFloatB(bb, bi, x);
        else
            putFloatL(bb, bi, x);
    }

    static void putFloat(long a, float x, boolean bigEndian) {
        if (bigEndian)
            putFloatB(a, x);
        else
            putFloatL(a, x);
    }


    // -- get/put double --

    static double getDoubleL(ByteBuffer bb, int bi) {
        return Double.longBitsToDouble(getLongL(bb, bi));
    }

    static double getDoubleL(long a) {
        return Double.longBitsToDouble(getLongL(a));
    }

    static double getDoubleB(ByteBuffer bb, int bi) {
        return Double.longBitsToDouble(getLongB(bb, bi));
    }

    static double getDoubleB(long a) {
        return Double.longBitsToDouble(getLongB(a));
    }

    static double getDouble(ByteBuffer bb, int bi, boolean bigEndian) {
        return bigEndian ? getDoubleB(bb, bi) : getDoubleL(bb, bi);
    }

    static double getDouble(long a, boolean bigEndian) {
        return bigEndian ? getDoubleB(a) : getDoubleL(a);
    }

    static void putDoubleL(ByteBuffer bb, int bi, double x) {
        putLongL(bb, bi, Double.doubleToRawLongBits(x));
    }

    static void putDoubleL(long a, double x) {
        putLongL(a, Double.doubleToRawLongBits(x));
    }

    static void putDoubleB(ByteBuffer bb, int bi, double x) {
        putLongB(bb, bi, Double.doubleToRawLongBits(x));
    }

    static void putDoubleB(long a, double x) {
        putLongB(a, Double.doubleToRawLongBits(x));
    }

    static void putDouble(ByteBuffer bb, int bi, double x, boolean bigEndian) {
        if (bigEndian)
            putDoubleB(bb, bi, x);
        else
            putDoubleL(bb, bi, x);
    }

    static void putDouble(long a, double x, boolean bigEndian) {
        if (bigEndian)
            putDoubleB(a, x);
        else
            putDoubleL(a, x);
    }


    // -- Unsafe access --

    private static final Unsafe unsafe = Unsafe.getUnsafe();

    private static byte _get(long a) {
        return unsafe.getByte(a);
    }

    private static void _put(long a, byte b) {
        unsafe.putByte(a, b);
    }

    static Unsafe unsafe() {
        return unsafe;
    }


    // -- Processor and memory-system properties --

    private static final ByteOrder byteOrder;

    static ByteOrder byteOrder() {
        if (byteOrder == null)
            throw new Error("Unknown byte order");
        return byteOrder;
    }

    static {
        long a = unsafe.allocateMemory(8);
        try {
            unsafe.putLong(a, 0x0102030405060708L);
            byte b = unsafe.getByte(a);
            switch (b) {
            case 0x01: byteOrder = ByteOrder.BIG_ENDIAN;     break;
            case 0x08: byteOrder = ByteOrder.LITTLE_ENDIAN;  break;
            default:
                assert false;
                byteOrder = null;
            }
        } finally {
            unsafe.freeMemory(a);
        }
    }


    private static int pageSize = -1;

    static int pageSize() {
        if (pageSize == -1)
            pageSize = unsafe().pageSize();
        return pageSize;
    }

    static int pageCount(long size) {
        return (int)(size + (long)pageSize() - 1L) / pageSize();
    }

    private static boolean unaligned;
    private static boolean unalignedKnown = false;

    static boolean unaligned() {
        if (unalignedKnown)
            return unaligned;
        String arch = AccessController.doPrivileged(
            new sun.security.action.GetPropertyAction("os.arch"));
        unaligned = arch.equals("i386") || arch.equals("x86")
            || arch.equals("amd64") || arch.equals("x86_64")
            || arch.equals("ppc64") || arch.equals("ppc64le")
            || arch.equals("aarch64");
        unalignedKnown = true;
        return unaligned;
    }


    // -- Direct memory management --

    // A user-settable upper limit on the maximum amount of allocatable
    // direct buffer memory.  This value may be changed during VM
    // initialization if it is launched with "-XX:MaxDirectMemorySize=<size>".
    private static volatile long maxMemory = VM.maxDirectMemory();
    private static final AtomicLong reservedMemory = new AtomicLong();
    private static final AtomicLong totalCapacity = new AtomicLong();
    private static final AtomicLong count = new AtomicLong();
    private static volatile boolean memoryLimitSet = false;
    // max. number of sleeps during try-reserving with exponentially
    // increasing delay before throwing OutOfMemoryError:
    // 1, 2, 4, 8, 16, 32, 64, 128, 256 (total 511 ms ~ 0.5 s)
    // which means that OOME will be thrown after 0.5 s of trying
    private static final int MAX_SLEEPS = 9;

    /* ==================== 堆外内存四级水位 + GC 风暴消除改造 ====================
     * 【为什么改】原生 reserveMemory 在堆外内存配额不足时，每一个分配失败的
     * 线程都会各自调用一次 System.gc()（Full GC，全程 STW）。高并发场景下
     * 几十上百个 IO 线程同时分配失败 => 瞬间连续触发几十上百次 Full GC，
     * 业务整体卡顿几百毫秒甚至数秒，即"GC 风暴"；而多数场景只是 Cleaner
     * 队列处理稍慢，内存马上就能释放，根本不需要 Full GC，属于无效 STW。
     *
     * 【改什么】本次改造全部在 Java 层完成，不修改 HotSpot C++ 内核：
     *   1. 四级水位（安全/预警/警戒/超限）：按堆外内存使用率梯度响应，
     *      低水位只做轻量 Cleaner 清理，只有超限区（默认 >=95%）才触发
     *      Full GC，避免大量无意义的 STW；
     *   2. GC 请求全局合并：同一时刻只允许一个线程真正执行 System.gc()，
     *      其余失败线程等待其完成，从根源上消灭 Full GC 风暴；
     *   3. Full GC 最小间隔控制：避免极端场景下短时间反复触发 Full GC。
     *
     * 【为什么不改 C++ 也行】堆外内存的配额记账、失败重试、GC 触发时机
     * 全部是 java.nio.Bits 的 Java 层逻辑；真正向操作系统申请/释放内存的
     * Unsafe.allocateMemory/freeMemory 在 DirectByteBuffer 中调用，只负责
     * "申请/释放"本身，不含配额与重试逻辑，因此无需改动 HotSpot。
     *
     * 【兼容性】快速分配路径（tryReserveMemory 的 CAS）保持原样，零额外
     * 开销；reserveMemory 方法签名、异常类型（OutOfMemoryError）不变，
     * 不影响既有功能；水位阈值可通过 -D 系统属性调整（-XX: 形式的 JVM
     * 参数必须由 C++ 内核解析，纯 Java 改造无法新增 -XX: 参数，故采用
     * -D 系统属性方案）。
     * ======================================================================== */

    // ---- 水位等级常量 ----
    // 安全区：使用率 < WATERMARK_SAFE，正常分配，仅做最少量的 Cleaner 清理
    private static final int LEVEL_SAFE  = 0;
    // 预警区：WATERMARK_SAFE ~ WATERMARK_WARN，适度加速 Cleaner 回收
    private static final int LEVEL_WARN  = 1;
    // 警戒区：WATERMARK_WARN ~ WATERMARK_ALERT，全力清理 Cleaner，仍不触发 Full GC
    private static final int LEVEL_ALERT = 2;
    // 超限区：>= WATERMARK_ALERT，才触发（合并式）Full GC 兜底
    private static final int LEVEL_OVER  = 3;

    // ---- 水位阈值（堆外内存使用率，可通过 -D 系统属性覆盖） ----
    // 例如：-Djdk.nio.bits.watermark.safe=0.70
    //       -Djdk.nio.bits.watermark.warn=0.85
    //       -Djdk.nio.bits.watermark.alert=0.95
    private static final float WATERMARK_SAFE;
    private static final float WATERMARK_WARN;
    private static final float WATERMARK_ALERT;

    // ---- GC 风暴控制状态 ----
    // 【为什么需要这个标记】标记当前是否有线程正在执行合并式 Full GC，
    // 同一时刻只允许一个线程持有执行权，其余失败线程走 waitForGcFinish()
    // 等待，从根源上消除"每线程各自触发一次 System.gc()"的 GC 风暴。
    private static final AtomicBoolean fullGcInProgress = new AtomicBoolean(false);
    // GC 完成版本号：每完成一轮 Full GC 自增一次，用于唤醒所有等待线程
    private static volatile long gcVersion = 0;
    // 两次 Full GC 的最小间隔（毫秒）：避免极端场景下短时间反复触发 Full GC
    private static final long MIN_FULL_GC_INTERVAL_MS;
    // 上一次 Full GC 的触发时间（毫秒），与 MIN_FULL_GC_INTERVAL_MS 配合做间隔控制
    private static volatile long lastFullGcTime = 0;

    static {
        /* 【为什么在这里做配置解析】水位阈值允许用户按业务场景通过 -D 系统
         * 属性动态调整（延迟敏感场景调低、吞吐优先场景调高）。但必须校验
         * 配置合法性：数值越界 / 非数字 / 顺序颠倒的配置都会导致水位逻辑
         * 异常，因此解析失败时回退默认值，顺序颠倒时自动排序修正，保证
         * 任何配置下水位区间始终合法（safe <= warn <= alert）。 */
        float safe  = parseWatermarkProperty("jdk.nio.bits.watermark.safe",  0.70f);
        float warn  = parseWatermarkProperty("jdk.nio.bits.watermark.warn",  0.85f);
        float alert = parseWatermarkProperty("jdk.nio.bits.watermark.alert", 0.95f);
        // 用户配置乱序时自动排序修正，避免出现永远无法命中的水位区间
        if (warn < safe)  { float t = safe;  safe  = warn;  warn  = t; }
        if (alert < warn) { float t = warn;  warn  = alert; alert = t; }
        if (warn < safe)  { float t = safe;  safe  = warn;  warn  = t; }
        WATERMARK_SAFE  = safe;
        WATERMARK_WARN  = warn;
        WATERMARK_ALERT = alert;
        MIN_FULL_GC_INTERVAL_MS =
            parseIntervalProperty("jdk.nio.bits.fullgc.interval.ms", 500L);
    }

    /**
     * 【新增】解析水位配置系统属性。
     * 【为什么加校验】水位必须是 [0,1] 之间的合法使用率；用户手误配置了
     * 非数字或越界值（如 1.5）时若直接采用，会导致水位区间错乱甚至所有
     * 分配都落入超限区、频繁触发 Full GC。此处对非法值静默回退默认值，
     * 保证 JVM 不会因为一个错误配置而行为异常。
     *
     * @param name         系统属性名
     * @param defaultValue 默认值（合法范围内）
     * @return 校验通过后的水位值
     */
    private static float parseWatermarkProperty(String name, float defaultValue) {
        float value = defaultValue;
        String prop = AccessController.doPrivileged(
            new sun.security.action.GetPropertyAction(name));
        if (prop != null) {
            try {
                float parsed = Float.parseFloat(prop);
                if (parsed >= 0.0f && parsed <= 1.0f) {
                    value = parsed;
                }
                // 越界值：忽略，使用默认值
            } catch (NumberFormatException e) {
                // 非数字配置：忽略，使用默认值
            }
        }
        return value;
    }

    /**
     * 【新增】解析 Full GC 最小间隔配置（毫秒，必须 >= 0）。
     * 非法值回退默认值，理由同 parseWatermarkProperty。
     */
    private static long parseIntervalProperty(String name, long defaultValue) {
        long value = defaultValue;
        String prop = AccessController.doPrivileged(
            new sun.security.action.GetPropertyAction(name));
        if (prop != null) {
            try {
                long parsed = Long.parseLong(prop);
                if (parsed >= 0L) {
                    value = parsed;
                }
            } catch (NumberFormatException e) {
                // 非数字配置：忽略，使用默认值
            }
        }
        return value;
    }

    /**
     * 【新增】计算当前堆外内存使用率（0~1）。
     * 【为什么用 totalCapacity 而不是 reservedMemory】tryReserveMemory 的
     * 配额判断用的是 totalCapacity（-XX:MaxDirectMemorySize 限制的是总容量
     * 而非实际占用），使用率与配额判断保持同一口径，水位等级才与"分配
     * 是否会失败"精确对应。maxMemory <= 0 表示未设置配额上限，视为安全。
     */
    private static float getUsageRatio() {
        long max = maxMemory;
        if (max <= 0) {
            return 0f;
        }
        return (float) totalCapacity.get() / (float) max;
    }

    /**
     * 【新增】根据当前使用率计算水位等级。
     * 安全区 [0, safe)：正常分配，无需任何额外动作；
     * 预警区 [safe, warn)：适度加速 Cleaner 回收；
     * 警戒区 [warn, alert)：全力清理 Cleaner，仍不触发 Full GC；
     * 超限区 [alert, 1]：才触发（合并式）Full GC 兜底。
     */
    private static int getCurrentWaterLevel() {
        float ratio = getUsageRatio();
        if (ratio < WATERMARK_SAFE) {
            return LEVEL_SAFE;
        } else if (ratio < WATERMARK_WARN) {
            return LEVEL_WARN;
        } else if (ratio < WATERMARK_ALERT) {
            return LEVEL_ALERT;
        } else {
            return LEVEL_OVER;
        }
    }

    /**
     * 【新增】水位越高，Cleaner 清理轮次越多、回收越激进。
     * 【为什么按水位分级清理】大多数"伪耗尽"只是 Cleaner 队列处理稍慢，
     * 多清理几轮 pending 引用（其中包含释放直接内存的 Cleaner）就能满足
     * 分配；水位越高说明配额越紧张，清理越要穷尽。注意：
     * tryHandlePendingReference 处理完队列即返回 false，上层会提前退出，
     * 轮次上限只是防止极端场景下长时间滞留。
     */
    private static int getCleanRoundsByLevel(int level) {
        switch (level) {
            case LEVEL_SAFE:  return 2;    // 安全区：大概率是并发竞争，浅尝辄止
            case LEVEL_WARN:  return 10;   // 预警区：多轮清理，尽量不触发 GC
            case LEVEL_ALERT: return 50;   // 警戒区：全力清理 pending 引用
            case LEVEL_OVER:
            default:          return 100;  // 超限区：穷尽所有可回收的 Cleaner
        }
    }

    /**
     * 【新增】合并式 Full GC：同一时刻只允许一个线程真正执行 System.gc()。
     * 【为什么改】原生每个分配失败的线程各自调用 System.gc()，几十上百个
     * 线程同时失败 => 几十上百次 Full GC 风暴。这里用 CAS 抢占执行权：
     * 抢到的线程负责执行一次 System.gc()，抢不到的线程等待其完成，保证
     * 同一时刻最多只有 1 次 Full GC。
     *
     * @param force true=无视间隔限制强制执行（用于接近 OOM 时的兜底）；
     *              false=常规触发，受 MIN_FULL_GC_INTERVAL_MS 间隔限制
     * @return true=当前线程执行了 GC；false=其他线程正在执行，当前线程已等待其完成
     */
    private static boolean tryTriggerMergedFullGc(boolean force) {
        // 快速判断：已有线程在执行 GC，直接等待完成，避免自己也触发一次
        if (fullGcInProgress.get()) {
            waitForGcFinish();
            return false;
        }

        // CAS 抢占 GC 执行权：只有一个线程能成功
        if (fullGcInProgress.compareAndSet(false, true)) {
            try {
                if (!force) {
                    /* 【为什么加间隔控制】极端场景下多个线程先后抢到执行权，
                     * 若不加最小间隔限制，可能在几百毫秒内连续触发多次 Full GC；
                     * 间隔不足时直接跳过本次 GC，保证 Full GC 频率有上限。 */
                    long now = System.currentTimeMillis();
                    long gap = now - lastFullGcTime;
                    if (gap < MIN_FULL_GC_INTERVAL_MS) {
                        /* 【为什么跳过而不是 park 补齐】若在此 park 等待间隔，
                         * 排队场景下每个失败线程都会轮流 park 一次间隔（如
                         * 500ms），其他等待线程全部被堵在这个间隔上，形成
                         * 串行瓶颈，反而拉长分配延迟。改为直接跳过返回：
                         * 调用方 reserveMemory 的重试循环本身带指数退避
                         * sleep（1,2,4...256ms），下次再尝试时自然满足间隔，
                         * GC 频率同样受控，且不阻塞任何线程。finally 中版本
                         * 号自增会立即唤醒所有等待线程。 */
                        return false;
                    }
                }
                // 真正执行 Full GC：整个进程此刻最多只有这一次
                System.gc();
                lastFullGcTime = System.currentTimeMillis();
                return true;
            } finally {
                // 版本号自增并复位标记：唤醒所有等待线程
                gcVersion++;
                fullGcInProgress.set(false);
            }
        } else {
            // CAS 失败：另一个线程抢先执行，等待其 GC 完成
            waitForGcFinish();
            return false;
        }
    }

    /**
     * 【新增】等待正在执行的合并式 GC 完成，带超时保护。
     * 【为什么用版本号 + park 轮询】System.gc() 只是"通知"JVM 执行 GC，
     * 调用返回时 GC 可能尚未真正完成，等待方醒来后仍需通过上层重试循环
     * 兜底；这里等待的真正目的是"避免自己也触发一次 GC"，因此只要执行
     * 线程发出 GC 请求（版本号更新）即可返回。带 200ms 超时防极端场景
     * 无限等待，超时后回到重试循环继续处理，整体仍然收敛。
     */
    private static void waitForGcFinish() {
        long startVersion = gcVersion;
        long timeoutNs = 200_000_000L; // 200ms 超时兜底
        long start = System.nanoTime();
        // 循环检查：GC 标记复位 或 版本号更新，就退出等待
        while (fullGcInProgress.get() && gcVersion == startVersion) {
            LockSupport.parkNanos(10_000_000L); // 每 10ms 轮询一次
            if (System.nanoTime() - start > timeoutNs) {
                break;
            }
        }
    }

    // These methods should be called whenever direct memory is allocated or
    // freed.  They allow the user to control the amount of direct memory
    // which a process may access.  All sizes are specified in bytes.
    /* 【为什么改】见上方"堆外内存四级水位 + GC 风暴消除改造"总注释：
     * 原生实现只在"分配失败后清理一轮 pending 引用 + 无条件 System.gc() +
     * 指数退避重试"，高并发下形成 Full GC 风暴。改造后快速路径不变，
     * 仅重写失败兜底路径：按四级水位梯度响应 + GC 请求全局合并。 */
    static void reserveMemory(long size, int cap) {

        // ---- 原生逻辑：初始化最大堆外内存配额，保持不变 ----
        if (!memoryLimitSet && VM.isBooted()) {
            maxMemory = VM.maxDirectMemory();
            memoryLimitSet = true;
        }

        // ---- 【快速路径】与原生完全一致：CAS 成功直接返回，零额外开销 ----
        // optimist!
        if (tryReserveMemory(size, cap)) {
            return;
        }

        final JavaLangRefAccess jlra = SharedSecrets.getJavaLangRefAccess();

        // 【新增】计算当前水位：入口水位决定本次失败兜底的策略强度。
        // 注意：入口水位在清理前计算，即使清理后水位下降仍按入口水位
        // 决策，行为保守、可预期。
        int currentLevel = getCurrentWaterLevel();

        // ---- 【第一步：按水位分级清理 Cleaner，优先释放无引用内存】----
        // 【为什么改】原生化只做一轮"清理到没有 pending 引用为止"；改为
        // 按水位决定清理轮次：水位越高清理越激进，尽量通过释放已死亡
        // Buffer 的直接内存满足本次分配，从而在低水位区间完全不触发
        // Full GC。retry while helping enqueue pending Reference objects
        // which includes executing pending Cleaner(s) which includes
        // Cleaner(s) that free direct buffer memory
        int cleanRounds = getCleanRoundsByLevel(currentLevel);
        for (int i = 0; i < cleanRounds; i++) {
            if (!jlra.tryHandlePendingReference()) {
                break;
            }
            if (tryReserveMemory(size, cap)) {
                return;
            }
        }

        // ---- 【第二步：只有超限区（>=95%）才触发合并式 Full GC】----
        // 【为什么改】原生无论使用率多少，清理后必然调用 System.gc()；
        // 改造后只有使用率 >= 超限水位时才触发，且多个失败线程的 GC 请求
        // 会被合并为一次（tryTriggerMergedFullGc），从根源上消灭高并发下
        // 的 Full GC 风暴。低水位区间完全不触发 Full GC，避免无效 STW。
        if (currentLevel >= LEVEL_OVER) {
            tryTriggerMergedFullGc(false);
        }

        // ---- 【第三步：指数退避重试循环，与原生一致】----
        // a retry loop with exponential back-off delays
        // (this gives VM some time to do it's job)
        boolean interrupted = false;
        try {
            long sleepTime = 1;
            int sleeps = 0;
            while (true) {
                if (tryReserveMemory(size, cap)) {
                    return;
                }
                if (sleeps >= MAX_SLEEPS) {
                    /* 【为什么改】原生在此直接 break 抛 OOM；改造后 break 前
                     * 做一次"最终兜底"：强制触发一轮合并式 Full GC（无视间隔
                     * 限制），再全量清理 pending 引用并重试。原因：重试循环
                     * 中后期触发的合并式 GC 会把死亡 Buffer 的 Cleaner 入队，
                     * 若 ReferenceHandler 线程尚未处理，此处可同步处理并完成
                     * 最后一次分配机会；只有当"GC + 全量清理后配额仍不足"
                     * （即内存真实耗尽）时才抛 OOM，保证改造后绝不比原生更
                     * 容易 OOM。合并机制保证多线程同时到此也只触发 1 次 GC。 */
                    tryTriggerMergedFullGc(true);
                    while (jlra.tryHandlePendingReference()) {
                        if (tryReserveMemory(size, cap)) {
                            return;
                        }
                    }
                    if (tryReserveMemory(size, cap)) {
                        return;
                    }
                    break;
                }
                if (!jlra.tryHandlePendingReference()) {
                    int level = getCurrentWaterLevel();
                    /* 【为什么改】原生的 System.gc() 只在进入循环前调用一次；
                     * 改造后：超限区在重试期间持续走合并式 GC；同时为了让
                     * 低水位场景（如警戒区 85%~95%）在即将 OOM 前仍有一次
                     * GC 兜底机会（回收"已死亡但尚未被 GC 发现"的 Buffer，
                     * 这类对象必须先经过 GC 才能进入 pending 队列），在最
                     * 后三次重试前无条件触发合并式 GC（force=true 无视间隔
                     * 限制）：否则当两次 GC 间隔（默认 500ms）大于退避窗口
                     * 内的尝试时机时，后续 GC 将永远没有机会执行，导致改造
                     * 后比原生更容易 OOM。提前三轮（sleeps >= MAX_SLEEPS-3，
                     * 即退避累计 63ms 处）触发，还给 GC 后入队的 pending 引用
                     * 留出足够处理时间。这样保证任何水位下行为都不劣于原生。 */
                    boolean nearOom = sleeps >= MAX_SLEEPS - 3;
                    if (level >= LEVEL_OVER || nearOom) {
                        tryTriggerMergedFullGc(nearOom);
                    }
                    try {
                        Thread.sleep(sleepTime);
                        sleepTime <<= 1;
                        sleeps++;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            }

            // no luck
            /* 【为什么改】原生只抛出 "Direct buffer memory" 一句话，线上
             * 排障无法得知配额与用量详情；此处补充 max/used/allocating/
             * usage 诊断信息。异常类型不变（OutOfMemoryError），不影响依赖
             * 该异常的既有代码；Locale.ROOT 避免特殊区域设置下格式化异常。 */
            throw new OutOfMemoryError("Direct buffer memory"
                    + ", max=" + maxMemory
                    + ", used=" + reservedMemory.get()
                    + ", allocating=" + size
                    + ", usage="
                    + String.format(Locale.ROOT, "%.1f%%", getUsageRatio() * 100));

        } finally {
            if (interrupted) {
                // don't swallow interrupts
                Thread.currentThread().interrupt();
            }
        }
    }

    private static boolean tryReserveMemory(long size, int cap) {

        // -XX:MaxDirectMemorySize limits the total capacity rather than the
        // actual memory usage, which will differ when buffers are page
        // aligned.
        long totalCap;
        while (cap <= maxMemory - (totalCap = totalCapacity.get())) {
            if (totalCapacity.compareAndSet(totalCap, totalCap + cap)) {
                reservedMemory.addAndGet(size);
                count.incrementAndGet();
                return true;
            }
        }

        return false;
    }


    static void unreserveMemory(long size, int cap) {
        long cnt = count.decrementAndGet();
        long reservedMem = reservedMemory.addAndGet(-size);
        long totalCap = totalCapacity.addAndGet(-cap);
        assert cnt >= 0 && reservedMem >= 0 && totalCap >= 0;
    }

    // -- Monitoring of direct buffer usage --

    static {
        // setup access to this package in SharedSecrets
        sun.misc.SharedSecrets.setJavaNioAccess(
            new sun.misc.JavaNioAccess() {
                @Override
                public sun.misc.JavaNioAccess.BufferPool getDirectBufferPool() {
                    return new sun.misc.JavaNioAccess.BufferPool() {
                        @Override
                        public String getName() {
                            return "direct";
                        }
                        @Override
                        public long getCount() {
                            return Bits.count.get();
                        }
                        @Override
                        public long getTotalCapacity() {
                            return Bits.totalCapacity.get();
                        }
                        @Override
                        public long getMemoryUsed() {
                            return Bits.reservedMemory.get();
                        }
                    };
                }
                @Override
                public ByteBuffer newDirectByteBuffer(long addr, int cap, Object ob) {
                    return new DirectByteBuffer(addr, cap, ob);
                }
                @Override
                public void truncate(Buffer buf) {
                    buf.truncate();
                }
        });
    }

    // -- Bulk get/put acceleration --

    // These numbers represent the point at which we have empirically
    // determined that the average cost of a JNI call exceeds the expense
    // of an element by element copy.  These numbers may change over time.
    static final int JNI_COPY_TO_ARRAY_THRESHOLD   = 6;
    static final int JNI_COPY_FROM_ARRAY_THRESHOLD = 6;

    // This number limits the number of bytes to copy per call to Unsafe's
    // copyMemory method. A limit is imposed to allow for safepoint polling
    // during a large copy
    static final long UNSAFE_COPY_THRESHOLD = 1024L * 1024L;

    // These methods do no bounds checking.  Verification that the copy will not
    // result in memory corruption should be done prior to invocation.
    // All positions and lengths are specified in bytes.

    /**
     * Copy from given source array to destination address.
     *
     * @param   src
     *          source array
     * @param   srcBaseOffset
     *          offset of first element of storage in source array
     * @param   srcPos
     *          offset within source array of the first element to read
     * @param   dstAddr
     *          destination address
     * @param   length
     *          number of bytes to copy
     */
    static void copyFromArray(Object src, long srcBaseOffset, long srcPos,
                              long dstAddr, long length)
    {
        long offset = srcBaseOffset + srcPos;
        while (length > 0) {
            long size = (length > UNSAFE_COPY_THRESHOLD) ? UNSAFE_COPY_THRESHOLD : length;
            unsafe.copyMemory(src, offset, null, dstAddr, size);
            length -= size;
            offset += size;
            dstAddr += size;
        }
    }

    /**
     * Copy from source address into given destination array.
     *
     * @param   srcAddr
     *          source address
     * @param   dst
     *          destination array
     * @param   dstBaseOffset
     *          offset of first element of storage in destination array
     * @param   dstPos
     *          offset within destination array of the first element to write
     * @param   length
     *          number of bytes to copy
     */
    static void copyToArray(long srcAddr, Object dst, long dstBaseOffset, long dstPos,
                            long length)
    {
        long offset = dstBaseOffset + dstPos;
        while (length > 0) {
            long size = (length > UNSAFE_COPY_THRESHOLD) ? UNSAFE_COPY_THRESHOLD : length;
            unsafe.copyMemory(null, srcAddr, dst, offset, size);
            length -= size;
            srcAddr += size;
            offset += size;
        }
    }

    /**
     * Copy and unconditionally byte swap 16 bit elements from a heap array to off-heap memory
     *
     * @param src
     *        the source array, must be a 16-bit primitive array type
     * @param srcPos
     *        byte offset within source array of the first element to read
     * @param dstAddr
     *        destination address
     * @param length
     *        number of bytes to copy
     */
    static void copyFromCharArray(Object src, long srcPos, long dstAddr, long length) {
        copySwapMemory(src, unsafe.arrayBaseOffset(src.getClass()) + srcPos, null, dstAddr, length, 2);
    }

    /**
     * Copy and unconditionally byte swap 16 bit elements from off-heap memory to a heap array
     *
     * @param srcAddr
     *        source address
     * @param dst
     *        destination array, must be a 16-bit primitive array type
     * @param dstPos
     *        byte offset within the destination array of the first element to write
     * @param length
     *        number of bytes to copy
     */
    static void copyToCharArray(long srcAddr, Object dst, long dstPos, long length) {
        copySwapMemory(null, srcAddr, dst, unsafe.arrayBaseOffset(dst.getClass()) + dstPos, length, 2);
    }

    /**
     * Copy and unconditionally byte swap 16 bit elements from a heap array to off-heap memory
     *
     * @param src
     *        the source array, must be a 16-bit primitive array type
     * @param srcPos
     *        byte offset within source array of the first element to read
     * @param dstAddr
     *        destination address
     * @param length
     *        number of bytes to copy
     */
    static void copyFromShortArray(Object src, long srcPos, long dstAddr, long length) {
        copySwapMemory(src, unsafe.arrayBaseOffset(src.getClass()) + srcPos, null, dstAddr, length, 2);
    }

    /**
     * Copy and unconditionally byte swap 16 bit elements from off-heap memory to a heap array
     *
     * @param srcAddr
     *        source address
     * @param dst
     *        destination array, must be a 16-bit primitive array type
     * @param dstPos
     *        byte offset within the destination array of the first element to write
     * @param length
     *        number of bytes to copy
     */
    static void copyToShortArray(long srcAddr, Object dst, long dstPos, long length) {
        copySwapMemory(null, srcAddr, dst, unsafe.arrayBaseOffset(dst.getClass()) + dstPos, length, 2);
    }

    /**
     * Copy and unconditionally byte swap 32 bit elements from a heap array to off-heap memory
     *
     * @param src
     *        the source array, must be a 32-bit primitive array type
     * @param srcPos
     *        byte offset within source array of the first element to read
     * @param dstAddr
     *        destination address
     * @param length
     *        number of bytes to copy
     */
    static void copyFromIntArray(Object src, long srcPos, long dstAddr, long length) {
        copySwapMemory(src, unsafe.arrayBaseOffset(src.getClass()) + srcPos, null, dstAddr, length, 4);
    }

    /**
     * Copy and unconditionally byte swap 32 bit elements from off-heap memory to a heap array
     *
     * @param srcAddr
     *        source address
     * @param dst
     *        destination array, must be a 32-bit primitive array type
     * @param dstPos
     *        byte offset within the destination array of the first element to write
     * @param length
     *        number of bytes to copy
     */
    static void copyToIntArray(long srcAddr, Object dst, long dstPos, long length) {
        copySwapMemory(null, srcAddr, dst, unsafe.arrayBaseOffset(dst.getClass()) + dstPos, length, 4);
    }

    /**
     * Copy and unconditionally byte swap 64 bit elements from a heap array to off-heap memory
     *
     * @param src
     *        the source array, must be a 64-bit primitive array type
     * @param srcPos
     *        byte offset within source array of the first element to read
     * @param dstAddr
     *        destination address
     * @param length
     *        number of bytes to copy
     */
    static void copyFromLongArray(Object src, long srcPos, long dstAddr, long length) {
        copySwapMemory(src, unsafe.arrayBaseOffset(src.getClass()) + srcPos, null, dstAddr, length, 8);
    }

    /**
     * Copy and unconditionally byte swap 64 bit elements from off-heap memory to a heap array
     *
     * @param srcAddr
     *        source address
     * @param dst
     *        destination array, must be a 64-bit primitive array type
     * @param dstPos
     *        byte offset within the destination array of the first element to write
     * @param length
     *        number of bytes to copy
     */
    static void copyToLongArray(long srcAddr, Object dst, long dstPos, long length) {
        copySwapMemory(null, srcAddr, dst, unsafe.arrayBaseOffset(dst.getClass()) + dstPos, length, 8);
    }

    private static boolean isPrimitiveArray(Class<?> c) {
        Class<?> componentType = c.getComponentType();
        return componentType != null && componentType.isPrimitive();
    }

    private native static void copySwapMemory0(Object srcBase, long srcOffset,
                                        Object destBase, long destOffset,
                                        long bytes, long elemSize);

    /**
     * Copies all elements from one block of memory to another block,
     * *unconditionally* byte swapping the elements on the fly.
     *
     * <p>This method determines each block's base address by means of two parameters,
     * and so it provides (in effect) a <em>double-register</em> addressing mode,
     * as discussed in {@link sun.misc.Unsafe#getInt(Object,long)}.  When the
     * object reference is null, the offset supplies an absolute base address.
     *
     * @since 8u201
     */
    private static void copySwapMemory(Object srcBase, long srcOffset,
                               Object destBase, long destOffset,
                               long bytes, long elemSize) {
        if (bytes < 0) {
            throw new IllegalArgumentException();
        }
        if (elemSize != 2 && elemSize != 4 && elemSize != 8) {
            throw new IllegalArgumentException();
        }
        if (bytes % elemSize != 0) {
            throw new IllegalArgumentException();
        }
        if ((srcBase == null && srcOffset == 0) ||
            (destBase == null && destOffset == 0)) {
            throw new NullPointerException();
        }

        // Must be off-heap, or primitive heap arrays
        if (srcBase != null && (srcOffset < 0 || !isPrimitiveArray(srcBase.getClass()))) {
            throw new IllegalArgumentException();
        }
        if (destBase != null && (destOffset < 0 || !isPrimitiveArray(destBase.getClass()))) {
            throw new IllegalArgumentException();
        }

        // Sanity check size and offsets on 32-bit platforms. Most
        // significant 32 bits must be zero.
        if (unsafe.addressSize() == 4 &&
            (bytes >>> 32 != 0 || srcOffset >>> 32 != 0 || destOffset >>> 32 != 0)) {
            throw new IllegalArgumentException();
        }

        if (bytes == 0) {
            return;
        }

        copySwapMemory0(srcBase, srcOffset, destBase, destOffset, bytes, elemSize);
    }

}
