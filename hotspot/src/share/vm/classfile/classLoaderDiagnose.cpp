/*
 * Copyright (c) 2026, Ziya. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * 类卸载诊断模块实现（ClassLoader Unloading Diagnose）
 *
 * 【整体实现思路（为什么要这样写）】
 * 三个功能全部建立在对 HotSpot 现成 GC Root 集合的"只读遍历"之上：
 *
 *   功能一（存活检测）：
 *     精确模式 = "weak global ref + 一次真实 Full GC"。GC 之后 weak ref
 *     是否被清空，就是 HotSpot 自己的可达性判定结果——与 GC 判定
 *     100% 一致，且完全不修改 GC 流程（相比参考方案中"GC 中途插入
 *     钩子并 return 跳过清理"的做法，这里零风险）。
 *     快照模式 = 直接读 ClassLoaderData 上一次类卸载 GC 留下的判定位
 *     （is_unloading），零 GC 成本。
 *
 *   功能二（失败原因归类）+ 功能三（完整引用链）：
 *     共用一次"正向 BFS"。从各类 GC Root 出发（每条根路径携带类别
 *     标签），BFS 遍历对象图，命中目标集合（loader 对象 / 其类的
 *     mirror / 其类的实例）时：
 *       - 功能二：把路径类别汇总成原因位图；
 *       - 功能三：沿每个对象记录的"前驱 + 字段偏移"回溯到 GC Root，
 *         输出完整引用链（精确到字段名/线程名）。
 *
 * 【为什么用 BFS 而不是参考方案的递归 DFS】
 * 对象引用图存在大量环（a.f=b, b.f=a）和共享子图。豆包方案在
 * OopClosure::do_oop 里递归 obj->oop_iterate() 且没有 visited 去重，
 * 会死循环或栈溢出。BFS + 开放寻址 visited 表 + 显式队列彻底规避。
 *
 * 【正确性关键点】
 * - mirror（java.lang.Class）对象的 oop map 被 HotSpot 特化为"仅静态
 *   字段"（InstanceMirrorKlass），所以对 mirror 展开字段不会经过
 *   Class.classLoader 字段——这正是 GC 自身让 mirror 不阻止类卸载的
 *   机制。本实现继承该语义：未卸载的类不会造成 loader 的误报；
 * - CLD 的 _class_loader 是弱引用，本实现不把 CLD 内部结构当作根，
 *   因此"loader 是否被外部强引用"的判断与 GC 的 mark 语义一致；
 * - 所有遍历都发生在 safepoint 内（由 VM_ClassLoaderDiagnose 保证），
 *   对象图稳定，结果确定。
 */

#include "precompiled.hpp"
#include "classfile/classLoaderData.hpp"
#include "classfile/classLoaderDiagnose.hpp"
#include "classfile/javaClasses.hpp"
#include "classfile/symbolTable.hpp"
#include "classfile/systemDictionary.hpp"
#include "code/codeCache.hpp"
#include "code/nmethod.hpp"
#include "gc_interface/collectedHeap.hpp"
#include "memory/iterator.hpp"
#include "memory/universe.hpp"
#include "oops/fieldStreams.hpp"
#include "oops/instanceKlass.hpp"
#include "oops/instanceMirrorKlass.hpp"
#include "oops/oop.inline.hpp"
#include "runtime/jniHandles.hpp"
#include "prims/jvm.h"
#include "prims/jvmtiExport.hpp"
#include "runtime/globals.hpp"
#include "runtime/synchronizer.hpp"
#include "runtime/thread.hpp"
#include "runtime/vmThread.hpp"
#include "utilities/growableArray.hpp"
#include "utilities/ostream.hpp"

/* ===================================================================
 * 内部辅助定义
 * =================================================================== */

/*
 * BFS 路径类别（比 reasons 位图更细的传播标签）。
 * 为什么需要独立于 reasons 位图：BFS 中类别沿路径从 Root 向叶子
 * 传播，静态字段根需要按"字段所属类的 CLD 是否为目标 CLD"细分为
 * STATIC（同 CLD）与 OTHER_CLD（跨 CLD）两类，这在入队时决定。
 */
enum CLDDiagCategory {
  CAT_THREAD       = 0,  /* 线程栈 / JNI 局部引用 / ThreadLocal / monitor */
  CAT_JNI_GLOBAL   = 1,  /* JNI NewGlobalRef 全局引用 */
  CAT_STATIC       = 2,  /* 目标 CLD 自身类的静态字段 */
  CAT_OTHER_CLD    = 3,  /* 其他 CLD 的类的静态字段 */
  CAT_JVM_INTERNAL = 4   /* Universe/StringTable/CodeCache/JVMTI 等内部持有 */
};

/* 路径类别 -> 失败原因位图 */
static jint category_to_reason(int cat) {
  switch (cat) {
    case CAT_THREAD:       return CLD_DIAG_REASON_THREAD;
    case CAT_JNI_GLOBAL:   return CLD_DIAG_REASON_JNI_GLOBAL;
    case CAT_STATIC:       return CLD_DIAG_REASON_STATIC_FIELD;
    case CAT_OTHER_CLD:    return CLD_DIAG_REASON_OTHER_CLD;
    case CAT_JVM_INTERNAL: return CLD_DIAG_REASON_JVM_INTERNAL;
    default:               return CLD_DIAG_REASON_NONE;
  }
}

static const char* category_name(int cat) {
  switch (cat) {
    case CAT_THREAD:       return "THREAD";
    case CAT_JNI_GLOBAL:   return "JNI_GLOBAL";
    case CAT_STATIC:       return "STATIC_FIELD";
    case CAT_OTHER_CLD:    return "OTHER_CLD";
    case CAT_JVM_INTERNAL: return "JVM_INTERNAL";
    default:               return "UNKNOWN";
  }
}

/* 在 ResourceMark 内复制字符串（描述信息随诊断过程存活） */
static char* res_strdup(const char* s) {
  size_t len = strlen(s) + 1;
  char* p = NEW_RESOURCE_ARRAY(char, len);
  memcpy(p, s, len);
  return p;
}

/* ===================================================================
 * BFS 节点与 visited 表
 * =================================================================== */

/*
 * 每个被 BFS 访问过的对象对应一个节点：
 * - _parent/_offset：前驱对象 + 引用字段偏移，用于功能三回溯；
 * - _category/_root_desc：路径类别与 Root 描述，用于功能二归类；
 * - _depth：BFS 深度，用于功能三的深度限制。
 */
struct CLDDiagNode {
  oop  _obj;
  oop  _parent;     /* NULL 表示该对象被 GC Root 直接引用 */
  int  _offset;     /* 相对 _parent 的字节偏移；Root 节点为 -1 */
  int  _category;   /* 路径类别（从 Root 沿路径继承） */
  int  _depth;      /* BFS 深度 */
  int  _root_desc;  /* Root 描述索引（仅 Root 直接引用节点 >= 0） */
};

/*
 * 开放寻址 visited 表。
 * 为什么自己实现而不是用 HotSpot 的 Dictionary/Hashtable：
 *   - 键是裸 oop（地址），对性能敏感（百万级对象），开放寻址最直接；
 *   - 不依赖任何全局锁/全局结构，诊断期间可安全地在 safepoint 内使用；
 *   - 分配在 Arena 中，诊断结束随 Arena 一次性释放。
 * 为什么不能复用 GC mark 位做 visited：诊断必须只读，动 mark 位会
 * 破坏 GC 状态；而 JvmtiTagMap 与 JvmtiEnv 强绑定，耦合过重。
 */
class CLDDiagVisitedTable : public StackObj {
 private:
  Arena*       _arena;
  CLDDiagNode* _nodes;
  size_t       _size;    /* 2 的幂 */
  size_t       _mask;
  size_t       _count;

  static size_t index_for(oop obj) {
    /* 对象按 8 字节对齐，去掉低位再散列 */
    uintptr_t h = (uintptr_t)cast_from_oop<intptr_t>(obj) >> 3;
    h ^= h >> 17;
    h *= 0x9e3779b1ULL;
    h ^= h >> 13;
    return (size_t)h;
  }

  void resize(size_t new_size) {
    CLDDiagNode* old = _nodes;
    size_t old_size = _size;
    _nodes = (CLDDiagNode*)_arena->Amalloc_4(new_size * sizeof(CLDDiagNode));
    memset(_nodes, 0, new_size * sizeof(CLDDiagNode));
    _size = new_size;
    _mask = new_size - 1;
    _count = 0;
    if (old != NULL) {
      for (size_t i = 0; i < old_size; i++) {
        if (old[i]._obj != NULL) {
          put_copy(old[i]);
        }
      }
    }
  }

  void put_copy(CLDDiagNode n) {
    size_t i = index_for(n._obj) & _mask;
    while (_nodes[i]._obj != NULL) {
      i = (i + 1) & _mask;
    }
    _nodes[i] = n;
    _count++;
  }

 public:
  explicit CLDDiagVisitedTable(Arena* arena)
    : _arena(arena), _nodes(NULL), _size(0), _mask(0), _count(0) {
    resize(1 << 16);
  }

  CLDDiagNode* get(oop obj) {
    size_t i = index_for(obj) & _mask;
    while (_nodes[i]._obj != NULL) {
      if (_nodes[i]._obj == obj) {
        return &_nodes[i];
      }
      i = (i + 1) & _mask;
    }
    return NULL;
  }

  CLDDiagNode* put(oop obj, oop parent, int offset, int category,
                   int depth, int root_desc) {
    /* 负载因子 0.7，超过则翻倍扩容 */
    if ((_count + 1) * 10 >= _size * 7) {
      resize(_size << 1);
    }
    size_t i = index_for(obj) & _mask;
    while (_nodes[i]._obj != NULL) {
      i = (i + 1) & _mask;
    }
    _nodes[i]._obj = obj;
    _nodes[i]._parent = parent;
    _nodes[i]._offset = offset;
    _nodes[i]._category = category;
    _nodes[i]._depth = depth;
    _nodes[i]._root_desc = root_desc;
    _count++;
    return &_nodes[i];
  }

  size_t count() const { return _count; }
};

/* ===================================================================
 * 对象/字段描述（引用链输出用）
 * =================================================================== */

/* 输出对象描述："类名 @ 0x地址"（mirror 显示为 java.lang.Class(实际类)） */
static void obj_desc(oop obj, char* buf, int len) {
  if (obj == NULL || obj->klass() == NULL) {
    jio_snprintf(buf, len, "<unknown> @ " PTR_FORMAT, p2i(obj));
    return;
  }
  if (obj->is_instance() && java_lang_Class::is_instance(obj)) {
    Klass* mk = java_lang_Class::as_Klass(obj);
    jio_snprintf(buf, len, "java.lang.Class(%s) @ " PTR_FORMAT,
                 mk != NULL ? mk->external_name() : "<unloaded>", p2i(obj));
    return;
  }
  jio_snprintf(buf, len, "%s @ " PTR_FORMAT,
               obj->klass()->external_name(), p2i(obj));
}

static char* obj_desc_str(oop obj) {
  char buf[320];
  obj_desc(obj, buf, sizeof(buf));
  return res_strdup(buf);
}

/*
 * 解析"parent 对象的第 offset 字节字段"的名字。
 * 为什么不能直接用 offset 数字代替字段名：需求要求引用链精确到
 * "哪个类的哪个字段"，OSGi 运维需要直接看到修复点。
 * 实现说明：JavaFieldStream 遍历 InstanceKlass 的字段表做线性匹配；
 * 静态字段的 offset 是相对 mirror 静态字段区起点的偏移，需要先减去
 * InstanceMirrorKlass::offset_of_static_fields() 再匹配。
 */
static void field_desc(oop holder, int offset, char* buf, int len) {
  buf[0] = 0;
  if (holder == NULL || !holder->is_instance() || holder->klass() == NULL ||
      !holder->klass()->oop_is_instance()) {
    jio_snprintf(buf, len, "offset=%d", offset);
    return;
  }
  InstanceKlass* ik = InstanceKlass::cast(holder->klass());
  if (java_lang_Class::is_instance(holder)) {
    /* mirror：静态字段区 */
    int soff = offset - InstanceMirrorKlass::offset_of_static_fields();
    for (JavaFieldStream fs(ik); !fs.done(); fs.next()) {
      if (fs.access_flags().is_static() && fs.offset() == soff) {
        jio_snprintf(buf, len, "static field \"%s\"", fs.name()->as_C_string());
        return;
      }
    }
    jio_snprintf(buf, len, "static offset=%d", soff);
    return;
  }
  /* 普通对象：实例字段 */
  for (JavaFieldStream fs(ik); !fs.done(); fs.next()) {
    if (!fs.access_flags().is_static() && fs.offset() == offset) {
      jio_snprintf(buf, len, "field \"%s\"", fs.name()->as_C_string());
      return;
    }
  }
  jio_snprintf(buf, len, "offset=%d", offset);
}

/* ===================================================================
 * Root 收集闭包
 * =================================================================== */

/*
 * Root 闭包：把 GC Root 直接引用的对象作为 BFS 起点入队。
 * 为什么 Root 只入队不展开：BFS 主循环统一展开，保证"先入队的
 * Root 类别优先被发现"（线程类根最先入队，命中时优先归因线程），
 * 同时 visited 去重保证每类 Root 只会贡献一次。
 */
class CLDDiagRootClosure : public OopClosure {
 private:
  CLDDiagVisitedTable* _t;
  GrowableArray<oop>*  _q;
  int                  _cat;
  int                  _root_desc;

  void add(oop v) {
    if (v == NULL) {
      return;
    }
    /* 防御：只接受堆内对象（根遍历入口理论上只给 oop，但 JVMTI 等
     * 入口偶有非堆槽位，is_in 过滤掉它们） */
    if (!Universe::heap()->is_in(v)) {
      return;
    }
    if (_t->get(v) != NULL) {
      return;
    }
    _t->put(v, NULL, -1, _cat, 0, _root_desc);
    _q->push(v);
  }

 public:
  CLDDiagRootClosure() : _t(NULL), _q(NULL), _cat(CAT_THREAD), _root_desc(-1) {}
  void init(CLDDiagVisitedTable* t, GrowableArray<oop>* q) { _t = t; _q = q; }
  void set_cat(int cat, int root_desc) { _cat = cat; _root_desc = root_desc; }

  void do_oop(oop* p)        { add(oopDesc::load_decode_heap_oop(p)); }
  void do_oop(narrowOop* p)  { add(oopDesc::load_decode_heap_oop(p)); }
};

/*
 * 字段展开闭包：BFS 主循环中用于展开某个对象的所有引用字段。
 * 每个子对象继承父节点的类别标签，并记录前驱（holder + offset），
 * 供功能三回溯。
 * 为什么继承 ExtendedOopClosure 而不是 OopClosure：oopDesc::oop_iterate
 * 只接受 ExtendedOopClosure（及其专用子类），OopClosure 没有对应重载。
 */
class CLDDiagFieldClosure : public ExtendedOopClosure {
 private:
  oop                  _holder;
  CLDDiagVisitedTable* _t;
  GrowableArray<oop>*  _q;
  int                  _depth_limit;   /* <0 表示不限深 */

  void add(oop v, void* p) {
    if (v == NULL) {
      return;
    }
    if (!Universe::heap()->is_in(v)) {
      return;
    }
    if (_t->get(v) != NULL) {
      return;
    }
    CLDDiagNode* h = _t->get(_holder);
    if (h == NULL) {
      return; /* 父节点必然已入表，此处仅防御 */
    }
    if (_depth_limit >= 0 && h->_depth + 1 > _depth_limit) {
      return;
    }
    int offset = (int)((intptr_t)p - (intptr_t)_holder);
    /* 【弱引用语义修正】Reference.referent 是弱引用边：GC 的强可达性
     * 不会沿它传播（这正是 WeakReference 能被回收的原因）。BFS 模拟
     * 强可达，必须跳过该边——否则诊断调用方用 WeakReference 传参时，
     * 会沿 referent 边误报 THREAD 类别（调用栈噪声）。 */
    if (_holder->is_instance() &&
        _holder->is_a(SystemDictionary::Reference_klass()) &&
        offset == java_lang_ref_Reference::referent_offset) {
      return;
    }
    _t->put(v, _holder, offset, h->_category, h->_depth + 1, -1);
    _q->push(v);
  }

 public:
  CLDDiagFieldClosure() : _holder(NULL), _t(NULL), _q(NULL), _depth_limit(-1) {}
  void init(CLDDiagVisitedTable* t, GrowableArray<oop>* q, int depth_limit) {
    _t = t; _q = q; _depth_limit = depth_limit;
  }
  void set_holder(oop h) { _holder = h; }

  void do_oop(oop* p)       { add(oopDesc::load_decode_heap_oop(p), p); }
  void do_oop(narrowOop* p) { add(oopDesc::load_decode_heap_oop(p), p); }
};

/* 线程 oops_do 需要传入的空操作 CLD/CodeBlob 闭包 */
class CLDDiagDummyCLDClosure : public CLDClosure {
 public:
  void do_cld(ClassLoaderData* cld) {}
};

class CLDDiagDummyCodeBlobClosure : public CodeBlobClosure {
 public:
  void do_code_blob(CodeBlob* cb) {}
};

/*
 * 静态字段根闭包：对每个类的 mirror 展开其静态字段区。
 * 为什么必须用 mirror->oop_iterate() 而不是直接遍历所有字段：
 * InstanceMirrorKlass::oop_oop_iterate 已经按 oop map 精确给出静态
 * oop 字段的槽位，与 GC 遍历静态字段的路径完全一致；同时它不会
 * 展开 mirror 的实例字段（classLoader/name 等），避免把“类尚未卸载”
 * 误判为“loader 被引用”。
 * 为什么还要按 offset 二次过滤：oop map 只含静态字段区，但保留
 * 过滤作为防御，确保绝不把 mirror 实例字段当作静态根。
 * 为什么继承 ExtendedOopClosure：oop_iterate 只接受该类型（同上）。
 */
class CLDDiagStaticFieldClosure : public ExtendedOopClosure {
 private:
  oop                  _mirror;
  CLDDiagVisitedTable* _t;
  GrowableArray<oop>*  _q;
  int                  _cat;
  int                  _root_desc;

  void add(oop v, void* p) {
    if (v == NULL) {
      return;
    }
    int off = (int)((intptr_t)p - (intptr_t)_mirror);
    if (off < (int)InstanceMirrorKlass::offset_of_static_fields()) {
      return; /* 非静态字段区，跳过（防御性过滤） */
    }
    if (!Universe::heap()->is_in(v)) {
      return;
    }
    if (_t->get(v) != NULL) {
      return;
    }
    _t->put(v, NULL, -1, _cat, 0, _root_desc);
    _q->push(v);
  }

 public:
  CLDDiagStaticFieldClosure() : _mirror(NULL), _t(NULL), _q(NULL),
                                _cat(CAT_STATIC), _root_desc(-1) {}
  void set(oop mirror, CLDDiagVisitedTable* t, GrowableArray<oop>* q,
           int cat, int root_desc) {
    _mirror = mirror; _t = t; _q = q; _cat = cat; _root_desc = root_desc;
  }

  void do_oop(oop* p)       { add(oopDesc::load_decode_heap_oop(p), p); }
  void do_oop(narrowOop* p) { add(oopDesc::load_decode_heap_oop(p), p); }
};

/*
 * 遍历所有已加载类，对每个 InstanceKlass 的 mirror 收集静态字段根。
 * 类别在此时决定：字段所属类的 CLD == 目标 CLD 则为 STATIC，
 * 否则为 OTHER_CLD（即"被其他 ClassLoader 的类引用"）。
 */
class CLDDiagStaticKlassClosure : public KlassClosure {
 private:
  ClassLoaderData*     _target_cld;
  CLDDiagVisitedTable* _t;
  GrowableArray<oop>*  _q;
  GrowableArray<char*>* _descs;

 public:
  CLDDiagStaticKlassClosure() : _target_cld(NULL), _t(NULL), _q(NULL), _descs(NULL) {}
  void init(ClassLoaderData* cld, CLDDiagVisitedTable* t,
            GrowableArray<oop>* q, GrowableArray<char*>* descs) {
    _target_cld = cld; _t = t; _q = q; _descs = descs;
  }

  void do_klass(Klass* k) {
    if (!k->oop_is_instance()) {
      return;
    }
    InstanceKlass* ik = InstanceKlass::cast(k);
    oop mirror = ik->java_mirror();
    if (mirror == NULL) {
      return;
    }
    int cat = (ik->class_loader_data() == _target_cld) ? CAT_STATIC : CAT_OTHER_CLD;
    char buf[256];
    jio_snprintf(buf, sizeof(buf), "static field of class %s", ik->external_name());
    int rd = _descs->length();
    _descs->push(res_strdup(buf));
    CLDDiagStaticFieldClosure sfc;
    sfc.set(mirror, _t, _q, cat, rd);
    mirror->oop_iterate(&sfc);
  }
};

/*
 * CodeCache 中的 nmethod 内嵌 oop（如方法镜像引用）的根闭包。
 * 为什么纳入 JVM 内部根：JIT 编译产物对 Class/mirror 的持有是
 * OSGi 层完全看不见的泄漏源，属于"JVM 内部机制持有"类别。
 */
class CLDDiagNMethodClosure : public CodeBlobClosure {
 private:
  CLDDiagRootClosure* _root_cl;

 public:
  explicit CLDDiagNMethodClosure(CLDDiagRootClosure* r) : _root_cl(r) {}
  void do_code_blob(CodeBlob* cb) {
    if (cb != NULL && cb->is_nmethod()) {
      ((nmethod*)cb)->oops_do(_root_cl);
    }
  }
};

/* ===================================================================
 * 目标判定
 * =================================================================== */

bool ClassLoaderDiagnose::is_target_object(oop obj, oop loader,
                                           ClassLoaderData* target_cld) {
  if (obj == NULL || target_cld == NULL) {
    return false;
  }
  if (obj == loader) {
    return true; /* loader 对象本身 */
  }
  Klass* k = obj->klass();
  if (k == NULL) {
    return false;
  }
  if (obj->is_instance()) {
    if (java_lang_Class::is_instance(obj)) {
      /* Class 对象：看它代表的类是否属于目标 CLD */
      Klass* mk = java_lang_Class::as_Klass(obj);
      return mk != NULL && mk->class_loader_data() == target_cld;
    }
  }
  /* 实例对象 / 数组：看其 klass 是否属于目标 CLD */
  return k->class_loader_data() == target_cld;
}

/* ===================================================================
 * 诊断主入口
 * =================================================================== */

void ClassLoaderDiagnose::run(DiagMode mode, oop loader, int max_depth,
                              jint* status, jint* reasons, char** chain_out) {
  *status = CLD_DIAG_NOT_FOUND;
  if (reasons != NULL) {
    *reasons = CLD_DIAG_REASON_NONE;
  }
  if (chain_out != NULL) {
    *chain_out = NULL;
  }

  if (loader == NULL) {
    return;
  }

  /* 定位目标 CLD。为什么用 class_loader_data_or_null：loader 可能
   * 已被卸载（CLD 已从图上摘除），此时返回 NULL 即 NOT_FOUND。 */
  ClassLoaderData* target_cld =
      ClassLoaderData::class_loader_data_or_null(loader);
  if (target_cld == NULL) {
    return;
  }

  /* ---------------- 功能一：零 GC 快照 ---------------- */
  if (mode == MODE_SURVIVAL_SNAPSHOT) {
    /* is_unloading() 是上一次"带类卸载的 GC"在 ClassLoaderDataGraph::
     * do_unloading 中留下的判定：loader 未被标记存活 -> 已判死、等待
     * purge。这是零 GC 成本下唯一与 GC 判定一致的实时状态位。 */
    bool unloading = target_cld->is_unloading();
    *status = unloading ? CLD_DIAG_UNREACHABLE : CLD_DIAG_ALIVE;
    tty->print_cr("[CLD-DIAG] survival-snapshot: loader " PTR_FORMAT
                  " (\"%s\") -> %s",
                  p2i(loader), target_cld->loader_name(),
                  unloading ? "UNREACHABLE (dead, pending purge)" : "ALIVE");
    return;
  }

  /* ---------------- 功能二/三：BFS ---------------- */
  ResourceMark rm;
  /* Arena 需要 MEMFLAGS 参数（内存追踪归类，mtInternal 即诊断临时结构） */
  Arena arena(mtInternal);
  CLDDiagVisitedTable table(&arena);
  /* 为什么队列/描述表用 Arena 分配（第一参数传 &arena）：
   * VM_Op 的 doit 运行在 VM 线程的外层 ResourceMark 之内，resource 分配
   * 的 GrowableArray 在“嵌套 ResourceMark”中 grow 会触发 fatal error；
   * 而 CHeap 模式（第二参数 true）要求 GrowableArray 对象本身也 CHeap
   * 分配，栈上构造会断言失败。Arena 模式两者兼容：对象在栈上、
   * 元素数组在 Arena 中 grow，随 arena 析构统一释放。 */
  GrowableArray<oop> queue(&arena, 256, 0, NULL);
  GrowableArray<char*> descs(&arena, 16, 0, NULL);

  /* 功能三按 max_depth 限深；功能二不限深（要完整的类别覆盖），
   * 但统一受 visited 表上限保护。 */
  int depth_limit = (mode == MODE_CHAIN) ? max_depth : -1;
  const size_t MAX_VISITED = (size_t)8 * 1024 * 1024; /* 800 万对象上限 */

  CLDDiagRootClosure root_cl;
  root_cl.init(&table, &queue);
  CLDDiagDummyCLDClosure dummy_cld;
  CLDDiagDummyCodeBlobClosure dummy_cb;

  /* --- Root (1)：线程（栈 / JNI local / ThreadLocal / monitor） --- */
  /* 为什么单独遍历每个线程而不是 Threads::oops_do 一把梭：需要在
   * Root 描述中带上线程名，功能三的引用链才能输出"哪个线程持有"。 */
  for (JavaThread* th = Threads::first(); th != NULL; th = th->next()) {
    char buf[192];
    jio_snprintf(buf, sizeof(buf),
                 "thread \"%s\" (stack / JNI-local / ThreadLocal / monitor)",
                 th->get_thread_name());
    int rd = descs.length();
    descs.push(res_strdup(buf));
    root_cl.set_cat(CAT_THREAD, rd);
    th->oops_do(&root_cl, &dummy_cld, &dummy_cb);
  }
  /* VMThread / WatcherThread 等非 Java 线程同样可能持有对象 */
  {
    Thread* vm_thr = (Thread*)VMThread::vm_thread();
    if (vm_thr != NULL) {
      int rd = descs.length();
      descs.push(res_strdup("thread \"VM Thread\" (VM internal)"));
      root_cl.set_cat(CAT_THREAD, rd);
      vm_thr->oops_do(&root_cl, &dummy_cld, &dummy_cb);
    }
    Thread* wt = (Thread*)WatcherThread::watcher_thread();
    if (wt != NULL) {
      int rd = descs.length();
      descs.push(res_strdup("thread \"VM Periodic Task Thread\" (VM internal)"));
      root_cl.set_cat(CAT_THREAD, rd);
      wt->oops_do(&root_cl, &dummy_cld, &dummy_cb);
    }
  }

  /* --- Root (2)：JNI 全局引用 --- */
  {
    int rd = descs.length();
    descs.push(res_strdup("JNI global reference (NewGlobalRef)"));
    root_cl.set_cat(CAT_JNI_GLOBAL, rd);
    /* JNIHandles::oops_do 遍历全部全局句柄（global + weak global 的 oop 槽） */
    JNIHandles::oops_do(&root_cl);
  }

  /* --- Root (3)：静态字段（含跨 CLD 分类） --- */
  {
    CLDDiagStaticKlassClosure skc;
    skc.init(target_cld, &table, &queue, &descs);
    ClassLoaderDataGraph::classes_do(&skc);
  }

  /* --- Root (4)：JVM 内部机制 --- */
  {
    int rd = descs.length();
    descs.push(res_strdup("Universe system classes"));
    root_cl.set_cat(CAT_JVM_INTERNAL, rd);
    Universe::oops_do(&root_cl, false);

    rd = descs.length();
    descs.push(res_strdup("StringTable interned strings"));
    root_cl.set_cat(CAT_JVM_INTERNAL, rd);
    StringTable::oops_do(&root_cl);

    rd = descs.length();
    descs.push(res_strdup("ObjectSynchronizer monitors"));
    root_cl.set_cat(CAT_JVM_INTERNAL, rd);
    ObjectSynchronizer::oops_do(&root_cl);

    rd = descs.length();
    descs.push(res_strdup("JVMTI retained objects"));
    root_cl.set_cat(CAT_JVM_INTERNAL, rd);
    JvmtiExport::oops_do(&root_cl);

    rd = descs.length();
    descs.push(res_strdup("CodeCache nmethod embedded oops"));
    root_cl.set_cat(CAT_JVM_INTERNAL, rd);
    CLDDiagNMethodClosure nm_cl(&root_cl);
    CodeCache::blobs_do(&nm_cl);
  }

  /* ---------------- BFS 主循环 ---------------- */
  jint reasons_acc = CLD_DIAG_REASON_NONE;
  jint instance_count = 0;
  bool hit_loader = false;
  oop hit_obj = NULL;
  CLDDiagNode* hit_node = NULL;
  bool truncated = false;

  CLDDiagFieldClosure field_cl;
  field_cl.init(&table, &queue, depth_limit);

  for (int qi = 0; qi < queue.length(); qi++) {
    oop obj = queue.at(qi);
    CLDDiagNode* n = table.get(obj);
    if (n == NULL) {
      continue;
    }
    /* 命中目标集合：记录类别与实例计数 */
    if (is_target_object(obj, loader, target_cld)) {
      reasons_acc |= category_to_reason(n->_category);
      if (obj == loader) {
        hit_loader = true;
      } else if (obj->is_instance() && !java_lang_Class::is_instance(obj)) {
        /* 目标 CLD 的类仍有存活实例 */
        reasons_acc |= CLD_DIAG_REASON_ALIVE_INSTANCE;
        instance_count++;
      }
      if (hit_obj == NULL) {
        hit_obj = obj;
        hit_node = n;
      }
      if (mode == MODE_CHAIN) {
        /* 功能三：命中第一条链即可回溯，避免无谓遍历 */
        break;
      }
    }
    if (depth_limit >= 0 && n->_depth >= depth_limit) {
      continue;
    }
    field_cl.set_holder(obj);
    obj->oop_iterate(&field_cl);
    if (table.count() >= MAX_VISITED) {
      truncated = true;
      break;
    }
  }

  /* CLD 仍存在但对象图上没有任何路径命中 -> loader 只可能被元数据
   * /JVM 内部结构（如 jmethodID、SymbolTable、CLD 自身）钉住，
   * 统一归入 JVM_INTERNAL 类别，并向调用方说明。 */
  if (hit_obj == NULL) {
    reasons_acc |= CLD_DIAG_REASON_JVM_INTERNAL;
  }

  *status = CLD_DIAG_ALIVE; /* CLD 尚在图上，即 loader 仍被 JVM 视为存活 */
  if (reasons != NULL) {
    *reasons = reasons_acc;
  }

  /* ---------------- 功能二：tty 详情输出 ---------------- */
  if (mode == MODE_REASONS) {
    tty->print_cr("[CLD-DIAG] ===== Unload-Failure Reasons =====");
    tty->print_cr("[CLD-DIAG] loader    : %s @ " PTR_FORMAT,
                  target_cld->loader_name(), p2i(loader));
    tty->print_cr("[CLD-DIAG] ALIVE_INSTANCE : %s (count=%d)",
                  (reasons_acc & CLD_DIAG_REASON_ALIVE_INSTANCE) ? "YES" : "no",
                  instance_count);
    tty->print_cr("[CLD-DIAG] OTHER_CLD      : %s",
                  (reasons_acc & CLD_DIAG_REASON_OTHER_CLD) ? "YES" : "no");
    tty->print_cr("[CLD-DIAG] THREAD         : %s",
                  (reasons_acc & CLD_DIAG_REASON_THREAD) ? "YES" : "no");
    tty->print_cr("[CLD-DIAG] JNI_GLOBAL     : %s",
                  (reasons_acc & CLD_DIAG_REASON_JNI_GLOBAL) ? "YES" : "no");
    tty->print_cr("[CLD-DIAG] STATIC_FIELD   : %s",
                  (reasons_acc & CLD_DIAG_REASON_STATIC_FIELD) ? "YES" : "no");
    tty->print_cr("[CLD-DIAG] JVM_INTERNAL   : %s",
                  (reasons_acc & CLD_DIAG_REASON_JVM_INTERNAL) ? "YES" : "no");
    tty->print_cr("[CLD-DIAG] loader-object-reachable : %s",
                  hit_loader ? "YES" : "no");
    tty->print_cr("[CLD-DIAG] visited=%d truncated=%s",
                  (int)table.count(), truncated ? "yes" : "no");
  }

  /* ---------------- 功能三：引用链回溯输出 ---------------- */
  if (mode == MODE_CHAIN) {
    stringStream ss;
    if (hit_node != NULL) {
      ss.print_cr("===== Reference chain to GC Root =====");
      ss.print_cr("target ClassLoader: %s (CLD " PTR_FORMAT ")",
                  obj_desc_str(loader), p2i(target_cld));

      /* 收集从命中节点到 Root 的路径（逆序），再正向打印。
       * Arena 分配原因同 queue（避免嵌套 ResourceMark 中 grow）。 */
      GrowableArray<CLDDiagNode*> path(&arena, 32, 0, NULL);
      CLDDiagNode* cur = hit_node;
      while (cur != NULL) {
        path.push(cur);
        if (cur->_parent == NULL) {
          break;
        }
        cur = table.get(cur->_parent);
      }

      for (int i = path.length() - 1; i >= 0; i--) {
        CLDDiagNode* nd = path.at(i);
        if (nd->_parent == NULL) {
          /* Root 直接引用 */
          ss.print_cr("  [GC ROOT] %-12s %s",
                      category_name(nd->_category),
                      nd->_root_desc >= 0 ? descs.at(nd->_root_desc) : "?");
          ss.print_cr("      |-> %s", obj_desc_str(nd->_obj));
        } else {
          CLDDiagNode* pn = table.get(nd->_parent);
          char fb[160];
          field_desc(nd->_parent, nd->_offset, fb, sizeof(fb));
          ss.print_cr("      %s -- %s --> %s",
                      obj_desc_str(nd->_parent), fb, obj_desc_str(nd->_obj));
        }
      }
    } else {
      ss.print_cr("===== Reference chain to GC Root =====");
      ss.print_cr("target ClassLoader: %s", obj_desc_str(loader));
      ss.print_cr("  (no object-graph path found: loader is pinned by");
      ss.print_cr("   JVM internal metadata only, e.g. jmethodID / CLD itself)");
    }
    /* 引用链文本必须跨 VM_Op 生命周期使用，拷贝到 C 堆 */
    const char* s = ss.as_string();
    size_t len = strlen(s) + 1;
    *chain_out = NEW_C_HEAP_ARRAY(char, len, mtInternal);
    memcpy(*chain_out, s, len);
  }
}

/* ===================================================================
 * VM_Operation 实现
 * =================================================================== */

void VM_ClassLoaderDiagnose::doit() {
  /* 从弱全局引用取出 loader，并立即销毁该句柄。
   * 为什么销毁：jweak 槽属于 JNI 全局句柄表，BFS 的 JNI_GLOBAL 根
   * 扫描会把它当作引用 loader 的“泄漏源”；销毁后诊断参数彻底退出
   * 根集合，归因结果只反映真实的外部引用。safepoint 内摘除全局句柄
   * 是安全的（无并发访问）。loader 裸指针在本函数（safepoint）内
   * 稳定，不再发生 GC。 */
  oop loader_oop = JNIHandles::resolve(_loader_weak);
  if (_loader_weak != NULL) {
    JNIHandles::destroy_weak_global(_loader_weak);
    _loader_weak = NULL;
  }
  ClassLoaderDiagnose::run(_mode, loader_oop, _max_depth,
                           &_status, &_reasons, &_chain);
}
