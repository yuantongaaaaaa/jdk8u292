#!/bin/bash
# openjdk8u292 多租户内存硬隔离（TLAB/G1/CMS）JNI 接口 —— 编译 + 运行测试
#
# 前置条件：
#   1) 已用本工程修改后的 hotspot 源码构建出 libjvm.so（含 JVM_AddTenant /
#      JVM_DeleteTenant / JVM_SetTenantHeapLimit / JVM_GetTenantOccupiedMemory /
#      JVM_SetThreadTenantContext / JVM_GetThreadTenantContext 六个导出符号）
#   2) JAVA_HOME 指向该定制 JDK（如 build/linux-x86_64-normal-server-slowdebug/images/j2sdk-image）
#
# 用法: JAVA_HOME=/path/to/custom-jdk ./run.sh
set -e

if [ -z "$JAVA_HOME" ]; then
    echo "请先设置 JAVA_HOME 指向定制 JDK" >&2
    exit 1
fi

cd "$(dirname "$0")"

echo "== 1/3 编译 JNI 包装库 libtenant_test.so =="
gcc -shared -fPIC -O2 \
    -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    src/native/tenant_test.c -o libtenant_test.so -ldl

echo "== 2/3 编译 Java =="
rm -rf classes && mkdir -p classes
"$JAVA_HOME/bin/javac" -encoding UTF-8 \
    -d classes src/com/example/TenantContainer.java TenantIsolationMain.java

echo "== 3/3 运行测试 =="
echo ""
echo "#################### 场景一：G1（region 粒度硬隔离） ####################"
"$JAVA_HOME/bin/java" \
    -XX:+UseG1GC \
    -XX:+PrintGCDetails -XX:+PrintGCCause \
    -XX:+TraceTenantIsolation \
    -Djava.library.path="$(pwd)" \
    -Xms512m -Xmx512m \
    -cp classes TenantIsolationMain
G1_RC=$?

echo ""
echo "#################### 场景二：CMS（字节记账式硬隔离） ####################"
"$JAVA_HOME/bin/java" \
    -XX:+UseConcMarkSweepGC \
    -XX:+PrintGCDetails -XX:+PrintGCCause \
    -XX:+TraceTenantIsolation \
    -Djava.library.path="$(pwd)" \
    -Xms512m -Xmx512m -XX:NewSize=128m -XX:MaxNewSize=128m \
    -cp classes TenantIsolationMain
CMS_RC=$?

echo ""
if [ "$G1_RC" -eq 0 ] && [ "$CMS_RC" -eq 0 ]; then
    echo "== 全部通过：G1=$G1_RC CMS=$CMS_RC EXIT=0 =="
    exit 0
else
    echo "== 存在失败：G1=$G1_RC CMS=$CMS_RC ==" >&2
    exit 1
fi
