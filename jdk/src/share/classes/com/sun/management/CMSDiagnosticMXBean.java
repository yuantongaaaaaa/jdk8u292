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

package com.sun.management;

import java.lang.management.PlatformManagedObject;

/**
 * Diagnostic management interface for the CMS (Concurrent Mark Sweep)
 * garbage collector.
 *
 * <p>This interface is a customization of OpenJDK 8u292. Why it was added:
 * production services running with CMS can hit promotion failures during
 * traffic spikes, when the old generation fills faster than the concurrent
 * collector can reclaim it. The resulting STW Full GC pauses can last
 * seconds. This MXBean exposes the HotSpot-internal prediction of "how many
 * seconds until the CMS old generation is exhausted", so that an external
 * gateway (e.g. nginx) can poll it and start shedding load (10%-20% rate
 * limiting) *before* exhaustion, trading a few rejected requests for
 * avoiding multi-second Full GC stalls.
 *
 * <p>The MXBean is registered to the platform MBeanServer just like other
 * platform MXBeans. The <tt>ObjectName</tt> for uniquely identifying it is:
 * <blockquote>
 *    <tt>com.sun.management:type=CMSDiagnostic</tt>
 * </blockquote>
 * It can be obtained by calling the
 * {@link PlatformManagedObject#getObjectName} method.
 *
 * @see ManagementFactory#getPlatformMXBeans(Class)
 */
@jdk.Exported
public interface CMSDiagnosticMXBean extends PlatformManagedObject {
    /**
     * Returns the estimated time, in seconds, until the CMS old generation
     * is exhausted.
     *
     * <p>The value is computed by HotSpot's
     * CMSStats::time_until_cms_gen_full(): the old generation free space
     * (minus the expected promotion for the next minor collection, scaled
     * by a safety factor) divided by the old generation consumption rate
     * (promotion rate + direct allocation rate).
     *
     * <p>Contract with the gateway (nginx) side:
     * <ul>
     *   <li>&gt;= 0.0: estimated seconds until exhaustion. The smaller the
     *       value the closer to exhaustion. Gateway convention: start
     *       10%-20% rate limiting when the value drops below 30 seconds.</li>
     *   <li>-1.0: statistics are not ready yet (at least one young GC and
     *       one CMS cycle must have completed), or the CMS collector is not
     *       in use (G1 / Parallel / Serial). Gateway convention: treat -1
     *       as "no signal", do not rate limit.</li>
     * </ul>
     *
     * @return estimated seconds until CMS old generation exhaustion,
     *         or -1.0 when the statistics are unavailable.
     */
    public double getCMSTimeToExhaust();
}
