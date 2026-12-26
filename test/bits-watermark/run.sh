#!/bin/bash
# =============================================================================
# 堆外内存四级水位 + GC 风暴消除 测试脚本
#
# 用法（在 test/bits-watermark 目录下执行）：
#   ./run.sh build      只编译测试类
#   ./run.sh run        用改造后的 JDK 运行压测（默认参数）
#   ./run.sh compare    改造后 JDK 与原生 JDK 各跑一遍，输出对比
#
# 环境变量：
#   JDK_HOME     改造后 JDK 的 j2sdk-image 路径
#                （默认 ../../build/linux-x86_64-normal-server-slowdebug/images/j2sdk-image）
#   NATIVE_JAVA  原生 JDK 的 java 命令路径（默认 java，即系统自带 JDK8）
#   EXTRA_OPTS   追加的 JVM 参数（如 -Djdk.nio.bits.watermark.warn=0.80）
#
# 说明：
#   -XX:MaxDirectMemorySize=32m 限制堆外配额，制造"配额打满 -> 多线程同时
#   分配失败"的高并发场景；不要加 -XX:+DisableExplicitGC（会禁用 System.gc）。
# =============================================================================
set -e
cd "$(dirname "$0")"

JDK_HOME="${JDK_HOME:-$PWD/../../build/linux-x86_64-normal-server-slowdebug/images/j2sdk-image}"
NATIVE_JAVA="${NATIVE_JAVA:-java}"
# 压测参数：线程数 每线程轮数 块大小(字节) 保留窗口
TEST_ARGS="${TEST_ARGS:-8 200 262144 2}"

build() {
    echo "=== 编译测试类（javac: $JDK_HOME/bin/javac）==="
    rm -rf classes
    mkdir -p classes
    "$JDK_HOME/bin/javac" -encoding UTF-8 -d classes DirectMemoryStormTest.java
}

run_one() {
    local java_bin="$1"
    local tag="$2"
    local gc_log="gc-$tag.log"
    echo ""
    echo "================ 运行（$tag）：$java_bin ================"
    "$java_bin" -Xms256m -Xmx256m \
        -XX:MaxDirectMemorySize=32m \
        -Xloggc:"$gc_log" \
        $EXTRA_OPTS \
        -cp classes DirectMemoryStormTest $TEST_ARGS
    echo "GC 日志已写入: $gc_log"
}

case "${1:-run}" in
    build)
        build
        ;;
    run)
        build
        run_one "$JDK_HOME/bin/java" "patched"
        ;;
    compare)
        build
        run_one "$JDK_HOME/bin/java" "patched"
        run_one "$NATIVE_JAVA" "native"
        ;;
    *)
        echo "用法: ./run.sh [build|run|compare]"
        exit 1
        ;;
esac
