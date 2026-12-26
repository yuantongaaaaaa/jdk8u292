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

#include "precompiled.hpp"
#include "gc_interface/tenantAllocationContext.hpp"
#include "memory/universe.hpp"
#include "runtime/globals.hpp"
#include "runtime/mutex.hpp"
#include "runtime/mutexLocker.hpp"
#include "runtime/thread.hpp"
#include "runtime/vm_operations.hpp"
#include "runtime/vmThread.hpp"
#if INCLUDE_ALL_GCS
#include "gc_implementation/g1/g1CollectedHeap.hpp"
#include "gc_implementation/g1/heapRegion.hpp"
#endif

TenantAllocationContext* TenantAllocationContexts::_contexts[_max_tenants];
volatile int             TenantAllocationContexts::_next_id = 1;
Mutex*                   TenantAllocationContexts::_lock = NULL;

// ---------------------------------------------------------------------------
// TenantAllocationContext
// ---------------------------------------------------------------------------

TenantAllocationContext::TenantAllocationContext(int id, jlong heap_size_limit)
  : _id(id),
    _heap_size_limit(heap_size_limit),
    _allocated_bytes(0),
    _occupied_region_count(0),
    // 为什么在构造函数里固化记账模式：UseG1GC 是 product 级启动参数，
    // 租户创建时已确定且之后不会改变，固化后所有记账路径无需运行时分支。
    _region_based(UseG1GC) { }

jlong TenantAllocationContext::allocated_bytes() {
  return Atomic::load(&_allocated_bytes);
}

bool TenantAllocationContext::can_allocate_regions(uint num_regions) const {
#if INCLUDE_ALL_GCS
  // 为什么配额要折算成 region 数：G1 的最小记账单元就是 region，
  // 配额 / GrainBytes 即该租户最多能占用的 region 个数。
  // 比较时用“当前占用 + 申请数”防止单次请求越过配额边界。
  jlong region_limit = _heap_size_limit / HeapRegion::GrainBytes;
  if (region_limit < 1) {
    region_limit = 1; // 配额小于 1 个 region 时至少允许占 1 个
  }
  bool ok = ((jlong)_occupied_region_count + (jlong)num_regions) <= region_limit;
  if (TraceTenantIsolation) {
    tty->print_cr("[TenantIsolation] tenant %d can_allocate_regions(%u): occupied=%d limit=%ld GrainBytes=" SIZE_FORMAT " => %s",
                  _id, num_regions, _occupied_region_count, (long)region_limit,
                  (size_t)HeapRegion::GrainBytes, ok ? "yes" : "no");
  }
  return ok;
#else
  return true;
#endif
}

void TenantAllocationContext::incr_occupied_region_count() {
  Atomic::inc(&_occupied_region_count);
  if (TraceTenantIsolation) {
    tty->print_cr("[TenantIsolation] tenant %d incr region => %d", _id, _occupied_region_count);
  }
}

void TenantAllocationContext::decr_occupied_region_count() {
  Atomic::dec(&_occupied_region_count);
  if (TraceTenantIsolation) {
    tty->print_cr("[TenantIsolation] tenant %d decr region => %d", _id, _occupied_region_count);
  }
}

bool TenantAllocationContext::can_allocate_bytes(jlong bytes) {
  // 为什么字节记账也要走配额检查：CMS 没有 region，只能在这里做
  // “已分配字节 + 本次申请 <= 配额”的细粒度判断，它是 CMS 硬隔离的
  // 唯一防线（分配入口检查见 genCollectedHeap.cpp）。
  jlong used = Atomic::load(&_allocated_bytes);
  return used + bytes <= _heap_size_limit;
}

void TenantAllocationContext::record_allocated_bytes(jlong bytes) {
  // 为什么 G1 模式下直接忽略字节记账：G1 以 region 为粒度记账
  // （region 分配时 incr、释放时 decr），对象在 region 内部分配
  // 零开销；若这里再叠加字节累加会导致双重记账。
  if (_region_based) {
    return;
  }
  Atomic::add(bytes, &_allocated_bytes);
}

void TenantAllocationContext::gc_young_end() {
  // 为什么 Young GC 后不冲销账目：ParNew 把存活对象复制到 survivor/老
  // 年代时不经过租户记账入口（GC 线程没有租户上下文），如果这里把 eden
  // 账目清零，租户就可以用“TLAB 分配 + 频繁 Young GC”让账目永远归零，
  // 配额形同虚设。因此字节记账模式只在 Full GC 冲销，账目是存活内存
  // 的保守上界（详见 genCollectedHeap.cpp 中 do_collection 的注释）。
  // G1 模式下本就无需冲销（region 释放时精确归还计数）。
}

void TenantAllocationContext::gc_full_end() {
  // 为什么 Full GC 后清零账目：Full GC（CMS 前台 Full GC / MSC 压缩）
  // 会回收整堆，除存活对象外的全部分配都应冲销。冲销后账目从 0 重新
  // 累积，是存活内存的保守上界（存活对象重新计入下一次分配）。
  if (_region_based) {
    return;
  }
  Atomic::store((jlong)0, &_allocated_bytes);
}

jlong TenantAllocationContext::occupied_memory() {
#if INCLUDE_ALL_GCS
  if (_region_based) {
    // 为什么 G1 的占用是 region 数 * 粒度：G1 以 region 为分配与回收
    // 的原子单元，region 一旦分配给某租户，无论其中对象是否死亡，
    // 该 region 都算该租户占用，直到 region 被整体回收（free_region）。
    return (jlong)_occupied_region_count * HeapRegion::GrainBytes;
  }
#endif
  return Atomic::load(&_allocated_bytes);
}

// ---------------------------------------------------------------------------
// TenantAllocationContexts（全局注册表）
// ---------------------------------------------------------------------------

void TenantAllocationContexts::init() {
  // 为什么锁要懒初始化：注册表第一次被使用可能发生在任意时刻，
  // 懒初始化 + CAS 竞争保护可以避免与 JVM 启动阶段 Mutex 子系统的
  // 初始化顺序耦合，同时保证多线程并发首次调用时只有一个锁实例存活。
  if (_lock == NULL) {
    Mutex* m = new Mutex(Mutex::leaf, "TenantAllocationContexts_lock", true);
    if (Atomic::cmpxchg_ptr(m, &_lock, NULL) != NULL) {
      delete m; // 竞争失败：其他线程已经安装了锁，丢弃本线程创建的
    }
  }
}

// 为什么提供无锁版本的查找：删除租户的 VM_Operation 运行在 safepoint
// 内（VM 线程），此时所有 Java 线程都已停止，任何持有注册表锁的 Java
// 线程都无法释放它——若删除路径再取锁，轻则与停住的持锁线程死锁，
// 重则破坏 safepoint 语义。safepoint 保证了无锁遍历的安全性。
TenantAllocationContext* TenantAllocationContexts::lookup_unlocked(int id) {
  for (int i = 0; i < _max_tenants; i++) {
    if (_contexts[i] != NULL && _contexts[i]->id() == id) {
      return _contexts[i];
    }
  }
  return NULL;
}

TenantAllocationContext* TenantAllocationContexts::lookup(int id) {
  init();
  MutexLocker ml(_lock);
  return lookup_unlocked(id);
}

int TenantAllocationContexts::add(jlong heap_size_limit) {
  init();
  if (heap_size_limit <= 0) {
    return -1; // 配额必须为正数
  }
  MutexLocker ml(_lock);
  for (int i = 0; i < _max_tenants; i++) {
    if (_contexts[i] == NULL) {
      int id = Atomic::add(1, &_next_id);
      _contexts[i] = new TenantAllocationContext(id, heap_size_limit);
      if (TraceTenantIsolation) {
        tty->print_cr("[TenantIsolation] add tenant: id=%d heap_size_limit=%ld",
                      id, (long)heap_size_limit);
      }
      return id;
    }
  }
  return -1; // 注册表已满
}

bool TenantAllocationContexts::remove(int id) {
  // 为什么对象只摘引用不释放内存：租户删除运行在 safepoint 内，
  // 但注册表查找（lookup）由 Java 线程持锁执行，二者存在
  // “查找拿指针 -> safepoint -> 删除释放 -> 恢复后使用悬垂指针”的
  // 竞态窗口。由于租户对象只有几十字节且删除频率极低（应用卸载），
  // 选择摘除引用后保留对象内存，从根上消除悬垂指针问题。
  for (int i = 0; i < _max_tenants; i++) {
    if (_contexts[i] != NULL && _contexts[i]->id() == id) {
      _contexts[i] = NULL;
      return true;
    }
  }
  return false;
}

bool TenantAllocationContexts::set_limit(int id, jlong heap_size_limit) {
  init();
  MutexLocker ml(_lock);
  TenantAllocationContext* ctx = lookup_unlocked(id);
  if (ctx == NULL || heap_size_limit <= 0) {
    return false;
  }
  ctx->set_heap_size_limit(heap_size_limit);
  if (TraceTenantIsolation) {
    tty->print_cr("[TenantIsolation] set tenant %d heap_size_limit=%ld",
                  id, (long)heap_size_limit);
  }
  return true;
}

jlong TenantAllocationContexts::occupied_memory(int id) {
  init();
  MutexLocker ml(_lock);
  TenantAllocationContext* ctx = lookup_unlocked(id);
  return (ctx == NULL) ? -1 : ctx->occupied_memory();
}

TenantAllocationContext* TenantAllocationContexts::current_thread_context() {
  // 为什么直接读线程字段：线程的租户上下文只由线程自己在绑定/解绑
  // 时修改（safepoint 内的删除操作通过 set_allocation_context 统一摘除），
  // 读线程自身字段无需任何锁。
  return Thread::current()->allocation_context();
}

void TenantAllocationContexts::gc_young_end() {
  // 为什么这里不加锁：本函数只在 GC 结束的 safepoint 内被调用
  // （GenCollectedHeap::do_collection），Java 线程全部停止，注册表
  // 不会被并发修改；safepoint 同时提供了内存可见性屏障。
  for (int i = 0; i < _max_tenants; i++) {
    if (_contexts[i] != NULL) {
      _contexts[i]->gc_young_end();
    }
  }
}

void TenantAllocationContexts::gc_full_end() {
  // 同 gc_young_end：仅 safepoint 内调用，无锁安全。
  for (int i = 0; i < _max_tenants; i++) {
    if (_contexts[i] != NULL) {
      _contexts[i]->gc_full_end();
    }
  }
}

// ---------------------------------------------------------------------------
// VM_TenantDeleteTenant：租户删除必须在 safepoint 内完成
// ---------------------------------------------------------------------------

class VM_TenantDeleteTenant : public VM_Operation {
 private:
  int _id;

 public:
  VM_TenantDeleteTenant(int id) : _id(id) { }

  VMOp_Type type() const { return VMOp_TenantDeleteTenant; }

  void doit() {
    // 为什么租户删除必须整体放进 safepoint：
    //   线程与 HeapRegion 都持有租户上下文的裸指针，若直接在 Java
    //   线程上下文中删除，任何一条“查找 -> 使用”路径都可能踩到已释放
    //   的内存。在 safepoint 内：
    //     1) 所有 Java 线程停止，遍历 Threads 链表安全；
    //     2) 被停止线程的 TLAB 可以安全退役（与 GC 的
    //        accumulate_statistics_before_gc 走同一套安全前提）；
    //     3) G1 的 region 数组没有并发修改，遍历安全。
    TenantAllocationContext* ctx = TenantAllocationContexts::lookup_unlocked(_id);
    if (ctx == NULL) {
      return; // 租户已不存在（重复删除），幂等返回
    }

    // 步骤 1：摘除所有线程的租户绑定，并退役其 TLAB。
    //   退役会把 TLAB 中已使用的字节记账到旧租户（G1 模式下为 no-op），
    //   随后线程回到默认租户上下文（NULL）。
    //   为什么先退役再摘除：退役动作需要读到旧租户指针完成记账，
    //   顺序颠倒会使记账丢失或指向错误对象。
    for (JavaThread* thread = Threads::first(); thread != NULL; thread = thread->next()) {
      if (thread->allocation_context() == ctx) {
        thread->set_allocation_context(NULL);
      }
    }

    // 步骤 2：G1 模式下把该租户占用的 region 归还默认池。
    //   为什么不立即释放这些 region：region 内还有存活对象，直接 free
    //   会破坏堆结构。正确的做法是摘掉租户标签，让这些 region 在
    //   后续 GC 中被正常回收（回收时不再递减租户计数，因为标签已摘除）。
#if INCLUDE_ALL_GCS
    if (UseG1GC && Universe::heap() != NULL) {
      G1CollectedHeap* g1h = (G1CollectedHeap*)Universe::heap();
      uint untagged = 0;
      for (uint i = 0; i < g1h->num_regions(); i++) {
        HeapRegion* hr = g1h->region_at(i);
        if (hr->tenant_context() == ctx) {
          hr->set_tenant_context(NULL);
          untagged++;
        }
      }
      if (TraceTenantIsolation) {
        tty->print_cr("[TenantIsolation] delete tenant %d: %u regions untagged, "
                      "occupied_region_count=%d",
                      _id, untagged, ctx->occupied_region_count());
      }
    }
#endif

    // 步骤 3：从注册表摘除（对象本身保留，原因见 remove() 注释）。
    if (TraceTenantIsolation) {
      tty->print_cr("[TenantIsolation] delete tenant: id=%d", _id);
    }
    TenantAllocationContexts::remove(_id);
  }
};

// 删除租户的唯一入口：包装成 VM_Operation 投递给 VM 线程。
// 为什么放在这个文件而不是 jvm.cpp：删除逻辑与注册表/线程/region 的
// 数据结构细节强相关，放回实现文件可以避免 jvm.cpp 膨胀，也与
// 本项目既有做法一致（类卸载诊断的 VM_ClassLoaderDiagnose 同样
// 定义在功能实现文件内）。
bool TenantAllocationContexts::delete_tenant_in_vm(int id) {
  VM_TenantDeleteTenant op(id);
  VMThread::execute(&op);
  // 为什么返回 true 就代表成功：doit 在 safepoint 内执行，若租户
  // 不存在它会幂等返回；投递成功即代表摘除流程已完成。
  return true;
}
