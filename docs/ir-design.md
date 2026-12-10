# Rx 编译器 IR 生成设计（`--stage ir`）

> 状态：设计完成；Phase 0 核心已实现并通过 LLVM 22 `llvm-as` 验证（2026-12-04），
> Phase 1a 标量 lowering、Phase 1b（形参/用户函数调用/`get_i32`/`return`/赋值/`as`）已通过 `llvm-as`（2026-12-06）；
> Phase 2（`if`/`while`/`loop`/`break`/`continue`/`&&`/`||`）与 Phase 3 之一（`place`/`&`/`*`）、
> 之二（struct 类型/字面量/字段）、之三（方法/UFCS）已通过 `llvm-as`（2026-12-07）；
> Phase 4 之一（聚合 ABI：按值参数/sret 返回/按值 self）已通过 `llvm-as`（2026-12-08）；
> Phase 4 之二（数组：字面量、下标读写、`lowerPlace` 递归、`.len()`）与
> 之三（引用调整：`adjustmentOf` 执行、引用比较逐层解引用）已通过 `llvm-as`（2026-12-09）；
> Phase 5 之一（Box：`Box::new`、深拷贝 `Box::clone`、嵌套解引用）已通过 `llvm-as`（2026-12-09）；
> Phase 5 之三（derive：`Clone`/`PartialEq` 的生成函数、递归类型、Vec clone）已通过 `llvm-as`（2026-12-10）；
> 官方 codegen 语料 **60/60** 全部通过。
> Phase 6（`scripts/check_ir.py`、`config.mk` 接入 IR、`make dist-jar`、边界补测）已完成（2026-12-10）。
> 本地 runner 与共享布局 API 待补。
>
> 前置：AST 与 `SemanticModel`（Phase 0–9）已完成；语义语料 accept 69/69、reject 167/167；
> 所有 accepted 的 semantic/codegen 程序都能通过 `--verify-model`。
> 本文只讨论 **IR 阶段（输出 LLVM `.ll`）**，不讨论 `codegen` 汇编和寄存器分配。

---

## 0. 目标与结论

### 0.1 最终产物是 `.ll`

IR 阶段的契约是：编译器把 **textual LLVM IR** 写到 `{output}`（通常是 `program.ll`）。
之后由测试运行器调用 clang 把它编译成 RV32IM 汇编，再交给 REIMU 执行：

```text
rx 源码
  │ lex / parse / build AST
  ▼
AST
  │ semantic
  ▼
带类型的 AST + SemanticModel
  │ --stage ir（本文）
  ▼
program.ll
  │ clang-22 -S -x ir --target=riscv32-unknown-none-elf -march=rv32im -mabi=ilp32 -O0
  ▼
program.s
  │ REIMU
  ▼
stdout / 周期数
```

所以：

- **`.ll` 是 IR 阶段交给外部的最终文件**；
- `.s` 是运行器或后续 `codegen` 阶段的事；
- 我们不做 LLVM C++ API，也不边 lowering 边拼字符串；先建 IR 树，再统一打印。

### 0.2 验收语料

官方没有单独的 `tests/official/ir/` 目录。`scripts/test.py` 会把每个 `codegen` 条目
额外生成一条 `ir` 用例。因此：

- IR 的验收语料 = `codegen` 里的 accepted 程序（当前约 60 条）；
- 本地/官方入口是 `make test STAGE=ir`；
- IR 用例的判定：`.ll` 必须能被 clang 成功编译，且程序输出与 `.out` 完全一致。

### 0.3 非目标

本阶段不做：

- 直接输出 RV32 汇编（`--stage codegen`）；
- 优化（`-O0` 即可，优化套件以后再说）；
- SSA 构造算法与 `phi`（变量统一 alloca + load/store，简单且正确）；
- 调试信息、异常、原子、向量、varargs 用户函数等高级 LLVM 特性。

---

## 1. 总体架构

### 1.1 分层

```text
source.rx
  │
  ▼
AST（rx.ast）
  │
  ▼
SemanticModel（rx.semantic 侧表：类型、绑定、place、布局、coercion、循环信息）
  │
  ▼
rx.lower（Lowering：只翻译，不再做名字解析/类型检查）
  │
  ▼
rx.ir（IrModule 树）
  │
  ▼
IrPrinter
  │
  ▼
program.ll
```

同一棵 IR 树将来可以有两个消费者：

```text
                 ┌──► IrPrinter ──► .ll ──► clang ──► .s（现在）
AST ──► IR 树 ───┤
                 └──► 自己的 RV32 后端 ──► .s（以后，可选）
```

这是“建树、打印、消费分开”的最大好处：现在用来让 clang 验证前端，将来也能直接喂给后端。

### 1.2 模块划分

| 层 | 位置 | 职责 |
| --- | --- | --- |
| IR 数据结构 | `rx/ir/` | Module / Function / Block / Instruction / Operand / Terminator |
| 类型与布局 | `rx/ir/` + `rx.semantic` | `Type → LLVM 类型`、size/align、struct/Vec 类型定义 |
| 打印 | `rx/ir/IrPrinter.kt` | 把 IR 树确定性打印成 `.ll` |
| IR Builder | `rx/ir/IrBuilder.kt` | 当前块、临时值编号、`alloca/load/store/gep/call/br/ret` 快捷方法 |
| Lowering | `rx/lower/` | 模块、函数、语句、表达式、place、控制流、内建、derive |
| ABI / 运行时 | `rx/lower/` | printf/scanf/malloc、main wrapper、聚合传参/返回 |
| 验收 | `scripts/`、`config.mk` | `--stage ir`、本地 runner、官方 `make test STAGE=ir` |

### 1.3 语义阶段的交接契约

IR 只读 `SemanticModel` 的侧表，**不重新做名字解析、方法查找或类型推导**。主要 API：

| 需求 | 查询 |
| --- | --- |
| 表达式类型 | `model.typeOf(expr)` |
| 类型引用解析结果 | `model.typeRef(ref)` |
| 路径绑定 | `model.bindingOf(path)` |
| 调用目标 | `model.callTargetOf(call)` |
| 方法目标与 receiver 调整 | `model.methodTargetOf(call)` |
| 字段下标/类型 | `model.fieldOf(field)` |
| 结构体字面量目标 | `model.structOf(lit)` |
| `let` 的局部符号 | `model.localOf(let)` |
| 常量值 | `model.constValue(symbol)` |
| 结构体布局 | `model.layoutOf(symbol)` |
| 循环信息 | `model.loopOf(node)` |
| break/continue 目标 | `model.breakTargetOf` / `continueTargetOf` |
| place 链 | `model.placeOf(expr)` |
| 使用点类型调整 | `model.adjustmentOf(expr)` |
| derive 计划 | `model.derivedOf(owner, trait)` |
| 函数摘要 | `model.functionOf(node)` |

约定：

- accepted program 的 model 必须完整；侧表缺失是语义阶段的 bug，IR 不猜，直接报错（退出 3）。
- `ExprNode.type` 不得是 `UnknownType`。
- 若 IR 发现两个类型不一致但 `adjustmentOf` 为空，先报错，不要偷偷插入转换。
- 唯一需要语义阶段补的口子：把 `LayoutPass` 的 `sizeAlign` 提升为共享 API
  （例如 `SemanticModel.sizeOf/alignOf`），IR 不复制一份布局规则。

---

## 2. 核心 lowering 契约

### 2.1 四个入口

整个 lowering 对外只暴露四个函数（与 `docs/llvm-ir-guide.md` 第 6 章一致）：

```kotlin
fun lowerScalar(e: ExprNode): IrValue      // 标量表达式 -> SSA 值（i1/i32/ptr）
fun lowerInto(e: ExprNode, dst: Addr)      // 聚合表达式 -> 直接写进目标地址
fun lowerPlace(e: ExprNode): Addr          // place 表达式 -> 地址（&x、x.f、a[i]、*p）
fun lowerDiscard(e: ExprNode)              // 只要副作用（表达式语句）
```

`Addr` 表示“一个指向 Rx 类型的 LLVM 指针”：

```kotlin
data class Addr(val ptr: IrValue, val type: Type)
```

### 2.2 值的三种形态

```text
Scalar —— 一个 SSA 值：%t3，类型 i32/i1/ptr
Addr   —— 一个地址：%p，指向某个聚合或标量槽位
Unit   —— ()，没有值
```

分工：

- 标量表达式走 `lowerScalar`；
- 聚合表达式走 `lowerInto`；
- 需要地址但手上是聚合右值时，用 `materialize(e)` 落一个临时槽；
- `()` 不产生值；
- `NeverType` / `expr.diverges == true`：发射完终结指令后返回占位 `undef`，不再继续发射。

### 2.3 临时槽与 alloca 的位置

- 局部变量、参数、聚合字面量的临时存储都使用 `alloca`；
- **所有 `alloca` 统一放在函数 `entry` 块的最前面**，不要在循环体里 alloca；
- 否则每次循环迭代都会向栈要一块新空间，1 MiB 的栈很快会用完；
- 先不做 `phi`：`if`/`loop` 的结果用“结果槽 + store/load”实现，clang `-O0` 完全够用。

### 2.4 发散与终结块

- 每个基本块必须以 `br` / `ret` / `unreachable` 结束；
- `return`、`break`、`continue`、发散表达式之后，当前块已经终结；
- 后续 lowering 不得再向已终结的块追加指令；
- 用 `model.diverges(stmt)` / `expr.diverges` 判断并跳过不可达语句；
- 函数体结束时若当前块还没有终结指令：返回 `()` 就 `ret void`，否则补 `unreachable`。

---

## 3. 类型、布局与 ABI

### 3.1 类型映射

| Rx 类型 | LLVM 类型 | 说明 |
| --- | --- | --- |
| `i32` / `u32` / `isize` / `usize` | `i32` | 符号性不体现在类型上，体现在指令选择 |
| `bool` | `i1` | 内存 1 字节、align 1，与 `LayoutPass` 一致 |
| `()` | 无（`void`） | 不产生值；函数返回时省略 |
| `!` | 无 | 发散，不产生值；块以 `unreachable` 结束 |
| `&T` / `&mut T` | `ptr` | 可变性只存在于编译期 |
| `Box<T>` | `ptr` | 指向堆上的 `T` |
| `[T; N]` | `[N x T]` | 例如 `[3 x i32]` |
| `struct S` | `%rx$S` | 字段按声明顺序 |
| `Vec<T>` | `%rx$Vec$<T>` | 内联 `{ ptr, i32, i32 }` |

命名约定（沿用 `Mangler` 的 `rx$` 前缀，用户源码标识符不能含 `$`，不会撞名）：

- 顶层函数：`@rx$f`；
- 方法：`@rx$S$m`；
- derive 方法：`@rx$S$__derive$clone` / `@rx$S$__derive$partial_eq`；
- struct 类型：`%rx$S`；
- Vec 类型：`%rx$Vec$<element>`，例如 `%rx$Vec$i32`；
- 局部临时值：`%t0`、`%t1`…（每个函数独立计数）；
- 局部槽：`%<name>.addr` 或 `%slot<id>.<name>`（shadowing 用 `LocalSymbol.id` 区分）；
- 基本块：`entry`、`bb1`、`if.then0`、`if.else0`、`if.end0`、`while.cond0` 等。

### 3.2 布局

| 类型 | size | align |
| --- | ---: | ---: |
| 四个整数 | 4 | 4 |
| `bool` | 1 | 1 |
| `&T` / `&mut T` / `Box<T>` | 4 | 4 |
| `Vec<T>` | 12 | 4 |
| `[T; N]` | `size(T) * N` | `align(T)` |
| `()` / `!` | 0 | 1 |
| `struct S` | 由字段布局计算 | 字段最大 align |

实现原则：

- struct 布局直接读 `model.layoutOf(symbol)`，IR **不重写**字段偏移规则；
- 字段访问用 GEP 索引（`getelementptr inbounds %rx$S, ptr %p, i32 0, i32 <index>`），
  不手写字节偏移；
- `sizeOf/alignOf` 只在 `malloc`、`memcpy/memmove`、`Vec` 扩容、`Box` 分配时使用；
- LLVM 的结构体布局规则与语义阶段一致（声明顺序、自然对齐、尾部补齐），
  但最终仍要用 `llvm-as`/clang 验证一次。

### 3.3 `Vec<T>` 的表示

```llvm
%rx$Vec$i32 = type { ptr, i32, i32 }   ; data, len, cap
```

- 字段顺序冻结为 **data, len, cap**（与讲义一致；Rust 内部是 ptr/cap/len，
  但我们只要求自己前后一致）；
- `Vec` 值本身是 12 字节的内联聚合，元素数组在堆上；
- 空 Vec：`data = null, len = 0, cap = 0`；
- `push` 扩容：`cap == 0 → 4`，否则翻倍；
- `remove` 用 `llvm.memmove`（源和目标区间重叠）；
- 按规范允许泄漏，Phase 5 先不调用 `free`；如果后续测试要求释放，再补 drop 逻辑。

### 3.4 调用约定

| 参数类型 | 传什么 | 谁负责复制 |
| --- | --- | --- |
| `i32` / `bool` / `&T` / `Box<T>` | SSA 值 | 不需要 |
| `struct` / `[T; N]` / `Vec<T>` | `ptr`，指向一份被调方可以随便用的副本 | 调用方在求值点复制 |

聚合返回用隐藏返回槽（sret）：

```llvm
; fn make() -> Point
define void @rx$make(ptr %ret) {
entry:
  ; 往 %ret 里构造 Point
  ret void
}
```

- 有多个 `return` 时，每个 `return e` 都 `lowerInto(e, retSlot)` 然后 `ret void`；
- 函数尾表达式同理；
- `()` 返回值不需要返回槽，直接 `ret void`。

### 3.5 `self` 与参数槽

- `self` 永远是第 0 个参数；
- `&self` / `&mut self`：LLVM 参数是 `ptr`（引用值）；为该局部 alloca 一个 `ptr` 槽并 store；
- 按值 `self`：LLVM 参数也是 `ptr`，但指向一份副本；**直接把参数指针当作该 local 的存储**，
  不要再包一层 alloca；
- 普通标量参数：alloca + store；
- 普通聚合参数：与按值 `self` 相同，参数指针直接作为存储；
- `FunctionInfo.locals` 的顺序就是 slot 顺序（self → 参数 → let）；
- `LocalSymbol.type` 决定该槽是标量还是聚合。

### 3.6 运行时符号

统一从 `RuntimeNames` 取，不要手写字符串：

| 源码 | 运行时 |
| --- | --- |
| `print_i32(x)` | `printf("%d", x)` |
| `println_i32(x)` | `printf("%d\n", x)` |
| `get_i32()` | `scanf("%d", &tmp)` |
| `Box::new` / `Vec` 缓冲区 | `malloc(size)` |
| 大块复制 | `llvm.memcpy` / `llvm.memmove` |

需要的声明：

```llvm
declare i32 @printf(ptr, ...)
declare i32 @scanf(ptr, ...)
declare ptr @malloc(i32)
declare void @free(ptr)
declare void @llvm.memcpy.p0.p0.i32(ptr, ptr, i32, i1)
declare void @llvm.memmove.p0.p0.i32(ptr, ptr, i32, i1)
```

格式串是私有全局常量：

```llvm
@rx$fmt$int   = private unnamed_addr constant [3 x i8] c"%d\00"
@rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"
@rx$fmt$scan  = private unnamed_addr constant [3 x i8] c"%d\00"
```

> 讲义里的 `print_i32` / `println_i32` 只是概念示意；本仓库以 `RuntimeNames`
> 为准，实际调用 REIMU libc 的 `printf` / `scanf`。

### 3.7 入口

源码 `main` 改名 `@rx$main`；另外生成 C ABI 的包装器：

```llvm
define i32 @main() {
entry:
  call void @rx$main()
  ret i32 0
}
```

不能省：REIMU 从全局符号 `main` 开始执行，并期望返回值在 `a0`。

### 3.8 运算与求值顺序

- 整数除法/取模：有符号 `sdiv/srem`，无符号 `udiv/urem`；
- 右移：有符号 `ashr`，无符号 `lshr`；
- 移位量先 `and 31`（RV32 字长 32）；
- 不加 `nsw/nuw`，让整数按位回绕；
- 除零、溢出按规范属于 UB，不生成检查；
- 二元、调用参数、结构体字段、数组元素、`let` 初始化：从左到右；
- 方法调用：先接收者，再实参；
- 普通赋值：先算右边，再算左边 place（官方用例
  `acc-ordinary-assignment-is-right-first...` 明确要求）；
- `&&` / `||` 必须用基本块实现，不能用 `and/or` 指令（要保留短路副作用）。

### 3.9 Rx 小词典（写给实现时的自己）

| Rx 写法 | 可以先这样理解 | IR 表示 |
| --- | --- | --- |
| `&T` / `&mut T` | 非空指针；可变性由编译器检查 | `ptr` |
| `Box<T>` | 类似 `std::unique_ptr<T>`，拥有堆对象 | `ptr` |
| `Vec<T>` | 类似 `std::vector<T>`，data/len/cap | 内联 12 字节 struct |
| `derive(Clone)` | 自动生成深拷贝方法 | 生成 `clone` 函数 |
| `derive(PartialEq)` | 自动生成逐字段相等 | 生成 `partial_eq` 函数 |
| `derive(Copy)` | 复制就是按位拷贝 | clone 可直接 memcpy |
| `self` | 类似 `this`，但显式作为第一个参数 | 第 0 个 `ptr` 参数 |
| `loop { break v; }` | 无限循环，break 可带值 | 基本块 + 结果槽 |
| `if c { 1 } else { 2 }` | if 是表达式，有值 | 分支 + 结果槽 |
| `()` | 没有数据 | 不产生值 |
| `!` | 永不正常返回 | `unreachable` |

---

## 4. IR 数据结构与打印

### 4.1 数据模型

建议的小文件结构：

```text
rx/ir/
  IrModule.kt      Module：target 行、类型定义、全局、声明、定义
  IrFunction.kt    函数：名字、返回类型、参数、基本块、entry allocas
  IrBlock.kt       基本块：label + 指令列表 + terminator
  IrInstr.kt       指令：op / result / type / operands / attrs
  IrOperand.kt     temp / global / int / bool / null / undef
  IrBuilder.kt     当前块、临时值编号、alloca/load/store/gep/call/br/ret
  IrPrinter.kt     类型、操作数、指令、函数、模块的确定性打印
```

指令建议用“一个通用指令 + 终结指令”：

```kotlin
data class IrInstr(
    val op: String,              // "add" / "load" / "getelementptr" / "call" ...
    val type: Type?,             // i32 / %rx$S / null（store、call void）
    val result: IrValue?,        // %t3 或 null
    val operands: List<IrValue>, // 已结构化的操作数
    val attrs: List<String> = emptyList(), // "inbounds"、align 等
)

sealed interface IrTerminator {
    data class Br(val target: String) : IrTerminator
    data class CondBr(val cond: IrValue, val ifTrue: String, val ifFalse: String) : IrTerminator
    data class Ret(val type: Type?, val value: IrValue?) : IrTerminator
    data object Unreachable : IrTerminator
}
```

`IrBuilder` 提供带类型的快捷方法，避免手写字符串：

- `newTemp(type)`、`newBlock(hint)`；
- `alloca(type)`（记到 entry allocas）、`load`、`store`、`gep`；
- `add/sub/mul/sdiv/udiv/...`、`icmp`、`zext`、`select`；
- `call(callee, args, retType)`、`br`、`condBr`、`ret`、`unreachable`；
- 对已终结的块追加指令要报错，帮助尽早发现 lowering bug。

### 4.2 打印顺序

`IrPrinter` 采用“两遍”：

1. 收集并去重所有需要的类型定义（struct、Vec），按依赖顺序打印；
2. 打印 target 行、类型定义、全局格式串、外部声明、所有函数声明，再打印函数定义。

只 `declare` 外部函数（printf/scanf/malloc 等）。自己有定义的函数**不要**再 `declare`：
LLVM 22 的 `llvm-as` 会报 `invalid redefinition of function`（同一符号不能既声明又定义）。

### 4.3 一个最小例子

```llvm
target datalayout = "e-m:e-p:32:32-i64:64-n32-S128"
target triple = "riscv32-unknown-none-elf"

@rx$fmt$int = private unnamed_addr constant [3 x i8] c"%d\00"
declare i32 @printf(ptr, ...)

define void @rx$main() {
entry:
  %t0 = add i32 1, 2
  %t1 = call i32 (ptr, ...) @printf(ptr @rx$fmt$int, i32 %t0)
  ret void
}

define i32 @main() {
entry:
  call void @rx$main()
  ret i32 0
}
```

> `target datalayout/triple` 不要凭记忆写。Phase 0 用 clang 生成一份空 C 文件的 IR，
> 抄前两行并冻结成常量；上面的值来自讲义，最终以 clang-22 实测为准。

---

## 5. 文件划分与 300 行约束

每节课/每次提交的代码控制在 300 行以内；文件按职责拆分，超了就继续拆：

```text
src/main/kotlin/rx/
  ir/
    IrModule.kt
    IrFunction.kt
    IrBlock.kt
    IrInstr.kt
    IrOperand.kt
    IrBuilder.kt
    IrPrinter.kt
  lower/
    Lowering.kt        入口：CrateNode + SemanticModel -> IrModule
    LowerItem.kt       函数、struct、常量、main wrapper
    LowerFunction.kt   entry、局部槽、参数、函数体
    LowerStmt.kt       let / 表达式语句 / 块
    LowerExpr.kt       标量表达式分派（超了就拆 Scalar/Agg）
    LowerPlace.kt      place / addrOf / materialize
    LowerControl.kt    if / while / loop / break / continue
    LowerCall.kt       用户函数、方法、内建、derive、UFCS
    LowerAgg.kt        struct / 数组 / Vec / Box 的 lowerInto 与复制
    LowerRuntime.kt    printf/scanf/malloc/memcpy 声明与格式串
    LowerDerive.kt     clone / partial_eq 生成
```

原则：

- 每个文件先写“单一职责”的骨架，再填实现；
- `make compiler` 必须始终是绿的；
- 不支持的节点抛 `IrUnsupported`（CLI 转成退出码 3），不要静默生成错误 IR；
- 每次只推进一个 Phase，不跨阶段大重构。

---

## 6. Phase 划分

### Phase 0：地基与验收闭环（先不写表达式）

**目标：** 能生成结构正确的空程序 `.ll`。

工作：

- 建 `rx/ir/` 数据结构和 `IrPrinter`；
- 建 `IrBuilder`（当前块、编号、常用指令快捷方法）；
- 建 `TypeMapper`：`Type → LLVM 类型文本`；
- 把 `LayoutPass.sizeAlign` 提升为共享 API（`SemanticModel.sizeOf/alignOf`）；
- `Main.kt` 增加 `--stage ir` 和 `-o/--output`；
- `Lowering` 只处理空 `fn main() {}`、函数声明/定义、main wrapper；
- 增加 `scripts/check_ir.py`（编译检查用，不依赖 REIMU）。

验收：

```sh
./scripts/rxc --stage ir -o /tmp/empty.ll empty.rx
llvm-as /tmp/empty.ll -o /dev/null
clang-22 -S -x ir --target=riscv32-unknown-none-elf \
  -march=rv32im -mabi=ilp32 -O0 /tmp/empty.ll -o /tmp/empty.s
```

**当前进度（2026-12-04）：** 已完成 `rx/ir/Ir.kt`（值/指令/块/函数/模块、Builder、Printer、
类型映射）、`rx/lower/IrLowering.kt`（空函数体 + main wrapper）、CLI `--stage ir -o`。
`fn main() {}` 能生成 `.ll`，并已通过 LLVM 22 `llvm-as`（22.1.8）验证；
非空函数体会以退出码 3 报“尚未实现”。`llvm-as` 安装在 `~/.local/bin/llvm-as`。
`scripts/check_ir.py` 和 `SemanticModel.sizeOf/alignOf` 尚未落地；`clang-22` 与 REIMU 尚未安装，
端到端运行待补。

### Phase 1：标量表达式、局部变量、函数调用（M1）

**目标：** `print_i32(1 + 2)` 输出 `3`。

**当前进度（2026-12-05，Phase 1a）：** 已实现整数字面量、bool 字面量、局部变量
`alloca/load/store`、`let`、路径（局部/常量）、一元 `- !`、二元算术/位运算/移位/比较、
`print_i32` / `println_i32`。`fn main() { let x = 1 + 2 * 3; println_i32(x); }`
生成的 `.ll` 已通过 LLVM 22 `llvm-as`。尚未实现：函数参数、用户函数调用、`get_i32`、
赋值、`as`、`return`、`&&/||`（Phase 1b / Phase 2）。

**当前进度（2026-12-05，Phase 1b 之一）：** 形参与顶层用户函数调用已接通。
形参在签名里生成 `IrParam("p$i", type)`（生成名 `p0/p1…`，避开 `%tN` 局部名字空间），
entry 里逐个 `store` 进 alloca 槽，此后参数与 `let` 变量走同一条 load/store 路径。
`CallTarget.UserFunction` 通过 `model.functionOf(symbol.node).mangledName` 取符号，
实参从左到右 lower 后发 `call`；Unit 返回值的调用无结果。方法（`self`）仍报未实现。
验证：含前向引用（`main` 在 callee 前）、void 调用、bool 形参、递归自引用的 `.ll`
均通过 `llvm-as`。

**当前进度（2026-12-06，Phase 1b 之二）：** `get_i32` 接通：`declare i32 @scanf(ptr, ...)`；
lowering 为每个调用开一个 entry 临时槽，先 `store 0`（对应参考实现 `let mut value = 0`，
EOF 时返回 0），再 `call @scanf(ptr @rx$fmt$int, ptr %slot)`，最后 `load` 出值作为表达式结果。

**当前进度（2026-12-06，Phase 1b 之三）：** `return` 接通：`ReturnExprNode` 是终结指令，
lower 完返回值后发 `ret`（无值发 `ret void`），并向表达式链返回 `null`；所在块的后续语句
由“块已有 terminator”检查自动跳过（死代码不生成）。Never 类型局部（如 `let x = return 7;` 的 `x`）
不需要槽。发散实参（`println_i32(return 3)`、`f(return 1, 2)`）会丢弃整个调用；函数体尾部
必须先 lower tail 再检查 terminator，否则会 NPE。

**当前进度（2026-12-06，Phase 1b 之四）：** 赋值与复合赋值接通：`assign()` 对普通赋值
先算右边再取 place；复合赋值先 place、load 旧值，再算右边，运算表由 `binary()` 抽出的
`binaryOp()` 共用（`binOpOf` 把 `AssignOp` 映射到 `BinOp`）。标量 `place()` 目前只支持局部
变量（含参数）的槽；Unit/Never 目标的赋值直接忽略（无槽可写）。

**当前进度（2026-12-06，Phase 1b 之五，标量部分收尾）：** `as` 接通：同宽整数转换零指令
（signedness 是 opcode 属性而非值属性，直接返回原操作数）；`bool as 整数` 发 `zext i1 %v to i32`
（`IrBuilder.zext` + printer 专用分支，`to` 目标类型存于 attrs）。目标类型读 `model.typeRef`。
验证：`u32 /= 3` 选 `udiv`、`i32 /= 3` 选 `sdiv`，证明无指令转换仍影响后续 opcode 选择。
Phase 1b 全部完成；下一步：`&&/||`、控制流（Phase 2）。

工作：

- 整数字面量、bool 字面量、`()`；
- 路径：局部变量（load）、常量（`model.constValue`）；
- 一元 `-x` / `!x`；
- 二元算术、位运算、移位、比较；
- `as`：同宽整数无操作，`bool as i32` 用 `zext`；
- `let` / 赋值 / 表达式语句 / 块尾表达式；
- 顶层函数定义与调用、递归、`return`；
- 内建 I/O：`print_i32` / `println_i32` / `get_i32`；
- main wrapper；
- 标量参数：alloca + store。

验收用例：`builtin-io`、`integer-arithmetic`、`casts-and-literals`、
`source-main-calls`、`names-and-shadowing`（标量部分）。

注意：

- 不做 `&&` / `||`（Phase 2）；
- 不做聚合、引用、Box/Vec；
- 除法按 `IntegerType.signed` 选 `sdiv/udiv`；
- 移位先 `and 31`；
- 常量统一按 32 位有符号十进制打印，避免 `u32` 边界问题。

### Phase 2：控制流（M2）

**目标：** if/while/loop/break/continue 和短路布尔。

工作：

- `if`（带 else / else-if）作为表达式：结果槽 + 分支 + 合并；
- `while`：`cond / body / end` 三块；
- `loop` + 带值 `break`：结果槽 + `LoopInfo`；
- `continue` / `break` 根据 `model.breakTargetOf` / `continueTargetOf` 跳转；
- `&&` / `||` 用基本块实现，不用 `and/or` 指令；
- 发散处理：已终结的块不再追加指令；
- 两分支类型不同时，按 `model.adjustmentOf` 的调整再写入结果槽。

验收用例：`boolean-and-short-circuit`、`loops-and-jumps`、`blocks-if-and-never`、
`loop-state-merges`、`runtime-value-merges`、`compound-assignment`。

**当前进度（2026-12-06，Phase 2 之一）：** `if` 接通：结果槽 + `condBr` + `merge`，
不用 phi；无 else 时 false 边直达 merge、无结果槽；`else if` 递归 lowering；
分支已终结则不补 `br`；两分支都发散时给 merge 补 `unreachable`。
`IrBuilder` 新增 `createBlock/switchTo/br/condBr/unreachable`；函数体与块表达式共用 `block()`。

**当前进度（2026-12-06，Phase 2 之二）：** `while` 接通：`while.cond/while.body/while.end`
三块，条件指令只生成一份、由回边反复执行；body 未终结则补 `br cond`（回边）；条件发散时
body 补 `unreachable`；`while` 值为 `()`，返回 null。

**当前进度（2026-12-06，Phase 2 之三）：** `loop` / `break` / `continue` 接通：lowering 维护
`LoopContext` 栈（`LoopInfo → continue/break 标签 + 结果槽`），`break`/`continue` 用
`model.breakTargetOf/continueTargetOf` 从栈顶向内匹配。`while` 的 continue 跳 cond、无结果槽；
`loop` 的 continue 跳 body、`break v` 先 store 进结果槽；body 落空则无条件跳回 body；
没有任何 break 的 `loop` 是发散的（end 补 `unreachable`）。

**当前进度（2026-12-06，Phase 2 之四，Phase 2 完成）：** `&&`/`||` 接通：短路即控制流。
分支前先把短路答案 store 进 i1 结果槽（`&&`→false，`||`→true），再按操作符选边
（`&&` 真走 rhs，`||` 假走 rhs），rhs 求值后覆盖槽；merge 至少有一条短路前驱，load 安全。
`&&`/`||` 是普通 bool 表达式（cond 只是常见位置），cond 位置时 merge 的 load 直接喂 `condBr`。
不能用 `and i1`/`select`：它们会急切求值两侧，破坏短路副作用。

注意：不用 `phi`；`if`/`loop` 的结果统一用 alloca 结果槽。

### Phase 3：地址、引用、结构体、字段、方法

**目标：** `struct + impl + &self` 能跑。

工作：

- `lowerPlace`：按 `PlaceInfo.root + projections` 生成地址；
  - `Local` → alloca 地址；
  - `Temporary` → materialize 到临时槽；
  - `Field` → `gep %rx$S, ptr, 0, index`；
  - `DerefRef` / `DerefBox` → `load ptr`；
- `&x` / `&mut x`：返回 place 地址；
- `*p`：作为 place 时返回 `p` 里的地址；作为右值时再 `load`；
- `addrOf(e)`：自动穿过 `&T` / `&mut T` / `Box<T>`；
- struct 类型定义、struct 字面量、字段访问；
- 方法定义与调用：`self` 是第 0 个参数；
- 基本的 receiver 调整：`BORROW_SHARED`、`BORROW_MUT`、`DEREF_REF`；
- 常量、`Self::N`、关联常量。

验收用例：`structs-and-fields`、`methods-and-self`、`references-and-mutability`（基础部分）、
`constants-and-paths`。

注意：

- 字段访问用 GEP 索引，不手写字节偏移；
- 参数槽区分标量/聚合：
  - 标量参数：alloca + store；
  - 聚合参数：LLVM 参数本身就是指向副本的 `ptr`，直接当存储；
  - `&self` 是标量 `ptr`；按值 `self` 是聚合；
- `lowerPlace(self)` 对 `&self` 返回“引用变量槽的地址”，`addrOf(self)` 再 load 出对象地址。

**当前进度（2026-12-07，Phase 3 之一）：** `place` / 引用接通。`lowerPlace` 直接消费语义的
`PlaceInfo`：`Local` 取 alloca 槽；`Temporary` 求值一次写临时槽（`&mut 3`、`*f()` 的物化）；
`DerefRef` / `DerefBox` 都是 `load ptr`。`&e` / `&mut e` 就是 `lowerPlace(operand)`，IR 里两者
没有区别；`*p` 当左值时用地址、当右值时再 `load` 一层。`RefType` 归入标量（`alloca ptr`，
align 4），因此引用可以做局部变量、形参和返回值；赋值目标改走 `lowerPlace`，`*p = v` 与
`*p += v` 自动可用。引用参与的运算符（`&a + &b`、`p == q`）需要“应用 adjustment”，
目前明确抛 `IrUnsupported`（退出码 3），留到 Phase 4。

**当前进度（2026-12-07，Phase 3 之二）：** struct 接通。模块开头按语义布局输出
`%rx$S = type { ... }`（字段顺序 = 声明顺序；含 Vec 字段的结构体暂不输出）；本地 struct 是
一块 `alloca %rx$S`，字段用 `getelementptr inbounds %rx$S, ptr %base, i32 0, i32 index` 取址，
不手写字节偏移。聚合值在 IR 里统一用“指向存储的 ptr”表示：`readValue` 对标量 `load`、对
struct 原样返回地址；`writeValue` 对标量 `store`、对 struct 先 `load` 整个值再 `store`（按位
复制）。`S { ... }` 按源码顺序求值、按声明顺序写字段，返回槽地址；`s.x`、`s.x = v`、`*p += v`、
`if`/`loop` 产生 struct、struct 之间赋值都可用。按值传递 / 返回 struct 需要调用方复制和
`sret`，属于 Phase 4，目前明确抛 `IrUnsupported`（退出码 3）。

**当前进度（2026-12-07，Phase 3 之三）：** 方法接通（`&self` / `&mut self`）。定义侧：
`self` 是第 0 个参数，IR 参数表 = `selfLocal + params`（`p0` 是 self）；方法名用语义的
`rx$S$f` mangled name；方法体里 `self.x` 的 `PlaceInfo` 是 `Local(self)+[DerefRef,Field]`，
现有 `lowerPlace` 直接能翻。调用侧：`methodCall` 取 `MethodTarget.Inherent`，先求值 receiver
（方法 receiver 在语义上一定是 place），再按 `adjustment.steps` 得到 self 实参：
`DEREF_REF`/`DEREF_BOX` → `load ptr`；`BORROW_SHARED`/`BORROW_MUT` → 当前地址（零指令）；
`REBORROW_MUT` / steps 为空 → 取指针值；然后求值显式实参、调 mangled name。UFCS
`S::f(recv, ...)` 走 `CallTarget.AssociatedFunction` 的 `directCall`（语义已把 self 摊成第一个
参数）；`Self::N` 走 `PathBinding.AssociatedValue` 读常量。按值 `self` 和返回 struct 仍是
Phase 4，明确退出码 3。

### Phase 4：聚合 ABI、数组、引用调整

**目标：** 函数能按值收发 struct / 数组，数组能索引和复制。

工作：

- 聚合参数：调用方复制，传 `ptr`；
- 聚合返回：隐藏 `sret` 参数，函数返回 `void`；
- 按值 `self`：复制一份再传；
- 数组：`[T; N]` 类型、数组字面量、`[x; N]`、下标读写、`.len()`；
- 聚合赋值/let：`lowerInto` 直接构造到目标；
- `memcpy` 用于大块复制；小数组/结构体也可以逐字段复制；
- 引用调整：`MUT_REF_TO_SHARED`、`DEREF_REF`、`DEREF_BOX`（Box 部分可延后）；
- 引用比较/算术：按语义规则先解引用再比较/运算；
- 临时值物化：`f().x`、`make_array()[i]`、`Vec::new().push(..)` 只求值一次。

验收用例：`arrays`、`aggregate-arguments-and-reference-fields`、`reference-coercions`、
`reference-lub`、`scalar-reference-operators`、`comprehensive-large-frame`、
`evaluation-order-and-temporaries`。

注意：

- 普通赋值是“先右后左”；其他表达式从左到右；
- 聚合参数要提前复制，不能直接把调用方变量的地址传进去；
- 数组下标 GEP：`getelementptr inbounds [N x T], ptr %arr, i32 0, i32 %i`；
- `mutable` 只影响语义检查，IR 里 `&T` 和 `&mut T` 都是 `ptr`。

**当前进度（2026-12-08，Phase 4 之一）：** 聚合 ABI 接通。`slots` 从 `IrTemp` 改成
`IrValue`：标量变量/形参是 alloca 槽，**聚合形参（含按值 `self`）直接映射到 `IrParamRef`**
（参数 ptr 就是存储，不再复制）。函数参数表里聚合形参的类型写成 `ptr`。聚合返回用隐藏的
最后一个参数 `ptr %sret`，函数返回 `void`；函数体尾表达式和 `return e` 都先
`writeValue` 到 `%sret` 再 `ret void`；调用方 `emitCall` 先分配结果槽，把槽地址作为最后一个
实参传入，表达式值就是槽地址。调用方对所有聚合实参**先复制**（`copyAggregate`：新 alloca +
整块 load/store），被调方改的是副本。`readValue`/`writeValue` 的聚合判断从 `StructType`
泛化为 `isAggregate`（struct/数组），`alignOf(ArrayType)=alignOf(element)`，为下一块数组
做好准备。官方 `methods-and-self` 现在只卡在 `Box`（Phase 5），`structs-and-fields`/`arrays`
卡在数组下标（Phase 4 之二）。

**当前进度（2026-12-09，Phase 4 之二 Round A）：** 数组字面量接通。`IrBuilder` 的 GEP 统一成
「基址 + 下标操作数」形式（`gep` 指令的 `operands = [base, i32 0, index]`，printer 直接拼接），
新增 `indexPtr(array, base, index)` → `getelementptr inbounds [N x T], ptr %arr, i32 0, i32 %i`。
`ArrayLitNode` → `arrayLit()`：alloca 一块 `[N x T]` 槽，列表形式按源码顺序逐元素
`writeValue`；重复形式 `[x; N]` 只求值 `x` 一次，同一个值重复写 N 份（N 取
`model.typeOf(lit) as ArrayType` 的 length；元素是聚合时每次整块 load/store）。
数组作为聚合，`[x; N]`、嵌套数组、struct 数组字段、数组复制都直接复用 `writeValue`。
新增 `dev/ir-tests/arr/` a1–a5。Round B：`lowerPlace` 从「照抄 PlaceInfo」改成沿 AST 递归
（`Path` → slots；`Field`/`Index` → 递归 receiver → `stripToContainer` 剥掉外层引用/Box →
`fieldPtr`/`indexPtr`；`*e` → 递归 + `load ptr`；其它 → `materialize` 临时槽）。原因是
`Projection.ArrayIndex` 不带下标表达式，算地址必须真的求值下标。接收者的自动解引用照抄语义的
`containerPlace`（`r.field`、`&arr[0]`）。新增 `indexValue()`（下标右值 = lowerPlace +
readValue）、`MethodTarget.ArrayLen → IrIntConst(length)`（receiver 仍求值保证副作用，
`.len()` 零指令）。新增 b1–b7（读写、变量下标+复合赋值、`.len()`、按值数组参数+sret、
嵌套下标、临时数组下标、`&mut s.a[i]`、struct 数组元素字段）。全套 49/49 `llvm-as` PASS。
官方 `arrays` 现在只卡在 `Box::new`（Phase 5）。

**Phase 4 之三（2026-12-09，引用调整）：** 语义侧表的 `TypeAdjustment(from, to, steps)`
现在被 IR 执行。新增 `useType(expr)`（有 adjustment 用 `to`，否则 `typeOf`）、`lowerChecked(expr)`
（`lowerScalar` + `applyAdjustment`）、`applyAdjustment`（按 from→to 镜像 steps：
`&mut T → &T` 零指令；`&T → T` 是 `readValue`——标量 load，聚合的地址就是值；
`&Box<..> → &T` 逐层 `load ptr` 拿出 Box 句柄）。替换了所有 coercion 站点：let、赋值/复合赋值
RHS、一元 `-`/`!`、算术/位运算/移位左操作数、struct/数组字面量元素、if 分支（LUB）、loop `break`
值、`return`/函数尾表达式（adjustment 记在 body 节点上）、实参、`printf` 参数。相等/排序不做
adjustment（语义不记）：新增 `comparison()` + `derefForCompare()`，引用操作数逐层 load 到标量再
`icmp`（`&a < &mut b` 比被指值；`&&a < &&b` 是 load ptr 再 load i32）；聚合引用的结构比较留 Phase 5。
`binaryOp` 的 signedness 改用 `signed(type)`（bool 不再 NPE）。新增 `dev/ir-tests/adj/c1–c5`，
全套 54/54 PASS；官方 `scalar-reference-operators` 两个文件全过，`references-and-mutability`、
`reference-lub`、`aggregate-arguments-and-reference-fields`、`evaluation-order`（ordinary）也过。
官方 codegen 共 32/60 `llvm-as` PASS，剩余全部卡在 Box/Vec/Builtin/derive（Phase 5）。

下一步 Phase 5：Box、Vec、derive（M4）。

### Phase 5：Box、Vec、derive（M4）

**目标：** 容器和自动生成的 clone/eq 能跑。

工作：

- `Box::<T>::new(v)`：`malloc(size(T))` + `store`；返回值是 `ptr`；
- `*b`：`load ptr` 再按需 `load`；
- `Box::clone`：分配新块 + 递归 clone 元素；
- `Vec::<T>::new()`：写 `{null, 0, 0}`；
- `Vec::push`：容量满时按 `0 → 4`、否则翻倍计算新容量，
  `malloc` 新缓冲区 + `memcpy` 旧数据 + 更新 header；
- `Vec::len` / `is_empty` / `remove` / `clone` / 下标；
- `Vec` 按元素类型单态化：`rx$Vec$i32$push`、`rx$Vec$Point$push`；
- `derive(Clone)`：生成 `rx$S$__derive$clone(ptr dst, ptr src)`；
- `derive(PartialEq/Eq)`：生成 `rx$S$__derive$partial_eq(ptr a, ptr b) -> i1`；
- 递归规则：
  - 标量：直接 load/store 或 `icmp`；
  - struct：逐字段；
  - 数组：循环或展开；
  - Box：clone 分配新块，eq 比较内容；
  - Vec：clone 分配 `len*size` 再逐元素，eq 先比 len 再逐元素；
  - 引用：clone 复制指针，eq 比较被指向的值；
- `Copy` 的 clone 是位拷贝；`Clone` 才是深拷贝。

验收用例：`box-and-moves`、`vec-operations`、`vec-index-mutability`、`nested-containers`、
`copy-clone-and-equality`、`trait-dispatch-and-reference-equality`、`recursive-traits`、
`comprehensive-owned-tree`。

**当前进度（2026-12-09，Phase 5 之一）：** `Box::new` 接通。`BoxType` 加入 `isScalar`
（IR 里就是一个 ptr，局部/形参/返回/赋值全部复用标量路径），`isStorable` 自动覆盖。
模块新增 `declare ptr @malloc(i32)`（`RuntimeNames.MALLOC`；REIMU libc 提供，RV32 size_t=i32；
规范允许泄漏，暂不 `free`）。`CallTarget.BuiltinContainer` → `containerCall()`：
`Box::<T>::new(v)` = `malloc(sizeOf(T))` + `writeValue(T, v, heap)`，表达式值就是堆地址；
新增 `sizeOf(type)`（bool 1；整数/引用/Box 4；struct 查 `layout.size`；数组 = 长度 × 元素大小）。
解引用全部复用现有路径：`*b` 读 = `load ptr` + load；`*b = v` 直接写堆；`**b` 三层 load；
`p.field` 靠 `stripToContainer` 自动穿过 Box。新测试 `dev/ir-tests/box/d1–d4`（读写、嵌套、
struct 字段、参数/返回+移动）。全套 58/58 PASS。官方 `methods-and-self`、`reference-coercions`、
`expected-types` 转绿，codegen 整体 37/60；`box-and-moves` 卡在 `Box::clone`（下一步）。

**Phase 5 之一续（Box 深拷贝）：** `Box::<T>::clone(&b)`（`CallTarget.BuiltinContainer`，UFCS）
与 `b.clone()`（`MethodTarget.Builtin`）共用 `cloneBox(selfAddress, box)`：从存储 `load ptr` 出
旧句柄 → `malloc(sizeOf(T))` → `cloneInto(T, src, dst)` 递归复制 → 返回新句柄。
`cloneInto`：标量/引用 `load+store`；`Box` 再分配新堆块递归；struct 逐字段下降；数组按长度展开；
Vec 留给下一步。深拷贝后新旧盒子完全独立（新堆块、不 free 旧块）。新测试 `box/e1–e3`
（UFCS clone 独立性、`Box<P>` 含两个 Box 字段的两层深拷贝、`Box<[i32;3]>` 数组拷贝）；全套
61/61 PASS；官方 `box-and-moves` 转绿，codegen 38/60。

下一步：`Vec::new`（`{ptr,i32,i32}` 头部 + VecType 的存储/值语义）、Vec 的 push/len/remove，
然后 derive（`DerivedClone` / `partial_eq`）。

**Phase 5 之二（Vec Round 1）：** `Vec<T>` 按「内联 12 字节头部」处理（`LayoutPass` 早就是
12/4）：`llvmType(VecType)` 预留的 `%rx$Vec$T` 终于在 typeDefs 里发出。`structTypeDefs()`
先递归收集所有用到的 VecType（函数签名/局部/struct 字段，含 `Box`/数组/Vec 嵌套），
按元素类型单态化发 `%rx$Vec$T = type { ptr, i32, i32 }`（`typeName` 改为公开）；
`printable(VecType)` = 对应名字已发，含 Vec 字段的 struct 也一起输出。`isAggregate` 加
`VecType` → let/赋值/参数/返回/if 结果槽全部复用「值=地址」约定（ABI 自动 ptr 参数 + sret）；
`sizeOf(VecType)=12`。`IrBuilder` 新增 `vecFieldPtr(vec, base, index, fieldType)`（头部字段 GEP）
与 `elemPtr(element, base, index)`（`getelementptr inbounds T, ptr %data, i32 %i`，无前导 0）。
`Vec::<T>::new()` → 开头部槽、`data=null`/`len=0`/`cap=0`，表达式值 = 槽地址。
`v[i]` 读/写：`lowerPlace` Index 分支加 VecType → 头部字段 0 `load ptr` 得 data → `elemPtr`。
`MethodTarget.Builtin` 的 `len`/`is_empty` → load 头部字段 1（usize 也是 i32），`is_empty` =
`icmp eq 0`。新测试 `dev/ir-tests/vec/f1–f4`（new+len/is_empty、`&mut Vec`/`&Vec` 下标读写、
Vec 字段+sret 返回、嵌套 `Vec<Vec<i32>>` 命名），全套 65/65 PASS。官方 38/60，剩余 22 条中
~19 条只卡 `Vec.push`；下一步 Round 2：push（增长 + memcpy）、remove。

**Phase 5 之二续（Vec.push）：** REIMU 的 libc 没有 Rx 专用函数，所以 push 不 declare 外部符号，
而是**自己生成单态化辅助函数** `rx$Vec$<T>$push(ptr %v, T %x)`（聚合元素第二个参数是 `ptr`，
每个元素类型一份，全模块共享）。主体：`len/cap` 一比 → `grow`/`store` 两块；`grow` 里
`newCap = cap == 0 ? 4 : cap*2`（新 `IrBuilder.select`，纯计算安全）、`realloc(data, newCap*sizeOf(T))`
（REIMU：`realloc(null,n)=malloc`，增长自动复制旧内容，不用手写 memcpy）、回写 data/cap；
`store` 块**重新 load** data（增长分支可能刚换过）、`elemPtr(data, len)` 写入、`len+1`。
调用点：`builtinMethod` 的 `push` 分支先 `selfArgument`（头部地址）再求值实参（聚合复制），
发一条 `call void @rx$Vec$T$push(ptr %self, T %x)`。`RuntimeNames` 新增 `REALLOC`；模块始终
`declare ptr @realloc(ptr, i32)`。新测试 `vec/g1–g3`（基本 push+跨增长边界、struct 元素、
`&mut Vec` 参数里 push），全套 68/68 PASS。官方 codegen **38→48/60**；剩余 12 条：Vec.remove ×5、
DerivedClone ×4、CloneFallback ×1、Vec.clone ×1、结构体 `==`（derive PartialEq）×1。

下一步：derive（`DerivedClone` / `CloneFallback` / `partial_eq`）或 `Vec.remove`。

**Phase 5 之二续（`Vec.remove` + UFCS）：** remove 同样生成单态化辅助函数
`rx$Vec$<T>$remove(ptr %v, i32 %idx[, ptr %sret])`：先把要返回的元素读出来（聚合写进 sret），
再 `memmove(data+i*size, data+(i+1)*size, (len-i-1)*size)` 左移，最后 `len-1`。删除最后一个元素
时移位为 0 字节，用 `icmp eq 0` 跳过 memmove（避免把末尾后一位置交给 libc 做区域检查）。
`RuntimeNames` 新增 `MEMMOVE`，模块 `declare void @memmove(ptr, ptr, i32)`。同时补齐 UFCS 形式
（`Vec::<T>::len/is_empty/push/remove(&v, ...)`）：`containerCall` 的 VecType 分支按 method 分派。
新测试 `vec/h1–h4`（删中间/删到空/struct 元素 sret/UFCS remove 跨增长边界），全套 72/72 PASS。
官方 codegen **48→53/60**；剩余 7 条全是 derive/clone：DerivedClone ×3、Vec.clone ×2、
CloneFallback ×1、结构体 `==`（derive PartialEq）×1。

下一步：derive（生成 `rx$S$__derive$clone` / `partial_eq` 函数），最后 Vec.clone。

**Phase 5 之三（derive）：** 语义侧表里的派生计划不需要重新推导，IR 只负责按字段递归生成指令。
`emitClone(type, dst, src)`：Copy 类型（标量/共享引用/数组/`derive(Copy)` struct）整块
`load+store`；`Box<T>` 新 malloc + 递归；数组按长度展开；`Vec<T>` → `malloc(len*size)`，Copy
元素 `memcpy`（零字节用 `icmp` 跳过，空 vec 的 data 是 null），否则运行时循环逐元素深拷贝。
`emitEq(type, left, right)`：`Box`/引用比被指对象；数组逐元素 `and`；`Vec` 先比 len 再循环
（`ok` 槽累加，无 phi）；标量 `icmp eq`；`!=` = 结果 `xor true`。**递归类型（`Node { next: Box<Node> }`）
不能内联展开**——会无限展开，所以 struct 的 clone/eq 各生成一个命名函数
`rx$Clone$S(ptr dst, ptr src)` / `rx$Eq$S(ptr a, ptr b) -> i1`，**先在 helpers 表里注册再生成函数体**，
递归相遇时直接复用（同一个 `helpers` 表，与 Vec.push/remove 共用）。调用点：
`MethodTarget.DerivedClone`（`x.clone()`）、`CallTarget.DerivedClone`（`S::clone(&x)`）→ 新槽 +
`emitClone`；`MethodTarget.CloneFallback`（标量/数组/共享引用）→ 直接用 receiver 的 place 地址：
标量 load、数组 `copyAggregate`（注意不能走 `selfArgument`，它会多 load 一层）；
结构体 `==`/`!=` 在 `comparison()` 里不再报错，改走 `emitEq`。新测试 `derive/i1–i3`
（Copy+eq+数组相等+UFCS clone、`Owned{Box<Pair>, Vec<i32>}` 深拷贝+结构相等、引用/数组/标量 clone），
全套 75/75 PASS。官方 codegen **60/60 全过**（含 `copy-clone-and-equality`、`recursive-traits`、
`comprehensive-owned-tree`、`trait-dispatch-and-reference-equality`）。

### Phase 6：全量语料与边界（M5）

**目标：** `make test STAGE=ir` 全绿，评测机 IR suite 通过。

工作：

- 跑完 codegen 的 accepted 程序对应的 IR 用例；
- 修边界：零长数组、空 Vec、递归类型、按值 self、参考相等、LUB 调整、求值顺序；
- 用 `llvm-as` / clang 做最终语法与验证；
- `make dist` 刷新 `dist/`，确认评测机命令正常；
- 提交评测机 IR suite。

**当前进度（2026-12-10，Phase 6）：** 新增 `scripts/check_ir.py`（按 manifest 跑
`--stage ir` + `llvm-as`，逐目录统计，支持 SUBSTR 过滤 / `-v`，`LLVM_AS` 可指定路径），
官方 codegen 语料 **60/60** 通过；`config.mk` 接通
`IR = java -cp 'dist/rxc.jar:dist/lib/*' rx.MainKt --stage ir {source} -o {output}`。
边界补测 `dev/ir-tests/edge/`（`[i32; 0]` 零长数组、空 Vec 的 clone/eq），全套 77/77。
本机无 Maven，新增 `make dist-jar`：从 `build/kotlin-classes` + `build/classes` 重打包
`dist/rxc.jar`（复用 `dist/lib/`），已验证 dist jar 的 semantic + IR 两阶段可用；有 Maven 的
机器仍用 `make dist`。本机没有 clang-22 / REIMU（`scripts/test.py` 的 `STAGE=ir` 需要先
clang 再把 `.s` 交给 REIMU 执行 IO），端到端运行留待工具链就绪。

可选后续：`--stage codegen`。如果课程还要求直接输出 `.s`，可以：

1. 先让 `--stage codegen` 生成 `.ll`，再调用 clang 转 `.s`（如果评测环境允许）；
2. 或者写自己的 RV32 后端，消费同一棵 IR 树。

这属于 IR 之后的工作，不影响现在的设计。

### 里程碑对照

| 里程碑 | 阶段 | 代表性能力 |
| --- | --- | --- |
| M1 | Phase 1 | `print_i32(1 + 2)` 输出 `3` |
| M2 | Phase 2 | 循环求和、无容器快排 |
| M3 | Phase 3 + 4 | struct + 方法 + 数组 + 聚合 ABI |
| M4 | Phase 5 | Box / Vec / clone / eq |
| M5 | Phase 6 | 官方 IR 语料全量 |

---

## 7. 测试与调试闭环

### 7.1 本地单文件

```sh
make compiler

./scripts/rxc --stage ir -o /tmp/a.ll path/to/file.rx
llvm-as /tmp/a.ll -o /dev/null
```

### 7.2 用 clang 编译

```sh
clang-22 -S -x ir \
  --target=riscv32-unknown-none-elf \
  -march=rv32im -mabi=ilp32 -O0 \
  /tmp/a.ll -o /tmp/a.s
```

### 7.3 官方 runner

```sh
make test STAGE=ir FILTER=official:codegen:builtin-io
```

注意：

- `config.mk` 的 `IR` 最终要使用 `dist/rxc.jar`（评测机没有 kotlinc）；
- 改完源码后必须 `make dist`，否则评测机跑的是旧二进制；
- `dist/` 目前是 2026-11-10 的旧产物，实现 IR 后要刷新。

### 7.4 本地快速回归

建议新增 `scripts/check_ir.py`：

- 用 `./scripts/rxc --stage ir` 逐条生成 `.ll`；
- 可选调用 `clang`/`llvm-as` 做语法检查；
- 统计 exit 3（未实现）的用例，按目录输出进度；
- 不依赖 REIMU，适合每个 Phase 的快速反馈。

### 7.5 调试顺序

1. `llvm-as` 报语法/类型错误：先看行号，修 IR 打印或指令构造；
2. clang 能编译但输出错：缩到最小用例，对照 C 的 `clang -S -emit-llvm` 输出；
3. 输出对但程序崩溃：检查 `alloca` 位置、块终结、`ret`、`malloc` 大小、`memcpy` 长度；
4. 全量失败集中在某类用例：先补该类 AST 节点的 lowering，不要逐个打补丁。

---

## 8. 风险与未决问题

| 风险/问题 | 当前决定 |
| --- | --- |
| bool 用 `i1` 还是 `i8` | 用 `i1`，与 `LayoutPass` 和 `icmp` 一致 |
| Vec 用内联还是指针句柄 | 内联 `{ptr, i32, i32}`，size 12/align 4 |
| Vec 字段顺序 | 冻结为 data, len, cap |
| 聚合传参 | 调用方复制，传 `ptr` |
| 聚合返回 | sret 隐藏参数，函数返回 `void` |
| I/O 用 `print_i32` 还是 printf | 用 `RuntimeNames` 的 printf/scanf |
| 是否 free | 规范允许泄漏，先不 free |
| 是否用 phi | 先不用；alloca + 结果槽 |
| 零长数组 `[T; 0]` | Phase 6 处理；先用 `[0 x T]`，必要时用 1 字节占位 |
| 按值 self 的 move | 先复制；语义阶段已保证 move 后不再使用源 |
| `NeverType` 返回 | 用 `void` + `unreachable`，Phase 6 校准 |
| 本机工具链 | `clang/llvm-as/reimu` 尚未安装；先做 golden 对比，端到端交给评测机或安装后验证 |
| `dist/` 过期 | 实现 IR 后运行 `make dist` 并提交 |

核心不变式：

> accepted program 的 SemanticModel 必须是完整的。
> IR 遇到缺失的侧表项、未知类型、无法解释的类型不一致时，**报错并退出 3**，
> 不要静默生成“看起来能跑”的 IR。

---

## 9. 下一步

先只做 **Phase 0**：

1. `rx/ir` 数据结构和 `IrPrinter`；
2. `--stage ir -o`；
3. `fn main() {}` 生成可被 `llvm-as`/clang 接受的 `.ll`；
4. `scripts/check_ir.py` 能跑通一个空程序。

这个里程碑很小，但把后面的“打印、类型、命名、CLI、验收”都固定下来了。
之后再按 Phase 1 做 `print_i32(1 + 2)`，逐步加控制流和聚合。
