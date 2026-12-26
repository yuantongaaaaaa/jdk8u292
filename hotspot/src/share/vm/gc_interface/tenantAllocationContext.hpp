/*
 * Copyright (c) 2014, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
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
 *
 */

#ifndef SHARE_VM_GC_INTERFACE_TENANTALLOCATIONCONTEXT_HPP
#define SHARE_VM_GC_INTERFACE_TENANTALLOCATIONCONTEXT_HPP

#include "memory/allocation.hpp"
#include "runtime/atomic.hpp"

// ---------------------------------------------------------------------------
// 多租户内存硬隔离：租户分配上下文（TenantAllocationContext）
// ---------------------------------------------------------------------------
// 为什么需要这个类：
//   在多租户（multi-tenant）场景下，同一个 JVM 进程承载多个应用（租户），
//   每个租户都需要一个“内存配额”来保证互不挤占：单个租户内存泄漏或突发
//   流量，最多只能耗尽自己的配额，而不能拖垮整个 JVM。这就是“硬隔离”。
//
// 为什么采用“两套记账模式”的统一设计（对参考实现文档的指正）：
//   参考文档为 G1 与 CMS 分别设计了 G1TenantAllocationContext 和
//   CmsTenantAllocationContext 两套类。经分析，两者的“租户生命周期管理”
//   （增删改查、线程绑定、配额检查入口）是完全重合的，真正的差异只在
//   “占用内存如何记账”这一点上：
//     - G1：堆被划分为等大的 HeapRegion，天然以 region 为粒度打租户标签，
//           记账 = occupied_region_count * GrainBytes，精确且零额外扫描；
//     - CMS/ParNew：没有 region 概念，只能对每次对象分配做字节级记账，
//           GC 回收时按“整代回收”近似冲销（详见 genCollectedHeap.cpp 注释）。
//   因此这里将两套类合并为一个类 + 一个全局注册表，用 _region_based 标志
//   区分记账模式。这样：
//     1) 线程绑定、JNI 接口、TLAB 隔离等公共逻辑只写一份，减少 50% 代码；
//     2) 两套记账不互相干扰（region 模式忽略字节记账，字节模式忽略 region 计数）；
//     3) 后续若要支持其他收集器，只需扩展记账模式，无需新开注册表。
//
// 为什么这个文件放在 gc_interface 而不是 g1 子目录：
//   租户上下文被 Thread（runtime 层）、TLAB（memory 层）、GenCollectedHeap
//   （CMS/Serial）、G1CollectedHeap、jvm.cpp（JNI 层）共同引用，属于
//   “GC 无关的公共基础设施”，必须随所有构建（含仅 Serial/Parallel 的
//   裁剪构建）一起编译。gc_interface 目录正好满足这个约束。
// ---------------------------------------------------------------------------

class TenantAllocationContext;

// 单个租户的分配上下文：记录配额与当前占用。
// 对象实例由 TenantAllocationContexts 注册表统一创建/销毁，
// 外部（线程、HeapRegion、分配路径）只持有裸指针引用。
class TenantAllocationContext : public CHeapObj<mtGC> {
 private:
  int             _id;                     // 租户 ID（1 起始，0 保留给默认租户）
  jlong           _heap_size_limit;        // 租户内存配额（字节）
  volatile jlong  _allocated_bytes;        // CMS 记账模式：自上次 Full GC 以来已分配字节数（原子累加）
  volatile jint   _occupied_region_count;  // G1 记账模式：占用 region 数（原子增减）
  bool            _region_based;           // true=G1 region 记账；false=CMS 字节记账

 public:
  TenantAllocationContext(int id, jlong heap_size_limit);

  int      id() const                { return _id; }
  jlong    heap_size_limit() const   { return _heap_size_limit; }
  bool     region_based() const      { return _region_based; }

  void     set_heap_size_limit(jlong limit) { _heap_size_limit = limit; }

  // ---- G1：region 级配额与记账（仅 UseG1GC 时被调用） ----
  // 为什么以 region 为单位而不是字节：
  //   G1 的对象分配发生在已分配的 region 内部（TLAB/直接分配都是无锁的
  //   bump-pointer），只有 region 耗尽才会走到 MutatorAllocRegion::
  //   allocate_new_region。因此配额检查只需在“申请新 region”这一粗粒度
  //   入口做一次，正常对象分配零开销。若用字节记账，每次对象分配都要
  //   过一遍原子加，性能损失不可接受（这也是参考文档的核心结论）。
  jint     occupied_region_count() const { return _occupied_region_count; }

  // 当前租户是否还能再申请 num_regions 个 region（不超过配额折算的 region 上限）
  bool     can_allocate_regions(uint num_regions) const;
  void     incr_occupied_region_count();
  void     decr_occupied_region_count();

  // ---- CMS/ParNew：字节级配额与记账 ----
  // 为什么 CMS 必须做字节记账：
  //   CMS 没有 region 这种天然可打标签的分配单元，无法“按块”归属租户，
  //   只能在分配入口（TLAB 退役 / eden 直接分配 / 老年代分配 / 大对象）
  //   处按字节累加。GC 回收时无法精确知道每个租户有多少字节死亡（没有
  //   对象头租户标记），所以采用“单计数器 + 仅 Full GC 冲销”的保守方案：
  //   计数器 = 自上次 Full GC 以来该租户的累计分配量，是存活内存的
  //   上界——宁可让租户提早触顶 OOM（保守偏差），也绝不允许配额被
  //   GC 重置绕过（见 genCollectedHeap.cpp 中 do_collection 的注释）。
  jlong    allocated_bytes();
  // 配额检查：已分配字节 + 待分配字节 <= 配额？
  bool     can_allocate_bytes(jlong bytes);
  // 记账：分配成功时把 bytes 计入
  void     record_allocated_bytes(jlong bytes);
  // GC 冲销：Young GC 后不冲销（为什么：ParNew 把存活对象复制到老年代
  //   时不经过租户记账入口，若冲销 eden 账目，租户可以用“TLAB 分配 +
  //   频繁 Young GC”的方式让账目永远归零，配额形同虚设）。
  void     gc_young_end();
  // GC 冲销：Full GC 后整堆回收，账目从 0 重新累积（保守上界）
  void     gc_full_end();

  // 当前占用的内存（字节）：G1 按 region 折算，CMS 按已分配字节。
  // 该接口就是 JVM_GetTenantOccupiedMemory 的数据来源。
  jlong    occupied_memory();
};

// 全局租户注册表：负责租户上下文的增删改查与生命周期管理。
class TenantAllocationContexts : AllStatic {
 private:
  // 为什么固定上限而不是动态扩容：
  //   租户数量等于“同一 JVM 中部署的应用数”，生产环境通常是几十到一两百，
  //   512 的固定上限足够且避免动态扩容带来的锁与指针失效问题
  //   （线程/region 持有裸指针，数组扩容会使所有指针失效，非常危险）。
  static const int _max_tenants = 512;

  static TenantAllocationContext* _contexts[_max_tenants];
  static volatile int             _next_id;   // 自增 ID 分配器
  static Mutex*                   _lock;      // 懒初始化的注册表锁
  static volatile bool            _initialized;

  // 初始化注册表（懒执行）
  static void init();

 public:
  // 创建租户，返回租户 ID；失败（如超上限）返回 -1。
  // 为什么需要在这里决定记账模式：租户创建于 Java 层（Tomcat 应用启动），
  // 此时 UseG1GC 已经确定且整个 JVM 生命周期内不会再变化，所以可以在
  // 创建时一次性固化 _region_based，之后所有记账路径无分支判断开销。
  static int  add(jlong heap_size_limit);

  // 删除租户。必须在 safepoint（VM_Operation）内调用，见
  // VM_TenantDeleteTenant::doit()：那里先把所有绑定线程与 region
  // 的引用摘除，再回来真正销毁对象，防止悬垂指针。
  static bool remove(int id);

  // 按 ID 查找租户上下文，不存在返回 NULL
  static TenantAllocationContext* lookup(int id);

  // 无锁查找（仅供 safepoint 内的删除 VM_Operation 使用），
  // 为什么公开它：VM_TenantDeleteTenant 定义在本 .cpp 文件中且不在
  // 类内，需要访问该内部接口；Java 线程在 safepoint 内全部停止，
  // 无锁遍历是安全的（详见 tenantAllocationContext.cpp 的注释）。
  static TenantAllocationContext* lookup_unlocked(int id);

  // 删除租户的唯一入口：包装成 VM_Operation 投递给 VM 线程，
  // 在 safepoint 内完成线程解绑、TLAB 退役、region 摘标签与注册表摘除。
  static bool delete_tenant_in_vm(int id);

  // 修改租户配额
  static bool set_limit(int id, jlong heap_size_limit);

  // 查询租户当前占用内存（字节），不存在返回 -1
  static jlong occupied_memory(int id);

  // 当前线程绑定的租户上下文，未绑定返回 NULL
  static TenantAllocationContext* current_thread_context();

  // GC 后统一冲销所有租户账目（CMS 字节记账模式专用）
  static void gc_young_end();
  static void gc_full_end();
};

#endif // SHARE_VM_GC_INTERFACE_TENANTALLOCATIONCONTEXT_HPP
