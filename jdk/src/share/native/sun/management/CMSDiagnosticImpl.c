/*
 * Copyright (c) 2003, 2020, Oracle and/or its affiliates. All rights reserved.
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

/*
 * =====================================================================
 * 本项目（OpenJDK 8u292 定制版）新增文件。
 *
 * 为什么新增本文件：
 *   JDK 侧的 libmanagement.so 是 JMM 私有接口的 JNI 代理层：Java 类
 *   （sun.management.*）声明的 native 方法全部在 libmanagement.so 中
 *   绑定，再由各 .c 文件通过 jmm_interface 函数指针表转发给 HotSpot
 *   （参见同目录 management.c 的 JNI_OnLoad 与 VMManagementImpl.c）。
 *
 *   为了把 HotSpot 新增的 jmm_GetCMSTimeToExhaust()（老年代预计耗尽
 *   时间）桥接到 Java 层新类 sun.management.CMSDiagnosticImpl，参照
 *   VMManagementImpl.c 的既有模式新增本文件：
 *     Java_sun_management_CMSDiagnosticImpl_getCMSTimeToExhaust0
 *         -> jmm_interface->GetCMSTimeToExhaust(env)
 *
 * 为什么不直接写在 VMManagementImpl.c 里：
 *   该文件只服务于 sun.management.VMManagementImpl 这一个 Java 类，
 *   Java 层的 CMS 诊断 MXBean（CMSDiagnosticImpl）是独立类，JNI 命名
 *   约定要求函数名与类名一一对应，拆到本文件职责更清晰，且被
 *   BUILD_LIBMANAGEMENT_SRC 目录级编译规则自动纳入，无需改 make 文件。
 * =====================================================================
 */

#include <jni.h>
#include "management.h"
#include "sun_management_CMSDiagnosticImpl.h"

/*
 * 转发实现：直接把 HotSpot 侧 jmm_GetCMSTimeToExhaust() 的返回值
 * 透传给 Java 层。返回值语义（秒，统计未就绪或非 CMS 返回 -1.0）
 * 由 HotSpot 侧保证，本函数不做任何加工，避免两层语义漂移。
 */
JNIEXPORT jdouble JNICALL
Java_sun_management_CMSDiagnosticImpl_getCMSTimeToExhaust0
  (JNIEnv *env, jobject dummy)
{
    return jmm_interface->GetCMSTimeToExhaust(env);
}
