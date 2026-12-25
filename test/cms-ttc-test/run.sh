#!/bin/bash
#
# CMS 老年代预计耗尽时间（CMSTimeToExhaust）功能测试脚本。
#
# 用途：验证 OpenJDK 8u292 定制版的 CMS 诊断 MXBean 全链路可用：
#   Java 层 MXBean -> libmanagement.so JNI -> JMM 接口表
#   -> HotSpot jmm_GetCMSTimeToExhaust -> CMSStats::time_until_cms_gen_full
#
# 前置条件：已通过顶层 make 构建出 images/j2sdk-image。

set -e

# ------------------------------------------------------------------
# 定位构建产物：j2sdk-image
# ------------------------------------------------------------------
WORKSPACE="$(cd "$(dirname "$0")/../.." && pwd)"
JAVA_HOME="${JAVA_HOME:-$WORKSPACE/build/linux-x86_64-normal-server-slowdebug/images/j2sdk-image}"

if [ ! -x "$JAVA_HOME/bin/java" ]; then
    echo "错误：未找到构建产物 $JAVA_HOME/bin/java"
    echo "请先在 OpenJDK 顶层执行：make JOBS=8 images"
    exit 1
fi
echo "使用 JDK：$JAVA_HOME"

TEST_DIR="$(cd "$(dirname "$0")" && pwd)"
OUT_DIR="$TEST_DIR/out"
rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"

# ------------------------------------------------------------------
# 编译测试类（依赖 j2sdk-image 内新的 com.sun.management.CMSDiagnosticMXBean）
# ------------------------------------------------------------------
"$JAVA_HOME/bin/javac" -d "$OUT_DIR" "$TEST_DIR/CMSExhaustTimeTest.java"

# ------------------------------------------------------------------
# 运行测试：
#   -XX:+UseConcMarkSweepGC    启用 CMS 回收器（本功能仅 CMS 有效）
#   -Xms/-Xmx 256m             缩小堆，让晋升压力更快出现
#   -XX:CMSInitiatingOccupancyFraction=70  让 CMS 更早启动、统计更快就绪
#   -XX:+PrintGCDetails         输出 GC 日志便于人工核对晋升/CMS 周期
# ------------------------------------------------------------------
"$JAVA_HOME/bin/java" \
    -XX:+UseConcMarkSweepGC \
    -Xms256m -Xmx256m \
    -XX:CMSInitiatingOccupancyFraction=70 \
    -XX:+PrintGCDetails \
    -cp "$OUT_DIR" \
    CMSExhaustTimeTest
