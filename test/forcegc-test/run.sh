#!/bin/bash
# openjdk8u292 GC 深度定制 JNI 接口 —— 编译 + 运行测试
#
# 前置条件：
#   1) 已用本工程修改后的 hotspot 源码构建出 libjvm.so（含 JVM_ForceCompaction /
#      JVM_ForceClearSoftRefs / JVM_ForceConcurrentGC 三个导出符号）
#   2) JAVA_HOME 指向该定制 JDK（如 build/linux-x86_64-normal-server-release/images/j2sdk-image）
#
# 用法: JAVA_HOME=/path/to/custom-jdk ./run.sh
set -e

if [ -z "$JAVA_HOME" ]; then
    echo "请先设置 JAVA_HOME 指向定制 JDK" >&2
    exit 1
fi

cd "$(dirname "$0")"

echo "== 1/3 编译 JNI 包装库 libforcegc_test.so =="
gcc -shared -fPIC -O2 \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    src/native/forcegc_test.c -o libforcegc_test.so -ldl

echo "== 2/3 编译 Java =="
rm -rf classes && mkdir -p classes
"$JAVA_HOME/bin/javac" -encoding UTF-8 \
    -d classes src/com/example/ForceGC.java ForceGCMain.java

echo "== 3/3 运行测试（CMS + 关闭默认压缩 + DisableExplicitGC） =="
echo "    对照日志：System.gc() 无日志行；三个 JNI 接口的 GC cause 分别为"
echo "    JNI Force Full GC / JNI Force Full GC (Clear Soft Refs) / JNI Force Concurrent GC"
"$JAVA_HOME/bin/java" \
    -XX:+UseConcMarkSweepGC \
    -XX:-UseCMSCompactAtFullCollection \
    -XX:CMSFullGCsBeforeCompaction=1000000 \
    -XX:+DisableExplicitGC \
    -Xms512m -Xmx512m -XX:NewSize=128m -XX:MaxNewSize=128m \
    -XX:+PrintGCDetails -XX:+PrintGCCause -XX:+PrintGCDateStamps \
    -Djava.library.path="$(pwd)" \
    -cp classes ForceGCMain
