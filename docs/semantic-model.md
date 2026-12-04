# SemanticModel 与侧表设计（IR 前准备）

> 状态：设计稿，2026-11-18。
> 目标：把 2.5 语义阶段的“检查结果”变成 IR 可以稳定消费的产物。
> 非目标：本文档不实现 IR、不改文法、不改现有检查的接受/拒绝行为；只规划语义产物的保存方式。

---

## 0. 为什么需要这个文档

当前语义阶段（`src/main/kotlin/rx/semantic/`）已经能通过官方 semantic 语料，也能让全部 60 个 codegen 程序通过语义检查。但它目前是一个**校验器**，不是一个**生产者**：

- `SemanticAnalyzer.analyze(crate)` 返回 `Unit`；
- `SemanticContext` 是 `private`，分析结束后被丢弃；
- `Scope`、`LocalSymbol`、`FunctionSymbol`、`ConstEval` 的求值结果、循环上下文等全部是临时的；
- AST 节点上只有 `ExprNode.type` / `diverges` 两个槽位，名字解析、字段下标、调用目标等都没有保存。

IR 需要的不是“再查一遍”，而是“每个节点都能 O(1) 查到类型、符号、槽位、布局和控制流目标”。因此先引入一个 **SemanticModel**，用侧表（side table）保存语义产物。

---

## 1. 总体设计

```
             CrateNode（纯语法 AST）
                    │
                    ▼
            SemanticAnalyzer
              ├─ 现有检查（保持 fail-fast）
              └─ 填充 ModelBuilder 的侧表
                    │
                    ▼
             SemanticModel（只读视图）
                    │
                    ▼
               IRBuilder
                    │
                    ▼
              LLVM .ll
```

### 1.1 设计原则

1. **AST 保持纯语法**：不往 `rx.ast` 的节点上新增 `Symbol` 字段，避免 `rx.ast` 反向依赖 `rx.semantic`。
2. **侧表 key 用节点身份**：所有新产物放在 `SemanticModel` 内部的 `IdentityHashMap` 中，key 是 AST 节点对象本身（AST 节点没有重写 `equals`，用 `IdentityHashMap` 明确表达“同一个节点”）。
3. **单一事实来源**：
   - 已有的 `ExprNode.type` / `ExprNode.diverges` **继续作为表达式类型/发散性的权威来源**，不在侧表里重复保存（`Type` 本来就在 `rx.ast`，不产生包依赖）。
   - 其余新产物（符号绑定、槽位、布局、控制流、place、coercion 等）全部进侧表。
4. **只增不改**：模型填充不能改变现有检查的接受/拒绝结果。每完成一个阶段都跑全量回归；语义规则修正单独作为后续阶段。
5. **fail-fast**：语义错误发生时直接抛 `SemanticError`，不返回不完整的 model。只有 accepted program 才要求 model 完整。
6. **确定性**：声明顺序、字段顺序、局部变量顺序、槽位编号必须稳定，保证 IR 输出可复现。
7. **builder 内部可变，model 对外只读**：`ModelBuilder` 只在语义阶段使用；`SemanticModel` 暴露 `Map` 只读视图和查询方法。

### 1.2 不做的事

- 不在 AST 上做结构性重写/desugar（`&&`/`||` 短路、复合赋值拆解、方法调用转函数调用等留给 IR）。
- 不让 IR 重新做名字解析。
- 不把 `Scope` 树原样暴露给 IR；IR 通过绑定和 `FunctionInfo.locals` 工作。

---

## 2. 数据模型

### 2.1 顶层 `SemanticModel`

```kotlin
class SemanticModel internal constructor(
    val globals: Scope,
    val structs: List<StructInfo>,
    val functions: List<FunctionInfo>,
    val constants: List<ConstantInfo>,
    val entry: FunctionInfo,
    internal val tables: Tables,
) {
    fun typeOf(expr: ExprNode): Type =
        expr.type ?: error("missing type for ${expr::class.simpleName}")

    fun typeRef(ref: TypeRefNode): Type =
        tables.typeRefs[ref] ?: error("missing resolved type for $ref")

    fun bindingOf(path: PathExprNode): PathBinding = ...
    fun callTargetOf(call: CallExprNode): CallTarget = ...
    fun methodTargetOf(call: MethodCallExprNode): MethodTarget = ...
    fun fieldOf(field: FieldExprNode): FieldAccess = ...
    fun structOf(lit: StructLitNode): StructSymbol = ...
    fun localOf(let: LetNode): LocalSymbol = ...
    fun loopOf(node: ExprNode): LoopInfo = ...
    fun breakTargetOf(node: BreakExprNode): LoopInfo = ...
    fun continueTargetOf(node: ContinueExprNode): LoopInfo = ...
    fun placeOf(expr: ExprNode): PlaceInfo? = tables.places[expr]
    fun adjustmentOf(expr: ExprNode): TypeAdjustment? = tables.adjustments[expr]
    fun diverges(stmt: StmtNode): Boolean = tables.stmtDiverges[stmt] ?: false
    fun constValue(symbol: ConstantSymbol): ConstValue = ...
    fun derivedOf(owner: StructSymbol, trait: Derive): DerivedMethodInfo? = ...
    fun functionOf(node: FnNode): FunctionInfo = ...
    fun structInfoOf(symbol: StructSymbol): StructInfo = ...
}
```

### 2.2 子信息

```kotlin
class StructInfo(
    val symbol: StructSymbol,
    val layout: StructLayout,
    val fieldIndex: Map<String, Int>,
)

class FunctionInfo(
    val symbol: FunctionSymbol,
    val node: FnNode,
    val owner: StructSymbol?,          // null = 顶层函数
    val mangledName: String,
    val signature: FunctionSignature,
    val params: List<LocalSymbol>,     // 不含 self
    val selfLocal: LocalSymbol?,       // 方法才有
    val locals: List<LocalSymbol>,     // params + self + 所有 let，按声明顺序
)

class ConstantInfo(
    val symbol: ConstantSymbol,
    val owner: StructSymbol?,          // null = 顶层常量
    val declaredType: Type?,           // accepted program 中非 null
    val value: ConstValue?,            // accepted program 中非 null
)
```

### 2.3 侧表一览

`Tables` 内部全部用 `java.util.IdentityHashMap`：

| 表 | key | value | 填充者 |
|---|---|---|---|
| `typeRefs` | `TypeRefNode` | `Type` | `SemanticContext.resolveType` |
| `pathBindings` | `PathExprNode` | `PathBinding` | `ExprChecker` |
| `callTargets` | `CallExprNode` | `CallTarget` | `ExprChecker` |
| `methodTargets` | `MethodCallExprNode` | `MethodTarget` | `ExprChecker` |
| `fieldAccesses` | `FieldExprNode` | `FieldAccess` | `ExprChecker` |
| `structLiterals` | `StructLitNode` | `StructSymbol` | `ExprChecker` |
| `letBindings` | `LetNode` | `LocalSymbol` | `BodyChecker` |
| `stmtDiverges` | `StmtNode` | `Boolean` | `BodyChecker` |
| `adjustments` | `ExprNode` | `TypeAdjustment` | `ExprChecker` |
| `loopInfos` | `LoopExprNode` / `WhileExprNode` | `LoopInfo` | `ExprChecker` |
| `breakTargets` | `BreakExprNode` | `LoopInfo` | `ExprChecker` |
| `continueTargets` | `ContinueExprNode` | `LoopInfo` | `ExprChecker` |
| `places` | `ExprNode` | `PlaceInfo` | `ExprChecker.checkPlace` |
| `derivedMethods` | `(StructSymbol, Derive)` | `DerivedMethodInfo` | `GlobalConstraints` |
| `constValues` | `ConstantSymbol` | `ConstValue` | `ConstEval` |
| `structLayouts` | `StructSymbol` | `StructLayout` | `LayoutPass` |

模型对外只暴露 `Map` 只读接口或查询方法；`ModelBuilder` 内部保留可变表。

---

## 3. 侧表细节

### 3.1 类型与 `TypeRefNode`

#### 3.1.1 表达式类型

- `ExprNode.type` 是权威类型槽位，必须满足：
  - 产生值的表达式：非 `null`、非 `UnknownType`；
  - 作为调用被调者的 `PathExprNode`：不要求值类型（它不是值位置，见 3.2.6）。
- `ExprNode.diverges` 已有，保留。
- `BlockExprNode` 的 `type` 由 `ExprChecker.check` 写入；函数体块由 `BodyChecker.checkFunctionBody` 直接调用 `checkBlock`，需要补写 `node.body.type`。
- `StmtNode` 没有类型字段，用 `stmtDiverges` 侧表记录“这条语句之后是否不可达”。

#### 3.1.2 `TypeRefNode → Type`

`SemanticContext.resolveType(ref)` 是唯一入口，在返回前写入 `typeRefs[ref] = type`：

```kotlin
fun resolveType(ref: TypeRefNode): Type {
    val type = when (ref) { ... }
    model.recordTypeRef(ref, type)   // 二次解析必须得到相同 Type，否则 assert
    return type
}
```

注意：

- `resolveType` 依赖 `currentSelfType`；同一个 `TypeRefNode` 只属于一个声明/表达式位置，解析上下文固定。二次解析结果不同说明阶段状态有 bug，直接 assert。
- `CastExprNode.targetType`、`LetNode.declaredType`、`FnParam.type`、`FnNode.returnType`、`StructField.type`、`ArrayTypeNode.length` 都会经过这里。
- 数组长度由 `ConstEval.requireUsize` 求值，最终长度已经存进 `ArrayType.length`；IR 不需要重新求值。

#### 3.1.3 coercion / adjustment

只保存“节点自己的类型”不够。以下位置需要记录“从源类型到使用点目标类型”的调整：

- `let` 初始化器；
- 普通赋值 RHS、复合赋值 RHS；
- 函数/方法/构造器实参；
- 结构体字段值；
- 数组字面量元素；
- 块尾表达式；
- `return` 值；
- `break` 值；
- `if` 分支、`loop` 的多个 `break` 的 LUB 结果。

数据：

```kotlin
data class TypeAdjustment(
    val from: Type,
    val to: Type,
    val steps: List<AdjustmentStep>,   // 空 = identity
)

enum class AdjustmentStep {
    KEEP,                 // 同型
    MUT_REF_TO_SHARED,    // &mut T -> &T
    DEREF_REF,            // &T / &mut T -> T
    DEREF_BOX,            // Box<T> -> T
    REBORROW_MUT,         // &mut T -> &mut T 的重借用
}
```

说明：

- `from == NeverType` 时 `steps` 为空（该路径不产生值）。
- 当前 `Coercion.assignable` / `join` 只判断“能不能”，不产出调整步骤；实现时增加 `planAdjustment(from, to): List<AdjustmentStep>?`，复用同样的规则。
- 实现顺序建议：先只记录 `&mut T → &T`、`&Box<T> → &T` 这类会影响 IR 生成（需要解引用/取地址）的调整；identity 可以省略。

Phase 6 实现备注：

- identity（`from == to`）不写侧表；`ModelBuilder.recordAdjustment` 只接收非 identity 的记录。
- `planAdjustment` 除了 `assignable` 的引用弱化 / Box 收敛，还覆盖运算符站点上的 `&T → T`（`[DEREF_REF]`，例如 `x += &y`、`&a + &b`、`-&a`、`x <<= &y`）。
- `REBORROW_MUT` 需要 place/权限上下文，只出现在 `ReceiverAdjustment.steps`，不由 `planAdjustment` 猜测。
- `if` 分支、`loop` 的 break 载荷、数组元素等 LUB 调整记录在**分支/载荷/元素表达式**上，不记录在 `if` / `loop` / 数组节点上；整个表达式再被外层使用时，外层站点会单独记录。
- 函数体的块结果也会向返回类型记录一次 adjustment。

#### 3.1.4 与 Rust 类型检查的对应

这一阶段处理的是 Rust 编译器里的**类型解析 + 类型检查结果保存**，不是借用检查，也不是布局/单态化：

| Rx 侧 | Rust/rustc 侧 | 说明 |
|---|---|---|
| `TypeRefNode` | `ast::Ty` / `hir::Ty` | 源码里写出来的类型语法 |
| `Type`（`i32`/`StructType`/`RefType`/...） | `Ty<'tcx>` / `TyKind` | 编译器理解的语义类型 |
| `SemanticContext.resolveType` | `rustc_ast_lowering` + `rustc_hir_analysis::lower_ty` | 把类型语法解析成语义类型，检查名字/arity/`Self` |
| `typeRefs` 侧表 | HIR 类型映射 / `TypeckResults` 的一部分 | 每个类型节点解析后的结果，供后续阶段复用 |
| `ExprNode.type` / `SemanticModel.typeOf` | `TypeckResults::node_type(expr.hir_id)` | 每个表达式检查后的类型 |
| `check(expr, expected)` 的 expected 传播 | `rustc_hir_typeck::Expectation` / coercion sites | 字面量定型、`if`/`break`/`return` 的目标类型 |
| `resolveType` 里的 `Self` 处理 | impl 内的 `SelfTy` / `TyKind::Adt` | `Self` 只在 struct/impl 上下文有意义 |
| `Box<T>`/`Vec<T>` arity 检查 | `lower_ty` 的 generic argument 检查 | 容器必须有一个具体类型实参 |

不包含：

- Rust 的 `rustc_borrowck` / MIR borrow check（Rx 的引用有效性由测试保证，不做借用检查器）；
- Rust 的 `rustc_target::abi::layout_of`（对应本文档 Phase 4 的 `LayoutPass`）；
- Rust 的 monomorphization（Rx 只有内建容器，没有用户泛型实例化）。

因此 Phase 1 的产物可以理解为“**一个简化版 `TypeckResults` 的类型部分**”：IR 读它就知道每个表达式的类型、每个类型注解解析成了什么，不需要再跑一遍类型推导。

### 3.2 名字绑定

#### 3.2.1 `PathBinding`

```kotlin
sealed interface PathBinding {
    data class LocalValue(val symbol: LocalSymbol) : PathBinding
    data class GlobalConstant(val symbol: ConstantSymbol) : PathBinding
    data class GlobalFunction(val symbol: FunctionSymbol) : PathBinding
    data class BuiltinFunction(val symbol: BuiltinFunctionSymbol) : PathBinding
    data class AssociatedValue(val owner: StructSymbol, val symbol: Symbol) : PathBinding
    data class BuiltinContainer(val kind: BuiltinTypeKind, val element: Type?, val item: String) : PathBinding
}
```

填充点：

- `ExprChecker.checkSingleSegmentValuePath`：局部变量/常量/函数/内建函数。
- `ExprChecker.checkMultiSegmentPath`：`Self::N`、`S::N`、`S::f`（作为值）。
- `ExprChecker.resolveCallTarget`：调用路径也要填 `pathBindings[callee]`。
- `ExprChecker.resolvePathOwner` 只负责第一段和泛型实参校验，不单独产生绑定。

#### 3.2.2 `CallTarget`

```kotlin
sealed interface CallTarget {
    data class UserFunction(val symbol: FunctionSymbol, val signature: FunctionSignature) : CallTarget
    data class BuiltinFunction(val symbol: BuiltinFunctionSymbol) : CallTarget
    data class AssociatedFunction(
        val owner: StructSymbol,
        val symbol: FunctionSymbol,
        val signature: FunctionSignature,
        val explicitSelf: Boolean,       // S::method(&s, ...) 的 UFCS 形式
    ) : CallTarget
    data class BuiltinContainer(
        val containerType: Type,         // Box<T> / Vec<T>
        val method: String,              // new / ...
        val signature: FunctionSignature,
        val explicitSelf: Boolean,
    ) : CallTarget
    data class DerivedClone(val owner: StructSymbol, val signature: FunctionSignature) : CallTarget
}
```

填充点：`ExprChecker.checkCallExpr` / `resolveCallTarget`。

#### 3.2.3 `MethodTarget` 与 receiver 调整

方法查找会沿 `&`、`&mut`、`Box` 解引用，并在每个类型后插入 `&T` / `&mut T` 候选。IR 需要知道最终怎么把 receiver 交给方法：

```kotlin
sealed interface MethodTarget {
    data class Inherent(
        val owner: StructSymbol,
        val symbol: FunctionSymbol,
        val signature: FunctionSignature,
        val adjustment: ReceiverAdjustment,
    ) : MethodTarget

    data class DerivedClone(
        val owner: StructSymbol,
        val signature: FunctionSignature,
        val adjustment: ReceiverAdjustment,
    ) : MethodTarget

    data class Builtin(
        val containerType: Type,
        val method: String,
        val signature: FunctionSignature,
        val adjustment: ReceiverAdjustment,
    ) : MethodTarget

    data class ArrayLen(
        val adjustment: ReceiverAdjustment,
    ) : MethodTarget
}

data class ReceiverAdjustment(
    val sourceType: Type,
    val targetSelfType: Type,
    val steps: List<ReceiverStep>,
)

enum class ReceiverStep {
    DEREF_REF,        // &T -> T 或 &mut T -> T
    DEREF_BOX,        // Box<T> -> T
    BORROW_SHARED,    // T -> &T
    BORROW_MUT,       // T -> &mut T
    REBORROW_MUT,     // &mut T -> &mut T
}
```

例子：

- `c.value()`，`value(&self)`：`BORROW_SHARED`；
- `c.add(1)`，`add(&mut self)`：`BORROW_MUT`；
- `b.add(1)`，`b: Box<Counter>`：`DEREF_BOX, BORROW_MUT`；
- `r.add(2)`，`r: &mut Box<Counter>`：`DEREF_REF, DEREF_BOX, BORROW_MUT`；
- `d.owned()`，`owned(self)`：按值接收，steps 为空或 `KEEP`。

#### 3.2.4 `FieldAccess`

```kotlin
data class FieldAccess(
    val owner: StructSymbol,
    val index: Int,
    val type: Type,
)
```

`index` 来自 `StructSymbol.fields` 的声明顺序；offset 通过 `StructInfo.layout.fields[index]` 获取。IR 不再按字段名查表。

#### 3.2.5 结构体字面量

```kotlin
// tables.structLiterals: Map<StructLitNode, StructSymbol>
```

`StructLitNode.path` 只有名字列表，`Self` 的上下文在语义结束后丢失；必须保存解析后的 `StructSymbol`。字段值本身按源码顺序保存在 `StructLitNode.fields`，布局顺序由 `StructInfo.layout` 决定。

#### 3.2.6 `LetNode → LocalSymbol`

`BodyChecker` 在检查 `let` 时创建/登记 `LocalSymbol`，并写入 `letBindings[letNode] = symbol`。`PathExprNode` 作为值使用时通过 `pathBindings` 指向同一个 `LocalSymbol`。

#### 3.2.7 调用被调者的类型

`PathExprNode` 作为 `CallExprNode.callee` 时不是值位置：

- 不要求 `callee.type` 是具体值类型；
- 它的语义由 `callTargets[call]` + `pathBindings[callee]` 表达；
- `ModelVerifier` 对“被调者 Path”豁免“必须是具体值类型”的检查。

如果同一个 `PathExprNode` 不是被调者（例如 `let x = S::N;`），则必须是具体值类型。

#### 3.2.8 名称 mangling

Phase 7 实际规则（集中在 `Mangler`）：

- 顶层函数：`rx$<name>`；
- 方法：`rx$<Struct>$<method>`；
- derive `Clone` / `Copy`：`rx$<Struct>$__derive$clone`；
- derive `PartialEq` / `Eq`：`rx$<Struct>$__derive$partial_eq`（`Eq` 复用同一符号）；
- 用户 `main`：`rx$main`；
- 导出入口：`main`（C ABI 包装，调用 `rx$main` 后返回 0）。

`$` 在 LLVM 标识符中可用，且用户源码标识符里不会出现，避免与用户函数重名。
derive 方法带 `__derive` 段，专门避免与用户显式定义的 `clone` / `eq` 撞名
（`generated clones bypass dot lookup` 用例依赖这一点）。

外部 C/REIMU 符号（`printf` / `scanf` / `malloc` / `free`）和入口 ABI 不放在
`Mangler`，而放在 `RuntimeNames`；IR 不自己拼名字。

#### 3.2.9 与 Rust 名字解析的对应

Phase 2 对应 Rust 的 **名字解析 + 调用/字段目标解析**，大致相当于 `rustc_resolve` 与 `rustc_hir_typeck` 的“目标选择”部分：

| Rx 侧 | Rust/rustc 侧 | 说明 |
|---|---|---|
| `PathBinding` | `rustc_resolve::Res` / `DefId` | `Res::Local`、`Res::Def(DefKind::Fn/Const/Struct, DefId)`、关联项 |
| `PathBinding.AssociatedValue` | `Res::Def` + `assoc_item` | `S::N`、`Self::f` 解析到具体关联项 |
| `CallTarget` | `TypeckResults::type_dependent_def_id` / callee resolution | 普通函数、内建函数、关联函数、构造器 |
| `MethodTarget` | `rustc_hir_typeck::method::probe` 的结果 | 方法候选搜索 + self 形参选择 |
| `FieldAccess.index` | `TypeckResults::field_indices` | 字段名 → 声明顺序下标 |
| `StructLitNode → StructSymbol` | struct 路径解析到 `DefId` | `Self { ... }` 也能解析回具体 ADT |
| `LetNode → LocalSymbol` | `Res::Local(HirId)` | 局部绑定身份（后续 Phase 3 再分配槽位） |

不包含：

- 借用检查 / 生命周期检查（`rustc_borrowck`）；
- 方法体的 MIR 构建（`rustc_mir_build`）；
- trait 解析的完整机制（Rx 只有四个内建 trait，derive 方法由 Phase 7 生成）。

Phase 2 的产物可以理解为“**一个简化版的 `Res`/`TypeckResults` 目标表**”：IR 看到路径、调用、字段访问时，不需要再查作用域或字段名。

### 3.3 局部变量、身份与槽位

#### 3.3.1 `LocalSymbol` 扩展

```kotlin
class LocalSymbol(
    val id: Int,                 // 函数内唯一，递增
    override val name: String,
    val mutable: Boolean,
    val type: Type,
    val span: Span?,
    val owner: FunctionSymbol?,  // 参数/局部都属于某个函数
    var slot: Int = -1,          // SlotAllocator 分配
) : Symbol
```

- `id` 用于区分 shadowing 的同名变量；
- `slot` 只表示“函数内第几个局部”，具体栈偏移由 IR 根据 `Layout` 计算；
- `self` 也是 `LocalSymbol`，类型为 `S` / `&S` / `&mut S`；
- 参数按源码顺序、`self` 在参数之前或之后要固定一种顺序（建议 `self` 最先），保证槽位稳定。

#### 3.3.2 `FunctionInfo`

- `params`：不含 `self` 的参数；
- `selfLocal`：方法才有；
- `locals`：`self` + 参数 + 所有 `let`，按声明顺序；
- `slot` 分配顺序与 `locals` 一致，参数/`self` 先分配，`let` 后分配；
- shadowing 产生新的 `LocalSymbol` 和新 `slot`，旧变量仍可通过 `pathBindings` 找到。

#### 3.3.3 作用域

`Scope` 仍是语义阶段的内部结构；IR 不需要作用域树。需要保留的是：

- 全局名字 → `StructSymbol` / `FunctionSymbol` / `ConstantSymbol`；
- 每个 `PathExprNode` → 具体符号；
- 每个 `let` → `LocalSymbol`；
- 每个函数 → `FunctionInfo.locals`。

#### 3.3.4 与 Rust 局部变量/槽位的对应

Phase 3 对应 Rust 编译器里“局部绑定身份 + 局部声明编号”的部分，不是寄存器分配：

| Rx 侧 | Rust/rustc 侧 | 说明 |
|---|---|---|
| `LocalSymbol.id` | `HirId`（局部 `Res::Local`） | 区分 shadowing 后的同名绑定 |
| `PathBinding.LocalValue` | `Res::Local(HirId)` | 每个路径使用点指向具体绑定 |
| `FunctionInfo.locals` | MIR `Body.local_decls` | 函数内所有局部声明（self/参数/let） |
| `LocalSymbol.slot` | MIR `Local` 下标 | 函数内第几个局部；栈偏移由 IR 再算 |
| `SlotAllocator` | MIR 构建时的局部编号 | 不是寄存器分配，也不做生命周期分析 |

不包含：

- 借用检查 / 生命周期分析（`rustc_borrowck`）；
- MIR 优化（`rustc_mir_transform`）；
- 寄存器分配（这是后续代码生成阶段的事）。

### 3.4 常量

- 把 `ConstEval.ConstValue` 提升为顶层 `ConstValue`（或在 `ConstEval` 中公开只读访问器）。
- `ConstEval` 在 `force` 成功后写入 `constValues[symbol] = value`。
- `ConstantInfo` 保存 `declaredType` 和 `value`。
- `ConstantSymbol` 仍然只负责名字/owner；值放在侧表，避免符号类承担求值状态。
- 数组长度/repeat 长度：
  - `ArrayType.length` 已经保存最终长度；
  - `repeat` 的长度类型也在 `ArrayType` 中；
  - 如需调试，可额外记录 `constExprValues: Map<ExprNode, ConstValue>`（可选）。

### 3.5 布局与 ABI

#### 3.5.1 `StructLayout`

```kotlin
class StructLayout(
    val size: Int,
    val align: Int,
    val fields: List<FieldLayout>,
)

class FieldLayout(
    val name: String,
    val type: Type,
    val index: Int,
    val offset: Int,
)
```

建议布局约定（非规范强制，已按 Rust 的方案敲定）：

- `i32/u32/isize/usize/&T/&mut T/Box<T>`：4 字节，align 4；
- `bool`：1 字节，align 1（与 LLVM `i1`/`i8` 的内存布局一致）；
- `()`：0 字节，align 1（测试排除零尺寸数据）；
- `[T; N]`：`size(T) * N`，align = align(T)；
- struct：字段按声明顺序依次对齐，整体 size 向上取整到 align；
- `Vec<T>`：内联 3 个 word（数据指针 + 容量 + 长度），RV32 上 12 字节、align 4（见 3.5.2）；
- `Box<T>`：4 字节指针。

> 说明：规范没有要求具体 size/alignment；测试只关心值的语义（例如相等忽略 padding），所以这里可以选择最简单的约定。

#### 3.5.2 `Box` / `Vec` 表示（已按 Rust 方案敲定）

- `Box<T>`：`ptr`，指向一块 `size(T)` 的堆内存；`Box::new` 调 `malloc`，把值写进去。
- `Vec<T>`：**内联 3 个 word 的聚合**（与 Rust `Vec<T>` 一致），RV32 上为 12 字节、align 4。
  - header（数据指针 + 容量 + 长度）内联在 Vec 值里；元素数组在堆上；
  - `Vec::new()` 不额外分配 header，只把内联的 `data = null`（或 dangling）、`len = 0`、`cap = 0`；
  - `push` 在 `len == cap` 时扩容（例如 `max(4, cap * 2)`），`malloc` 新 data，bit-copy 旧 data，旧 data 可泄漏；
  - `remove` 返回元素，后续元素前移；
  - `len` / `is_empty` 读内联的 len 字段；
  - 索引通过 `data + index * size(T)`；
  - 移动 Vec 按值复制这 3 个 word（所有权转移）；`clone` 深拷贝元素。
- 规范允许堆泄漏，不要求 free/drop；因此 IR 不需要生成析构代码。

这样 `Box<T>` 是 4 字节指针，`Vec<T>` 是 12 字节内联聚合（RV32）；字段顺序（如 `{data, cap, len}` 或 `{data, len, cap}`）是 IR 内部约定，写进 IR 文档并全局一致即可。

#### 3.5.3 函数 ABI（建议）

- 所有用户函数都是内部函数，可以自定义调用约定；
- 标量 / 引用 / `Box<T>` 按值传递（`i32` / `ptr`）；
- struct / array / `Vec<T>` 按值传递时，调用者在自己的栈帧里复制一份，传指针给被调者；返回聚合时用 `sret` 指针；
- `&self` / `&mut self` 传指针；
- `self` 按值传时，调用者在栈上复制后传指针（或按 IR 约定）；
- 导出入口固定为 C ABI：
  ```llvm
  define i32 @main() {
    call void @rx$main()
    ret i32 0
  }
  ```
- `print_i32` / `println_i32` / `get_i32` 直接调用 REIMU 提供的 `printf` / `scanf`（参考 `crates/rx/src/core.rs`），不依赖 `runtime.s`；
- 分配调用 REIMU 的 `malloc`。

#### 3.5.4 布局阶段

新增 `LayoutPass`（放在 `StructResolver` 之后）：

1. 计算每个 struct 的 `size/align/offset`；
2. 写入 `StructInfo`；
3. 保留 `GlobalConstraints` 的“递归布局无限大”检查（或复用其 DFS）。

`GlobalConstraints` 目前只做环检测，不计算布局；布局独立成 pass，职责更清晰。

### 3.6 控制流

```kotlin
class LoopInfo(
    val id: Int,                    // 函数内唯一
    val kind: LoopKind,             // LOOP / WHILE
    val node: ExprNode,             // LoopExprNode / WhileExprNode
    var resultType: Type?,          // loop 检查结束后定型；while 为 Unit
    var resultSlot: Int = -1,       // IR 分配
) {
    val breaks: MutableList<BreakInfo> = mutableListOf()
}

class BreakInfo(
    val node: BreakExprNode,
    val valueType: Type,            // 裸 break 为 UnitType
    val diverges: Boolean,
)
```

- `LoopContext` 是**检查期状态**，持有 `info: LoopInfo`；break 载荷直接记在 `info.breaks`，
  不再在 context 里维护一份可变列表，避免检查器与 model 不一致；
- `loopInfos[loopNode] = info`；
- `breakTargets[breakNode] = info`；
- `continueTargets[continueNode] = info`；
- 裸 `break;` 的载荷是 `()`（[BreakInfo.valueType] = `UnitType`），因此
  `loop { break; }` 的结果类型是 `()`，不是 `!`；
- `return` 不需要单独侧表：`FunctionInfo` 提供返回类型；IR 维护当前函数的返回标签；
- `stmtDiverges[stmt]` 由 `BodyChecker` 对每条 `LetNode` / `ExprStmtNode` 写入：
  `true` 表示求值完这条语句后不会正常继续（初始化器/表达式类型为 `!`，或表达式
  `diverges == true`）；IR 用它决定是否在基本块末尾发射 `unreachable` / 跳过后续语句；
- `ExprNode.diverges` 已有，IR 直接读。

### 3.7 place 与求值顺序

#### 3.7.1 `PlaceInfo`

```kotlin
class PlaceInfo(
    val root: PlaceRoot,
    val projections: List<Projection>,
    val type: Type,
    val mutable: Boolean,
    val underShared: Boolean,
)

sealed interface PlaceRoot {
    data class Local(val symbol: LocalSymbol) : PlaceRoot
    data class Temporary(val expr: ExprNode) : PlaceRoot
}

sealed interface Projection {
    data class Field(val owner: StructSymbol, val index: Int) : Projection
    data object ArrayIndex : Projection
    data object VecIndex : Projection
    data object DerefRef : Projection
    data object DerefBox : Projection
}
```

- `ExprChecker.checkPlace(expr)` 成功时写入 `places[expr] = placeInfo`；
- 非 place 表达式没有条目；但**需要地址的值表达式**（`&mut 3` 的操作数、
  `Vec::new().push(..)` 的 receiver）会以 `Temporary` root 额外登记；
- `mutable` / `underShared` 保留现有 `Place` 的语义；
- `Temporary` 表示需要 materialize 的值表达式（`&mut 3`、`make_array()[0]`、`Vec::new().push(5)`）。
- `PlaceInfo.type` 应等于 `expr.type`，`ModelVerifier` 校验。
- Phase 6 实现后，字段 / 下标 / 解引用表达式统一走 `checkPlace`，
  因此即使它们作为值使用，也会留下完整的 root + projection 信息。

#### 3.7.2 求值顺序（IR 必须遵守）

- 普通二元/比较/下标：先左后右；
- 调用实参、数组元素、结构体字段初始化：源码顺序，从左到右；
- 普通赋值：先 RHS，再目标地址，最后 store；
- 复合赋值：先 RHS，再目标地址，再读旧值、计算、写回；目标地址只求值一次；
- `&&` / `||`：短路，左侧先求值；
- 数组 repeat `[e; n]`：`e` 只求值一次，然后复制 n 份；
- 结构体字面量：按源码顺序求值，按声明顺序布局。

这些规则不需要额外的侧表（AST 已保留源码顺序），但 IR 不能擅自重排；`PlaceInfo` 的存在是为了让“目标地址只求值一次”有据可依。

#### 3.7.3 copy/move（可选）

- 至少使用 `Capabilities.isCopy(type)` 判断读取是 copy 还是 move；
- 规范允许“在没有可观察差异时复用存储”，且测试排除 use-after-move，所以 IR 可以按位复制；
- 如果需要更精确，可增加 `copyMove: Map<ExprNode, CopyMoveKind>`，但不是 P0。

### 3.8 derive 合成

```kotlin
class DerivedMethodInfo(
    val owner: StructSymbol,
    val trait: Derive,              // CLONE / PARTIAL_EQ / EQ
    val mangledName: String,
    val signature: FunctionSignature,
)
```

Phase 7 由 `DerivePlanner` 填充（`GlobalConstraints` 先保证 derive 能力合法）：

- `Clone` / `Copy` → 一个 `Derive.CLONE` 计划：
  - 名字 `rx$<Struct>$__derive$clone`；
  - 签名 `clone(&self) -> Self`；
  - `Copy` 复用同一个计划，IR 可根据 `isCopy(owner)` 退化成按位复制。
- `PartialEq` / `Eq` → 一个 `Derive.PARTIAL_EQ` 计划：
  - 名字 `rx$<Struct>$__derive$partial_eq`；
  - 签名 `partial_eq(&self, &Self) -> bool`；
  - `Eq` 额外记录一个 `Derive.EQ` 计划，mangled name 与签名和 `PartialEq` 完全相同（别名，不生成新符号）。
- 生成规则（IR 阶段执行）：
  - 逐字段按**字段类型**递归，不通过名字查找；
  - `Box<T>` / `Vec<T>` 递归到元素类型；
  - 标量、共享引用按位复制/比较；
  - 递归类型（通过 `Box`/`Vec`）用循环/惰性生成，避免无限展开；
- 名字竞争：
  - 显式 `Type::clone(&x)` 优先选择用户定义的关联方法（规范：inherent 优先）；
  - 点调用 `.clone()` 如果用户方法和 derived 方法竞争，属于 UB，测试排除；
  - struct 的 derived clone 在克隆字段时必须用 derived 规则，绕过用户定义的 `clone`（官方用例 `generated clones bypass dot lookup`）；
  - 因此 derive 方法的 mangled name 带 `__derive` 段，和用户方法 `rx$S$clone` 不冲突。

### 3.9 运行时/内建映射

```kotlin
enum class BuiltinMethodKind {
    BOX_NEW, VEC_NEW, VEC_LEN, VEC_IS_EMPTY, VEC_PUSH, VEC_REMOVE,
    BOX_CLONE, VEC_CLONE, ARRAY_LEN,
}
```

Phase 7 的 `RuntimeNames` 是外部符号的唯一字典：

- `BuiltinFunctionSymbol`（`print_i32` / `println_i32` / `get_i32`）在 model 里保留签名；
- IR 通过 `RuntimeNames.builtinFunction(name)` 映射：
  - `print_i32` / `println_i32` → `printf`；
  - `get_i32` → `scanf`；
  - 格式串由 `RuntimeNames.builtinFormat(name)` 提供；
- `Box` / `Vec` 的堆分配映射到 `malloc` / `free`；
- `Mangler` 负责编译器内部生成的符号（用户函数、方法、derive 方法），
  `RuntimeNames` 负责外部 C/REIMU 符号，两者不混用；
- 入口约定集中在 `RuntimeNames`：
  - 用户 main 的 mangled name 是 `rx$main`（由 `Mangler.functionName` 生成）；
  - 最终导出 `main` wrapper，返回类型 `i32`，调用 `rx$main` 后返回 0；
- `Vec` / `Box` 的 clone/equality/push/remove 可以按元素类型单态化生成辅助函数，名字由 `Mangler` 统一生成；
- IR 不散落字符串。

---

## 4. 各阶段填充顺序

建议的新 `SemanticAnalyzer`：

```kotlin
fun analyze(crate: CrateNode): SemanticModel {
    val builder = ModelBuilder()
    val ctx = SemanticContext(builder)

    Builtins.install(ctx.globals)                  // 全局内建符号
    CrateIndex(ctx).collect(crate.items)           // Struct/Function/Constant 符号
    ImplRegistry(ctx).register(crate.items)        // 关联项
    EntryChecker.check(crate)                      // main 契约；记录 entry 节点
    ctx.constEval.evaluateAll(crate)               // 常量值 → constValues
    StructResolver(ctx).resolve(crate.items)       // 字段类型 → typeRefs
    FunctionResolver(ctx).resolve(crate.items)     // 签名 + FunctionInfo
    GlobalConstraints(ctx).check(crate.items)      // 递归布局有限大小 + derive 能力
    LayoutPass(ctx).run(crate.items)               // StructInfo.layout
    BodyChecker(ctx).check(crate.items)            // 局部变量 / letBindings / stmtDiverges
    SlotAllocator(ctx).assign(crate.items)         // LocalSymbol.slot
    DerivePlanner(ctx).run(crate.items)            // DerivedMethodInfo + 符号名
    return builder.build(crate, ctx.globals, ctx.constEval)   // 只读 model
}
```

| 阶段 | 新增记录 |
|---|---|
| `Builtins` | 全局类型/函数符号 |
| `CrateIndex` | `StructSymbol` / `FunctionSymbol` / `ConstantSymbol`，声明顺序 |
| `ImplRegistry` | `StructSymbol.associatedValues`、impl owner |
| `EntryChecker` | `entry: FnNode`（或 main 符号） |
| `ConstEval` | `constValues` |
| `StructResolver` | `typeRefs`（字段类型）、`StructSymbol.fields` |
| `FunctionResolver` | `FunctionSignature`、`FunctionInfo`（params/self） |
| `GlobalConstraints` | 递归布局有限大小、derive 能力 |
| `LayoutPass` | `StructInfo.layout` / `fieldIndex` |
| `BodyChecker` | `letBindings`、`FunctionInfo.locals`、`stmtDiverges` |
| `SlotAllocator` | `LocalSymbol.slot` |
| `DerivePlanner` | `DerivedMethodInfo` / `derivedMethods`、derive 方法 mangled name |
| `ExprChecker` | `pathBindings` / `callTargets` / `methodTargets` / `fieldAccesses` / `structLiterals` / `adjustments` / `loopInfos` / `breakTargets` / `continueTargets` / `places` |

> `ExprChecker` 在 `BodyChecker` 内部运行，所以它的记录发生在最后一行之前。

---

## 5. 不变式与 `ModelVerifier`

对 accepted program，`SemanticModel` 必须满足：

1. 所有产生值的 `ExprNode.type` 非 `null` 且不是 `UnknownType`；
2. 所有 `PathExprNode`（非调用被调者）有 `pathBindings`；
3. 所有 `CallExprNode` 有 `callTargets`；
4. 所有 `MethodCallExprNode` 有 `methodTargets`；
5. 所有 `FieldExprNode` 有 `fieldAccesses`，且 `index` 在字段范围内；
6. 所有 `StructLitNode` 有 `structLiterals`；
7. 所有 `LetNode` 有 `letBindings`，且 `LocalSymbol.slot >= 0`；
8. 同一函数内 `LocalSymbol.id` / `slot` 唯一；
9. 所有 `BreakExprNode` / `ContinueExprNode` 有目标 `LoopInfo`；
10. 所有 `StructNode` 有 `StructInfo` / `StructLayout`，字段顺序/下标/offset 自洽；
11. 所有 `ConstNode` 有 `declaredType` 和 `ConstValue`，且二者类型一致；
12. 所有可达的 `TypeRefNode` 有 `typeRefs`；
13. `entry` 是非空、顶层、签名合法的函数；
14. 同一个 key 被重复记录时，值必须一致（`ModelBuilder.record` 里 assert）；
15. 带 `Clone`/`Copy` 的 struct 有 `DerivedMethodInfo(CLONE)`，带 `PartialEq`/`Eq` 的有
    `DerivedMethodInfo(PARTIAL_EQ)`，`Eq` 复用 `PartialEq` 的符号；
16. `entry.mangledName == "rx$main"`；外部运行时符号通过 `RuntimeNames` 获取。

实现：

```kotlin
object ModelVerifier {
    fun verify(crate: CrateNode, model: SemanticModel) {
        // 遍历 AST，检查上面的不变式
    }
}
```

- 默认只在 `--verify-model` 或调试构建中运行；
- 运行时机：`analyze` 成功后、返回 model 之前；
- reject 不需要 model，因此 verifier 只对 accepted program 有意义。

### 5.1 允许的例外

- `ExprNode.type == UnknownType` 只允许出现在规范明确为 UB、且测试排除的路径（例如无类型实参的 `Vec::new()`、空数组无期望类型）。建议在语义阶段直接拒绝这些程序，而不是把 `UnknownType` 留到 IR。
- `PathExprNode` 作为 `CallExprNode.callee` 时，不要求值类型；由 `callTargets` 表达语义。

---

## 6. 实施阶段

每个阶段结束都要：

- `make compiler` 绿；
- `python3 scripts/check_semantic.py` 保持通过（本地 236 条）；
- `python3 scripts/check_frontend.py` 保持 53/442；
- `tests/official/codegen` 的 60 个程序保持 `--stage semantic` 全部 exit 0；
- 不改变 reject 行为（除非该阶段明确修语义规则）。

### Phase 0：脚手架（已完成，2026-11-18）

- [x] 新增 `src/main/kotlin/rx/semantic/SemanticModel.kt`：`SemanticModel`、`ModelBuilder`、`Tables`、查询方法。
- [x] 新增 `ModelBuilder.record*` 系列（重复 key 一致性 assert）。
- [x] `SemanticAnalyzer.analyze` 返回 `SemanticModel`；`Main.kt` 暂时忽略返回值。
- [x] `SemanticContext` 持有 `ModelBuilder`。
- [x] 验收：`make compiler` 通过；accept/reject 冒烟行为不变。

Phase 0 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/ConstValue.kt` | 把 `ConstValue` 从 `ConstEval` 内部提升为顶层类型，供 model/IR 使用 |
| `semantic/ModelTypes.kt` | `StructInfo` / `StructLayout` / `FunctionInfo` / `ConstantInfo` / `DerivedMethodInfo` |
| `semantic/BindingTypes.kt` | `PathBinding` / `CallTarget` / `MethodTarget` / `ReceiverAdjustment` / `FieldAccess` |
| `semantic/FlowTypes.kt` | `TypeAdjustment` / `LoopInfo` / `PlaceInfo` / `Projection` |
| `semantic/SemanticModel.kt` | 只读 `SemanticModel` + 写入侧表的 `ModelBuilder` + `Tables` + `Mangler` |
| `semantic/SemanticContext.kt` | 构造函数新增 `model: ModelBuilder` |
| `semantic/SemanticAnalyzer.kt` | `analyze` 返回 `SemanticModel`，最后调用 `builder.build(...)` |
| `semantic/ConstEval.kt` | 删除内部 `ConstValue`，新增 `evaluatedValue(symbol)` 访问器 |

Phase 0 已填充的 model 内容：

- `structs`：`StructSymbol` + 字段名→声明顺序下标（`layout` 仍为 null）；
- `functions`：顶层函数 + impl 方法，含 `owner`、`mangledName`、已有签名；
- `constants`：顶层/关联常量 + `ConstEval` 已求出的值；
- `entry`：顶层 `main` 的 `FunctionInfo`。

Phase 0 尚未填充（后续 Phase）：

- `typeRefs` 侧表（Phase 1）；
- `pathBindings` / `callTargets` / `methodTargets` / `fieldAccesses` / `structLiterals`（Phase 2）；
- `FunctionInfo.params/selfLocal/locals`、`letBindings`（Phase 3）；
- `StructInfo.layout`、`constValues` 之外的布局信息（Phase 4）；
- `loopInfos` / `breakTargets` / `continueTargets` / `stmtDiverges`（Phase 5）；
- `places` / `adjustments`（Phase 6）；
- `derivedMethods`（Phase 7）。

> 注：Phase 0 的 `ConstantInfo.value` 已经能拿到 `ConstEval` 的结果，因此 `constValues` 表在 Phase 0 就已开始填充；Phase 4 只需要把它形式化并补布局。

### Phase 1：类型与 `TypeRef`（已完成，2026-12-01）

- [x] `SemanticContext.resolveType` 写入 `typeRefs`。
- [x] 补写 `BodyChecker.checkFunctionBody` 的函数体块类型。
- [x] `ExprChecker` 所有产生值的分支确保 `type` 具体化。
- [x] 处理调用被调者 Path 的例外。
- [x] 验收：`ModelVerifier` 的类型部分在 accept 语料上通过。

Phase 1 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/SemanticContext.kt` | `resolveType` 在返回前写 `typeRefs`，并检查重复解析一致性 |
| `semantic/BodyChecker.kt` | `checkBlock` 统一写回 `BlockExprNode.type`（函数体块不再漏类型） |
| `semantic/ConstEval.kt` | 常量表达式（const 初值 / 数组长度 / repeat 长度）也写回 `ExprNode.type` |
| `semantic/SemanticModelVerifier.kt` | Phase 1 类型完整性检查：TypeRef 已解析、类型具体、值表达式有类型 |
| `rx/Main.kt` | 新增 `--verify-model` 开发期开关；失败时 exit 3 |

验证结果（本地语料）：

- `tests/official/semantic`：accept **69/69** 通过 model 验证，reject **167/167** 仍正常拒绝；
- `tests/official/codegen`：**60/60** 通过 model 验证；
- `make compiler` 通过。

> 说明：`--verify-model` 默认关闭，不影响 `SEMANTIC` 的 0/1 退出码契约；它只用于开发期自检。调用被调者 `PathExprNode` 是唯一不要求值类型的表达式位置，由 `callTargets` 表达语义。

### Phase 2：名字绑定（已完成，2026-12-01）

- [x] `PathExprNode → PathBinding`（值位置、调用被调者、常量路径都覆盖）。
- [x] `CallExprNode → CallTarget`。
- [x] `MethodCallExprNode → MethodTarget`（目标已记录；receiver 调整链已在 Phase 6 补全）。
- [x] `FieldExprNode → FieldAccess`（字段声明顺序下标）。
- [x] `StructLitNode → StructSymbol`（包括 `Self { ... }`）。
- [x] `LetNode → LocalSymbol`。
- [x] `FunctionInfo.params/selfLocal/locals`：Phase 3 已完成局部符号登记。
- [x] 验收：`ModelVerifier` 的绑定部分通过。

Phase 2 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/ExprChecker.kt` | 路径/调用/方法/字段/结构体字面量的绑定写入；`ResolvedCall` / `MethodResolution` 保留目标种类 |
| `semantic/ConstEval.kt` | 常量路径（const 初值、数组长度、repeat 长度）也写 `PathBinding` |
| `semantic/BodyChecker.kt` | `let` 创建 `LocalSymbol` 后写 `letBindings` |
| `semantic/BindingTypes.kt` | 新增 `PathBinding.DerivedClone`、`MethodTarget.CloneFallback` |
| `semantic/SemanticModel.kt` | 新增 `pathBindingOrNull` / `callTargetOrNull` / `methodTargetOrNull` / `fieldAccessOrNull` / `structLiteralOrNull` / `letBindingOrNull` |
| `semantic/SemanticModelVerifier.kt` | 从“类型检查”扩展为“类型 + 名字绑定”检查 |

验证结果（本地语料）：

- `tests/official/semantic`：accept **69/69** 通过 model 验证，reject **167/167** 仍正常拒绝；
- `tests/official/codegen`：**60/60** 通过 model 验证；
- `make compiler` 通过。

> 说明：`MethodTarget.adjustment.steps` 在 Phase 2 先留空；目标种类（inherent / derived / builtin / array len / clone fallback）已经正确，Phase 6 已补上精确的 deref/autoref 链。`PathBinding` 对常量路径也适用，因为 `ConstEval` 同样是一个名字解析点。

### Phase 3：局部变量与槽位（已完成，2026-12-01）

- [x] `LocalSymbol` 增加 `id` / `owner` / `slot`。
- [x] `FunctionInfo.params` / `selfLocal` / `locals`。
- [x] `SlotAllocator`。
- [x] shadowing 测试：`tests/official/semantic/names-and-shadowing/acc-shadowing...`。
- [x] 验收：同一函数内 id/slot 唯一；`letBindings` 全部存在。

Phase 3 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/Symbols.kt` | `LocalSymbol` 增加 `id` / `owner` / `slot` |
| `semantic/BodyChecker.kt` | self → 参数 → let 依次创建 `LocalSymbol`；登记到作用域、`letBindings` 和函数局部表 |
| `semantic/SemanticModel.kt` | `ModelBuilder` 增加 `newLocalId` / `recordFunctionSelf` / `recordFunctionParam` / `recordFunctionLet` / `functionLocalsOf`；`FunctionInfo` 构建时填入 params/selfLocal/locals |
| `semantic/SlotAllocator.kt` | 按 self → 参数 → let 的顺序分配 `slot = 0..n-1` |
| `semantic/SemanticAnalyzer.kt` | BodyChecker 之后调用 `SlotAllocator` |
| `semantic/SemanticModelVerifier.kt` | 检查 id/slot 唯一且连续、self/参数在 locals 中、局部有 slot |

槽位顺序固定为：

```
self → 参数（源码顺序）→ let（声明顺序）
```

验证结果（本地语料）：

- `tests/official/semantic`：accept **69/69** 通过 model 验证，reject **167/167** 仍正常拒绝；
- `tests/official/codegen`：**60/60** 通过 model 验证；
- `make compiler` 通过。

> 说明：`slot` 只是“函数内第几个局部”，不是最终栈偏移；具体偏移由 IR 根据类型布局计算。Phase 3 也不做寄存器分配。

### Phase 4：常量与布局（已完成，2026-12-02）

- [x] `ConstValue` 顶层化 / 公开访问。
- [x] `ConstEval` 写入 `constValues`。
- [x] `ConstantInfo`（含 `declaredType`）。
- [x] `LayoutPass`：`StructInfo.layout` / `fieldIndex`。
- [x] `GlobalConstraints` 与新 pass 协调：先检查无限大小，再计算布局。
- [x] 验收：所有 struct 有 layout；所有常量有值。

Phase 4 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/LayoutPass.kt` | 三色 DFS 计算每个 struct 的 size / align / 字段 offset，写入 `structLayouts` |
| `semantic/ConstEval.kt` | 新增 `declaredTypeOf(symbol)` 访问器 |
| `semantic/ModelTypes.kt` | `ConstantInfo` 增加 `declaredType`；`StructInfo.layout` 由 `LayoutPass` 填充 |
| `semantic/SemanticModel.kt` | 新增 `structLayouts` 侧表、`recordStructLayout` / `structLayoutOf` / `layoutOf` / `constValueOrNull`；`build` 填入 layout / declaredType |
| `semantic/SemanticAnalyzer.kt` | 第 8 步运行 `LayoutPass`（在 `GlobalConstraints` 之后） |
| `semantic/SemanticModelVerifier.kt` | 检查 layout 完整/字段顺序/offset 单调，常量声明类型与值一致 |

布局规则（与 §10.1 一致）：字段按声明顺序放置，每个字段先对齐到自己的 align；
struct 的 align = 最大字段 align，size 向上取整到 align；空 struct 为 size 0 / align 1。

验证结果（本地语料）：

- `tests/official/semantic`：accept **69/69** 通过 model 验证，reject **167/167** 仍正常拒绝；
- `tests/official/codegen`：**60/60** 通过 model 验证；
- 手工抽查（`Empty` / `Inner { bool, [i32; 3] }` / `Outer { i32, Empty, Inner, &mut i32, Box<i32>, Vec<bool> }`）：
  - `Inner`：bool@0、数组@4、size 16、align 4；
  - `Outer`：offset 0/4/4/20/24/28、size 40、align 4（Vec 现在内联 12 字节）；
- `make compiler` 通过。

> 说明：`offset` / `size` 只是 IR 生成 GEP / alloca 的输入，不改变语义检查结果；
> `bool` 的 1 字节与 `Vec` 的 12 字节内联聚合（RV32）是当前 IR 约定（见 §9.4/§9.5）。

### Phase 5：控制流（已完成，2026-12-02）

- [x] `LoopInfo` / `BreakInfo`。
- [x] `loopInfos` / `breakTargets` / `continueTargets`。
- [x] `stmtDiverges`。
- [x] 修正裸 `break` 的 `UnitType`（见 §7）。
- [x] 验收：`loops-and-jumps`、`blocks-if-and-never`、`unreachable-checks` 仍通过；model 中 break/continue 目标完整。

Phase 5 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/FlowTypes.kt` | `LoopInfo.resultType` 改为 `var`（循环体检查完才定型） |
| `semantic/SemanticContext.kt` | `LoopContext` 持有 `info: LoopInfo`，删除重复的 breakTypes/breakDiverges |
| `semantic/ExprChecker.kt` | while/loop 创建并登记 `LoopInfo`；break/continue 记录目标；裸 break 载荷为 `()` |
| `semantic/BodyChecker.kt` | 每条 let/表达式语句写 `stmtDiverges` |
| `semantic/SemanticModel.kt` | `newLoopId()` 计数器 + `loopInfoOrNull` / `breakTargetOrNull` / `continueTargetOrNull` / `stmtDivergesOrNull` |
| `semantic/SemanticModelVerifier.kt` | 检查 stmtDiverges、LoopInfo 定型、break/continue 目标、裸 break 的 `()` 载荷 |

验证结果（本地语料）：

- `tests/official/semantic`：accept **69/69** 通过 model 验证，reject **167/167** 仍正常拒绝；
- `tests/official/codegen`：**60/60** 通过 model 验证；
- 手工抽查（裸 break、嵌套 loop、while+continue）：
  - `loop { break; }` → `result=()`、`break payload=()`；
  - 外层 `loop { inner loop; break 7; }` → 外层 `result=i32`、内层 `result=()`，target 分别指向自己的 loop；
  - `while` 的 `continue`/`break` 都指向同一个 while `LoopInfo`；
  - `stmtDiverges` 对 `break;` 语句为 true，对含 break 的 loop 语句为 false；
- `make compiler` 通过。

> 说明：`stmtDiverges` 与 `ExprNode.diverges` 是两层信息：前者是“语句层是否可达”的持久记录，
> 后者是“表达式是否发散”的类型检查副产物；IR 两者都会用到。

### Phase 6：coercion 与 place（已完成，2026-12-02）

- [x] `TypeAdjustment` / `AdjustmentStep` / `planAdjustment`。
- [x] coercion 站点记录。
- [x] `PlaceInfo` / `PlaceRoot` / `Projection`。
- [x] `checkPlace` 成功时写入 `places`。
- [x] 验收：引用/可变性相关语料仍通过；model 中 place 信息完整。

Phase 6 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/Coercion.kt` | `planAdjustment(from, to)`：identity → 空；`&mut T → &T` → `MUT_REF_TO_SHARED`；Box 链 → `DEREF_BOX`；`&T → T` → `DEREF_REF`（运算符站点） |
| `semantic/Place.kt` | 检查期 `Place` 增加 `root` / `projections`，并提供 `toPlaceInfo()` |
| `semantic/FlowTypes.kt` | `PlaceInfo` 改为 data class，便于同一节点重复 check 时幂等登记 |
| `semantic/ExprChecker.kt` | coercion 站点记录；字段/下标/解引用统一走 `checkPlace`；非 place 但需地址的值物化为 `Temporary` place；方法 receiver 调整链填入 `ReceiverAdjustment.steps` |
| `semantic/BodyChecker.kt` | `let` 初始化器、函数体块、无分号表达式语句的 adjustment 记录 |
| `semantic/SemanticModelVerifier.kt` | 校验 adjustment 的 from/steps、place 的 root/projection 类型链、方法 receiver 调整 |

覆盖的 coercion 站点：

- `let x: T = e` 的 `e`；
- 普通赋值 RHS、复合赋值的算术/位运算 RHS；
- 一元 `-` / `!`、算术/位运算/移位运算符的操作数，以及移位复合赋值（`<<=` / `>>=`）的 RHS（`&T → T`，`[DEREF_REF]`）；
- 函数/方法/构造器实参；
- 结构体字段值、数组元素；
- `return` 值、`break` 载荷；
- `if` 分支结果、`loop` 的多个 break 的 LUB；
- 函数体块结果。

其中 `if` / `loop` / 数组的调整记录在分支块 / break 载荷 / 元素表达式上；
identity 不写表。`REBORROW_MUT` 只由方法 receiver 解析产生。

验证结果（本地语料）：

- `tests/official/semantic`：accept **69/69** 通过 model 验证，reject **167/167** 仍正常拒绝；
- `tests/official/codegen`：**60/60** 通过 model 验证；
- 手工抽查：
  - `read(&b)`，`b: Box<Box<i32>>` → `&Box<Box<i32>> → &i32`，steps `[DEREF_BOX, DEREF_BOX]`；
  - `[&mut a, &b]` → 第一个元素记录 `&mut i32 → &i32` / `[MUT_REF_TO_SHARED]`；
  - `x += &2` → `&i32 → i32` / `[DEREF_REF]`；
  - `r.add(2)`，`r: &mut Box<Counter>`，`add(&mut self)` → `[DEREF_REF, DEREF_BOX, BORROW_MUT]`；
  - `&mut 20` 的字面量操作数登记为 `Temporary` place；
  - `self.field` → root `Local(self)` + `[DerefRef, Field(...)]`；
  - `make().field` → root `Temporary(make())` + `[Field(...)]`；
- `make compiler` 通过。

### Phase 7：derive 与运行时映射（已完成，2026-12-02）

- [x] `DerivedMethodInfo`。
- [x] `Mangler` / `RuntimeNames`。
- [x] `main` wrapper 约定。
- [x] 验收：`copy-clone-and-equality`、`trait-dispatch-and-reference-equality` 相关语义用例仍通过。

Phase 7 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/DerivePlanner.kt` | 为 `Clone`/`Copy` 记录 `CLONE` 方法计划；为 `PartialEq`/`Eq` 记录 `PARTIAL_EQ` 计划；`Eq` 额外记录同名同签名的 `EQ` 别名 |
| `semantic/RuntimeNames.kt` | 外部运行时符号字典：`printf` / `scanf` / `malloc` / `free`、I/O 格式串、`main` wrapper 常量 |
| `semantic/SemanticModel.kt` | `Mangler` 增加 `derivedMethodName`（derive 方法带 `__derive` 段） |
| `semantic/SemanticAnalyzer.kt` | 新增阶段 11 `DerivePlanner` |
| `semantic/SemanticModelVerifier.kt` | 校验 derive 方法的 owner/trait/名字/签名、`Eq` 复用 `PartialEq` 符号、用户 main 为 `rx$main` |
| `semantic/ModelTypes.kt` | `DerivedMethodInfo` 注释更新：`Copy` 复用 `CLONE`，`Eq` 复用 `PARTIAL_EQ` |

derive 方法名：

- `Clone` / `Copy`：`rx$<Struct>$__derive$clone`；
- `PartialEq`：`rx$<Struct>$__derive$partial_eq`；
- `Eq`：与 `PartialEq` 相同的符号，不新增名字。

这样用户显式写的 `impl S { fn clone(...) }`（`rx$S$clone`）与 derive 生成的
clone 不会撞名，`generated clones bypass dot lookup` 可以正确区分两者。

运行时/入口约定：

- 用户 `main` → `rx$main`；
- 导出 `main` wrapper 返回 `i32`，调用 `rx$main` 后返回 0；
- `print_i32` / `println_i32` → `printf`，`get_i32` → `scanf`；
- `Box` / `Vec` 分配 → `malloc` / `free`；
- 这些外部名字只从 `RuntimeNames` 获取。

验证结果（本地语料）：

- `tests/official/semantic`：accept **69/69**，reject **167/167**；
- accepted 语义与 codegen 用例 `--verify-model`：**0 model 失败**；
- 手工抽查 `copy-clone-and-equality` / `trait-dispatch-and-reference-equality`：
  - `Pair`（`Clone, Copy, PartialEq, Eq`）→ `CLONE`、`PARTIAL_EQ`、`EQ` 三个计划；
  - `Inner` 同时有用户 `clone` 和 derive clone → 符号分别是 `rx$Inner$clone`
    与 `rx$Inner$__derive$clone`；
  - `Outer` 的 derive 计划名字/签名正确；
  - `entry.mangledName = rx$main`；
- `make compiler` 通过。

### Phase 8：语义规则修正（已完成，2026-12-02）

- [x] 引用相等：比较被指对象，`&T`/`&mut T` 要求 `T: PartialEq`。
- [x] 裸 `break` 的载荷是 `()`（Phase 5 已完成）。
- [x] 未知内建/关联项报错。
- [x] 函数/关联函数作值报错。
- [x] 无类型实参的 `Box::new` / `Vec::new`、无期望类型的空数组：拒绝（UB，测试排除）。
- [ ] 方法 receiver 按值 self 的 move 语义（可选，测试排除；暂未实现）。
- [x] 验收：本地 236/236；评测机 239/239；codegen 60/60 semantic。

Phase 8 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/Capabilities.kt` | `supportsPartialEq(RefType)` 改为递归检查被指类型；引用相等要求 `T: PartialEq` |
| `semantic/ExprChecker.kt` | 函数/内建函数作值报错；未知关联项/内建方法报错；`Box`/`Vec` 表达式路径必须带一个类型实参；无期望类型的空数组报错 |
| `semantic/SemanticModelVerifier.kt` | 无需新增侧表；沿用 Phase 6/7 的完整性与 derive 检查 |

行为变化：

- `let f = foo;`、`let f = S::bar;`、`let f = Vec::<i32>::new;` → 报错；
- `Box::new(7)`、`Vec::new()` → 报错（缺少元素类型实参）；
- `let a = [];` → 报错（无法推断元素类型）；
- `let a: [i32; 0] = [];` → 允许（由期望类型推断）；
- `Vec::<i32>::missing()`、`S::MISSING`、`i32::x` → 报错；
- `&Opaque == &Opaque` 且 `Opaque` 未实现 `PartialEq` → 报错；
- `&i32 == &i32`、`&mut i32 == &mut i32` → 允许，IR 必须解引用后比较被指值。

验证结果：

- 本地 `tests/official/semantic`：accept **69/69**，reject **167/167**；
- 评测机 239 条语义语料：**239/239**；
- accepted 语义与 codegen 用例 `--verify-model`：**0 model 失败**；
- `make compiler` 通过。

### Phase 9：dump 与 IR 交接（已完成，2026-12-02）

- [x] `--dump-semantic`：打印 structs/layouts/functions/locals/consts/derive 摘要。
- [x] `--dump-bindings`：按函数打印 `Path/Call/Method/Field` 绑定。
- [x] 文档更新：在 `docs/semantic_design.md` 末尾加链接。
- [ ] 之后开始 `--stage ir`（下一步）。

Phase 9 实际落地内容：

| 文件 | 作用 |
|---|---|
| `semantic/SemanticDumper.kt` | 新增；只读 `SemanticModel`，输出 model 摘要与名字绑定 |
| `Main.kt` | 新增 `--dump-semantic` / `--dump-bindings`；两者可隐式触发语义分析，要求 `--entry crate`，`--stage lex` 下禁用 |
| `docs/semantic_design.md` | 末尾增加指向本文档的链接 |

行为说明：

- `--dump-semantic` 输出 4 个稳定分节：
  - `[structs]`：size / align / 字段下标、类型、offset；
  - `[functions]`：mangled name、签名、locals 的 id/slot/kind/type/mutable；
  - `[constants]`：声明类型与求值结果；
  - `[derives]`：trait → mangled name / 签名（`Copy` 复用 `CLONE`，`Eq` 复用 `PARTIAL_EQ`）；
- `--dump-bindings` 按函数体前序打印 `path` / `call` / `method` / `field` 四类绑定，
  方法行带 receiver adjustment steps（如 `steps=[DEREF_REF, DEREF_BOX, BORROW_MUT]`），
  行尾是 `@行:列`；
- 两个开关不强制 `--stage semantic`（与 `--dump-ast` 一致，隐式触发分析）；
  `--verify-model` 仍在 dump 之前执行；
- 只影响 stdout，退出码契约不变（0 接受 / 1 拒绝 / 2 用法 / 3 model 不完整），
  评测机命令不受影响。

验证结果：

- 129 个 accept 用例（语义 69 + codegen 60）全部可 dump，`--verify-model` 0 失败；
- 本地 `tests/official/semantic`：accept **69/69**，reject **167/167**；
- 评测机 239 条语义语料：**239/239**；
- 同一输入两次 dump 输出完全一致；
- `make compiler` 通过。

---

## 7. 需要同步修复的语义规则

以下问题会影响 IR 正确性，建议在 Phase 5/8 修复：

### 7.1 引用相等

规范：

> Reference operands compare target values, not addresses.

Phase 8 已把 `Capabilities.supportsPartialEq` 改为：

```kotlin
is RefType -> supportsPartialEq(type.inner)
```

因此 `&T` / `&mut T` 的相等性要求 `T: PartialEq`；IR 对 `==` / `!=` 的
`RefType` 操作数必须解引用后比较被指值，不能比较指针。

### 7.2 裸 `break` 的载荷

规范：

> A bare `break;` supplies `()`.

Phase 5 已修复：裸 `break;` 会登记 `BreakInfo(node, UnitType, false)`，
因此 `let x = loop { break; };` 的类型是 `()`，不是 `!`。

### 7.3 未知内建/关联项

- `resolveCallTarget` 对 `Box`/`Vec` 找不到方法时返回 `null`，`checkCallExpr` 静默返回 `UnknownType`；
- `checkMultiSegmentPath` 对不存在的关联值返回 `UnknownType`。

应改为明确抛出 `SemanticError`，保证 accepted program 不会出现“没有目标的调用”。

### 7.4 函数/关联函数作值

Phase 8 已明确报错（Rx 里函数不是一等值）：

- `let f = foo;` → `function 'foo' is not a value`；
- `let f = S::bar;` → `function 'bar' is not a value`；
- `let f = Vec::<i32>::new;` → `associated function 'new' is not a value`；
- `S::N` 关联常量仍可作为值ociated item '...'`；
- `checkMultiSegmentPath` 对不存在的关联值抛
  `no associated item '...' in '...'`；
-r（除非是常量）。

Phase 8 已拒绝这些 UB 路径：

- `Box::new(7)` / `Vec::new()` → `requires exactly one type argument here`；
- `[]` 没有期望类型 → `cannot infer the element type of an empty array literal`；
- 有 `[T; 0]` 期望类型时，`[]` 仍允许
- `Box::new(7)` / `Vec::new()`：规范为 UB，测试排除；建议拒绝，避免 `BoxType(UnknownType)`。
- `[]` 没有期望类型：同样建议拒绝 “cannot infer element type”。

### 7.6 函数体块类型

Phase 5/6 已修复：`BodyChecker.checkBlock` 会写回 `block.type`，
函数体块也满足“每个产生值的表达式都有 type”的不变式。

### 7.7 方法 receiver 的按值 self（可选）

`resolveMethod` 会剥掉引用后找到 `fn take(self)`，即使 receiver 是 `&S`。规范测试排除 move out of borrowed content，所以不是必须诊断；Phase 8 暂未增加额外检查。IR 传参时按 `T: Copy` 决定复制还是移动；`ReceiverAdjustment` 已经记录解引用链。

---

## 8. 测试与验收

### 8.1 回归命令

```bash
make compiler
python3 scripts/check_frontend.py          # lex 53 / parse 442
python3 scripts/check_semantic.py          # 本地 236 条
```

codegen 语义冒烟：

```bash
for f in $(find tests/official/codegen -name '*.rx' | sort); do
  ./scripts/rxc --stage semantic "$f" >/dev/null 2>&1 || echo "FAIL $f"
done
```

### 8.2 model 验收

- 所有 accept 用例：`ModelVerifier` 通过；
- 所有 reject 用例：仍然 exit 1（不要求 model）；
- 重点抽查：
  - `names-and-shadowing`（局部身份/槽位）；
  - `methods-and-self`（receiver 调整）；
  - `references-and-mutability`（place/mutable）；
  - `loops-and-jumps`（loop/break/continue）；
  - `constants-and-paths` / `constant-errors`（常量值）；
  - `comprehensive-owned-tree`（Box/Vec/derive）；
  - `trait-dispatch-and-reference-equality`（引用相等/derived clone）。

### 8.3 评测机

- 本地 semantic 236；评测机 corpus 239（`1abfeaef...`）。
- 修改后重新 `make dist` 并提交 `dist/`，再在 rxoj 上跑 Semantic 套件。
- IR 阶段本地需要 clang；当前环境未安装，先用 `--stage ir` 输出文本 + `clang` 手动验证。

---

## 9. 风险与未决问题

1. **`ExprNode.type` 与侧表重复**：本文档选择保留 `ExprNode.type`（已有字段，无包依赖），侧表只存新产物。不要同时维护两份类型。
2. **`TypeRefNode` 缓存与 `Self`**：同一个 `TypeRefNode` 只能在一个上下文解析；二次解析结果不一致时 assert。
3. **coercion 记录的工作量**：先记录影响 IR 的调整（引用/Box 解引用），identity 可省略；`join` 的 LUB 调整后续补齐。
4. **布局约定**：已按 Rust 方案敲定 bool 1 字节、`Vec` 内联 3-word 聚合；IR 必须与 `LayoutPass` 使用同一套 size/align。
5. **`Vec` 表示**：采用 Rust 风格的内联 `{data, cap, len}`（RV32 12 字节/align 4）；不再使用 4 字节句柄。
6. **derive 递归**：`Box`/`Vec` 递归类型要惰性生成，避免无限展开；用户方法与 derived 方法的竞争按规范 UB 处理（测试排除）。
7. **拒绝行为变化**：Phase 1–7 只记录、不改变检查；Phase 8 的修正要逐条跑全量语料。
8. **`Scope` 暴露**：IR 不需要 `Scope` 树；如果后续调试需要，可以额外导出只读视图。
9. **`UnknownType`**：accepted program 不应出现；UB 路径建议直接拒绝，避免 IR 处理 `?`。

---

## 10. 附录

### 10.1 建议的 size / align

| 类型 | size | align |
|---|---|---|
| `i32/u32/isize/usize` | 4 | 4 |
| `bool` | 1 | 1 |
| `&T` / `&mut T` / `Box<T>` | 4 | 4 |
| `Vec<T>`（内联 ptr+cap+len，RV32） | 12 | 4 |
| `()` | 0 | 1 |
| `[T; N]` | `size(T) * N` | `align(T)` |
| struct | 字段顺序累加 + 尾部对齐 | 最大字段 align |

### 10.2 mangling

| 实体 | 名字 |
|---|---|
| 顶层函数 `f` | `rx$f` |
| 方法 `S::m` | `rx$S$m` |
| 关联常量 `S::N` | 不需要函数名；常量值内联或 `rx$S$N` |
| 内建函数 | `rx$builtin$print_i32` 等 |
| 用户 `main` | `rx$main` |
| 导出入口 | `main` |

### 10.3 `AdjustmentStep` 与 `ReceiverStep` 的区别

- `AdjustmentStep`：表达式**值**的类型调整（coercion），IR 可能需要取地址/解引用/重借用；
- `ReceiverStep`：方法调用 receiver 的调整链，专门描述“从 receiver 表达式到 self 形参”的过程。

两者都只记录“需要做什么”，不记录具体指令；指令由 IR 生成。

### 10.4 最小可用顺序

如果时间有限，按下面顺序先做：

1. `SemanticModel` + `typeRefs` + `pathBindings` + `letBindings`；
2. `fieldAccesses` + `structLiterals` + `callTargets` + `methodTargets`；
3. `LocalSymbol.id/slot`；
4. `LayoutPass`；
5. `constValues`；
6. `loopInfos` / `breakTargets` / `continueTargets`；
7. `places` / `adjustments`；
8. `derivedMethods`。

前 6 项是 IR 的硬依赖；`places` / `adjustments` 可以在 IR 实现过程中逐步补，但一旦发现 IR 在重复名字解析，就说明侧表漏了。
