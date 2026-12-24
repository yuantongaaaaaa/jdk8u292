#!/bin/bash
# openjdk8u292 类卸载诊断三接口 —— 编译 + 运行测试
#
# 前置条件：
#   1) 已用本工程修改后的 hotspot 源码构建出 libjvm.so（含
#      JVM_ClassLoaderSurvivalCheck / JVM_ClassLoaderUnloadReasons /
#      JVM_ClassLoaderReferenceChain 三个导出符号）
#   2) JAVA_HOME 指向该定制 JDK（如 build/linux-x86_64-normal-server-slowdebug/images/j2sdk-image）
#
# 用法: JAVA_HOME=/path/to/custom-jdk ./run.sh
set -e

if [ -z "$JAVA_HOME" ]; then
    echo "请先设置 JAVA_HOME 指向定制 JDK" >&2
    exit 1
fi

cd "$(dirname "$0")"

echo "== 1/4 编译 JNI 包装库 libcld_test.so =="
gcc -shared -fPIC -O2 \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    src/native/cld_test.c -o libcld_test.so -ldl

echo "== 2/4 编译测试 Java（classpath 内） =="
rm -rf classes && mkdir -p classes
"$JAVA_HOME/bin/javac" -encoding UTF-8 \
    -d classes src/com/example/CLDDiag.java CLDMain.java

echo "== 3/4 编译目标类 HotClass（独立目录，模拟 BundleClassLoader 加载） =="
rm -rf loaded-classes && mkdir -p loaded-classes
"$JAVA_HOME/bin/javac" -encoding UTF-8 \
    -d loaded-classes src/com/example/HotClass.java

echo "== 4/4 运行测试（ParallelGC + 类卸载监控日志） =="
echo "    预期：S1 UNREACHABLE；S2 ALIVE(OTHER_CLD)；S3 ALIVE(THREAD)；"
echo "          S4 ALIVE(JNI_GLOBAL)；S5 观察 HotSpot 对存活实例的行为"
"$JAVA_HOME/bin/java" \
    -XX:+UseParallelGC \
    -XX:+TraceClassLoaderUnloadingDiag \
    -XX:+UnlockDiagnosticVMOptions \
    -Xms512m -Xmx512m -XX:MetaspaceSize=64m -XX:MaxMetaspaceSize=256m \
    -Djava.library.path="$(pwd)" \
    -cp classes CLDMain loaded-classes
