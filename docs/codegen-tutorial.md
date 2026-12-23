# Rx 编译器 Codegen 教学与实现路线图（RV32IM 汇编）

> 状态（2026-12-23）：Phase 0–7 已实现——`--stage codegen` 能把官方 codegen 语料
> 全部 60 条 accepted 用例翻译成 RV32IM 汇编，并通过 `llvm-mc -triple=riscv32 -mattr=+m`
> 语法检查；本地检查脚本为 `scripts/check_codegen.py`。IR 阶段 60/60、语义阶段 239/239。
> 运行期 IO 对比还需要 REIMU（评测机走 Codegen 套件）。
>
> 怎么读这份文档：
> 1. 先读第 0 节建立整体印象；
> 2. 写 Phase 0 前读第 1、2 节（输入、目标机器、指令）；
> 3. 写 Phase 1 前读第 3 节（栈帧和翻译模板）；
> 4. 第 4 节是分阶段的路线图，每完成一个 Phase 对照它的“验证”；
> 5. 卡住时查第 5、6 节，术语忘了查第 7 节。

---

## 0. 先用三分钟看清全貌

### 0.1 codegen 在流水线的哪一步

```text
Rx 源码 (.rx)
   │ 词法/语法分析、构建 AST
   ▼
AST
   │ 语义检查
   ▼
带类型的 AST + SemanticModel
   │ IrLowering（已有，--stage ir）
   ▼
IrModule  ──────────────┬──► IrPrinter ──► program.ll ──► clang ──► .s（现在）
                        │
                        └──► 新的后端（本文）──► program.s ──► REIMU 直接运行
```

**codegen（代码生成）** 就是把编译器内部已经整理好的程序，翻译成目标机器的汇编代码。
它不需要再理解 Rx 的语法，也不需要再做类型检查——这些在前面的阶段已经做完了。
你可以把它想成“查表 + 套模板”的机械工作：每一种 IR 指令都有一套固定的翻译方法。

### 0.2 你只需要回答三个问题

1. **每个值住在哪里？**
   IR 里有几千个临时值（`%t0`、`%t1`……）、局部变量、参数。寄存器只有 32 个，不够放；
   最省心的办法是**在栈上给它们每人都挖一个坑（栈槽）**。
2. **每条 IR 指令翻成哪几条汇编？**
   比如 `%t4 = add i32 %t2, %t3` 翻成：把 `%t2` 和 `%t3` 从栈槽读进寄存器、
   做一次 `add`、把结果写回 `%t4` 的栈槽。每条指令都是这个套路。
3. **控制流和函数调用怎么接起来？**
   IR 的每个基本块变成一个汇编标签（label）；块的结尾是跳转/返回指令。
   函数调用按 RISC-V 的调用约定（ABI）把参数放进寄存器或栈里，再 `call` 函数名。

回答完这三个问题，剩下的就只是编码量和耐心。

### 0.3 我们采用的总策略：把值全放在栈上（“栈槽法”）

第一次写后端，最难的永远不是“翻译指令”，而是“决定哪个值放哪个寄存器、什么时候
可以覆盖它”（这叫**寄存器分配**）。我们先完全不做这件事：

- 每个 IR 临时值、每个参数，都有一个固定的栈槽（4 字节）。
- 每条 IR 指令：从栈槽读操作数 → 用 `t0/t1/t2` 三个临时寄存器算 → 把结果写回栈槽。
- 被调函数会把 `t0`~`t6`、`a0`~`a7` 随便改掉？没关系，我们的值都在栈里，不怕。
- 我们完全不使用 `s0`~`s11`（调用者保存的那批寄存器），所以也不用保存和恢复它们。

这套做法通常叫 **-O0（不优化）风格**，真实编译器在最不优化时也大量使用栈槽；
我们只是更彻底一点。代价是代码比较长、比较慢，但**非常容易写对、容易调试**。
等正确性全过了，优化套件阶段再来考虑寄存器分配（见 Phase 8）。

---

## 1. 输入：已经有什么数据、从哪里读

### 1.1 接入位置

现有的 `--stage ir` 在 `src/main/kotlin/rx/Main.kt` 里是这样做的：

```kotlin
val model = SemanticAnalyzer().analyze(root)
// ...
val text = IrPrinter().print(IrLowering(model).lower())
File(output!!).writeText(text)
```

我们要加的 `--stage codegen` 复用同样的前半段，只是把最后的消费者换成自己的后端：

```kotlin
val model = SemanticAnalyzer().analyze(root)
// ...
val module = IrLowering(model).lower()          // 同一个 IrModule
val text = Rv32Codegen(model, module).emit()     // 新写的后端
File(output!!).writeText(text)                   // 写 program.s
```

> **注意：不要从 `.ll` 文本反解析回来。** `.ll` 只是 IR 的一种打印格式；
> 我们手里已经有 Kotlin 对象 `IrModule`，直接遍历对象最准确、最省事。

`Main.kt` 需要做的改动（记得同步 `USAGE`）：

- 允许 `--stage codegen`；
- `needsModel` 加上 `codegen`；
- `stage == "codegen"` 时要求 `-o`/`--output` 必填（和 `ir` 一样）；
- 捕获 `IrUnsupported` 或后端自己抛的错误，退出码约定保持：
  - `0` 成功，`1` 语义/语法错误（在 semantic 阶段就退出了），`2` 用法/IO 错误，`3` 尚未支持。

建议新建一个包 `rx.backend`，两三个文件即可：

```text
src/main/kotlin/rx/backend/
├── AsmWriter.kt     // 只是拼字符串：label / 指令 / 指示符 / 注释
├── Layout.kt        // sizeOf / alignOf / fieldOffset（只读 SemanticModel）
└── Rv32Codegen.kt   // module → 函数 → 块 → 指令
```

### 1.2 输入一：`IrModule`（`rx.ir` 包）

`IrLowering(model).lower()` 返回一个 `IrModule`。它里面已经有全部要编译的东西：

| 字段 | 内容 | codegen 用途 |
| --- | --- | --- |
| `typeDefs` | 结构体/Vec 类型定义（字段类型列表） | 主要用来查字段顺序；真正的字节布局从 `SemanticModel` 取 |
| `globals` | 字符串常量（目前是 `%d`、`%d\n` 两个格式串） | 输出到 `.rodata`，用 `.asciz` 存 |
| `declarations` | 外部函数声明：`printf`、`scanf`、`malloc`、`realloc`、`memmove`、`memcpy` | **不要**给它们生成代码，只让 `call` 引用这些符号名 |
| `definitions` | 所有要编译的函数：用户函数、方法、Vec/derive 生成的辅助函数、`main` 包装函数 | 逐个翻译成汇编标签和指令 |

`definitions` 里全都是普通函数，后端**不需要知道**谁是用户写的、谁是指令生成的：

| 字段（`IrFunction`） | 含义 |
| --- | --- |
| `name` | 汇编里的符号名，已经 mangle 好（如 `rx$add`、`rx$Counter$inc`、`main`） |
| `returnType` | 返回类型；`null` 表示 `void`（聚合返回值会变成额外的 `sret` 参数，返回类型为 `void`） |
| `params` | 形参列表，每项是 `IrParam(name, type)`；名字是 `p0`、`p1`……，隐藏的返回指针叫 `sret` |
| `vararg` | 只有外部声明会用到（printf/scanf），后端可以忽略 |
| `blocks` | 基本块列表；每个函数至少有一个 `entry` 块 |
| `entryAllocas` | 所有 `alloca` 指令被单独放在这里，打印时放在 `entry` 块最前面 |

一个 `IrBlock` 只有三样东西：

```kotlin
class IrBlock(val label: String) {
    val instructions: MutableList<IrInstr>
    var terminator: IrTerminator?
}
```

一条 `IrInstr` 长这样：

```kotlin
data class IrInstr(
    val op: String,               // "add"、"load"、"gep"、"call"……
    val result: IrTemp?,          // 结果临时值；没有结果（store/void call）时为 null
    val type: Type?,              // 指令自己的类型（见下表）
    val operands: List<IrValue>,  // 操作数
    val attrs: List<String>,      // icmp 的比较条件、call 的签名文本、alloca 的对齐
)
```

不同指令里 `type` 的含义不一样，翻译时别弄混：

| 指令 | `type` 是什么 | `result` 的类型 |
| --- | --- | --- |
| `alloca` | 要分配的对象类型（如 `i32`、`%rx$Vec$i32`） | 指向它的指针 |
| `load` | 读出来的值的类型 | 同 `type` |
| `store` | 写进去的值的类型 | `null` |
| `gep` | 用来算地址的“容器类型”或元素类型 | 指针 |
| `add/sub/...` | 运算数的类型（`i32` 等） | 同 `type` |
| `icmp` | 比较的操作数类型 | `bool` |
| `select` | 选出来的值的类型 | 同 `type` |
| `zext` | 源类型（`bool`） | 目标类型（某个整数类型） |
| `call` | 返回类型（void 时是 `()`） | 返回类型；void 调用为 `null` |

操作数 `IrValue` 一共有这几种：

| 种类 | 打印出来长什么样 | 含义 / codegen 怎么处理 |
| --- | --- | --- |
| `IrTemp` | `%t7` | 某条指令的结果；住在它的栈槽里（`load` 到寄存器即可） |
| `IrParamRef` | `%p0`、`%sret` | 函数参数；住在参数槽里（入口处已从 `a0`~`a7`/栈上拷贝好） |
| `IrGlobalRef` | `@rx$fmt$int` | 全局符号：作为值出现时用 `la` 取地址；作为 `call` 的第一个操作数时是函数名 |
| `IrIntConst` | `i32 123` | 整数常量；用 `li` |
| `IrBoolConst` | `i1 true` | 布尔常量；用 `li 0/1` |
| `IrNull` | `ptr null` | 空指针；用 `li 0` |
| `IrUndef` | `i32 undef` | 目前不会出现；真遇到就当 0 |

基本块的结尾一定是下面四种之一（`IrTerminator`）：

| 终结指令 | 含义 |
| --- | --- |
| `IrBr(target)` | 无条件跳到某个块 |
| `IrCondBr(cond, ifTrue, ifFalse)` | 条件为真跳 `ifTrue`，否则跳 `ifFalse` |
| `IrRet(value?)` | 返回值（可选）并结束函数 |
| `IrUnreachable` | 永远不会执行到这里（发散的分支汇合处） |

**目前 IR lowering 实际会发出的指令 op 集合**（后面 Phase 按这个顺序做）：

- 内存：`alloca`、`load`、`store`、`gep`
- 整数算术：`add`、`sub`、`mul`、`sdiv`、`udiv`、`srem`、`urem`
- 位运算/移位：`and`、`or`、`xor`、`shl`、`lshr`、`ashr`
- 比较与转换：`icmp`（`attrs` 是 `eq/ne/slt/ult/sle/ule/sgt/ugt/sge/uge` 之一）、`zext`、`select`
- 调用：`call`
- 终结：`br`（`IrBr`/`IrCondBr`）、`ret`、`unreachable`

没有 `phi`、没有浮点、没有 64 位整数、没有函数指针、没有全局变量（只有字符串常量）。

### 1.3 IR 已经帮 codegen 做好的简化（很重要）

理解这几条，后端会简单很多：

1. **每个整数都是 32 位。** `i32/u32/isize/usize` 在 RV32 上都是 4 字节，有符号/无符号的
   区别只体现在指令选择上（比如 `sdiv` 对 `div`、`udiv` 对 `divu`）。
2. **`bool` 的寄存器值永远是 0 或 1。** 比较、逻辑运算的结果都是 0/1；
   但它在内存里只占 **1 字节**（结构体和数组的布局按 1 字节算）。
3. **指针和 `Box<T>` 都是 4 字节地址。** 在汇编里都是 `lw/sw` 一个 32 位字。
4. **聚合参数和聚合返回值已经被改写成了指针。**
   - 按值传结构体/数组/Vec：IR 里参数类型变成 `ptr`（4 字节），调用方在 IR 里已经复制好；
   - 聚合返回值：IR 函数变成 `void`，参数表最后多一个 `ptr %sret`，被调函数把结果写进这块内存。
   所以后端在调用约定上**只需要处理整数和指针**，不用实现 RISC-V 的结构体传参规则。
5. **`Vec<T>` 是内联的 12 字节头部**：`{ data ptr @0, len i32 @4, cap i32 @8 }`（元素存在堆上）。
   IR 里 `Vec` 的 GEP 就是访问这 3 个字段。
6. **`alloca` 全部集中在 `fn.entryAllocas`。** 不会有“循环里每次迭代都 alloca”的动态栈调整，
   所有对象的大小在编译期就能算出来。
7. **`main` 包装函数已经生成好。** 用户写的 `fn main()` 被改名成 `rx$main`，另有一个
   IR 函数 `main`：调用 `rx$main` 然后返回 0。backend 只要编译它，它就会成为汇编入口。

### 1.4 输入二：`SemanticModel` 的布局数据

codegen 只需要从语义模型里拿**大小、对齐、字段偏移**（不要回看 AST，更不要重新做名字解析）：

```kotlin
// StructLayout(size: Int, align: Int, fields: List<FieldLayout>)
// FieldLayout(name: String, type: Type, index: Int, offset: Int)  ← offset 是字节偏移
fun structLayout(t: StructType): StructLayout =
    model.structs.first { it.symbol.name == t.name }.layout!!
```

布局规则（与 `LayoutPass` 一致，`docs/semantic-model.md` §10.1）：

| 类型 | 大小（字节） | 对齐（字节） | 汇编里怎么读写 |
| --- | --- | --- | --- |
| `i32/u32/isize/usize` | 4 | 4 | `lw` / `sw` |
| `bool` | 1 | 1 | `lbu` / `sb`（存进我们的私有槽时仍用 4 字节 `lw/sw`） |
| `&T` / `&mut T` / `Box<T>` | 4 | 4 | `lw` / `sw` |
| `Vec<T>` | 12 | 4 | 头部三字段偏移 0、4、8 |
| `[T; N]` | `N * size(T)` | `align(T)` | 元素地址 = 基址 + i * size(T) |
| `struct S` | `layout.size` | `layout.align` | 字段偏移取 `layout.fields[i].offset` |

建议在 `rx/backend/Layout.kt` 里写几个和 `IrLowering` 里同名的小函数（别用 `llvmType` 文本长度去算）：

```kotlin
fun sizeOf(t: Type): Int = when (t) {
    BoolType -> 1
    is StructType -> structLayout(t).size
    is ArrayType -> t.length.toInt() * sizeOf(t.element)
    is VecType -> 12
    else -> 4   // 整数、引用、Box
}

fun alignOf(t: Type): Int = when (t) {
    BoolType -> 1
    is StructType -> structLayout(t).align
    is ArrayType -> alignOf(t.element)
    else -> 4
}
```

> 例子：`struct P { a: bool, b: i32 }` 的布局是 `a@0`、`b@4`、`size=8`、`align=4`。
> 中间 1~3 字节是填充（padding），**绝对不能**自己用“前面字段大小相加”去算偏移，
> 必须用 `layout.fields[i].offset`。

### 1.5 输出什么

`--stage codegen` 输出一个**纯文本的 RV32IM 汇编文件**（通常叫 `program.s`），
结构大致是：

```text
    .rodata
rx$fmt$int:
    .asciz "%d"
rx$fmt$intln:
    .asciz "%d\n"

    .text
    .globl main
函数标签:
    ...函数体...
```

- `.rodata` 段放只读字符串常量（`IrModule.globals`）；
- `.text` 段放所有函数（`IrModule.definitions`）；
- 必须有全局符号 `main`（来自 IR 的 `main` 包装函数），REIMU 从它开始执行；
- `printf`、`scanf`、`malloc`、`realloc`、`memmove`、`memcpy` 是 REIMU 内置的 libc，
  **不需要我们提供实现**，直接 `call` 它们的名字即可；
- 不需要单独的 runtime 汇编文件（`BUILD` 写一个空的 `{runtime}` 就行）；
- 输出的 `.s` 直接交给 REIMU 运行，**不经过 clang 汇编**（所以语法必须符合 REIMU 的要求，见 2.6）。

---

## 2. 目标机器速成（RV32IM）

### 2.1 读汇编的基本语法

- 一行一条指令或一个指示符；`#` 后面是注释。
- `标签名:` 表示“当前位置的一个名字”，跳转时写标签名。
- 指令通常写成 `操作码 目标寄存器, 源寄存器1, 源寄存器2`；
  访存写成 `lw 目标, 偏移(基址寄存器)`。
- **寄存器**：CPU 内部 32 个固定的小格子，读写几乎不花时间（比内存快）。
  RV32 有 32 个 32 位通用寄存器，名字见下表。
- **立即数（immediate）**：直接写在指令里的常数，比如 `addi sp, sp, -16` 的 `-16`。
  它只能表示有限范围（通常 12 位有符号：-2048 ~ 2047）。
- **RV32IM**：RISC-V 的 32 位基础整数指令集（I）+ 乘除法扩展（M）。
  没有浮点指令，没有 64 位寄存器；每个寄存器装 32 bit = 4 字节。

### 2.2 寄存器表与我们的分工

| 寄存器 | ABI 名字 | 约定用途 | 谁负责保存 | 我们怎么用 |
| --- | --- | --- | --- | --- |
| x0 | `zero` | 永远是 0 | — | 伪指令内部用，不主动写 |
| x1 | `ra` | 返回地址（`call` 写它，`ret` 跳回它） | 调用者 | **每个函数开头存进栈，结尾恢复** |
| x2 | `sp` | 栈指针（指向当前栈帧最低地址） | 调用者（必须恢复原样） | 函数内固定不动（除了 prologue/epilogue） |
| x5~x7, x28~x31 | `t0`~`t6` | 临时寄存器 | **调用者**（被调函数可以随便改） | `t0/t1` 操作数，`t2` 结果，`t6` 算地址的临时工 |
| x10~x17 | `a0`~`a7` | 参数/返回值 | **调用者** | 只在调用函数时用；`a0` 也放返回值 |
| x8~x9, x18~x27 | `s0`~`s11` | 需要跨调用保留的值 | **被调函数** | **完全不用**（所以也不用保存恢复） |

> **调用者保存 / 被调函数保存**：如果函数 F 调用 G，F 不能指望 `t`、`a`、`ra` 在
> 调用之后还保持原值（G 可以随便写）；而 G 如果用了 `s` 寄存器，就必须在返回前恢复成
> F 原来的值。我们把所有值都放在栈槽里，完全不用 `s` 寄存器，所以这个问题自动消失。

我们生成的代码只会在这些地方用到寄存器：

- 算一条指令：`t0`、`t1` 读操作数，`t2` 放结果，`t6` 算大偏移地址；
- 调用函数：`a0`~`a7` 放前 8 个参数，`a0` 接返回值；
- 函数开头/结尾：`sp` 调栈帧大小，`ra` 保存/恢复返回地址。

### 2.3 内存、栈和调用约定（ABI）

- 内存按字节编号（地址是 0、1、2……），RV32 是小端序；`lw`/`sw` 读写 4 字节并要求
  地址是 4 的倍数（对齐），`lbu`/`sb` 读写 1 字节，没有对齐要求。
- **栈**是一块从高地址向低地址长的内存。`sp` 指向当前函数栈帧的最低地址；
  减 `sp` 就是“分配”，加 `sp` 就是“释放”。
- 每个函数在栈上占的一块区域叫**栈帧（stack frame）**：放保存的 `ra`、局部对象（`alloca`）、
  以及我们给每个临时值挖的栈槽。
- **调用约定（ABI）** 是函数之间传参/返回的规则，RISC-V 的 32 位版本叫 **ILP32**：

  | 规则 | 内容 |
  | --- | --- |
  | 参数 0~7 | 放进 `a0`~`a7` |
  | 第 9 个及以后的参数 | 放在栈上：调用前 `sp` 已指向的位置 `0(sp)`、`4(sp)`…… |
  | 返回值 | 放进 `a0`（void 则忽略） |
  | 返回地址 | `call` 自动把下一条指令地址写进 `ra`；`ret` 跳到 `ra` |
  | 栈对齐 | 调用任何函数时 `sp` 必须是 16 的倍数 |
  | 可能被被调函数改掉 | `a0`~`a7`、`t0`~`t6`、`ra` |
  | 被调函数必须恢复 | `sp`、`s0`~`s11` |

- REIMU 启动程序时：直接从全局符号 `main` 开始执行，`sp` 已经设成内存顶端（由模拟器
  设置，我们不用自己初始化），`ra` 设成 `0x4`（模拟器约定的“退出地址”）。
  `main` 执行 `ret` 后，模拟器停止，`a0` 里的值就是退出码（我们的 `main` wrapper 永远返回 0）。
- REIMU 默认栈大小只有 32 KiB（可以用 `--stack=1M` 调大）。官方测试里有一个
  `comprehensive-large-frame`，光局部数组就有 16 KiB，**本地跑大测试时请加 `--stack=1M`**。

### 2.4 我们会用到的每条指令

> 标记“伪指令”的写法不是真实机器指令，REIMU 汇编器会自动把它展开成一两条真实指令。
> 写代码时直接用伪指令就行，但你要知道它到底干了什么。

#### 数据搬运

| 指令 | 语法 | 含义 |
| --- | --- | --- |
| `li`（伪指令） | `li rd, 常数` | 把任意 32 位常数放进 `rd`（可能是 `lui` + `addi` 展开） |
| `la`（伪指令） | `la rd, 符号` | 把符号（字符串、函数）的地址放进 `rd`（`lui` + `addi` 展开） |
| `mv`（伪指令） | `mv rd, rs` | 复制寄存器：`rd = rs` |
| `lui` | `lui rd, imm` | 取 20 位立即数放到高 20 位、低 12 位补 0（`li/la` 内部用） |
| `lw` | `lw rd, off(rs)` | 从地址 `rs + off` 读 4 字节到 `rd` |
| `sw` | `sw rs2, off(rs1)` | 把 `rs2` 的 4 字节写到地址 `rs1 + off` |
| `lbu` | `lbu rd, off(rs)` | 从地址 `rs + off` 读 1 字节，零扩展成 32 位放进 `rd` |
| `sb` | `sb rs2, off(rs1)` | 把 `rs2` 最低的 1 字节写到地址 `rs1 + off` |

#### 整数算术

| 指令 | 语法 | 含义 |
| --- | --- | --- |
| `add` | `add rd, rs1, rs2` | `rd = rs1 + rs2`（低 32 位） |
| `addi` | `addi rd, rs1, imm` | `rd = rs1 + imm`（立即数 -2048~2047） |
| `sub` | `sub rd, rs1, rs2` | `rd = rs1 - rs2` |
| `neg`（伪指令） | `neg rd, rs` | `rd = -rs`（就是 `sub rd, x0, rs`） |
| `mul` | `mul rd, rs1, rs2` | `rd = rs1 * rs2` 的低 32 位（RV32M） |
| `div` | `div rd, rs1, rs2` | 有符号除法，`rd = rs1 / rs2` |
| `divu` | `divu rd, rs1, rs2` | 无符号除法 |
| `rem` | `rem rd, rs1, rs2` | 有符号取余，`rd = rs1 % rs2` |
| `remu` | `remu rd, rs1, rs2` | 无符号取余 |

> RISC-V 的除法不会因为除 0 或溢出而陷入异常（有定义好的结果）；Rx 里这些情况本来
> 就是未定义行为，所以**不用加任何检查**。

#### 逻辑与移位

| 指令 | 语法 | 含义 |
| --- | --- | --- |
| `and` / `andi` | `and rd, rs1, rs2` | 按位与 |
| `or` / `ori` | `or rd, rs1, rs2` | 按位或 |
| `xor` / `xori` | `xor rd, rs1, rs2` | 按位异或 |
| `not`（伪指令） | `not rd, rs` | 按位取反（`xori rd, rs, -1`） |
| `sll` / `slli` | `sll rd, rs1, rs2` | 逻辑左移（高位丢弃，低位补 0） |
| `srl` / `srli` | `srl rd, rs1, rs2` | 逻辑右移（高位补 0） |
| `sra` / `srai` | `sra rd, rs1, rs2` | 算术右移（高位补符号位） |

> RV32 的移位指令只看移位量的低 5 位（0~31），所以 IR 里给移位量做的 `and 31`
> 直接照翻也不会错。

#### 比较与置 1/0

| 指令 | 语法 | 含义 |
| --- | --- | --- |
| `slt` | `slt rd, rs1, rs2` | 有符号比较：`(rs1 < rs2) ? 1 : 0` |
| `sltu` | `sltu rd, rs1, rs2` | 无符号比较：`(rs1 < rs2) ? 1 : 0` |
| `slti` / `sltiu` | `slti rd, rs1, imm` | 与立即数比较（本课程暂时用不到，可用 `li`+`slt` 代替） |
| `seqz`（伪指令） | `seqz rd, rs` | `(rs == 0) ? 1 : 0` |
| `snez`（伪指令） | `snez rd, rs` | `(rs != 0) ? 1 : 0` |

#### 跳转、分支与函数调用

| 指令 | 语法 | 含义 |
| --- | --- | --- |
| `j`（伪指令） | `j label` | 无条件跳转（`jal x0, label`），范围约 ±1 MiB |
| `beq` | `beq rs1, rs2, label` | 相等则跳 |
| `bne` | `bne rs1, rs2, label` | 不等则跳 |
| `blt` / `bge` | `blt rs1, rs2, label` | 有符号小于/大于等于则跳 |
| `bltu` / `bgeu` | `bltu rs1, rs2, label` | 无符号小于/大于等于则跳 |
| `beqz` / `bnez`（伪指令） | `beqz rs, label` | 与 0 比较：等于/不等于 0 则跳 |
| `call`（伪指令） | `call 符号` | 调用任意远的函数：把返回地址存进 `ra`，跳到符号 |
| `jal` | `jal ra, label` | 跳转并把下一条指令地址存进 `ra`（`call` 在近处时会简化成它） |
| `jalr` | `jalr rd, rs1, imm` | 跳到地址 `rs1 + imm`，把返回地址存进 `rd` |
| `ret`（伪指令） | `ret` | 返回：`jalr x0, 0(ra)` |
| `auipc` | `auipc rd, imm` | 把当前 PC 的高位放进 `rd`（`call`/`la` 的展开会用到，我们不用直接写） |

> **条件分支的射程只有 ±4 KiB**（`beq/bne/blt/bge/bltu/bgeu/beqz/bnez` 都是）。
> 我们的函数可能很大（官方就有上万个 IR 指令的大函数），所以**条件分支必须走跳板**：
> 先用条件分支跳到紧挨着的一条 `j`，再由 `j` 跳到真正的目标（`j` 能跳 ±1 MiB）。
> 具体模板见 3.5 节。

### 2.5 伪指令与汇编指示符

| 指示符 | 含义 |
| --- | --- |
| `.text` | 下面的内容是代码段 |
| `.rodata` | 下面的内容是只读数据（字符串） |
| `.data` | 可写数据段（目前用不到） |
| `.globl 符号` | 把符号导出给外部（至少 `main` 要写） |
| `.asciz "字符串"` | 输出以 `\0` 结尾的字符串；支持 `\n`、`\"`、`\\` 等转义 |
| `.byte a,b,...` | 逐字节输出数据（必要时可用它代替 `.asciz` 避免转义麻烦） |
| `.word a,b,...` | 输出 32 位整数（目前用不到） |
| `.align n` / `.p2align n` | 对齐：`.align n` 是 2^n 字节对齐，`.p2align n` 是 2^n 字节对齐（详见 REIMU 文档） |
| `.zero n` | 输出 n 个零字节（目前用不到） |

### 2.6 REIMU 的几个特别注意事项（踩坑预警）

1. **不支持局部标签。** 所有标签共享一个全局命名空间，即使名字以 `.L` 开头也是全局的。
   所以块标签必须带上函数名做前缀（例如 `rx$add$cg$entry`），绝不能两个函数都叫 `entry:`。
2. **标签字符限制**：只允许字母、数字、`_`、`.`、`@`、`$`。
   函数名里的 `$`（如 `rx$main`）是合法的；不要用 `-`、`+` 之类。
3. **没有 `ecall` / `ebreak` / `fence` / CSR 指令**（REIMU 不支持）。不要生成它们。
4. **`lw`/`sw` 的偏移是 12 位有符号**（-2048~2047）。大栈帧的偏移必须用
   `li t6, offset; add t6, sp, t6; lw/sw ..., 0(t6)` 绕过（见 3.7）。
5. **条件分支 ±4 KiB**，大函数必须用跳板（见 3.5）。
6. **默认栈 32 KiB**；本地跑大数组测试加 `--stack=1M`。
7. **libc 在 REIMU 里内置**：`printf/scanf/malloc/realloc/free/memset/memcmp/memcpy/memmove`
   以及字符串函数等。我们只会 `call` 它们，**不要给它们生成函数体**。
   `printf`/`scanf` 只支持简单格式串，且参数必须通过寄存器传（也就是普通 `a0..a7`）。
8. **`memcpy`/`memmove` 即使 size=0 也会检查指针**（REIMU 源码里会先 `libc_access`）。
   所以拷贝 0 字节（空数组、零大小类型）时要**直接跳过**，不要调用它们。
9. **程序入口是全局 `main`**；`main` 返回时 `ret` 即可，模拟器用 `a0` 当退出码。

---

## 3. 设计的核心：栈帧与翻译模板

### 3.1 私有槽 vs 对象内存

先分清两种内存，后面所有设计都围绕它们的区别：

| | 私有槽（spill slot） | 对象内存（alloca object） |
| --- | --- | --- |
| 用途 | 存 IR 临时值、参数、`alloca` 返回的地址 | 存 Rx 程序里真正“有地址”的变量、聚合对象 |
| 大小 | 一律 4 字节 | `sizeOf(type)` 字节（`bool` 就是 1 字节） |
| 布局要求 | 4 字节对齐即可，Rx 程序看不到它 | 必须严格遵守 `LayoutPass` 的布局（字段偏移/数组步长） |
| 访问方式 | 统一 `lw`/`sw`（因为是 32 位值/地址） | 看类型：`i32`/指针 `lw/sw`，`bool` `lbu/sb`，聚合整体用 `memcpy` |
| 读写宽度 | 永远 4 字节 | **必须匹配类型**（1 字节的 bool 用 `sb`，否则会踩掉旁边的字段） |

**聚合类型的临时值**：在 IR lowering 里，聚合值（结构体、数组、Vec）的约定就是“用它的
地址代表它”。所以：

- `%t = load %rx$S, ptr %addr`：结果临时值 `%t` 的私有槽只存**地址**（4 字节），不复制整块结构体；
- `store %rx$S %t, ptr %dst`：把 `%t` 槽里的地址取出来，从那个地址整块拷贝到 `%dst`。

> 这不是偷懒，而是和现有 IR lowering 的约定一致（它生成的聚合 `load` 都紧接着被
> 唯一的 `store` 使用）。好处是：16 KiB 的大数组作为临时值也只占 4 字节槽，否则栈会爆。
> 以后如果 IR 生成方式变了，要重新检查这个前提（见 Phase 5）。

### 3.2 栈帧布局

每个函数调用时，在栈上划一块 `frameSize` 字节的帧。**从低地址到高地址**按这个顺序排：

```text
低地址
  sp + 0                 ┌─────────────────────────────────────┐
                         │ 给被调函数的多余参数（outArea）     │  ← 只有参数 > 8 的 call 才用
  sp + outArea           ├─────────────────────────────────────┤
                         │ 保存的 ra（4 字节）                 │
  sp + raOff             ├─────────────────────────────────────┤
                         │ 每个 IR 参数一个 4 字节槽           │  ← p0, p1, ..., sret
                         ├─────────────────────────────────────┤
                         │ 每条有结果的指令一个 4 字节槽       │  ← 临时值/参数/聚合=地址
                         ├─────────────────────────────────────┤
                         │ 每个 alloca 的对象区（sizeOf(T)）   │  ← 按需 4 字节对齐
                         ├─────────────────────────────────────┤
  sp + frameSize         │ 调用者放在栈上的第 9+ 个参数        │  ← 调用者的 outArea
高地址
```

分配偏移的算法（写成一个纯函数，Phase 1 就做）：

```text
1. outArea = 4 * max(0, 本函数所有 call 的最大参数个数 - 8)
2. cursor = outArea
3. raOff = cursor；cursor += 4
4. 按 fn.params 顺序，给每个参数分 4 字节槽
5. 按“entryAllocas 在前、各块指令在后”的顺序，给每个有 result 的指令分 4 字节槽
6. 按顺序给每条 alloca 分对象区：先把 cursor 对齐到 max(4, alignOf(instr.type))，
   再占 sizeOf(instr.type) 字节
7. frameSize = 把 cursor 向上取整到 16 的倍数
```

几个关键数字：

- 调用时，调用者把第 9 个参数（下标 8）放在 `0(sp)`、第 10 个放在 `4(sp)`……
  （这就是我们的 outArea，从帧的最低地址开始，不和其他槽重叠）。
- 被调函数开头执行 `sp -= frameSize` 后，这些参数就在它的 `frameSize(sp)`、`frameSize+4(sp)`……
  处。所以**第 i 个参数（i ≥ 8）在入口处位于 `frameSize + 4*(i-8)(sp)`**。
- 对齐：`sp` 在每次 `call` 时必须是 16 的倍数；`frameSize` 取整到 16 就自动保证了。
- 所有槽/对象区至少按 4 对齐（`bool` 对象也放到 4 的倍数地址，过度对齐是安全的；
  对象内部的 1 字节字段偏移仍然按 `LayoutPass`）。

### 3.3 读值、写结果的工具函数

先写几个小工具，后面每条指令的翻译都会用到它们（**不要每个地方手写偏移逻辑**）：

**读一个 IR 值到寄存器 `reg`：**

| 值的种类 | 生成的汇编 |
| --- | --- |
| `IrTemp` | 从它对应的私有槽 `lw reg, off(sp)` |
| `IrParamRef` | 从它对应的参数槽 `lw reg, off(sp)` |
| `IrIntConst` | `li reg, value` |
| `IrBoolConst` | `li reg, 0` 或 `li reg, 1` |
| `IrNull` | `li reg, 0` |
| `IrGlobalRef` | `la reg, name` |
| `IrUndef` | `li reg, 0`（当前不会出现） |

**写一个结果回槽**：如果 `instr.result != null`，把寄存器里的值 `sw` 进它的私有槽。

**按栈偏移读写（处理 12 位限制）**：

```text
loadSlot(reg, off):
    if off <= 2047:
        lw reg, off(sp)
    else:
        li t6, off
        add t6, sp, t6
        lw reg, 0(t6)

storeSlot(reg, off):
    if off <= 2047:
        sw reg, off(sp)
    else:
        li t6, off
        add t6, sp, t6
        sw reg, 0(t6)
```

> **约定：`t6` 只做地址计算临时工，永远不要把 `t6` 当作 `reg` 传给这两个函数。**
> 操作数用 `t0/t1`，结果用 `t2`，调用参数用 `a0`~`a7`。

**调整 `sp`（大帧也要安全）**：

```text
prologue:  frameSize <= 2047 ? addi sp, sp, -frameSize
                             : (li t6, frameSize; sub sp, sp, t6)
epilogue:  frameSize <= 2047 ? addi sp, sp, frameSize
                             : (li t6, frameSize; add sp, sp, t6)
```

### 3.4 函数的骨架（prologue / body / epilogue）

每个 `IrFunction` 的汇编长这样：

```text
函数名:                        # 例如 rx$add；调用者 call 这里
    # 1. 调 sp（frameSize 见 3.2）
    # 2. storeSlot(ra, raOff)      —— 先保存返回地址，之后随便 call
    # 3. 把参数从 a0~a7 / 栈上传到参数槽（i>=8 用 loadSlot(t0, frameSize+4*(i-8))）
    # 4. 给 entryAllocas 里的每个 alloca 算地址并写进它的结果槽：
    #      地址 = sp + 对象偏移（大偏移用 li+add），再 storeSlot(t0, 结果槽)
函数名$cg$entry:               # 第一个 IR 块的标签（所有块都按同样规则命名）
    ...每条 IR 指令的翻译...
    ...终结指令（j / 条件跳转 / j epilogue）...
函数名$cg$<其他块名>:           # 其他 IR 块
    ...
函数名$cg$epilogue:            # 所有 ret 都跳到这里
    # loadSlot(ra, raOff)
    # 恢复 sp（加回 frameSize）
    ret
```

几条规则：

- 标签一律用 `函数名 + "$cg$" + 块名`，保证全局唯一（REIMU 没有局部标签）；
- 代码生成自己需要的临时标签（`select` 用、跳板用、epilogue）用
  `函数名 + "$cg$" + 用途 + 递增编号`，比如 `rx$add$cg$false3`、`rx$main$cg$epilogue`；
- 函数入口在 prologue **之前**，prologue 之后才是 `entry` 块标签（`j` 永远跳块标签，
  不会跳过 prologue）；
- `ret` 终结指令不是直接 `ret`，而是把返回值放进 `a0` 后 `j 函数名$cg$epilogue`。

### 3.5 IR 指令 → RV32IM 汇编模板

下面假设操作数已经可以用 `loadValue` 读出来，结果写回槽统一用 `storeSlot`。
约定：`t0/t1` 是操作数，`t2` 是结果，`t6` 是地址临时工。

#### `alloca`

已经在 prologue 里处理：在对象区取 `sp + objOff` 的地址，写进 `alloca` 结果临时值的槽。
后面用到这个临时值时，`lw` 它的槽就得到对象地址。

#### `load`（标量：i32 / 指针 / bool）

```text
loadValue(t0, 指针操作数)        # 得到地址
if type == bool:
    lbu t2, 0(t0)                # 1 字节，零扩展
else:
    lw t2, 0(t0)                 # 4 字节
storeSlot(t2, 结果槽)
```

#### `store`（标量：i32 / 指针 / bool）

```text
loadValue(t0, 值操作数)
loadValue(t1, 指针操作数)
if type == bool:
    sb t0, 0(t1)                 # 只写 1 字节！
else:
    sw t0, 0(t1)
```

#### `load` / `store`（聚合：struct / array / Vec）

按 3.1 的约定，聚合临时值的槽里放的是**地址**：

```text
# load 聚合：结果槽 = 源地址（不拷贝）
loadValue(t0, 指针操作数)
storeSlot(t0, 结果槽)

# store 聚合：memcpy(dst, src, sizeOf(type))
n = sizeOf(type)
if n > 0:                        # 0 字节直接跳过（REIMU 的 memcpy 会检查空指针）
    loadValue(a0, 目标指针操作数)   # dst
    loadValue(a1, 值操作数)        # src（聚合临时值的槽里就是地址）
    li a2, n
    call memcpy
```

> `memcpy` 会改掉 `a0`~`a7`、`t0`~`t6`、`ra`，但我们的值都在栈槽里，`ra` 也在
> prologue 存过，所以没关系。
> 如果担心源和目标可能有重叠，把 `memcpy` 换成 `memmove` 也可以（REIMU 都提供）。

#### 二元整数运算

IR 里的操作数先从槽读进 `t0`、`t1`，再按 op 映射：

| IR op | RV32 指令 |
| --- | --- |
| `add` | `add t2, t0, t1` |
| `sub` | `sub t2, t0, t1` |
| `mul` | `mul t2, t0, t1` |
| `sdiv` / `udiv` | `div t2, t0, t1` / `divu t2, t0, t1` |
| `srem` / `urem` | `rem t2, t0, t1` / `remu t2, t0, t1` |
| `and` / `or` / `xor` | `and` / `or` / `xor t2, t0, t1` |
| `shl` | `sll t2, t0, t1` |
| `lshr` | `srl t2, t0, t1` |
| `ashr` | `sra t2, t0, t1` |

然后 `storeSlot(t2, 结果槽)`。注意：`bool` 的 `and/or/xor` 也是同样的指令，
因为 0/1 的位运算结果仍是 0/1。

#### `icmp`（比较，结果 0/1）

`icmp` 的 `attrs[0]` 是比较条件。设 `t0 = 左操作数`，`t1 = 右操作数`：

| `attrs[0]` | 汇编 |
| --- | --- |
| `eq` | `xor t2, t0, t1` + `seqz t2, t2` |
| `ne` | `xor t2, t0, t1` + `snez t2, t2` |
| `slt` | `slt t2, t0, t1` |
| `ult` | `sltu t2, t0, t1` |
| `sgt` | `slt t2, t1, t0` |
| `ugt` | `sltu t2, t1, t0` |
| `sle` | `slt t2, t1, t0` + `xori t2, t2, 1` |
| `ule` | `sltu t2, t1, t0` + `xori t2, t2, 1` |
| `sge` | `slt t2, t0, t1` + `xori t2, t2, 1` |
| `uge` | `sltu t2, t0, t1` + `xori t2, t2, 1` |

然后 `storeSlot(t2, 结果槽)`。指针比较只会出现 `eq/ne`，用 `xor + seqz/snez` 也正确。

#### `zext`（bool → 整数）

我们的 bool 在寄存器里本来就是 32 位的 0/1，所以**不需要转换**：把操作数读出来
写进结果槽即可（`lw t0, 操作数槽; storeSlot(t0, 结果槽)`）。

#### `select`（条件选择）

`select cond, a, b` 的语义是“cond 为真取 a，否则取 b”。用两个标签分支：

```text
loadValue(t0, cond)
bnez t0, 本地标签_true
loadValue(t2, b)           # 假分支顺序执行
j 本地标签_end
本地标签_true:
loadValue(t2, a)
本地标签_end:
storeSlot(t2, 结果槽)
```

#### `gep`（算地址，不访问内存）

`gep` 的操作数有两种形态，按操作数个数和 `type` 分类：

```text
形态 A（3 个操作数）：operands = [base, 0, index]
    type 是 StructType : index 必须是常量 → 字节偏移 = layout.fields[index].offset
    type 是 VecType    : index 是 0/1/2    → 字节偏移 = index * 4
    type 是 ArrayType  : 字节偏移 = index * sizeOf(type.element)

形态 B（2 个操作数）：operands = [base, index]
    指针算术：字节偏移 = index * sizeOf(type)   # type 可以是 i32、ptr、struct……
```

生成代码：

```text
loadValue(t0, base)
如果 index 是 IrIntConst：
    字节偏移 = 常量折叠出来的数
    if 偏移 != 0:
        能放进 12 位立即数 ? addi t0, t0, 偏移
                          : li t2, 偏移; add t0, t0, t2
否则（动态 index）：
    loadValue(t1, index)
    li t2, 元素大小
    mul t2, t1, t2              # 元素大小是 1 时可省略
    add t0, t0, t2
storeSlot(t0, 结果槽)
```

> 注意：数组/结构体索引不要自己硬算，字段偏移一定查 `layout`；
> `index * sizeOf(element)` 的 `sizeOf` 必须包含 padding（例如 `[P; 2]` 的步长是 8，不是字段大小之和）。

#### `call`

```text
callee = (operands[0] as IrGlobalRef).name
args   = operands.drop(1)

# 1) 第 9 个及以后的参数写到调用者的 outArea：0(sp), 4(sp), ...
for (i, arg) in args.withIndex():
    if i >= 8:
        loadValue(t0, arg)
        storeSlot(t0, 4 * (i - 8))

# 2) 前 8 个参数放进 a0~a7
for i in 0 until min(8, args.size):
    loadValue("a$i", args[i])

# 3) 真正调用
call callee

# 4) 有返回值就接住（固定从 a0 来）
if instr.result != null:
    storeSlot("a0", 结果槽)
```

> 前提：这个函数在 3.2 的布局阶段已经预留了 `outArea`（大小 = 4 × 最大多余参数数）。
> `memcpy` 这种我们内部生成的 call 只有 3 个参数，不占 outArea。

#### 终结指令

```text
IrBr(label):
    j 块标签(label)

IrCondBr(cond, t, f):
    loadValue(t0, cond)
    beqz t0, L_false_tramp      # 跳到紧挨着的跳板（一定在 ±4KiB 内）
    j 块标签(t)                 # j 能跳 ±1MiB
L_false_tramp:
    j 块标签(f)

IrRet(value?):
    if value != null:
        loadValue("a0", value)
    j 函数名$cg$epilogue

IrUnreachable:
    j 当前块标签                # 永远不会执行；真执行了就是死循环，不会乱跑
```

> `IrCondBr` 的“跳板”是必须的：如果直接写 `bnez t0, 很远的块`，大函数会超出
> ±4 KiB 报错。跳板让条件分支永远只跳 8 字节，长距离交给 `j`。

### 3.6 完整例子：`add` + `println_i32`

源码：

```rust
fn add(a: i32, b: i32) -> i32 { a + b }
fn main() { println_i32(add(1, 2)); }
```

现有 `--stage ir` 生成的 IR（节选，就是我们要翻译的输入）：

```llvm
@rx$fmt$int = private unnamed_addr constant [3 x i8] c"%d\00"
@rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"

define i32 @rx$add(i32 %p0, i32 %p1) {
entry:
  %t0 = alloca i32, align 4
  %t1 = alloca i32, align 4
  store i32 %p0, ptr %t0
  store i32 %p1, ptr %t1
  %t2 = load i32, ptr %t0
  %t3 = load i32, ptr %t1
  %t4 = add i32 %t2, %t3
  ret i32 %t4
}

define void @rx$main() {
entry:
  %t0 = call i32 @rx$add(i32 1, i32 2)
  %t1 = call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %t0)
  ret void
}

define i32 @main() {
entry:
  call void @rx$main()
  ret i32 0
}
```

按本文方案算出来的栈帧（括号里是偏移）：

- `rx$add`：`ra@0`、`p0@4`、`p1@8`、`%t0`槽`@12`、`%t1`槽`@16`、`%t2@20`、`%t3@24`、
  `%t4@28`、`%t0`对象区`@32`（4B）、`%t1`对象区`@36`（4B），共 40 → 向上取整到 **48**。
- `rx$main`：`ra@0`、`%t0@4`、`%t1@8`，共 12 → **16**。
- `main`：`ra@0`，**16**。

预期汇编（`#` 是注释，实际输出可以不带）：

```asm
    .rodata
rx$fmt$int:
    .asciz "%d"
rx$fmt$intln:
    .asciz "%d\n"

    .text
    .globl main

rx$add:
    addi sp, sp, -48
    sw   ra, 0(sp)
    sw   a0, 4(sp)          # p0
    sw   a1, 8(sp)          # p1
    addi t0, sp, 32         # alloca %t0 的对象地址
    sw   t0, 12(sp)
    addi t0, sp, 36         # alloca %t1 的对象地址
    sw   t0, 16(sp)
rx$add$cg$entry:
    lw   t0, 4(sp)          # store %p0 -> %t0
    lw   t1, 12(sp)
    sw   t0, 0(t1)
    lw   t0, 8(sp)          # store %p1 -> %t1
    lw   t1, 16(sp)
    sw   t0, 0(t1)
    lw   t0, 12(sp)         # %t2 = load %t0
    lw   t2, 0(t0)
    sw   t2, 20(sp)
    lw   t0, 16(sp)         # %t3 = load %t1
    lw   t2, 0(t0)
    sw   t2, 24(sp)
    lw   t0, 20(sp)         # %t4 = add %t2, %t3
    lw   t1, 24(sp)
    add  t2, t0, t1
    sw   t2, 28(sp)
    lw   a0, 28(sp)         # ret %t4
    j    rx$add$cg$epilogue
rx$add$cg$epilogue:
    lw   ra, 0(sp)
    addi sp, sp, 48
    ret

rx$main:
    addi sp, sp, -16
    sw   ra, 0(sp)
rx$main$cg$entry:
    li   a0, 1              # 参数 1
    li   a1, 2              # 参数 2
    call rx$add
    sw   a0, 4(sp)          # %t0 = 返回值
    la   a0, rx$fmt$intln   # printf 的格式串地址
    lw   a1, 4(sp)          # printf 的第二个参数
    call printf
    sw   a0, 8(sp)          # %t1（返回值虽然后面不用，也照常存）
    j    rx$main$cg$epilogue
rx$main$cg$epilogue:
    lw   ra, 0(sp)
    addi sp, sp, 16
    ret

main:
    addi sp, sp, -16
    sw   ra, 0(sp)
main$cg$entry:
    call rx$main
    li   a0, 0              # main 返回 0
    j    main$cg$epilogue
main$cg$epilogue:
    lw   ra, 0(sp)
    addi sp, sp, 16
    ret
```

程序输出：`3\n`（`add(1, 2)` = 3，`println_i32` 的格式是 `%d\n`）。

> 小提醒：IR 里的 `%t0` 是“第 0 个临时值”，汇编里的 `t0` 是“寄存器 t0”，
> 两者只是名字碰巧相同，没有任何关系。

### 3.7 三条必须一开始就做对的规则

这三条不做对，功能测试早期可能碰不到，但官方大测试一定会炸：

1. **大偏移**：栈帧可能十几 KiB、结构体字段偏移可能几 KiB。所有 `lw/sw/addi` 的立即数
   都只有 12 位（-2048~2047）。所以：
   - 槽访问统一走 `loadSlot`/`storeSlot`（超范围用 `li t6, off; add t6, sp, t6`）；
   - `gep` 的常量偏移超范围用 `li` + `add`；
   - 调 `sp` 的 prologue/epilogue 超范围用 `li` + `sub/add`。
2. **长跳转**：条件分支 ±4 KiB，大函数里直接跳会超出范围。`IrCondBr` 一律用
   “条件跳到近处跳板，跳板再 `j` 远处目标”的 4 条指令模板（`j` 能跳 ±1 MiB）。
3. **16 字节对齐**：`frameSize` 向上取整到 16 的倍数；`sp` 在函数体内除了
   prologue/epilogue 不变。这样任何 `call`（包括 libc）时 `sp` 都是对齐的。

---

## 4. 分 Phase 路线图（从零到跑通官方语料）

每个 Phase 都尽量小，做完一个、验证一个、再进下一个。
建议每个 Phase 结束都 `make compiler` 并跑一次前面的小测试，避免错误累积。

### Phase 0：骨架与最小可运行程序

**目标**：打通 `--stage codegen`，让最简单的 `fn main() {}` 生成一份结构正确的 `.s`。

要做的：

1. 新建 `rx/backend/{AsmWriter, Rv32Codegen}.kt`；
2. `Main.kt` 接入 `--stage codegen -o <file.s>`；
3. `AsmWriter` 提供 `label()`、`ins()`、`directive()`、`comment()` 之类的小方法；
4. `Rv32Codegen.emit()`：
   - 输出 `.text` 和 `.globl main`；
   - 对每个 `definition`：输出函数标签、最小 prologue（`sp` 减 16、保存 `ra`）、
     `entry` 块标签、`ret` 终结指令（支持 `IrRet(null)` 和 `IrRet(IrIntConst)`）、
     最小 `call`（无参数、void 返回，用于 `main` 调 `rx$main`）、epilogue；
   - 跳过 `declarations`。
5. `entryAllocas`、参数、其他指令暂时可以报“尚未支持”（开发期用退出码 3）。

验证：

```rust
fn main() {}
```

`./scripts/rxc --stage codegen -o /tmp/empty.s /tmp/empty.rx` 应生成包含
`rx$main:`、`main:`、`.globl main` 的文件；如果本地有 REIMU，运行后退出码为 0、无输出。

**常见坑**：别忘了 `IrFunction.blocks` 里的 `entry` 块也要输出标签；
`main` 包装函数的 IR 里有 `call void @rx$main()` 和 `ret i32 0`，这两种都要能翻。

### Phase 1：栈帧、标量存取、简单函数调用

**目标**：能打印整数、能调用带参数（≤8 个）的函数、能使用局部变量。

要做的：

1. 实现 3.2 的帧布局：参数槽、每个指令结果槽、alloca 对象区、`ra` 槽、outArea、16 对齐；
2. 实现 `loadSlot`/`storeSlot`/`loadValue`/`storeResult`，**一开始就处理大偏移**；
3. prologue：保存 `ra`、把前 8 个参数从 `a0`~`a7` 存进参数槽、初始化 `entryAllocas`；
4. epilogue：恢复 `ra`、恢复 `sp`、`ret`；
5. 实现指令：`alloca`、标量 `load`/`store`（`lw/sw` + bool 的 `lbu/sb`）、
   `call`（≤8 参数、标量/void 返回值，`a0`~`a7` + `a0`）、`zext`（直接复制）；
6. `IrGlobalString` → `.rodata` + `.asciz`（注意转义 `\`、`"`、`\n`），
   `IrGlobalRef` 作值 → `la`；
7. 终结指令 `IrRet`（带值就放进 `a0`）。

验证（先肉眼检查 `.s`，有 REIMU 就运行）：

```rust
fn main() { println_i32(42); }                          // 输出 42
fn id(x: i32) -> i32 { x }
fn main() { println_i32(id(7)); }                       // 输出 7
fn main() { let x = 1; let y = x; println_i32(y); }    // 输出 1
fn main() { println_i32(true as i32); }                 // 输出 1
```

**常见坑**：

- 不要给 `printf`/`scanf` 等声明生成标签和函数体；
- `bool` 的 `store` 必须用 `sb`（1 字节），`load` 用 `lbu`；
- `printf` 调用会改掉 `t0`~`t6`，不要把值留在寄存器里跨调用；
- `.asciz` 里的换行要写成 `\n` 两个字符，不能真的换行。

### Phase 2：标量运算、比较、转换

**目标**：把 3.5 里的算术/逻辑/比较表全部实现。

要做的：

1. 二元运算：`add/sub/mul/sdiv/udiv/srem/urem/and/or/xor/shl/lshr/ashr`；
2. `icmp` 的十个条件（`eq/ne/slt/ult/sle/ule/sgt/ugt/sge/uge`）；
3. `select`（本地两个标签 + `bnez`/`j`）；
4. 检查 `zext` 仍然是复制即可；
5. 加一个小工具：`loadValue` 读取两个操作数到 `t0/t1`，结果统一从 `t2` 写回。

验证：

```rust
fn main() {
    println_i32(1 + 2 * 3);          // 7
    println_i32(10 / 3);             // 3
    println_i32(-7 % 2);             // -1
    let b = 3 < 5;
    println_i32(b as i32);           // 1
}
```

再用 `u32` 试一下无符号除法和比较（`u32` 常量/转换注意语法，可参考官方 codegen 语料里的写法）。

**常见坑**：

- `icmp` 的“大于”不要写反：`sgt` 是 `slt t2, t1, t0`（右 < 左）；
- `sle/ule/sge/uge` 用 `slt/sltu` 取反时别忘了 `xori t2, t2, 1`；
- IR 的 op 已经区分好有符号/无符号（`sdiv`/`udiv`、`ashr`/`lshr`），照着映射即可；
- 所有常数都用 `li` 装进寄存器，不要试图塞进 `addi`（范围可能不够）。

### Phase 3：控制流与标签

**目标**：`if`、`while`、`loop`、`break`、`continue`、`&&`、`||` 全部能用。

要做的：

1. 输出所有 `fn.blocks` 的标签（用函数名做前缀，保证全局唯一）；
2. 终结指令：`IrBr` → `j`；`IrCondBr` → **跳板模板**；`IrRet`；`IrUnreachable`；
3. 确认 `select` 和跳板用的临时标签不重名（每个函数一个计数器）；
4. 注意：**不需要为 if/while 写任何特殊代码**——IR lowering 已经把控制流拆成
   基本块 + 条件跳转 + 结果槽，后端只认识 `br/condBr` 就够了。

验证：

```rust
fn main() {
    let mut i = 0;
    let mut s = 0;
    while i < 5 {
        s += i;
        i += 1;
    }
    println_i32(s);                  // 10
    let x = loop { break 9; };
    println_i32(x);                  // 9
}
```

以及带副作用的 `&&`/`||`（确认短路没有变成两边都算）：

```rust
fn noisy(v: i32) -> bool { println_i32(v); v > 0 }
fn main() {
    if false && noisy(1) {}          // 不应打印 1
    if true || noisy(2) {}           // 不应打印 2
}
```

**常见坑**：

- 直接写 `bnez t0, 很远的块` 会超出 ±4 KiB；用 `beqz` 跳本地跳板再 `j`；
- 条件跳转不要跳反（`beqz` 跳假分支，真正目标用 `j`）；
- `IrUnreachable` 所在块也要有标签（自跳转用）；
- 每个 `IrCondBr`/`select` 生成的临时标签都不能重名。

### Phase 4：地址计算（GEP）与结构体/数组字段访问

**目标**：结构体字段、数组下标、Vec 头部字段、`.len()`、引用/Box 解引用都能正确读写。

要做的：

1. 在 `Layout.kt` 实现 `sizeOf` / `alignOf` / 字段偏移查询；
2. 实现 `gep` 的两种形态（3.5 节）：

   - 3 操作数 `[base, 0, index]`：`StructType` 查 `layout.fields[index].offset`；
     `VecType` 是 `index * 4`；`ArrayType` 是 `index * sizeOf(element)`；
   - 2 操作数 `[base, index]`：`index * sizeOf(type)`；

3. 常量 index 直接在编译期算成字节偏移；变量 index 用 `mul`（元素大小是 1 就省掉）；
4. 常量偏移超出 12 位时用 `li t2, 偏移; add t0, t0, t2`。

验证：

```rust
use rx::core::*;
struct P { a: bool, b: i32 }
fn main() {
    let mut p = P { a: true, b: 7 };
    p.b = 9;
    println_i32(p.b);                // 9
    println_i32(p.a as i32);         // 1
    let mut a = [0; 3];
    a[2] = 5;
    println_i32(a[2]);               // 5
}
```

Vec 版本（确认 `Vec::<i32>::new()` 写法）：

```rust
use rx::core::*;
fn main() {
    let mut v = Vec::<i32>::new();
    v.push(4);
    v.push(5);
    println_i32(v[1]);               // 5
    println_i32(v.len() as i32);     // 2
}
```

**常见坑**：

- 结构体字段偏移必须用 `layout.fields[i].offset`（中间有 padding）；
- `[T; N]` 的步长是 `sizeOf(T)`（含 padding），不是“字段和”；
- bool 字段可能只相隔 1 字节，读用 `lbu`、写用 `sb`；
- `gep` 的 `base` 是“指向对象的指针”，不是对象本身，别少 `lw` 一次；
- 数组 GEP 的第一个下标固定是 0（这是 `IrBuilder` 的写法），真正的下标是 `operands[2]`。

### Phase 5：聚合值与整块拷贝

**目标**：结构体/数组赋值、按值传参、`Box`、`Vec` 的 push/remove/clone/eq 都能跑。

要做的：

1. 落实 3.1 的聚合约定：

   - 聚合类型的 `IrTemp` 槽永远只有 4 字节，放的是地址；
   - 聚合 `load` = 把源地址抄进结果槽；
   - 聚合 `store` = `memcpy(dst, src, sizeOf(T))`，`sizeOf(T) == 0` 时跳过；
2. `alloca` 聚合对象区按 `sizeOf(T)` 分配（`Vec` 是 12，数组是 `N * sizeOf(T)`）；
3. 再次确认：`sret` 只是一个普通的最后一个指针参数，后端不需要特殊处理；
4. 跑 Vec/Box/derive 的官方语料，确认那些辅助函数（`rx$Vec$i32$push`、`rx$Clone$...`、
   `rx$Eq$...`）都只是普通 IR 函数，不需要后端专门认识它们。

验证（有 REIMU 时看输出，没有就对照 `.s` 结构）：

```rust
use rx::core::*;
fn main() {
    let b = Box::<i32>::new(3);
    println_i32(*b);                 // 3
}
```

结构体按值传参 / 返回、数组整体赋值、Vec 的 push/remove/clone、结构体 `==`，
建议直接跑官方对应目录（见 5.1 的过滤命令）。

**常见坑**：

- 零大小数组/空 Vec 的拷贝要跳过（REIMU 的 memcpy 即使 size=0 也会访问指针）；
- `memcpy` 的参数顺序是 `a0=dst, a1=src, a2=size`；
- 不要给聚合临时值按 `sizeOf` 开大槽（否则 16 KiB 数组测试会爆栈），它就是 4 字节地址槽；
- 聚合对象区的偏移可能很大，`alloca` 初始化要用大偏移安全写法；
- `Box::new` 调 `malloc(sizeOf(T))`、`Vec` 增长调 `realloc` 等都在 IR 里写好了，后端只要正常翻译 call。

### Phase 6：长参数列表与完整调用约定

**目标**：超过 8 个参数的函数、递归、嵌套调用、`get_i32`（scanf）全部正确。

要做的：

1. 帧布局时统计本函数所有 `call` 的最大参数个数：
   `outArea = 4 * max(0, maxArgCount - 8)`（放在帧的最底部 `0(sp)` 起）；
2. 调用侧（3.5 的 `call`）：第 9+ 个参数 `storeSlot(t0, 4*(i-8))`，前 8 个进 `a0`~`a7`；
3. 被调侧（prologue）：前 8 个参数从 `a0`~`a7` 存进槽；第 i 个（i ≥ 8）从
   `frameSize + 4*(i-8)(sp)` 读出来再存进槽；
4. 检查调用后 `a0` 接返回值、void 不接；`ra` 被每次 `call` 覆盖没关系（epilogue 会从栈恢复）；
5. 确认 `scanf`（`get_i32`）也走同一套 call：它把变量地址放进 `a1`，写内存后我们 `lw` 回来。

验证：

```rust
use rx::core::*;
fn sum10(a0: i32, a1: i32, a2: i32, a3: i32, a4: i32,
         a5: i32, a6: i32, a7: i32, a8: i32, a9: i32) -> i32 {
    a0 + a1 + a2 + a3 + a4 + a5 + a6 + a7 + a8 + a9
}
fn main() {
    println_i32(sum10(1, 2, 3, 4, 5, 6, 7, 8, 9, 10));   // 55
}
```

输入测试：

```rust
use rx::core::*;
fn main() {
    let x = get_i32();
    println_i32(x + 1);
}
```

输入 `41` 应输出 `42`。官方 `live-state-calls` 目录里有 33 个参数的函数，是这一阶段
最重要的验收。

**常见坑**：

- outArea 必须在帧的最低地址，其他槽从 outArea **之后**开始排，否则会覆盖；
- 被调函数读栈上参数时别忘了加 `frameSize`（因为 prologue 已经减了 sp）；
- 参数下标 8 对应 `0(sp)`（不是 `0` 号参数）；方法调用的 `self` 也算第 0 个参数；
- `sp` 必须在任何 `call` 时 16 对齐（frameSize 取整到 16）。

### Phase 7：全量跑通、接入测试与工程收尾

**目标**：官方 codegen 语料全部通过，能提交评测机。

要做的：

1. 本地构建 + 冒烟：

   ```sh
   make compiler
   ./scripts/rxc --stage ir      -o /tmp/a.ll some.rx    # 确认 IR 没被改坏
   ./scripts/rxc --stage codegen -o /tmp/a.s  some.rx
   ```

2. 把所有 accepted codegen 用例至少做一次“产出非空 `.s`”检查（可以照 `scripts/check_ir.py`
   写一个 `scripts/check_codegen.py`，有 REIMU 时再比对运行输出）；
3. 配置 `config.mk`（本地跑用 `scripts/rxc`，评测机提交用 `dist/rxc.jar`）：

   ```make
   CODEGEN = java -cp 'dist/rxc.jar:dist/lib/*' rx.MainKt --stage codegen {source} -o {output}
   ```

   本地有 REIMU 时再填 `RUN`（参考 README 的模板）：

   ```make
   RUN = xmake run -P vendor/REIMU reimu -f {output},{runtime} -o {stdout} -p {profile} 1>&2
   ```

   一个都不填也可以先做 `rxc` 层的冒烟；`RUN` 由评测机忽略，评测机用自己的 REIMU。
4. 本地跑（需要 REIMU）：

   ```sh
   make test STAGE=codegen FILTER=official:codegen:arrays
   make test STAGE=codegen
   ```

5. 重点观察三个“大”测试：
   - `comprehensive-large-frame`：16 KiB 数组 + 192 个活跃标量 → 测大偏移与长分支；
   - `live-state-calls`：33 参数递归 → 测栈上传参；
   - `comprehensive-owned-tree` / `trait-dispatch-and-reference-equality`：测聚合拷贝、
     Box/Vec、derive 辅助函数。
6. 提交评测机前：`make dist-jar`（当前 `dist/rxc.jar` 是旧的），提交并确认
   `CODEGEN` 已填（`SEMANTIC`/`IR` 保持原样）。

**常见坑**：

- 当前本机没有 xmake/REIMU/clang：先完成能做的部分；有工具后再跑 `make test STAGE=codegen`，
  或者接好 `config.mk` 直接提交 codegen 套件；
- 大帧测试可能让默认 32 KiB 栈不够：本地 REIMU 加 `--stack=1M`；如果评测机也报栈溢出，
  再考虑 Phase 8 的槽复用/精简；
- 改完 Kotlin 代码后 `dist/` 不会自动更新，提交前一定重新 `make dist-jar`。

### Phase 8（可选，做完 Phase 0~7 之后）：性能与寄存器分配

先说明：**优化套件（optimization）在 codegen 正确之后再做**。我们 Phase 0~7 的
“栈槽法”是正确但慢的版本，先拿满功能分，再考虑周期数。

可以按这个顺序优化（每一步都要能跑通回归）：

1. **小清理**：不生成无人使用的结果的 `storeSlot`；常量 `li` 不重复写；
   `gep` 的元素大小是 2 的幂时用 `slli` 代替 `li + mul`；
2. **合并 load/store**：同一块里 `load` 后马上 `store` 到另一个槽的情况，可以少一次中转；
3. **槽位复用**：给临时值做活跃分析（一个值从“定义”到最后一次“使用”之间是活跃的），
   不活跃后槽位可以给别的值用；大帧测试立刻就小了；
4. **寄存器分配**（regalloc）：把热点值放进寄存器，用 `s` 寄存器保存跨调用值
   （注意 ABI：用了 `s` 就必须在 prologue/epilogue 保存恢复）。这一步比较难，建议先把
   简单的线性扫描分配器写出来，不要一上来做图着色；
5. 之后再看冒险/优化套件的周期要求，做窥孔优化或局部公共子表达式消除。

---

## 5. 调试、验证与验收手册

### 5.1 常用命令

```sh
# 编译编译器（修改 src/main/kotlin 后）
make compiler

# 看 IR（输入给 codegen 的东西）
./scripts/rxc --stage ir -o /tmp/a.ll tests/official/codegen/arrays/acc-xxx.rx

# 生成汇编（我们新的阶段）
./scripts/rxc --stage codegen -o /tmp/a.s tests/official/codegen/arrays/acc-xxx.rx

# 把汇编贴进 REIMU 跑（先在本地编译好 REIMU；runtime 可以是空文件）
reimu --file=/tmp/a.s,/tmp/runtime.s --memory=256M --stack=1M --output=/tmp/a.out
# 有输入文件时：--input=/path/test.in
cat /tmp/a.out

# 本地测试单个官方 codegen 目录（需要先配置好 CODEGEN/RUN）
make test STAGE=codegen FILTER=official:codegen:arrays
make test STAGE=codegen VERBOSE=true

# 检查 IR 阶段回归没被弄坏（应该仍为 60/60）
python3 scripts/check_ir.py
```

> 现在这台机器上没有 `xmake`、`reimu`、`clang`，所以 `make test STAGE=codegen` 暂时
> 跑不了；要么按根目录 README 装好 REIMU，要么先把 `config.mk` 接好提交到评测机。
> 本地仍然可以先做 `rxc --stage codegen` 的输出检查和 `check_ir.py` 回归。

### 5.2 出问题时按这个顺序排查

1. **先看 `.s` 结构**：是不是每个函数都有标签/prologue/epilogue？是不是误发射了
   `printf:`、`malloc:` 之类的声明？标签有没有重名？
2. **缩小问题**：把失败的 Rx 程序缩到最小（一个运算、一次调用、一个字段）。改一处
   测一处。
3. **对照 IR**：`--stage ir` 输出 `.ll`，找到对应函数，逐条对照你翻译出的汇编。
4. **按症状查**：
   - 参数传错/返回值不对：检查 `a0`~`a7` 顺序、`sret` 是否是最后一个参数、调用后是否
     忘了从 `a0` 取返回值；
   - 函数调用返回后数据乱了：检查 `ra` 是否在 prologue 保存、是否把值留在 `t`/`a`
     寄存器里跨调用；
   - 输出少 1 字节/相邻字段坏了：是否把 `bool` 用 `sw` 写了 4 字节（应 `sb`）；
   - 结构体字段错位：是否自己算了偏移（应查 `layout.fields[i].offset`）；
   - REIMU 报 immediate out of range / 汇编失败：是否有大偏移没走 `li+add` 或大帧
     没走 `li+sub/add`；
   - REIMU 报 branch out of range：是否所有条件分支都用了跳板；
   - REIMU 报 libc 越界：是否调用了 size=0 的 `memcpy`，或数组下标/GEP 算错；
   - 栈溢出/运行异常：先加 `--stack=1M` 确认是否栈大小问题，再检查帧大小；
   - 输出值差 1 或逻辑反了：比较条件写反、有符号/无符号选错、`beqz`/`bnez` 用错。
5. **写最小复现**：把最小程序留在 `dev/codegen-smoke/`（该目录被 git 忽略）里，
   方便下次回归。

### 5.3 每阶段最小测试速查

| Phase | 测试程序 | 期望输出 |
| --- | --- | --- |
| 0 | `fn main() {}` | 无输出，退出码 0 |
| 1 | `fn main() { println_i32(42); }` | `42` |
| 1 | `fn id(x: i32) -> i32 { x } fn main() { println_i32(id(7)); }` | `7` |
| 2 | `fn main() { println_i32(1 + 2 * 3); }` | `7` |
| 2 | `fn main() { let b = 3 < 5; println_i32(b as i32); }` | `1` |
| 3 | `while` 求 0..4 的和 | `10` |
| 3 | `let x = loop { break 9; }; println_i32(x);` | `9` |
| 4 | 结构体字段 `p.b = 9` 后打印 | `9` |
| 4 | `[0; 3]` 的 `a[2] = 5` 后打印 | `5` |
| 5 | `Box::<i32>::new(3)` 解引用打印 | `3` |
| 5 | `Vec::<i32>::new()` push 4、5 后打印 `v[1]` 和 `len` | `5`、`2` |
| 6 | 10 个参数求和 `1..10` | `55` |
| 6 | `get_i32()` 输入 `41` 后打印 `x + 1` | `42` |
| 7 | 官方 60 个 accepted codegen 用例 | 与 `.out` 完全一致 |

---

## 6. 常见坑清单（写完代码后逐条对照）

1. [ ] 标签全局唯一（函数名前缀），REIMU 没有局部标签。
2. [ ] 只给 `definitions` 生成代码，`declarations` 只作为 `call` 的符号名。
3. [ ] `entryAllocas` 不再出现在 `entry.instructions` 里，别忘了处理它们。
4. [ ] 所有私有槽都是 4 字节；聚合临时值槽放地址，不是整块数据。
5. [ ] `bool` 对象内存读写用 `lbu`/`sb`（1 字节），私有槽用 `lw`/`sw`。
6. [ ] 字段偏移查 `StructLayout`，不要自己算（有 padding）。
7. [ ] 数组/元素指针 GEP 的 `index` 要乘 `sizeOf(element)`（含 padding）。
8. [ ] `lw/sw/addi` 的 12 位立即数限制：大偏移用 `li t6` + `add t6, sp, t6`。
9. [ ] 大帧的 `sp` 调整用 `li` + `sub/add`，不要直接大立即数 `addi`。
10. [ ] 条件分支全部走跳板（±4 KiB 限制）；`j` 的目标用块标签。
11. [ ] `frameSize` 向上取整到 16；任何 `call` 时 `sp` 16 对齐。
12. [ ] `ra` 每个函数都保存/恢复；调用者保存寄存器不跨 `call` 使用。
13. [ ] 第 9+ 个参数放 outArea（`0(sp)` 起）；被调函数读 `frameSize + 4*(i-8)(sp)`。
14. [ ] 聚合 `store` 用 `memcpy(dst, src, size)`，`size == 0` 直接跳过。
15. [ ] 聚合返回值靠最后的 `sret` 指针参数，返回值类型是 void，不用特殊处理。
16. [ ] `ret` 先把返回值放 `a0`，再 `j epilogue`；epilogue 才恢复 `ra` 和 `sp`。
17. [ ] `select` 和跳板的临时标签要有唯一编号。
18. [ ] `.rodata` 字符串转义正确（`\n`、`\"`、`\\`），并用 `.asciz` 补结尾 0。
19. [ ] `.globl main` 必须有；`main` 返回 0 在 `a0`。
20. [ ] 不要用 REIMU 不支持的指令（`ecall`/`ebreak`/CSR/浮点等），不要在标签里用 `-`/`+`。
21. [ ] 大栈帧测试本地跑 REIMU 时加 `--stack=1M`；提交前重新 `make dist-jar`。

---

## 7. 术语小词典

- **codegen（代码生成）**：把中间表示（IR）翻译成目标机器汇编的阶段。
- **IR（中间表示）**：编译器内部的一种简化程序形式，既有类型又接近汇编；我们的 IR 存在 `IrModule` 对象里。
- **RV32IM**：RISC-V 32 位整数基础指令集（I）+ 乘除法扩展（M）。
- **寄存器**：CPU 内部固定数量、有名字的 32 位小格子；RV32 有 32 个（x0~x31）。
- **伪指令**：汇编写法上的简写（`li`/`la`/`call`/`j`/`ret`/`mv` 等），由汇编器展开成真实指令。
- **立即数**：直接编码在指令里的常数（如 `addi sp, sp, -16` 的 `-16`），范围通常 12 位。
- **标签 / label**：汇编里一个地址的名字，跳转指令写标签名；REIMU 没有局部标签。
- **栈 / stack**：从高地址向低地址生长的内存区，用来放函数调用时的临时数据。
- **栈帧 / stack frame**：一次函数调用在栈上占用的那一段，放 `ra`、局部对象、栈槽。
- **`sp` / 栈指针**：指向当前栈帧最低地址的寄存器。
- **`ra` / 返回地址**：`call` 把返回地址存进 `ra`，`ret` 跳到 `ra`。
- **调用约定 / ABI**：函数之间传参、返回值、寄存器保存责任的统一规则；RISC-V 的 32 位版本叫 ILP32。
- **caller-saved / callee-saved**：前者是被调函数可以随便改的寄存器（调用者要自己小心）；后者是被调函数用了必须恢复的寄存器。
- **基本块**：一段顺序执行的指令，开头有标签，结尾是跳转/返回等终结指令。
- **终结指令 / terminator**：`br`/条件跳转/`ret`/`unreachable`，一个块的最后一条。
- **SSA（静态单赋值）**：每个 `%tN` 只被赋值一次；我们不做 `phi`，所有变量都走 `alloca` + `load/store`。
- **`alloca`**：在栈帧上分配一块对象空间（局部变量/临时聚合体的存储）。
- **`load` / `store`**：从内存读/往内存写；标量按宽度，聚合整块拷贝。
- **GEP（getelementptr）**：LLVM 的“算地址”操作，按结构体字段或数组下标算出指针，不访问内存。
- **聚合类型**：结构体、数组、`Vec` 这类由多个部分组成的类型。
- **`sret`**：聚合返回值的隐藏指针参数；被调函数把结果写到这块地址，返回值类型变成 void。
- **spill（溢出）/ 栈槽**：把值放到栈上而不是寄存器；我们故意把所有值都 spill。
- **对齐 / alignment**：数据地址是某个数的倍数；结构体字段之间可能有填充字节（padding）。
- **mangled name（符号修饰名）**：编译器给函数生成的唯一内部名字，如 `rx$Counter$inc`。
- **单态化**：为每种具体元素类型各生成一份函数，如 `rx$Vec$i32$push`；对后端只是普通函数。
- **寄存器分配（regalloc）**：决定哪个值放哪个寄存器、何时复用；我们的 Phase 0~7 完全不做，Phase 8 再说。

---

## 8. 附录：一页速查卡

```text
寄存器分工（我们生成的代码）：
  sp  栈指针，prologue/epilogue 调整，函数内固定
  ra  返回地址，每个函数开头 sw 到帧里，epilogue lw 回来
  t0  操作数 1 / 调用时的临时值
  t1  操作数 2 / 指针
  t2  运算结果
  t6  地址计算临时工（大偏移、大帧）
  a0..a7  调用参数；a0 也是返回值
  不使用 s0..s11；不依赖 a/t 跨调用保持

函数模板：
  fn:
      # sp -= frameSize（大帧用 li+sub）
      # storeSlot(ra, raOff)
      # 参数 a0..a7 存槽；i>=8 从 frameSize+4*(i-8)(sp) 读
      # 每个 alloca：地址 = sp + 对象偏移，写进结果槽
  fn$cg$entry:           # 第一个块
      ...
      j / 跳板 / j fn$cg$epilogue
  fn$cg$<其他块>:
      ...
  fn$cg$epilogue:
      # loadSlot(ra, raOff)
      # sp += frameSize
      ret

栈帧（低 → 高）：
  sp+0 ...            outArea（给被调函数第 9+ 个参数）
  ...                 ra
  ...                 每个参数 4 字节槽
  ...                 每条有结果指令 4 字节槽（聚合值 = 地址）
  ...                 每个 alloca 的对象区（sizeOf(T) 字节）
  sp+frameSize ...    调用者传来的第 9+ 个参数
  frameSize 向上取整到 16

IR → 汇编：
  load i32/ptr : lw      load bool : lbu      store i32/ptr : sw   store bool : sb
  load 聚合    : 结果槽 = 源地址              store 聚合 : memcpy(dst, src, size)
  add/sub/mul/and/or/xor/sll/srl/sra : 同名指令（div/divu/rem/remu 对应 sdiv/udiv/srem/urem）
  icmp eq/ne   : xor + seqz/snez             icmp slt/ult : slt/sltu
  icmp sgt/ugt : slt/sltu t2,t1,t0           icmp sle/sge/ule/uge : 对应 lt/le + xori 1
  zext         : 直接复制（bool 已是 0/1）
  select       : bnez + 两个本地标签
  gep          : base + 偏移（struct: 查 layout；array/Vec/elem: index * sizeOf）
  call         : a0..a7 + outArea 0(sp)..，call 符号，结果 a0
  condBr       : beqz t0, 本地跳板; j true; 跳板: j false
  ret          : 值 -> a0; j fn$cg$epilogue
  unreachable  : j 当前块标签（死循环）

三条铁律：
  立即数只保证 12 位  → 大偏移/大帧用 li + add/sub
  条件分支 ±4KiB      → 一律用跳板 + j
  call 时 sp 16 对齐  → frameSize 取整到 16
```

（完）
