/*
 * Copyright (c) 2026, Ziya. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * 类卸载诊断模块（ClassLoader Unloading Diagnose）
 * ------------------------------------------------------------------
 * 【为什么要新增这个文件】
 * 需求背景：OSGi 等热部署场景中，"Bundle 卸载"（OSGi 层的逻辑卸载）
 * 与"ClassLoader 被 JVM 真正回收"（物理卸载）是两回事。OSGi 只能
 * 保证自己不再引用 ClassLoader，但无法感知：
 *   1) ClassLoader 是否真的已不可达（可能仍被线程、JNI、静态字段等外部引用）；
 *   2) 卸载失败时到底是哪一类引用（线程/JNI/静态字段/JVM 内部）卡住了它；
 *   3) 从某个 GC Root 到该 ClassLoader 的完整引用链（精确到字段/线程）。
 * 这三件事只有站在 JVM 内部（GC Root 视角）才能回答，Java 层/OSGi 层
 * 无法拿到，因此必须在 HotSpot 中新增诊断能力。
 *
 * 【设计原则（为什么这样设计）】
 * 1. 完全复用 HotSpot 现成的 GC Root 遍历入口（Threads::oops_do、
 *    JNIHandles::global_oops_do、SystemDictionary、CodeCache、
 *    Universe、StringTable、ObjectSynchronizer、JvmtiExport），
 *    不重写可达性算法——与 GC 判定保持同一套根集合，结果与 GC 一致；
 * 2. 诊断逻辑全部为"只读"：只遍历对象图、记录信息，绝不修改任何
 *    GC 状态（不碰 mark 位、不动引用字段），因此对现有功能零影响；
 * 3. 所有诊断操作封装在 VM_Operation 中，在 safepoint 内执行，
 *    保证对象图稳定（与 GC、jmap -histo 等既有诊断的上下文一致）；
 * 4. 默认零开销：没有任何常驻的遍历/统计逻辑，只有 JNI 接口被调用
 *    时才执行诊断，不影响正常 GC 与类卸载流程；
 * 5. 三个功能共用一次"正向 BFS（广度优先遍历对象图）"：
 *    - 功能一（存活检测）：通过 weak global ref + 一次真实 Full GC
 *      复用 GC 自身的判定（GC 之后 weak ref 是否被清空 = loader 是否
 *      真的可回收），以及零 GC 快照模式（读上一次类卸载 GC 的判定位）；
 *    - 功能二（失败原因归类）：BFS 中记录每条路径的 Root 类别，命中
 *      目标时汇总成原因位图；
 *    - 功能三（完整引用链）：BFS 为每个对象记录"前驱对象 + 字段偏移"，
 *      命中目标后沿前驱回溯到 GC Root，输出完整引用链。
 *
 * 【与参考方案（千问/豆包）的差异与修正】
 * - 豆包方案在 OopClosure::do_oop 中递归 obj->oop_iterate() 且无
 *   visited 去重，对象图存在环（a.f=b, b.f=a）时会死循环/爆栈；
 *   本实现改用显式队列 BFS + 开放寻址 visited 表，杜绝环问题；
 * - 千问方案"只标记不清理的探测 GC"需要在 GC 流程中途插入钩子并
 *   return 跳过清理，会破坏 GC 状态机；本实现的功能一改用
 *   "weak global ref + 一次真实 Full GC"，判定与 GC 100% 一致
 *   且不修改任何 GC 流程代码；
 * - 两个参考方案都未注意 mirror 对象（java.lang.Class）的 oop map
 *   被 HotSpot 特化为"仅静态字段"（InstanceMirrorKlass），因此
 *   引用链分析不会误把"类还没卸载"报告成"loader 被引用"；
 *   本实现明确利用该特性做静态字段分类。
 */
#ifndef SHARE_VM_CLASSFILE_CLASSLOADERDIAGNOSE_HPP
#define SHARE_VM_CLASSFILE_CLASSLOADERDIAGNOSE_HPP

#include "memory/allocation.hpp"
#include "oops/oop.hpp"
#include "runtime/handles.hpp"
#include "runtime/jniHandles.hpp"
#include "runtime/vm_operations.hpp"

/* 前置声明：避免头文件循环依赖（classLoaderData.hpp 依赖面较大） */
class ClassLoaderData;

/* ------------------ 功能一：存活检测的返回值常量 ------------------ */
/*
 * 为什么用 int 常量而不是枚举：这些常量同时被 JNI 层（jvm.cpp）、
 * 诊断实现（classLoaderDiagnose.cpp）和 Java 测试代码使用，
 * 保持为宏定义最简单，且便于在 jvm.h 中向 Java 侧文档化。
 */
#define CLD_DIAG_UNREACHABLE   0   /* loader 已不可达（可回收/已回收），无泄漏 */
#define CLD_DIAG_ALIVE         1   /* loader 仍可达，存在泄漏 */
#define CLD_DIAG_NOT_FOUND    -1   /* JVM 中找不到该 loader 对应的 CLD（已卸载或非法） */

/* ------------------ 功能二：卸载失败原因位图 ------------------ */
/*
 * 为什么归类为这六类：它们与 HotSpot GC Root 集合的天然分类一一对应，
 * 每一类都能被一个现成的 root 遍历入口独立验证，OSGi 侧据此即可
 * 直接定位到排查方向（清线程、删 JNI 引用、改静态缓存……）。
 */
#define CLD_DIAG_REASON_NONE             0
#define CLD_DIAG_REASON_ALIVE_INSTANCE  (1 << 0) /* 该 CLD 的类仍有存活实例对象 */
#define CLD_DIAG_REASON_OTHER_CLD       (1 << 1) /* 被其他 ClassLoader 的类（静态字段）引用 */
#define CLD_DIAG_REASON_THREAD          (1 << 2) /* 被线程栈 / JNI 局部引用 / ThreadLocal 持有 */
#define CLD_DIAG_REASON_JNI_GLOBAL      (1 << 3) /* 被 JNI NewGlobalRef 全局引用持有 */
#define CLD_DIAG_REASON_STATIC_FIELD    (1 << 4) /* 被本 CLD 类自身的静态字段引用 */
#define CLD_DIAG_REASON_JVM_INTERNAL    (1 << 5) /* 被 JVM 内部机制（Universe/StringTable/CodeCache/JVMTI 等）持有 */

/*
 * ClassLoaderDiagnose：诊断主逻辑（全部为静态函数，无状态）。
 * 为什么做成 AllStatic：诊断是一次性操作，无需实例状态；
 * 所有临时结构都在 safepoint 内的 ResourceMark/Arena 中分配，执行完即释放。
 */
class ClassLoaderDiagnose : public AllStatic {
 public:
  /* 诊断模式：对应需求中的三个功能 */
  enum DiagMode {
    MODE_SURVIVAL_SNAPSHOT, /* 功能一：零 GC 快照（读上一次类卸载 GC 的判定） */
    MODE_REASONS,           /* 功能二：卸载失败原因归类（BFS 分类） */
    MODE_CHAIN              /* 功能三：完整引用链分析（BFS + 回溯） */
  };

  /*
   * 诊断主入口。必须在 safepoint 内调用（由 VM_ClassLoaderDiagnose::doit 调用）。
   * loader     : 目标 ClassLoader 对象（oop）
   * max_depth  : 功能三的引用链最大深度（功能二忽略深度上限）
   * status     : 输出，CLD_DIAG_ALIVE / CLD_DIAG_UNREACHABLE / CLD_DIAG_NOT_FOUND
   * reasons    : 输出，功能二的原因位图（失败原因归类结果）
   * chain_out  : 输出，功能三的引用链文本（C 堆分配，调用方负责释放）
   */
  static void run(DiagMode mode, oop loader, int max_depth,
                  jint* status, jint* reasons, char** chain_out);

  /*
   * 判断 obj 是否属于"目标集合"：
   *   (a) loader 对象本身；
   *   (b) 目标 CLD 加载的类（其 Class 对象 mirror 或其实例/数组）。
   * 为什么把 mirror 也算目标：OSGi 泄漏中"Class 对象被外部缓存持有"
   * 是常见泄漏形态，必须能检出并输出到引用链中。
   */
  static bool is_target_object(oop obj, oop loader, ClassLoaderData* target_cld);
};

/*
 * VM_ClassLoaderDiagnose：在 safepoint 内执行诊断的 VM_Operation。
 * 为什么必须走 VM_Operation 而不是 JNI 层直接执行：
 *   - 遍历对象图/CLD 链表需要对象图稳定，只有 safepoint 保证这一点；
 *   - 与 jmap -histo（VM_HeapInspection）、GC 等所有诊断共用同一
 *     VM 线程执行机制，无需自造同步原语。
 * 为什么 loader 用 jweak（弱全局引用）而不是 Handle 保存：
 *   a) Handle 槽位于调用线程 handle area——功能二/三的 BFS 会扫描
 *      线程 JNI handle 区（THREAD 根），Handle 槽会把自己当成引用
 *      loader 的“泄漏源”，掩盖真实类别；
 *   b) 在 doit 中把 Handle 槽置 NULL 会破坏 handle area 不变量
 *      （chunk_oops_do 对每个槽断言 is_oop）；
 *   c) jweak 独立于线程 handle 区，BFS 前由 doit 销毁该句柄即可把
 *      诊断参数彻底移出根集合；排队期间若发生 GC 且 loader 已死，
 *      weak 被清空、doit 返回 NOT_FOUND——这与调用语义一致（对象
 *      已死自然无从分析）。
 */
class VM_ClassLoaderDiagnose : public VM_Operation {
 public:
  VM_ClassLoaderDiagnose(ClassLoaderDiagnose::DiagMode mode, jweak loader_weak, int max_depth)
    : _mode(mode), _loader_weak(loader_weak), _max_depth(max_depth),
      _status(CLD_DIAG_NOT_FOUND), _reasons(CLD_DIAG_REASON_NONE), _chain(NULL) {}

  /* 引用链文本由 C 堆分配（跨越 VM_Op 的 ResourceMark 生命周期），必须手动释放 */
  ~VM_ClassLoaderDiagnose() {
    if (_loader_weak != NULL) {
      JNIHandles::destroy_weak_global(_loader_weak);
    }
    if (_chain != NULL) {
      FREE_C_HEAP_ARRAY(char, _chain, mtInternal);
    }
  }

  VMOp_Type type() const { return VMOp_ClassLoaderDiagnose; }
  void doit();
  bool allow_nested_vm_operations() const { return false; }

  jint  status()  const { return _status;  }
  jint  reasons() const { return _reasons; }
  char* chain()   const { return _chain;   }

 private:
  ClassLoaderDiagnose::DiagMode _mode;   /* 诊断模式（三个功能之一） */
  jweak  _loader_weak;                   /* 目标 ClassLoader（弱全局引用，见类注释） */
  int    _max_depth;                    /* 引用链最大深度 */
  jint   _status;                       /* 功能一：存活状态 */
  jint   _reasons;                      /* 功能二：失败原因位图 */
  char*  _chain;                        /* 功能三：引用链文本（C 堆） */
};

#endif // SHARE_VM_CLASSFILE_CLASSLOADERDIAGNOSE_HPP
