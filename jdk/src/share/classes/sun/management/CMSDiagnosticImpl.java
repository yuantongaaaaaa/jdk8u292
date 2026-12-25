/*
 * Copyright (c) 2020, Oracle and/or its affiliates. All rights reserved.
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

package sun.management;

import javax.management.ObjectName;

/**
 * Local implementation of CMSDiagnosticMXBean.
 *
 * <p>This class is a customization of OpenJDK 8u292. Why a dedicated MXBean
 * instead of stuffing a method into MemoryPoolImpl (the approach suggested
 * by some reference designs):
 * <ul>
 *   <li>MemoryPoolMXBean is a standard javax.management interface. Adding
 *       a CMS-private method to its implementation breaks the purity of the
 *       standard interface, and JMX clients (e.g. the nginx-side JMX
 *       exporter) can never see an implementation-only method through the
 *       standard interface anyway.</li>
 *   <li>A standalone MXBean follows the proven HotSpotDiagnostic pattern:
 *       the interface lives in com.sun.management (@jdk.Exported, visible
 *       to clients), the implementation lives in sun.management, and the
 *       PlatformComponent enum auto-registers it into the platform
 *       MBeanServer, so the gateway can simply poll the ObjectName.</li>
 * </ul>
 *
 * <p>Native binding chain of getCMSTimeToExhaust0:
 *   Java_sun_management_CMSDiagnosticImpl_getCMSTimeToExhaust0
 *   (in libmanagement.so, see jdk/src/share/native/sun/management/
 *   CMSDiagnosticImpl.c) -&gt; jmm_interface-&gt;GetCMSTimeToExhaust(env) -&gt;
 *   HotSpot jmm_GetCMSTimeToExhaust() in services/management.cpp -&gt;
 *   CMSStats::time_until_cms_gen_full().
 */
class CMSDiagnosticImpl implements com.sun.management.CMSDiagnosticMXBean {

    /**
     * The ObjectName used when registering to the platform MBeanServer,
     * following the HotSpotDiagnostic pattern (the implementation class
     * provides its own ObjectName, which ManagementFactory uses when
     * registering platform components). The gateway (nginx-side JMX
     * exporter) polls attribute CMSTimeToExhaust by this name.
     */
    public ObjectName getObjectName() {
        return Util.newObjectName("com.sun.management:type=CMSDiagnostic");
    }

    /**
     * Returns the estimated time until CMS old generation exhaustion, in
     * seconds. See CMSDiagnosticMXBean javadoc for the semantics. The
     * HotSpot side guarantees -1.0 when statistics are not ready or CMS is
     * not in use; this method passes the value through untouched so that
     * the two layers never drift apart semantically.
     */
    public double getCMSTimeToExhaust() {
        return getCMSTimeToExhaust0();
    }

    private native double getCMSTimeToExhaust0();
}
