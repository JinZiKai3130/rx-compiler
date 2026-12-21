# AI_CHAT_9 —— IR 阶段（`--stage ir`）实现对话记录

- 导出日期：2026-12-14
- 仓库：`/home/kai/ACM_class_project/rx-compiler`
- 范围：2026-12-04 → 2026-12-10（Phase 0 地基 → Phase 6 语料与边界）
- 内容：按时间顺序导出本会话中「你」与「Copilot」的对话文本。
- 说明：工具调用过程、终端中间输出与检索结果未逐条收录；代码、命令、配置与验证数据按对话原文保留。
  "Try Again" 等重试指令、重复发送的同一条消息未单独成节。
- 排版：为与导出文档自身的章节号区分，正文里的标题已整体下沉两级。

---

## 1. 2026-12-04 — 请你写把设计写进文档

**你**

> 请你写把设计写进文档

**Copilot**

已把设计写入 `docs/ir-design.md`（新建文件，尚未提交）。

文档包含：

- IR 阶段输出 `.ll` 的契约与评测流程；
- 总体架构、模块分层、`SemanticModel` 交接 API；
- 四个 lowering 入口：`lowerScalar` / `lowerInto` / `lowerPlace` / `lowerDiscard`；
- 已冻结的 ABI 决定：`bool=i1`、`Vec={ptr,len,cap}` 内联布局、聚合按指针传参、聚合返回用 `sret`、`printf/scanf`、`main` wrapper；
- IR 数据结构、Builder、Printer 的职责；
- Phase 0–6 的具体工作、验收用例和注意事项；
- 本地测试/调试闭环、风险与未决问题；
- 文件拆分方案，保证每个代码文件控制在 300 行以内。

没有修改任何源码。下一步建议按文档的 **Phase 0** 开始：先建 `rx/ir` 数据结构和 `IrPrinter`，打通 `--stage ir`，让 `fn main() {}` 生成可被 `llvm-as`/clang 接受的 `.ll`。需要我现在开始实现 Phase 0 吗？

---

## 2. 2026-12-04 — 现在开始phase 0吧，然后为我讲讲这这些代码每一段在做什么

**你**

> 现在开始phase 0吧，然后为我讲讲这这些代码每一段在做什么

**Copilot**

Phase 1a 已完成，本次新增代码约 160 行，控制在 300 行以内。

#### 完成内容

这次实现的是“标量 + 局部变量 + 输出”这一块：

- 整数字面量、bool 字面量、`()`
- `let` 局部变量：entry 里 `alloca`，初始化时 `store`
- 路径：局部变量 `load`、常量直接内联
- 一元 `-x`、`!x`
- 二元算术、位运算、移位、比较
- `print_i32` / `println_i32` → `printf`
- 每个函数自动生成 `main` 包装器

还没做：

- 函数参数、用户函数调用
- `get_i32` / `scanf`
- 赋值 `x = ...` / 复合赋值
- `as` 转换
- `return`
- `&&` / `||`（它们要短路，属于 Phase 2）

#### 改动位置

##### `rx/ir/Ir.kt`

补了 Phase 1 需要的基础设施：

- `IrGlobalString`：格式串全局常量，例如 `@rx$fmt$int = private unnamed_addr constant [3 x i8] c"%d\00"`
- `IrFunction.vararg`：支持 `declare i32 @printf(ptr, ...)`
- `IrBuilder` 新增：
  - `alloca(type, align)`
  - `load(type, ptr)` / `store(type, value, ptr)`
  - `binary(op, type, left, right)`
  - `call(callee, args, ret, attrs)`
- `IrPrinter` 新增：
  - 打印全局格式串
  - 打印可变参数函数声明
  - 打印带函数签名的 `call`，例如 `call i32 (ptr, ...) @printf(...)`
  - `alloca` 的 `, align 4` 格式

##### `rx/lower/IrLowering.kt`

现在分成两层：

- `IrLowering`：模块级入口，添加 `printf` 声明和格式串，遍历函数，生成 `main` 包装器。
- `ScalarLowering`：单个函数的 lowering：
  - 为所有标量局部变量分配 entry alloca
  - 处理 `let` / 表达式语句
  - 分派字面量、路径、一元、二元、调用
  - 根据操作数类型选择 `sdiv/udiv`、`ashr/lshr`、`icmp slt/ult` 等
  - 移位先 `and 31`

#### 验证结果

测试程序：

```rust
fn main() {
    let x = 1 + 2 * 3;
    println_i32(x);
}
```

生成的 IR：

```llvm
@rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"
declare i32 @printf(ptr, ...)

define void @rx$main() {
entry:
  %t0 = alloca i32, align 4
  %t1 = mul i32 2, 3
  %t2 = add i32 1, %t1
  store i32 %t2, ptr %t0
  %t3 = load i32, ptr %t0
  %t4 = call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %t3)
  ret void
}
```

验证：

```sh
make compiler                 # 通过
./scripts/rxc --stage ir -o /tmp/phase1a.ll /tmp/phase1a.rx
llvm-as /tmp/phase1a.ll -o /tmp/phase1a.bc
echo $?                       # 0
```

还测了：

- 算术、位运算、移位、比较、bool 局部变量；
- 常量 `const N: i32 = 7` 直接内联成 `i32 7`；
- `true && false` 正确返回退出码 `3`，提示短路尚未实现。

目前只验证到 LLVM IR 的语法和 verifier；还没有用 REIMU 跑实际输出，因为 `clang-22` 和 REIMU 还没装。

#### 去掉的防御性代码

这次删掉了：

- `if (model.entry == null) throw ...`：accepted program 一定有 main；
- `info.signature ?: throw ...`：直接 `info.signature!!`，语义阶段保证非空；
- “非空函数体不支持”的整段检查：现在已经能 lower 函数体；
- 一些重复的空值判断，改为信任 `SemanticModel` 的不变式。

保留的 `IrUnsupported` 只用于真正的“功能还没实现”，例如 `&&`、函数参数、引用等，这样退出码 `3` 仍然能当待办清单用。

#### 下一轮建议

Phase 1b 建议按这个顺序：

1. 函数参数与用户函数调用（先标量，支持递归）；
2. `get_i32` / `scanf`；
3. `return`；
4. 赋值与复合赋值；
5. `as` 转换。

完成后再进入 Phase 2 的 `if / while / loop / && / ||`。

---

## 3. 2026-12-05 — 请你先给我解释一下这个IrFunction 中的vararg是做什么的，…

**你**

> 请你先给我解释一下这个IrFunction 中的vararg是做什么的，这个Global String为什么要有这个东西？

**Copilot**

这两个东西都是为了支持 `printf` / `scanf` 这种 C 风格外部函数，Rx 自己的函数其实用不到。

#### 1. `IrFunction.vararg` 是做什么的

它对应 C 里的 `...`：

```c
int printf(const char *format, ...);
```

LLVM IR 里的声明是：

```llvm
declare i32 @printf(ptr, ...)
```

这里的 `...` 不是某个具体参数，而是“后面还可以跟任意多个参数”。所以不能把它塞进 `params: List<IrParam>` 里——`IrParam` 表示“一个有名字、有类型的固定参数”，而 `...` 没有名字也没有固定类型。

于是用一个布尔标记表示：

```kotlin
class IrFunction(
    val name: String,
    val returnType: Type?,
    val params: List<IrParam> = emptyList(),
    val isDefinition: Boolean = true,
    val vararg: Boolean = false,
)
```

我们当前只对 `printf` 这样用：

```kotlin
IrFunction(
    RuntimeNames.PRINTF,          // "printf"
    I32Type,                      // 返回 i32
    listOf(IrParam("", PTR)),     // 第一个固定参数：ptr
    isDefinition = false,
    vararg = true,
)
```

`IrPrinter` 打印参数时：

```kotlin
return if (!fn.vararg) base
       else if (base.isEmpty()) "..."
       else "$base, ..."
```

所以得到：

```llvm
declare i32 @printf(ptr, ...)
```

如果是普通 Rx 函数：

```rust
fn add(a: i32, b: i32) -> i32 { ... }
```

`vararg = false`，打印成：

```llvm
define i32 @rx$add(i32 %a, i32 %b) { ... }
```

##### 为什么调用时还要写 `(ptr, ...)`

LLVM 对可变参数函数的调用要求写出完整函数类型：

```llvm
call i32 (ptr, ...) @printf(ptr @rx$fmt$int, i32 %x)
```

所以 `IrInstr.attrs` 里会放 `"i32 (ptr, ...)"`，`IrPrinter.call` 用它打印调用签名。普通函数调用不需要这个，直接：

```llvm
call i32 @rx$add(i32 1, i32 2)
```

一句话：**`vararg` 只是“这个函数声明末尾有 `...`”的标记，专门给 `printf`/`scanf` 用。**

---

#### 2. `IrGlobalString` 为什么要有

因为 LLVM IR **不能把字符串字面量直接写在 `call` 的参数位置**。

C 里写：

```c
printf("%d\n", x);
```

字符串 `"%d\n"` 实际上放在只读数据段（`.rodata`）里，`printf` 拿到的是它的地址。

LLVM IR 也一样，必须先声明一个全局常量：

```llvm
@rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"
```

然后在调用时传地址：

```llvm
%t = call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %x)
```

`IrGlobalString` 就是用来在内存里表示这条全局常量的：

```kotlin
data class IrGlobalString(
    val name: String,    // @rx$fmt$intln
    val value: String,   // Kotlin 字符串："%d\n"
)
```

`IrPrinter.global` 负责把它变成 LLVM 文本：

- `\n` 转义成 `\0A`
- 末尾补 `\00`（C 字符串的 NUL 结尾）
- 长度是字节数：`%d\n` 是 3 个字符，加上 `\00` 是 4，所以是 `[4 x i8]`
- `private`：只在本模块可见
- `constant`：只读
- `unnamed_addr`：地址本身不重要，方便优化器合并相同的字符串

如果不用 `IrGlobalString`，我们就只能在 printer 里硬编码这些字符串，或者把 `.ll` 文本拆得七零八落；有了它，模块构建阶段就能像普通全局符号一样登记格式串，printer 统一输出。

##### 为什么不能直接写 `printf("%d\n", x)`

LLVM 的操作数只能是：

- SSA 值（`%t0`）
- 常量（`i32 42`、`i1 true`）
- 全局符号（`@foo`）
- `null` / `undef`

字符串是聚合类型 `[N x i8]`，不能作为一个“立即数”塞进 `call`。所以必须：

1. 建一个全局常量 `@rx$fmt$intln`；
2. 把它的地址 `ptr @rx$fmt$intln` 传给 `printf`。

这就是 `IrGlobalString` 存在的原因。

---

#### 3. 两者在我们代码里的关系

当前 `IrLowering.lower()` 里：

```kotlin
module.globals += IrGlobalString(FMT_INT, RuntimeNames.PRINT_I32_FORMAT)
module.globals += IrGlobalString(FMT_INTLN, RuntimeNames.PRINTLN_I32_FORMAT)

module.declarations += IrFunction(
    RuntimeNames.PRINTF,
    I32Type,
    listOf(IrParam("", PTR)),
    isDefinition = false,
    vararg = true,
)
```

- **全局字符串**：提供 `%d` / `%d\n` 在内存里的地址；
- **可变参数声明**：告诉 LLVM `printf` 的签名是 `i32 (ptr, ...)`；
- 调用时：`printf` 的第一个固定参数是格式串地址，后面的 `i32` 是可变参数。

所以最终才会生成：

```llvm
@rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"
declare i32 @printf(ptr, ...)

%t = call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %x)
```

这三行分别对应：数据、声明、调用。

> 小限制：当前 `IrGlobalString` 用 `value.length + 1` 算长度，只有格式串这种 ASCII 字符串是安全的；以后如果要支持任意字符串常量，要按 UTF-8 字节数计算。

---

## 4. 2026-12-05 — 请你直接这样吧，总体给我讲一下你是如何处理这个输出结构的？

**你**

> 请你直接这样吧，总体给我讲一下你是如何处理这个输出结构的？

**Copilot**

一句话总结：

> **lowering 只负责“建 IR 树”，`IrPrinter` 负责把树一次性压平成 `.ll` 文本；中间任何地方都不拼最终字符串。**

这样结构清楚，也方便以后换后端或加优化。

---

#### 1. 输出的五层结构

```text
IrModule                  整个 .ll 文件
 ├─ globals               全局常量（格式串）
 ├─ declarations          外部函数声明（printf）
 └─ definitions           源码里的函数
      └─ IrFunction       一个函数
           ├─ params      参数
           └─ blocks      基本块
                └─ IrBlock
                     ├─ entryAllocas   入口块的 alloca
                     ├─ instructions   普通指令
                     └─ terminator     结尾（ret/br/...）

IrInstr                    一条指令
 └─ operands: List<IrValue> 操作数
      ├─ IrTemp             %t0
      ├─ IrGlobalRef        @rx$main / @rx$fmt$int
      ├─ IrIntConst         i32 42
      ├─ IrBoolConst        i1 true
      ├─ IrNull             null
      └─ IrUndef            undef
```

对应到 `.ll`：

| IR 类 | `.ll` 里的东西 |
| --- | --- |
| `IrModule` | 整个文件 |
| `IrFunction` | `define ... { ... }` / `declare ...` |
| `IrBlock` | `entry:` 这样的标签和它下面的指令 |
| `IrInstr` | `%t0 = add i32 1, 2` |
| `IrValue` | `%t0`、`i32 42`、`@printf` |

---

#### 2. 模块级：先打印什么，后打印什么

`IrPrinter.print(module)` 的顺序是固定的：

```text
target datalayout / target triple
全局常量（格式串）
外部函数声明（printf）
源码函数定义
main 包装器
```

实际输出：

```llvm
target datalayout = "..."
target triple = "riscv32-unknown-none-elf"

@rx$fmt$int   = private unnamed_addr constant [3 x i8] c"%d\00"
@rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"

declare i32 @printf(ptr, ...)

define void @rx$main() { ... }
define i32 @main() { ... }
```

为什么这样排：

- target 必须在最前面；
- 全局格式串要在使用它的函数之前出现；
- `printf` 是外部函数，只 `declare`；
- 源码函数只 `define`，**不能既 declare 又 define**，否则 `llvm-as` 会报 `invalid redefinition`；
- `main` 包装器最后生成，逻辑上它是“机器入口”。

---

#### 3. 函数级：基本块和 entry alloca

一个函数打印成：

```llvm
define <返回类型> @<名字>(<参数>) {
entry:
  <entryAllocas>
  <instructions>
  <terminator>
}
```

例如：

```llvm
define void @rx$main() {
entry:
  %t0 = alloca i32, align 4
  %t1 = mul i32 2, 3
  %t2 = add i32 1, %t1
  store i32 %t2, ptr %t0
  %t3 = load i32, ptr %t0
  %t4 = call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %t3)
  ret void
}
```

关键点：

- **所有局部变量的 `alloca` 都集中在 `entry` 最前面**，由 `IrFunction.entryAllocas` 保存；
- 普通指令按 lowering 顺序放进 `IrBlock.instructions`；
- 每个块最后必须有 `terminator`，目前主要是 `ret`，Phase 2 会加 `br` / `condBr`；
- 当前只有 `entry` 一个块；以后 `if/while` 会生成多个块，printer 会按 `fn.blocks` 顺序逐个打印。

---

#### 4. 指令级：类型只写在该写的地方

LLVM 的语法不是“每个操作数都带类型”，所以 printer 里有两个函数：

- `operand(v)`：打印**带类型**的操作数，例如 `i32 %x`、`ptr %p`；
- `bare(v)`：只打印名字/值，例如 `%x`、`42`。

对应关系：

```llvm
ret i32 0                         ; ret 的操作数带类型
%t0 = add i32 %a, %b              ; 类型只写一次，操作数不带
store i32 %v, ptr %p              ; 值带类型，指针自己带 ptr
%t1 = load i32, ptr %p            ; load 的结果类型 + 指针操作数
%t2 = call i32 @f(i32 1)          ; 调用返回类型 + 参数类型
```

`IrInstr` 本身只保存：

```kotlin
op, result, type, operands, attrs
```

具体怎么排版，由 `IrPrinter.instr` 的 `when` 决定：

- `alloca`：`%t = alloca i32, align 4`
- `load`：`%t = load i32, ptr %p`
- `store`：`store i32 %v, ptr %p`
- `call`：普通调用 / 可变参数调用
- 其他：`%t = op type operands`，例如 `add`、`icmp`、`and`

---

#### 5. 以 `printf` 为例，三层怎么接起来

`printf` 不是 Rx 自带函数，而是外部 C 函数，所以它同时需要三样东西：

##### 第一层：数据

格式串必须放在全局常量里：

```llvm
@rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"
```

对应 `IrGlobalString`。

##### 第二层：声明

告诉 LLVM 这个函数的签名是“一个 `ptr`，后面可变参数”：

```llvm
declare i32 @printf(ptr, ...)
```

对应：

```kotlin
IrFunction(
    RuntimeNames.PRINTF,
    I32Type,
    listOf(IrParam("", PTR)),
    isDefinition = false,
    vararg = true,
)
```

##### 第三层：调用

调用时要写完整函数类型：

```llvm
%t4 = call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %t3)
```

对应：

```kotlin
IrInstr(
    op = "call",
    result = temp,
    type = I32Type,
    operands = listOf(IrGlobalRef("printf"), IrGlobalRef(fmt, PTR), value),
    attrs = listOf("i32 (ptr, ...)"),
)
```

所以 `vararg` 和 `IrGlobalString` 不是孤立的东西，它们分别负责“声明”和“数据”，最后在 `call` 指令里汇合。

---

#### 6. 为什么这样设计

| 做法 | 好处 |
| --- | --- |
| 先建 IR 树，再统一打印 | lowering 不关心空格、换行、逗号，逻辑更干净 |
| `operand` / `bare` 分开 | 避免类型重复或漏写 |
| `entryAllocas` 单独存 | 保证所有 `alloca` 在入口块，循环里不会反复占栈 |
| 外部函数只 `declare` | 避免 `llvm-as` 的 `invalid redefinition` |
| 全局格式串单独建模 | 字符串有确定的 `.rodata` 形式，便于以后复用/去重 |
| 输出顺序固定 | 同一份语义模型得到同一份 `.ll`，方便 diff 和回归测试 |

---

#### 7. 当前边界

现在的输出结构还是 Phase 1a 的最小版本：

- 只有 `entry` 一个基本块；
- 只有标量局部变量；
- 只有 `printf` 声明，没有 `scanf` / `malloc`；
- `printf` 的返回值临时值暂时没用，但仍是合法的 `%t = call i32 ...`；
- 还没有类型定义（struct/Vec），它们会在 Phase 3/5 加进 `IrModule` 的顶部；
- `if/while` 的多基本块结构会在 Phase 2 接上，printer 已经支持 `br` / `condBr`。

整体原则不变：**lowering 只填树，printer 只压平，`llvm-as` 负责验收。**

---

## 5. 2026-12-05 — 不不不，我都意思是请你给我解释一下你是如何处理print相关的指令的，刚…

**你**

> 不不不，我都意思是请你给我解释一下你是如何处理print相关的指令的，刚刚给我解释的哪些为什么要生成一个global string我没太明白

**Copilot**

换个角度，从最简单的这一行开始看：

```rust
println_i32(x);
```

#### 1. Rx 里没有 `println_i32` 这个 LLVM 函数

`println_i32` 是 Rx 的内建函数。到了 IR 阶段，我们不自己实现它，而是映射到 REIMU/C 运行时提供的 `printf`：

```c
printf("%d\n", x);
```

所以 lowering 要做的事是：

```text
println_i32(x)
  → 准备格式串 "%d\n"
  → 调用 printf(格式串地址, x)
```

难点就在“格式串地址”这五个字。

---

#### 2. LLVM 里的 `printf` 长什么样

先声明：

```llvm
declare i32 @printf(ptr, ...)
```

意思是：

- 返回 `i32`；
- 第一个参数是 `ptr`，指向格式串；
- 后面的 `...` 是可变参数，可以有任意多个。

调用：

```llvm
%t = call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %x)
```

这里有两个关键点：

1. `printf` 的第一个参数不是字符串本身，而是**字符串的地址**；
2. 这个地址必须指向一块真实存在的内存，里面按顺序放着 `%`、`d`、换行、`\0`。

---

#### 3. 为什么必须生成一个 global string

因为 LLVM IR **没有“字符串立即数”这种操作数**。

C 里可以写：

```c
printf("%d\n", x);
```

但 C 编译器背地里也会把 `"%d\n"` 放进只读数据段（`.rodata`），然后传它的地址给 `printf`。LLVM IR 只是把这个过程显式化了：

```llvm
@rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"
```

这条语句的意思是：

> 在全局数据里放 4 个字节，名字叫 `@rx$fmt$intln`。

内存里大概是这样：

```text
地址:        +0    +1    +2    +3
内容:        '%'   'd'   '\n'  '\0'
```

`printf` 拿到的是 `@rx$fmt$intln` 这个地址，也就是第一个字节 `'%'` 的地址。它从那里开始读：

1. 读到 `%`，知道后面要格式化一个值；
2. 读到 `d`，知道按十进制整数打印；
3. 读到 `\n`，输出换行；
4. 读到 `\0`，知道字符串结束了，停止。

如果没有 `\0`，`printf` 会继续往后读，直到撞到别的内存，输出就会乱掉。所以 `\00` 不是可选的。

##### 为什么是 `\0A` 而不是 `\n`

LLVM 的 `c"..."` 字符串语法里，换行要写成十六进制字节 `\0A`（0x0A），不能直接写 C 的 `\n`。所以：

```text
Kotlin 字符串 "%d\n"
  → LLVM 字节串 c"%d\0A\00"
  → 数组长度 4
```

如果只是 `print_i32`，没有换行：

```llvm
@rx$fmt$int = private unnamed_addr constant [3 x i8] c"%d\00"
```

长度是 3：`%`、`d`、`\0`。

---

#### 4. 我们代码里的分工

##### 第一层：数据 —— `IrGlobalString`

```kotlin
data class IrGlobalString(
    val name: String,    // "rx$fmt$intln"
    val value: String,   // "%d\n"
)
```

它只表示“模块里要有一条全局常量”。`IrPrinter.global` 负责：

- 补 `\00`；
- 把 `\n` 转成 `\0A`；
- 算数组长度；
- 打印成 `@name = private unnamed_addr constant [N x i8] c"..."`。

##### 第二层：声明 —— `IrFunction.vararg`

```kotlin
IrFunction(
    RuntimeNames.PRINTF,       // "printf"
    I32Type,                   // 返回 i32
    listOf(IrParam("", PTR)),  // 第一个参数 ptr
    isDefinition = false,
    vararg = true,             // 后面还有 ...
)
```

打印成：

```llvm
declare i32 @printf(ptr, ...)
```

##### 第三层：调用 —— `IrInstr("call", ...)`

在 `ScalarLowering.printf` 里：

```kotlin
builder.call(
    IrGlobalRef(RuntimeNames.PRINTF),
    listOf(
        IrGlobalRef(format, PTR),  // 格式串地址
        value,                     // 要打印的 i32
    ),
    I32Type,
    listOf("i32 (ptr, ...)"),
)
```

这里有两个 `IrGlobalRef`，但角色不同：

- `IrGlobalRef("printf")`：**被调用的函数**，打印成 `@printf`；
- `IrGlobalRef("rx$fmt$intln", PTR)`：**参数里的全局变量**，打印成 `ptr @rx$fmt$intln`。

为什么第二个要带 `PTR` 类型？因为它在实参位置，LLVM 需要知道这是一个 `ptr`。如果类型为空，printer 只会打印 `@rx$fmt$intln`，那就不符合 `printf` 的第一个参数类型了。

---

#### 5. 最终输出逐行看

以 `println_i32(x)` 为例，最终是：

```llvm
; 1. 格式串数据
@rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"

; 2. 外部函数声明
declare i32 @printf(ptr, ...)

; 3. 调用
%t = call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %x)
```

对应关系：

```text
Rx 源码:       println_i32(x)
                    │
                    ▼
格式串数据:    "%d\n"  →  @rx$fmt$intln
函数声明:      printf  →  i32 (ptr, ...)
调用:          printf(格式串地址, x)
```

所以 `IrGlobalString` 不是“为了好看”，而是因为：

> `printf` 需要一个指向真实内存的 `ptr`，而 LLVM 不允许把字符串直接写在 `call` 的参数位置。

---

#### 6. 几个常见疑问

**问：为什么不用局部变量 `alloca` 存格式串？**

可以，但没必要。格式串是编译期就确定的只读数据，放全局常量里更符合 C 的做法，也不需要每次调用都执行 `store`。

**问：为什么 `printf` 的返回值 `%t` 从来不用？**

`printf` 返回打印了多少个字符。我们不关心它，但 LLVM 的 `call` 仍然有 `i32` 返回值；保留一个临时值不影响合法性。以后也可以打印成不带结果的形式。

**问：`get_i32` 也这样吗？**

是的。`get_i32` 会映射到 `scanf`：

```llvm
declare i32 @scanf(ptr, ...)

%slot = alloca i32, align 4
call i32 (ptr, ...) @scanf(ptr @rx$fmt$scan, ptr %slot)
%value = load i32, ptr %slot
```

同样需要 `%d\0` 格式串，同样要传地址，只是这次传的是“往哪里写”的地址。`get_i32` 我们下一轮再实现。

---

一句话总结：

> `println_i32` 最终调用的是 C 的 `printf`；`printf` 要的是“格式串的地址”，不是字符串本身。LLVM 没有字符串立即数，所以我们必须先造一个全局字节数组 `@rx$fmt$intln`，再把它的 `ptr` 传进去。

---

## 6. 2026-12-05 — 这个给我们提供的c的printf在这个项目的哪里，然后这个是否涉及到多文…

**你**

> 这个给我们提供的c的printf在这个项目的哪里，然后这个是否涉及到多文件的协作，如果涉及了，请问这体现在哪里，如果没有，那么当前的LLVM IR是如何和提供的printf联系的？

**Copilot**

结论先说：

> **`printf` 的实现不在我们的编译器里，也不在生成的 `.ll` 里。**
> 我们的 `.ll` 只有一条“外部声明”；真正的实现是 REIMU 模拟器自带的 libc。
> 多文件协作是有的，但不是“源码 include”，而是**符号级链接**：`program.s` 里留下一个未定义的 `printf` 符号，REIMU 在加载时用内置 libc 符号表把它解析掉。

---

#### 1. 我们的 `.ll` 里只有“声明”

我们生成的是：

```llvm
declare i32 @printf(ptr, ...)
```

`declare` 的意思是：

> 这个函数存在，签名是这样，但它的代码不在当前文件里。

这和 C 里写：

```c
int printf(const char *format, ...);
```

然后调用 `printf` 是一回事。C 编译器也不会把 `printf` 的代码编进你的 `.o`，它只留下一个未定义符号，等链接器去 libc 里找。

所以 `llvm-as` 只检查“声明和调用写得对不对”，不要求 `printf` 有函数体。`llvm-as` 通过，不代表程序能跑；它只说明 IR 语法和类型没问题。

---

#### 2. `printf` 的实现到底在哪里

在这个项目里，**没有一份真正的 C 标准库源码**。RV32 裸机环境里也没有 glibc。

`printf` 是 REIMU 用 C++ **模拟**出来的 libc 函数，主要在这几个文件里：

| 文件 | 作用 |
| --- | --- |
| `vendor/REIMU/include/libc/libc.h` | 注册所有内建 libc 名字：`puts, putchar, printf, sprintf, getchar, scanf, ...` |
| `vendor/REIMU/src/libc/inout.cpp` | 真正实现 `printf` / `scanf`，例如 `auto printf(...)`、`checked_printf_impl` |
| `vendor/REIMU/src/linker/linker.cpp` | `Linker::add_libc()` 把 `printf` 等名字放进全局符号表，指向特殊的 libc 地址 |
| `vendor/REIMU/docs/extension.md` | 说明这些 libc 函数不是真实汇编，而是用 C++ 模拟，放在 text 段开头 |

`libc.h` 里有一句很直观的注册：

```cpp
register_functions(
    puts, putchar, printf, sprintf, getchar, scanf, sscanf, // IO functions
    malloc, calloc, realloc, free,                          // Memory management
    memset, memcmp, memcpy, memmove,                        // Memory manipulation
    strcpy, strlen, strcat, strcmp                          // Strings manipulation
);
```

`inout.cpp` 里的 `printf` 会：

1. 从寄存器 `a0` 取出格式串地址；
2. 从模拟内存里读出 `%d\0` 这些字节；
3. 从后续寄存器取可变参数；
4. 把结果写进 `dev.out`。

所以它是“模拟器里的 C++ 函数”，不是我们仓库里某个 `.c` 文件。

---

#### 3. 多文件协作体现在哪里

体现在这条链上：

```text
我们的编译器
    │ 生成 program.ll
    ▼
program.ll
    │ 里面有：declare i32 @printf(ptr, ...)
    │ 以及：call i32 (ptr, ...) @printf(...)
    ▼
clang -S -x ir
    │ 生成 program.s
    ▼
program.s
    │ 里面有：call printf
    │ 但没有 printf 的函数体
    ▼
REIMU
    │ 加载 program.s（以及可选的 runtime.s）
    │ 发现 printf 是未定义符号
    │ 查内置 libc 全局符号表
    ▼
REIMU 的 C++ printf 实现
```

这里至少有三种“文件/组件”在协作：

1. **我们生成的 `program.ll` / `program.s`**：只负责调用；
2. **REIMU 的内置 libc**：提供 `printf` 的定义；
3. **可选的 `runtime.s`**：BUILD 阶段生成，RUN 时和 `program.s` 一起交给 REIMU；当前我们的 `config.mk` BUILD 只创建一个空文件，因为 `printf` 由 REIMU 直接提供。

所以：

- **编译期**：不需要多文件链接，`llvm-as` 只验证 IR；
- **运行期**：REIMU 做符号解析，把 `program.s` 里的 `printf` 和内置 libc 对上；
- **接口**：符号名 `printf` + RV32 ILP32 ABI + `(ptr, ...)` 签名。

---

#### 4. `Linker::add_libc()` 具体做了什么

REIMU 的 linker 在处理用户汇编文件时：

1. 先把用户文件里的全局标签加入 `global_symbol_table`；
2. 然后调用 `add_libc()`；
3. `add_libc()` 遍历 `libc::names`（就是 `printf`、`scanf`、`malloc` 这些名字），
   给每个名字创建一个 `SymbolLocationLibc`，地址是 `libc::kLibcStart + offset`；
4. 如果用户自己定义了 `printf`，会冲突并报错。

伪代码：

```cpp
for (name in libc::names) {
    global_symbol_table[name] = SymbolLocationLibc(kLibcStart, offset);
}
```

所以 `program.s` 里的 `call printf` 最终跳到 `kLibcStart` 附近的特殊地址。
REIMU 执行到那片区域时，不把它当普通汇编，而是调用对应的 C++ 函数。

---

#### 5. 参考实现 `crates/rx` 也能说明这一点

默认的 Rust 参考实现里：

`crates/rx/src/core.rs`：

```rust
unsafe extern "C" {
    fn printf(format: *const u8, ...) -> i32;
    fn scanf(format: *const u8, ...) -> i32;
}

pub fn println_i32(value: i32) {
    unsafe { printf(c"%d\n".as_ptr().cast(), value) };
}
```

它也只是**声明** `printf`，没有实现。实现仍然是 REIMU 的 libc。

`crates/rx/src/entry.rs` 提供机器入口 `main`，`runtime.rs` 提供分配器和 panic 处理，但它们都不是 `printf` 的实现。

所以我们的 Kotlin 编译器只是换了一种方式生成同样的“外部声明 + 调用”，运行时的契约和参考实现一致。

---

#### 6. 当前我们项目的实际状态

- 我们的 `IrLowering` 已经生成：
  ```llvm
  @rx$fmt$intln = private unnamed_addr constant [4 x i8] c"%d\0A\00"
  declare i32 @printf(ptr, ...)
  ```
- `llvm-as` 通过：说明 IR 语法和类型正确；
- `config.mk` 里 `BUILD` 只创建空的 `{runtime}`，`IR` / `RUN` 还没接；
- 真正运行还需要 `clang-22` 把 `.ll` 变成 `.s`，以及 REIMU 提供 `printf`。

也就是说：

```text
编译器只负责“说明我要调用 printf”
REIMU 负责“真正提供 printf”
中间的 clang 负责“把 IR 变成带 call printf 的 RV32 汇编”
```

---

#### 7. 一句话总结

`printf` 在这个项目里不是一个普通的 C 源文件，而是 **REIMU 内置 libc 的 C++ 模拟实现**：

- 我们的 `.ll` 里只有 `declare i32 @printf(ptr, ...)`；
- `program.s` 里留下未定义的 `printf` 符号；
- REIMU 的 `Linker::add_libc()` 把它解析到内置 libc 地址；
- 运行时调用 `vendor/REIMU/src/libc/inout.cpp` 里的 `printf`。

所以是**多组件协作**，但协作点是 **符号和 ABI**，不是源码层面的 `#include` 或直接链接一个 `.c` 文件。

---

## 7. 2026-12-05 — 接下来给我讲一下为什么alloca里面就是把Instr加上去，但是loa…

**你**

> 接下来给我讲一下为什么alloca里面就是把Instr加上去，但是load、store什么的是emit，两者是什么区别

**Copilot**

一句话：

> `emit` 是“把指令追加到**当前基本块**的指令流里”；  
> `alloca` 是“把栈槽分配**提升到函数 entry 块**的专用列表 `entryAllocas` 里”。

两者不是同一类操作。

---

#### 1. `emit` 做什么

```kotlin
fun emit(instr: IrInstr) {
    check(current.terminator == null) { ... }
    current.instructions += instr
}
```

它做两件事：

1. 检查当前块还没有 `ret` / `br` 这类终结指令；
2. 把指令追加到 `current.instructions`。

所以 `emit` 管的是**普通指令在程序里的位置**：

```kotlin
builder.emit(IrInstr("add", ...))
builder.load(...)
builder.store(...)
```

这些指令必须按源码求值顺序出现在当前块里，因为它们有副作用或依赖前面的值。

`load` / `store` 用 `emit`，因为：

- `store` 是写内存，位置错了结果就错了；
- `load` 读的是“当前这一刻”的内存值；
- 它们必须跟着控制流走，比如循环体里的 `store` 每轮都要执行。

---

#### 2. `alloca` 为什么要特殊处理

```kotlin
fun alloca(type: Type, align: Int): IrTemp {
    val slot = temp(RefType(false, type))
    function.entryAllocas += IrInstr(
        "alloca",
        result = slot,
        type = type,
        attrs = listOf("align $align"),
    )
    return slot
}
```

注意它没有调用 `emit`，而是直接加到：

```kotlin
function.entryAllocas
```

`IrFunction` 里专门有这个列表：

```kotlin
class IrFunction(...) {
    val blocks = mutableListOf<IrBlock>()
    val entryAllocas = mutableListOf<IrInstr>()
}
```

`IrPrinter` 打印 `entry` 块时，会先打印 `entryAllocas`，再打印普通指令：

```llvm
define void @rx$main() {
entry:
  %t0 = alloca i32, align 4   ; entryAllocas
  %t1 = add i32 1, 2          ; instructions
  store i32 %t1, ptr %t0      ; instructions
  ret void
}
```

也就是说，`alloca` 虽然也是一条 LLVM 指令，但我们在**代码结构上把它“提前”到了函数入口**。

---

#### 3. 为什么要提前到 entry

##### 原因一：栈空间只分配一次

假设 `alloca` 跟着当前块走。如果我们在循环体里需要一个临时槽：

```llvm
loop.body:
  %tmp = alloca i32
  ...
  br label %loop.cond
```

每循环一次就 `alloca` 一次，栈会不断增长，最后爆栈。

放到 `entry` 后：

```llvm
entry:
  %tmp = alloca i32
  br label %loop.cond

loop.body:
  store i32 %v, ptr %tmp
  ...
  br label %loop.cond
```

`alloca` 只在函数入口执行一次，循环里只反复 `load/store`，栈空间不会增长。

这就像 C 函数里的局部变量：

- 栈空间在函数序言（prologue）里一次性分配；
- 每次使用变量只是 `load/store`，不会重新分配。

##### 原因二：支配关系

LLVM 要求一个值在使用它的地方必须被“支配”。

如果 `alloca` 在某个 `if` 分支里：

```llvm
if.then:
  %tmp = alloca i32
if.end:
  store i32 1, ptr %tmp   ; 错：if.end 不一定经过 if.then
```

`if.end` 不一定从 `if.then` 来，所以 `%tmp` 在 `if.end` 不可用。

把 `alloca` 放到 `entry` 后，entry 支配所有块，任何地方都能安全使用这个指针。

##### 原因三：方便后续优化

LLVM 的 `mem2reg` 等优化通常只提升**entry 块里的 alloca**。把局部槽统一放 entry，后续优化更容易识别。

---

#### 4. 对比表

| | `alloca` | `load` / `store` |
| --- | --- | --- |
| 目的 | 预留一块栈空间 | 在程序运行到此时读写内存 |
| 位置 | 函数 `entry` 块的最前面 | 当前基本块，按源码顺序 |
| 是否调用 `emit` | 否，直接加到 `entryAllocas` | 是 |
| 执行次数 | 函数每次调用一次 | 每次执行到该指令一次 |
| 是否受当前块终结影响 | 不受（它是函数级准备） | 受，`emit` 会检查 `terminator == null` |
| 典型用途 | 局部变量、临时聚合的槽位 | 变量读写、字段读写 |

---

#### 5. 一个最小的对照

```kotlin
val slot = builder.alloca(I32Type, 4)  // entryAllocas
builder.store(I32Type, value, slot)    // current.instructions
val v = builder.load(I32Type, slot)    // current.instructions
```

生成的 IR：

```llvm
define i32 @f() {
entry:
  %t0 = alloca i32, align 4   ; alloca → entryAllocas
  store i32 1, ptr %t0        ; store → current block
  %t1 = load i32, ptr %t0     ; load → current block
  ret i32 %t1
}
```

如果 `store` 写在循环体里，它会每轮执行；但 `%t0` 只在 entry 分配一次。

---

#### 6. 为什么 `alloca` 不直接用 `emit`

因为 `emit` 的语义是“放到当前程序点”，而 `alloca` 的语义是“函数级栈槽预留”。

如果写成：

```kotlin
emit(IrInstr("alloca", ...))
```

它会跟着 `current` 块走。现在 Phase 1 只有 entry 一个块，看起来没区别；但 Phase 2 有 `if` / `while` 后，如果在循环体里调用 `alloca`，就会每轮分配一次栈。

所以这里不是“`alloca` 特殊”，而是：

> **我们刻意把栈槽分配从普通指令流里拿出来，统一放到函数入口。**

`alloca` 仍然是一条 `IrInstr`，只是存放位置从 `current.instructions` 变成了 `function.entryAllocas`。Printer 打印 entry 块时，会把它放在最前面。

---

## 8. 2026-12-05 — ok，接下来我们来看IrLowering这个文件，这个文件在做什么，我看…

**你**

> ok，接下来我们来看IrLowering这个文件，这个文件在做什么，我看很多东西都在Ir这个文件里面存过了啊

**Copilot**

你的观察是对的：

> `Ir.kt` 里存的是 **“IR 长什么样”**；  
> `IrLowering.kt` 里写的是 **“Rx 的语义怎么变成 IR”**。

一个是数据结构 + 打印器，一个是翻译器。

---

#### 1. 两个文件的职责

```text
Rx AST + SemanticModel
        │
        │  IrLowering.kt   ← 翻译规则
        ▼
     IrModule
        │
        │  IrPrinter（在 Ir.kt 里） ← 纯打印
        ▼
     program.ll
```

| 文件 | 知道什么 | 不知道什么 |
| --- | --- | --- |
| `Ir.kt` | LLVM IR 有哪些值、指令、块、函数；怎么打印成 `.ll` | 不知道 `BinOp.ADD`、`PathBinding`、`FunctionInfo` 这些 Rx 概念 |
| `IrLowering.kt` | Rx 的 `let`、`+`、`println_i32` 应该变成什么指令 | 不知道 `.ll` 的逗号、缩进、类型怎么排版 |

可以类比成：

- `Ir.kt` 定义了 `std::vector`、`struct Instruction` 这些“容器”；
- `IrLowering.kt` 是往容器里 `push_back` 的代码，决定“这里该放 add，还是 load”。

`Ir.kt` 里虽然有 `IrBuilder`，但它只是“往 IR 树里塞指令的小工具”；**塞什么、为什么塞**，是 `IrLowering.kt` 决定的。

---

#### 2. `IrLowering.kt` 里的两个类

##### 2.1 `IrLowering`：模块级总装

它负责“整个 `.ll` 文件”的组成：

```kotlin
class IrLowering(private val model: SemanticModel) {
    fun lower(): IrModule {
        val module = IrModule()

        // 1. 模块级数据：格式串
        module.globals += IrGlobalString(FMT_INT, RuntimeNames.PRINT_I32_FORMAT)
        module.globals += IrGlobalString(FMT_INTLN, RuntimeNames.PRINTLN_I32_FORMAT)

        // 2. 外部函数声明：printf
        module.declarations += IrFunction(... vararg = true)

        // 3. 每个源码函数
        for (info in model.functions) {
            module.definitions += ScalarLowering(model, info).lower()
        }

        // 4. 机器入口 main
        module.definitions += mainWrapper()

        return module
    }
}
```

它关心的是“模块里有哪些全局东西、哪些函数、main 包装器怎么生成”，不关心 `x + 1` 里面是 `add` 还是 `sub`。

`mainWrapper()` 也很直接：

```llvm
define i32 @main() {
entry:
  call void @rx$main()
  ret i32 0
}
```

这就是模块级总装。

---

##### 2.2 `ScalarLowering`：单个函数内部的翻译

它只负责一个函数：

```kotlin
private class ScalarLowering(
    private val model: SemanticModel,
    private val info: FunctionInfo,
) {
    private val signature = info.signature!!
    private val fn = IrFunction(info.mangledName, ...)
    private val builder = IrBuilder(fn)
    private val slots = HashMap<LocalSymbol, IrTemp>()
}
```

几个字段：

- `signature`：函数签名，来自语义阶段；
- `fn`：要构建的 IR 函数；
- `builder`：用来发 `alloca/load/store/binary/call`；
- `slots`：`LocalSymbol -> alloca 临时值` 的映射。

###### `lower()`：函数级布局

```kotlin
for (local in info.locals) {
    if (local.type == UnitType) continue
    slots[local] = builder.alloca(local.type, alignOf(local.type))
}
```

注意：**它在进入函数体之前，就为所有局部变量分配了 entry alloca**。

所以后面 `let` 不需要再分配，只需要 `store`：

```kotlin
is LetNode -> {
    val symbol = model.localOf(stmt)
    val value = lowerScalar(stmt.initializer)
    if (value != null) builder.store(symbol.type, value, slots.getValue(symbol))
}
```

这就是为什么 `slots` 在 `lower()` 里先建好：`let` 只是“往已经存在的槽里写初值”。

然后：

```kotlin
for (stmt in body.statements) {
    if (builder.current.terminator != null) break
    lowerStmt(stmt)
}
```

如果函数有尾表达式：

```kotlin
val tail = body.tail?.let { lowerScalar(it) }
if (signature.returnType == UnitType) builder.ret()
else builder.ret(tail!!)
```

对应：

```rust
fn f() -> i32 { 1 + 2 }
```

生成：

```llvm
%t0 = add i32 1, 2
ret i32 %t0
```

###### `lowerScalar()`：表达式分派

```kotlin
private fun lowerScalar(expr: ExprNode): IrValue? = when (expr) {
    is IntLitNode -> IrIntConst(expr.value.toInt())
    is BoolLitNode -> IrBoolConst(expr.value)
    is UnitLitNode -> null
    is PathExprNode -> path(expr)
    is UnaryExprNode -> unary(expr)
    is BinaryExprNode -> binary(expr)
    is CallExprNode -> call(expr)
    else -> throw IrUnsupported(...)
}
```

它是“AST 节点 → IR 值”的总分派：

| Rx AST | 生成的 IR |
| --- | --- |
| `IntLitNode(42)` | `i32 42` |
| `BoolLitNode(true)` | `i1 true` |
| `UnitLitNode` | 不产生值 |
| `PathExprNode` 局部变量 | `load` |
| `PathExprNode` 常量 | 直接内联常量 |
| `UnaryExprNode` | `sub 0, x` / `xor` |
| `BinaryExprNode` | `add/sub/...` / `icmp` |
| `CallExprNode` | `printf` 调用 |

###### `path()`：名字绑定

```kotlin
when (val binding = model.bindingOf(expr)) {
    is PathBinding.LocalValue -> builder.load(type, slots.getValue(binding.symbol))
    is PathBinding.GlobalConstant -> 直接把常量值内联
    else -> throw IrUnsupported(...)
}
```

这里体现了语义阶段的交接：

- `model.bindingOf(path)` 已经告诉你“这个 `x` 是哪个局部变量”；
- lowering 不需要再查作用域，只需要 `slots[symbol]` 找到 `%t0`，然后 `load`。

###### `binary()`：选择 LLVM 指令

```kotlin
val type = model.typeOf(expr.left)
val integer = type as? IntegerType

BinOp.ADD -> builder.binary("add", type, left, right)
BinOp.DIV -> builder.binary(if (integer!!.signed) "sdiv" else "udiv", ...)
BinOp.SHR -> builder.binary(if (integer!!.signed) "ashr" else "lshr", ..., mask(right, type))
BinOp.LT  -> builder.binary("icmp", type, ..., listOf(if (integer!!.signed) "slt" else "ult"))
```

这段就是“Rx 运算符 → LLVM 指令”的映射表：

- `i32 / u32` 在 LLVM 里都是 `i32`，但有符号性要靠 `sdiv/udiv`、`ashr/lshr`、`icmp slt/ult` 区分；
- 移位先 `and 31`；
- 比较返回 `i1`，所以 `builder.binary("icmp", ...)` 的结果类型是 `BoolType`。

###### `call()` / `builtin()` / `printf()`

```kotlin
is CallTarget.BuiltinFunction -> builtin(target.symbol.name, expr)
```

目前只处理：

```kotlin
"print_i32"  -> printf(FMT_INT, args[0])
"println_i32" -> printf(FMT_INTLN, args[0])
```

`printf()` 再把 Rx 的“打印”翻译成外部 C 调用：

```kotlin
builder.call(
    IrGlobalRef(RuntimeNames.PRINTF),
    listOf(IrGlobalRef(format, PTR), value),
    I32Type,
    listOf("i32 (ptr, ...)"),
)
```

这段的产物就是：

```llvm
call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %x)
```

---

#### 3. 为什么不把这些都写进 `Ir.kt`

如果写进去，`Ir.kt` 就会同时知道：

- LLVM IR 的数据结构；
- LLVM 文本格式；
- Rx AST；
- 语义侧表；
- 每个 Rx 运算符该选哪条 LLVM 指令。

文件会变成一个“大杂烩”，而且以后想：

- 单独测试 printer；
- 换一个前端；
- 写自己的 RV32 后端；
- 加优化 pass；

都会很难，因为 IR 模型和 Rx 语义绑死了。

现在的分层是：

```text
Ir.kt
  ├─ IrValue / IrInstr / IrBlock / IrFunction / IrModule   ← 数据结构
  ├─ IrBuilder                                            ← 发指令工具
  ├─ llvmType                                             ← Type → LLVM 文本
  └─ IrPrinter                                            ← IR 树 → .ll

IrLowering.kt
  ├─ IrLowering     ← 模块级组装
  └─ ScalarLowering ← Rx AST/语义 → IR 指令
```

一句话：

> **`Ir.kt` 提供“词汇”和“排版器”，`IrLowering.kt` 决定“用哪些词、按什么顺序写句子”。**

---

#### 4. 当前这个文件的边界

Phase 1a 的 `ScalarLowering` 还很小，所以放在一个文件里：

- 标量局部变量、`let`；
- 字面量、路径、一元、二元；
- `print_i32` / `println_i32`；
- 函数尾表达式 / `ret`。

还没做：

- 函数参数、用户函数调用；
- `get_i32` / `scanf`；
- 赋值、`as`、`return`；
- `&&/||`、`if/while/loop`；
- 结构体、数组、引用、Box/Vec。

等 Phase 1b/2 变长后，`ScalarLowering` 会按职责拆成：

```text
lower/LowerExpr.kt
lower/LowerCall.kt
lower/LowerStmt.kt
lower/LowerControl.kt
```

但现在 178 行，一个文件刚好够用，也方便你整体阅读。

---

## 9. 2026-12-05 — 好的接下来我们这样，我希望你给我一个个按照这个顺序讲一下，然后我们一个个…

**你**

> 好的接下来我们这样，我希望你给我一个个按照这个顺序讲一下，然后我们一个个实现我们还没做的这些内容，首先是函数参数和用户函数调用，他们在LLVM IR中什么样子，然后你打算如何将他们变成LLVM IR需要的内容

**Copilot**

现在我理解了全部前置信息，先讲清楚概念，再动手实现。

#### 剩余 Phase 1b 清单（按顺序）

1. **函数参数与用户函数调用**（本轮）
2. `get_i32`（底层是 `scanf`）
3. `return` 语句
4. 赋值与复合赋值（`x = ...`、`x += ...`）
5. `as` 转换

---

#### 一、函数在 LLVM IR 里长什么样

先说一个关键概念：**LLVM IR 函数里的形参是“SSA 值”，不是内存**。它像一块只读的寄存器，有类型、有名字，函数体里直接用名字引用：

```llvm
define i32 @rx$add3(i32 %a, i32 %b, i32 %c) {
entry:
  %s1 = add i32 %a, %b
  %s2 = add i32 %s1, %c
  ret i32 %s2
}
```

**调用是一条指令**，结果也是一个 SSA 值：

```llvm
%t0 = call i32 @rx$add3(i32 1, i32 2, i32 3)
```

如果被调函数返回 `void`，调用就没有结果，独立成一条指令：

```llvm
call void @rx$hello()
```

另外三条和本项目相关的规则：

- **同一个模块内的函数不需要 `declare`**。`call i32 @rx$add3(...)` 可以直接引用文件中后面才出现的定义（前向引用），也可以引用正在定义的这个函数自己——所以**递归天然成立**，不需要任何特殊处理。
- 全局符号在一个模块里共享名字空间，所以我们必须用 mangled name（`rx$add3`），防止和 C 的 `printf`、`main` 撞名。
- `rx$main` 是普通函数，真正的入口 `@main` 是我们手写的 wrapper，这部分 Phase 0 已经做了。

#### 二、Rx 的形参怎么变成 IR

**核心决定：形参也走 alloca + store，和 `let` 变量完全一样。**

做法是在函数 `entry` 块最前面，为每个参数开一个栈槽，然后把进来的 SSA 值 `store` 进去：

```llvm
define i32 @rx$add3(i32 %p0, i32 %p1, i32 %p2) {
entry:
  %t0 = alloca i32, align 4
  %t1 = alloca i32, align 4
  %t2 = alloca i32, align 4
  store i32 %p0, ptr %t0
  store i32 %p1, ptr %t1
  store i32 %p2, ptr %t2
  %t3 = load i32, ptr %t0
  %t4 = load i32, ptr %t1
  %t5 = add i32 %t3, %t4
  ...
```

为什么不直接用 SSA 形参？四个理由：

1. Rx 参数可以是 `mut`，可以被重新赋值——SSA 值一辈子只能定义一次，装不进“赋值”这件事；
2. 后面要支持 `&param`（取地址）、方法 receiver 自动借用，这些都要求参数在内存里有“家”；
3. 统一：`path()` 里所有局部变量都是 `load from slot`，参数若特殊化，每处引用都要分叉判断；
4. 这正是 clang `-O0` 的做法；后面真正的优化器跑 `mem2reg` 会把 alloca 提升回 SSA，零成本。

还有一个坑：LLVM 里**形参和临时值共用一个“局部名字空间”**。我们的临时值叫 `%t0`、`%t1`……，如果用户写 `fn f(t0: i32)` 而我们把形参名原样搬进去，就会出现两个 `%t0`，`llvm-as` 直接报错。所以形参统一生成 `%p0`、`%p1`……，与用户起名无关。

#### 三、代码改动计划（很小）

1. `Ir.kt`：加一个值类型 `IrParamRef`，打印成 `%p0`；`IrTemp` 的名字自带 `%`，是给指令结果用的，不复用。
2. `IrLowering.kt`：
   - 构造 `IrFunction` 时带上 `info.params` 映射出的 `IrParam("p$i", type)`；
   - `lower()` 里去掉“有参数就报错”，改成把每个参数 `store` 进它的槽；
   - `call()` 里加 `CallTarget.UserFunction` 分支：用 `model.functionOf(symbol.node).mangledName` 找到符号，实参从左到右 lower，按 `target.signature.returnType` 发出 `call`。

现在动手。

#### 实现完成，两个文件都改动很小

**`Ir.kt`**（+4 行）：新增形参引用值

```kotlin
/** 函数形参的引用；[name] 是不含 `%` 的局部名（生成名 `p0`/`p1`，避开 `%tN`）。 */
data class IrParamRef(val name: String, override val type: Type) : IrValue
```

printer 里 `operand` 打印成 `i32 %p0`，`bare` 打印成 `%p0`。之所以不复用 `IrTemp`：`IrTemp` 的名字自带 `%`（比如 `%t0`），语义上它只代表“某条指令的结果”；形参不是指令结果，分开更清楚。

**`IrLowering.kt`**（+15 行）：

- 构造 `IrFunction` 时把 `info.params` 映射成 `IrParam("p$i", type)` 放进签名；
- `lower()` 里原来的“有参数就报错”改成“只有 `self` 报错”，alloca 循环之后加了两行核心逻辑：

```kotlin
// 形参从 SSA 值搬进栈槽；此后它和 let 变量完全一样，只走 load/store
info.params.forEachIndexed { i, param ->
    builder.store(param.type, IrParamRef("p$i", param.type), slots.getValue(param))
}
```

- `call()` 加了 `CallTarget.UserFunction` 分支：实参从左到右 reduce，用 `model.functionOf(symbol.node).mangledName` 拿符号名。

#### 验证结果（`llvm-as` 全部通过）

测试程序（注意 `main` 写在使用者**前面**，故意制造前向引用）：

```rx
fn main() {
    let x = add3(1, 2, 3);
    println_i32(x);
    hello();
    notb(true);
}
fn add3(a: i32, b: i32, c: i32) -> i32 { a + b + c }
fn hello() { print_i32(7); }
fn notb(b: bool) -> bool { !b }
```

生成的 IR 关键部分：

```llvm
define void @rx$main() {
entry:
  %t0 = alloca i32, align 4
  %t1 = call i32 @rx$add3(i32 1, i32 2, i32 3)   ; 前向引用，无需 declare
  store i32 %t1, ptr %t0
  %t2 = load i32, ptr %t0
  %t3 = call i32 (ptr, ...) @printf(ptr @rx$fmt$intln, i32 %t2)
  call void @rx$hello()                          ; void 调用：无结果
  %t4 = call i1 @rx$notb(i1 true)                ; bool → i1
  ret void
}

define i32 @rx$add3(i32 %p0, i32 %p1, i32 %p2) {
entry:
  %t0 = alloca i32, align 4
  %t1 = alloca i32, align 4
  %t2 = alloca i32, align 4
  store i32 %p0, ptr %t0    ; 形参落地，之后与 let 变量无差别
  store i32 %p1, ptr %t1
  store i32 %p2, ptr %t2
  %t3 = load i32, ptr %t0
  %t4 = load i32, ptr %t1
  %t5 = add i32 %t3, %t4
  %t6 = load i32, ptr %t2
  %t7 = add i32 %t5, %t6
  ret i32 %t7
}
```

另外用一个自递归函数 `fn f(n: i32) -> i32 { f(n) }` 验证了递归生成的 `call i32 @rx$f(...)` 能通过 `llvm-as`——符号自引用不需要任何特殊处理。Phase 1a 标量回归、方法（`self`）仍按预期以退出码 3 报"methods are not implemented yet"，都没问题。设计文档和仓库笔记已更新。

#### 下一步

按清单下一个是 **`get_i32`**：它和 print 是对称的——需要一个 `@rx$fmt$int` 的扫描版全局（内容一样是 `"%d"`，但语义上我们直接复用 `RuntimeNames.GET_I32_FORMAT`），声明 `scanf`，调用时传 `ptr` 变量槽（因为 scanf 要写入内存），返回 `i32`。要继续吗？

---

## 10. 2026-12-05 — return builder.call(IrGlobalRef(call…

**你**

> return builder.call(IrGlobalRef(callee.mangledName), args, target.signature.returnType)这个地方的return有什么用处，这里需要的东西似乎在call里面已经通过emit存入了，为什么还要return一个值出来

**Copilot**

好问题，这正是“IR 数据结构”和“IR 文本”容易混淆的地方。**`emit` 和 `return` 是两件事：**

- `emit` 负责把指令**追加到当前基本块的指令列表里**——这保证打印出来的 `.ll` 文本里有这一行；
- `return` 负责把“这条指令的结果值”这个**对象引用**交给调用者——这保证后面的指令能**引用它**。

看 `IrBuilder.call` 的实现就很清楚：

```kotlin
fun call(callee: IrGlobalRef, args: List<IrValue>, ret: Type, ...): IrTemp? {
    val result = if (ret == UnitType) null else temp(ret)   // 1. 造一个 %tN
    emit(IrInstr("call", result = result, ...))             // 2. 记进块里
    return result                                            // 3. 把 %tN 交出去
}
```

第 2 步之后，`%t1 = call ...` 确实“存在”于 IR 里了。但注意：**存在不等于编译器手里有它**。`%t1` 这个名字是 `IrBuilder.temp()` 用私有计数器 `tempCount` 生成的，调用方根本不知道刚才生成的是 `%t1` 还是 `%t7`。不通过返回值，调用方就永远拿不到那个 `IrTemp` 对象，也就没法在后续指令里写 `%t1` 作为操作数。指令列表只是一串顺序记录，它不提供“按名字反查结果”的服务。

**具体看谁在消费这个返回值。** 比如源码：

```rx
let x = add3(1, 2, 3);
```

调用链是：

```kotlin
// lowerStmt(LetNode)
val value = lowerScalar(stmt.initializer)          // 这里拿到 IrTemp("%t1", i32)
if (value != null) builder.store(symbol.type, value, slots.getValue(symbol))  // store i32 %t1, ptr %t0
```

如果没有 `return`，`lowerScalar` 就返回不了东西，`store` 就不知道该存哪个值。嵌套调用同理——`f(g(1), 2)` 里内层 `g` 的返回值是外层 `f` 调用实参列表的一项：

```llvm
%t1 = call i32 @rx$g(i32 1)
%t2 = call i32 @rx$f(i32 %t1, i32 2)
```

`args` 列表里的 `%t1` 就是内层 `call` 的返回值对象。

**再看 `mainWrapper` 里那句对比：**

```kotlin
builder.call(IrGlobalRef("rx\$main"), emptyList(), UnitType)   // 丢弃返回值
```

这里我们**故意**不接返回值——因为 `rx$main` 返回 void，`call` 返回 `null`，也没有后续指令需要它。这正好说明返回值是“按需使用”的：`expr` 求值器 `lowerScalar` 的职责就是“求出一个值交给上层”，所以 `call()` 必须把值交出去；而语句位置的调用（`hello();`）上层是 `lowerStmt`，它拿到值直接扔掉。

这也是 LLVM 官方 C++ `IRBuilder` 的惯例：`CreateAdd` / `CreateCall` 都是“插入指令 + 返回 `Value*`”一步完成。clang、Rust 的 codegen 全这么写——**插入解决“指令在不在”，返回值解决“数据流连不连”**，二者缺一不可。

---

## 11. 2026-12-05 — lowerScalar 那这个函数存出来具体的东西是什么，请你举个例子说…

**你**

> lowerScalar 那这个函数存出来具体的东西是什么，请你举个例子说明

**Copilot**

对，思路完全对称，但有一个关键的反向差异。先讲清楚再动手。

#### `get_i32` 在 LLVM IR 里的样子

参考实现（`crates/rx/src/core.rs`）是这么写的：

```rust
pub fn get_i32() -> i32 {
    let mut value = 0;
    unsafe { scanf(c"%d".as_ptr().cast(), &mut value) };
    value
}
```

注意 `&mut value`——scanf 没法“返回”读到的数，C 风格的输入是靠**指针往调用者的内存里写**。所以对应的 IR 是：

```llvm
declare i32 @scanf(ptr, ...)

; get_i32() 的 lowering
%t2 = alloca i32, align 4                              ; 栈槽：scanf 的写入目标
store i32 0, ptr %t2                                   ; 对应 let mut value = 0
%t3 = call i32 (ptr, ...) @scanf(ptr @rx$fmt$int, ptr %t2)  ; 注意第二个实参是 ptr
%t4 = load i32, ptr %t2                                ; 从内存把值读出来，作为表达式的值
```

和 printf 对比：

| | `print_i32(v)` | `get_i32()` |
|---|---|---|
| 数据方向 | 值 → 外部 | 外部 → **内存** → 值 |
| 传给 C 函数的东西 | 值本身 `i32 %v` | 一块可写内存的地址 `ptr %slot` |
| 调用之后 | 结束 | 还要 `load` 一次才拿到值 |
| 源码里的类型 | `()`，printf 的返回值丢弃 | `i32`，就是 load 的结果 |

所以 `builtin()` 里 `get_i32` 分支要造一个**临时栈槽**（我们的 `builder.alloca` 总是放 entry，天然满足"alloca 只能在 entry"的约束），传它的地址给 scanf，再 load 回来当成表达式的值返回——和上一轮说的返回值机制正好接上：这个 `load` 出的 `IrTemp` 就是 `get_i32()` 在源码里的值，可以参与任何表达式，比如 `let y = get_i32() + 1;`。

`store 0` 那行对应参考实现的 `let mut value = 0`：scanf 遇到 EOF 失败时不写内存，我们照参考实现返回 0，而不是读一块未初始化的栈内存。

另外两个细节和 printf 完全一样：`scanf` 也是外部符号，要 `declare`（不能 define）；变参调用必须写完整签名 `i32 (ptr, ...)`，否则 `llvm-as` 没法确定 ABI。

现在实现。

对，确实是镜像关系——**printf 是"值出去"，scanf 是"值进来，但必须先落进内存"**。实现完了，改动约 15 行。

#### 代码改动

**1. 声明 `scanf`**（和 `printf` 并排，两者都是外部符号，只能 declare）：

```kotlin
module.declarations += IrFunction(
    RuntimeNames.SCANF,
    I32Type,
    listOf(IrParam("", PTR)),
    isDefinition = false,
    vararg = true,
)
```

**2. `builtin()` 里加 `get_i32` 分支**：

```kotlin
"get_i32" -> {
    // scanf 通过指针写入，先准备槽；store 0 对应参考实现的 `let mut value = 0`
    val slot = builder.alloca(I32Type, 4)
    builder.store(I32Type, IrIntConst(0), slot)
    builder.call(
        IrGlobalRef(RuntimeNames.SCANF),
        listOf(IrGlobalRef(FMT_INT, PTR), slot),
        I32Type,
        listOf("i32 (ptr, ...)"),
    )
    builder.load(I32Type, slot)
}
```

注意最后一行——`load` 返回的 `IrTemp` 就是 `get_i32()` 这个表达式的值，直接顺着 `builtin → call → lowerScalar` 的返回值链交回给上层，和上一轮讲的机制严丝合缝。

#### 验证

测试程序 `let x = get_i32(); let y = get_i32() + 1;` 生成的 IR：

```llvm
declare i32 @printf(ptr, ...)
declare i32 @scanf(ptr, ...)

define void @rx$main() {
entry:
  %t0 = alloca i32, align 4          ; x 的槽
  %t1 = alloca i32, align 4          ; y 的槽
  %t2 = alloca i32, align 4          ; 第一个 get_i32 的临时槽
  %t5 = alloca i32, align 4          ; 第二个 get_i32 的临时槽
  store i32 0, ptr %t2
  %t3 = call i32 (ptr, ...) @scanf(ptr @rx$fmt$int, ptr %t2)
  %t4 = load i32, ptr %t2
  store i32 %t4, ptr %t0             ; let x = ...
  store i32 0, ptr %t5
  %t6 = call i32 (ptr, ...) @scanf(ptr @rx$fmt$int, ptr %t5)
  %t7 = load i32, ptr %t5
  %t8 = add i32 %t7, 1               ; get_i32() + 1，值直接流入运算
  store i32 %t8, ptr %t1
  ...
```

几个值得留意的点：

- 两个 `get_i32` 各开一个槽（`%t2`、`%t5`），互不干扰；它们都被 `builder.alloca` 塞进了 entry 的 alloca 区，即使调用点在函数中部也合法。
- `store 0` 是刻意保留的：scanf 读失败（EOF）时不会写内存，参考实现的 `let mut value = 0` 保证返回 0，我们照抄这个可观察行为。
- scanf 返回的"成功匹配项数"和 printf 的返回字符数一样，源码层面不可见，直接丢弃。
- 格式串复用了 `@rx$fmt$int`（内容就是 `"%d"`），没必要为扫描再造一个一样的全局。

`llvm-as` 通过，之前形参/调用、递归用例回归也全部通过。设计文档和笔记已更新。

下一个是 **`return` 语句**。它比 get_i32 稍微多一个概念：`return` 是**终结指令**（terminator）——一个基本块在 `ret` 之后不能再有指令，所以 `lower()` 里"遇到 terminator 就停掉后续语句"的逻辑从"永远不会触发"变成真正会用到。要继续吗？

---

## 12. 2026-12-06 — 好的接下来是return语句

**你**

> 好的接下来是return语句

**Copilot**

`return` 的核心新概念：它是**终结指令（terminator）**，一个基本块只能以一条终结指令收尾。先看 AST 和语义侧已有什么，再动手。

`ReturnExprNode(value: ExprNode?, span)`——`return;` 时 `value` 为 null，语义侧已把它的类型定为 `NeverType`，所以它天然不能参与算术表达式。lowering 只需三步：lower 返回值 → 发 `ret` → 告诉上层"没有值"。

修改 `IrLowering.kt`：

语义把 `let x = return 7;` 里 `x` 的类型推成了 `!`（Never）——这种变量没有值、也永远不可达，和 Unit 一样不需要槽。补一行跳过：

`return` 完成。改动 ~10 行，但引出了两个重要的编译概念。

#### 代码改动

**1. `lowerScalar` 分派加一行**，新增 `ret()`：

```kotlin
/** `return` 是终结指令：发完 `ret`，当前块就结束了，没有值交给上层。 */
private fun ret(expr: ReturnExprNode): IrValue? {
    val value = expr.value?.let { lowerScalar(it) }
    if (value == null) builder.ret() else builder.ret(value)
    return null
}
```

**2. alloca 循环跳过 Never 类型**：

```kotlin
if (local.type == UnitType || local.type == NeverType) continue
```

#### 两个新概念

**① 终结指令（terminator）**。一个基本块的最后一条指令必须是 `ret` / `br` / `unreachable` 之一，之后不能再有任何指令。这正好和 Phase 1a 就写好但一直"空转"的这段逻辑接上了：

```kotlin
for (stmt in body.statements) {
    if (builder.current.terminator != null) break   // 从没触发过，现在开始有用了
    lowerStmt(stmt)
}
if (builder.current.terminator == null) { /* 补 tail 或 ret */ }
```

`return` 之后的所有语句**根本不生成 IR**——死代码在 lowering 阶段就被丢掉，最后由 `llvm-as` 兜底的类型检查也不会看到它们。

**② Never 类型（`!`）**。测试时踩到一个真问题：`let x = return 7;` 里语义阶段把 `x` 的类型推成了 `!`（因为初始化器永远不返回）。这种变量既没有值、也永远不可达，和 `()` 一样不需要栈槽——一开始 alloca 循环把它当成"不支持的标量"报错了，加上 `NeverType` 跳过即可。

#### 验证

```rx
fn double(n: i32) -> i32 { return n * 2; }
fn none() { return; }
fn weird() -> i32 { let x = return 7; }
fn dead() -> i32 { return 1; let y = 2; println_i32(y); 0 }
```

生成的 IR：

```llvm
define i32 @rx$double(i32 %p0) {
entry:
  %t0 = alloca i32, align 4
  store i32 %p0, ptr %t0
  %t1 = load i32, ptr %t0
  %t2 = mul i32 %t1, 2
  ret i32 %t2           ; 有值 return
}
define void @rx$none() {
entry:
  ret void              ; return;（Unit 函数）
}
define i32 @rx$weird() {
entry:
  ret i32 7             ; let x = return 7; —— 槽和 store 都不存在
}
define i32 @rx$dead() {
entry:
  %t0 = alloca i32, align 4   ; y 的槽（局部变量统一在 entry 开）
  ret i32 1                   ; 后面三条语句全是死代码，不生成
}
```

注意 `dead` 里 `y` 的 alloca 还在——我们"先把所有 locals 开槽"的策略让它必然存在，但没人用它，`llvm-as` 完全接受未使用的 alloca。`ret i32 1` 之后的语句被循环里的 terminator 检查拦掉了。

全部通过 `llvm-as`，之前 4 个用例回归也通过。

#### 下一个：赋值

`x = expr;` 和 `x += expr;`。概念上它和 `let` 正好互补：`let` 是"造一个新槽"，赋值是"往已有的槽里 store"。但有个新东西——**赋值本身是一个表达式**（`()` 类型），可以出现在 `let y = (x = 3);` 里；另外复合赋值 `x += 1` 要先 `load` 再运算再 `store`，且语义侧会记录操作数调整（比如 `x <<= &y` 的 `&y` 要解引用）。要继续吗？

---

## 13. 2026-12-06 — 为什么这里ret这个函数的返回值是null，是不是因为return一定是…

**你**

> 为什么这里ret这个函数的返回值是null，是不是因为return一定是走 ExprStmtNode ，不可能在let后面

**Copilot**

这个问题问得很准，但答案**不是**"return 一定在 `ExprStmtNode` 里"——恰恰相反，`return` 在 AST 和语义里都是**表达式**（`ReturnExprNode : ExprNode`），可以出现在任何表达式能出现的位置。我刚实测了两种"不在语句位置"的写法：

```
fn g() -> i32 { 1 + (return 3) }        → 语义拒绝：operands must have the same type: i32 vs !
fn h() -> i32 { println_i32(return 3); } → 语义接受！exit 0
```

先回答"为什么返回 null"，再说这个第二例暴露的小问题。

#### `ret()` 返回 null 的真正原因

**因为 `return` 是一个"发散"（diverge）的表达式，它的类型是 `!`（Never），Never 类型没有任何值可言。**

`lowerScalar` 的返回值约定是"这个表达式求值得到的 IR 操作数"，而 `return` 执行后控制流永远离开了这个函数——不存在一个能交给上层使用的值。所以它和 `UnitLitNode`、`println_i32(...)`、void 函数调用一样，用 `null` 表示"没有值"。这跟语句位置无关，是**类型层面的**事实：

- `let x = return 7;` 我们上一轮测过，语义把 `x` 的类型推成 `!`（不是 i32！），我们为此在 alloca 循环里专门跳过了 `NeverType`。如果语义认为 `x` 是 i32，那才说明 `return` 被当成了"有值的表达式"，事实并非如此。
- `1 + (return 3)` 被语义拒绝，理由是 `i32 vs !` 类型不一致——Never 不能隐式变成操作数。这条规则保证了 `binary()` 里不会真的收到一个 return 的 null。

还有一个结构层面的作用：`ret()` 已经往当前块里放了终结指令，之后同一块里**不能再发任何指令**（`emit` 里有 `check`）。返回 null 让上层"顺水推舟"地停手，比如 `let` 看到 null 就不 store——如果返回一个假值，`store` 反而会撞上终结检查崩掉。

#### 第二例暴露的小问题

`println_i32(return 3);` 是语义**接受**的程序，但我们的 IR 阶段会报 `cannot print a unit value`（exit 3）。正确的行为应该是：lower 实参时先发出 `ret i32 3`，然后**整个 printf 调用根本不该生成**（反正永远执行不到）：

```llvm
define i32 @rx$h() {
entry:
  ret i32 3      ; println 的实参发散，调用被丢弃
}
```

这个修法很小：实参 lower 完之后检查 `builder.current.terminator != null`，若已终结就放弃发 `call`。`userCall` 和 `printf` 各加一处即可。同类的 `(return 1) == (return 2)` 这类奇怪写法先不管（语义层大概率也拒，且语料里没有）。

要不要我顺手把这两处检查加上？还是先继续做**赋值**（`x = ...` / `x += ...`），把这个边角留到后面一起处理？

---

## 14. 2026-12-06 — 先修一下吧

**你**

> 先修一下吧

**Copilot**

q2 修好了，但 q3 暴露了函数体的尾部逻辑有个真 bug：`fn k() -> i32 { two(return 5, 2) }` 的 tail 是那个调用，lower 它时 `return 5` 把块终结了，然后外层还试图 `ret(tail!!)` —— tail 是 null，直接 NPE。要在 lower 完 tail 之后再检查一次终结状态：

修好了，而且过程中又揪出一个真 bug。三处改动：

**1. `userCall`：`map` 换成循环，每个实参 lower 完先看块是否终结**

```kotlin
// 对于每一个arg都进行一下lower；若某个实参发散了（如 f(return 1)），调用本身不存在
val args = mutableListOf<IrValue>()
for (arg in expr.args) {
    val value = lowerScalar(arg)
    if (builder.current.terminator != null) return null
    args += value ?: throw IrUnsupported("cannot pass a unit value as an argument")
}
```

顺序很重要：**先**检查终结、**再**检查 null。因为 `return` 的 lower 结果恰好也是 null（Never 没值），如果先撞上 `?: throw` 就会误报"unit 实参"。终结检查是区分"发散"和"真的传了 `()`"的唯一信号。

**2. `printf`：同样的提前返回**

```kotlin
val value = lowerScalar(arg)
if (builder.current.terminator != null) return // 实参发散，调用永远执行不到
```

**3. 函数体尾部逻辑重构（这是 q3 测出来的真 bug）**

原来是这样：

```kotlin
if (builder.current.terminator == null) {
    val tail = body.tail?.let { lowerScalar(it) }
    if (signature.returnType == UnitType) builder.ret() else builder.ret(tail!!)
}
```

`fn k() -> i32 { two(return 5, 2) }` 的 tail 是那个 `two(...)` 调用：lower 它的第一个实参 `return 5` 时，块被 `ret` 终结，`userCall` 按新逻辑返回 null——于是 `tail` 是 null，外层却还在老位置执行 `ret(tail!!)` → **NullPointerException**（编译器崩溃，比报错还糟）。终结状态的检查必须放在 **lower 完 tail 之后**：

```kotlin
val tail = body.tail?.let { lowerScalar(it) }
if (builder.current.terminator == null) {
    if (signature.returnType == UnitType) builder.ret() else builder.ret(tail!!)
}
```

#### 验证

| 程序 | 修复前 | 修复后 |
|---|---|---|
| `fn h() -> i32 { println_i32(return 3); }` | exit 3 | `entry: ret i32 3`，printf 不存在 |
| `fn k() -> i32 { two(return 5, 2) }` | **NPE 崩溃** | `entry: ret i32 5`，`two` 调用不存在 |

两个 `.ll` 都通过 `llvm-as`；`t1`/`t2`/`g1`/`r1`/`r2` 五个既有用例回归全绿。

值得注意的是这类程序的共同形态：**能通过语义检查的"发散实参"最终 IR 都很短**——所有求值都在半路 `ret` 掉，后面的调用/打印指令根本没有存在的必要，我们现在的实现正好生成这种最小形态。

接下来继续做**赋值与复合赋值**吗？

---

## 15. 2026-12-06 — 我不太明白这个图景，这里修复了以后val tail = body.tai…

**你**

> 我不太明白这个图景，这里修复了以后val tail = body.tail?.let { lowerScalar(it) }
>         if (builder.current.terminator == null) {
>             if (signature.returnType == UnitType) builder.ret() else builder.ret(tail!!)
>         }lowerScalar不就是会返回null吗？tail那不是还是null吗？

**Copilot**

对，`tail` 确实还是 null——**修复的关键恰恰是：这种情况下整个 `if` 根本不进去**。你的困惑来自把"tail 是不是 null"当成了判决条件，真正的判决条件是 `builder.current.terminator`。

#### 修复前后的差别就一行位置

**修复前**：终结检查在 lower tail **之前**。

```kotlin
if (builder.current.terminator == null) {        // ① 此刻块还没终结
    val tail = body.tail?.let { lowerScalar(it) } // ② lower 的过程中块可能被终结！
    ... builder.ret(tail!!)                       // ③ 但这里还照常执行 → NPE
}
```

①和③之间，②悄悄把世界改了：`two(return 5, 2)` 里的 `return 5` 发出了 `ret i32 5`，块从此终结、`tail` = null。①看到的是过期的快照，③却踩到了新现实。

**修复后**：先 lower，**再**用最新的终结状态决策。

```kotlin
val tail = body.tail?.let { lowerScalar(it) }     // 先执行，世界可能被改变
if (builder.current.terminator == null) {         // 再看最新状态
    if (signature.returnType == UnitType) builder.ret() else builder.ret(tail!!)
}
```

#### 三种情况走一遍

| 函数 | lower tail 后 | 进 `if` 吗 | 结果 |
|---|---|---|---|
| `fn add() -> i32 { 1 + 2 }` | tail = `%t2`，terminator = null | 进 | `ret i32 %t2` ✓ |
| `fn k() -> i32 { two(return 5, 2) }` | tail = **null**，terminator = `ret i32 5` | **不进** | 函数体已经以 `ret i32 5` 收尾，`tail!!` 这行代码根本没被执行 ✓ |
| `fn none() { println_i32(7); }` | tail = null（无 tail），terminator = null | 进，Unit 分支 | `ret void` ✓ |

所以"tail 是 null"和"`tail!!` 会炸"之间，隔着一个 `terminator != null` 的短路——发散的程序在第 2 行就被拦截了，永远走不到 `!!`。

#### `tail!!` 为什么敢写（这不是防御性设计）

走到 `ret(tail!!)` 需要同时满足两个条件：**块没被终结** 且 **函数返回非 Unit**。在语义阶段已经保证：非 Unit 函数必须有产生值的尾表达式（否则 `body type mismatch` 之类的错误，根本到不了 IR 阶段）。所以此时 tail 必有值。`!!` 是在"断言语义契约"，不是检查。

再补一个容易忽略的点：为什么 Unit 函数也要**无条件** lower tail？因为 tail 可能有**副作用**——`fn f() { println_i32(1) }` 的 tail 就是那个打印调用，必须先生成 printf，再补 `ret void`。所以 `val tail = ...` 那行不能挪进 `if` 里面，执行它本身才是目的，返回值只是副产品。

一句话总结图景：**`tail` 的值只对"补一条 ret"有用；块是否已经自己终结，由 `terminator` 说了算，而且必须是 lower 完之后的最新值。**

---

## 16. 2026-12-06 — 接下来我们开始写赋值的部分，这里应当和let很像对吧？

**你**

> 接下来我们开始写赋值的部分，这里应当和let很像对吧？

**Copilot**

对——赋值和 `let` 的**存储动作**完全一样（都是 `store` 到一个已有槽），区别在于：

- `let` 是"新槽 + 一次性 store"，赋值是"对已有槽再 store"；
- 赋值**本身是表达式**，类型恒为 `()`，所以返回 null；
- 复合赋值 `x += v` = load 旧值 → 算 → store 回去，且可以复用 `binary()` 的运算表。

还有一条设计文档里冻结的求值顺序：**普通赋值先算右边再算左边 place**，复合赋值从左到右（先 place 再右边）。对局部变量这个顺序目前观察不到差别，但照规矩写。

先把 `binary()` 里的运算表抽成 `binaryOp()`，让复合赋值共用，然后加 `assign` / `place`：

是的，赋值就是"对已有槽 store"，实现完了。改动 ~50 行，其中一半是把 `binary()` 的运算表抽出来复用。

#### 代码结构

**1. 抽 `binaryOp()`**——原来 `binary()` 里那个 16 个分支的 `when (expr.op)` 表搬进了共享函数：

```kotlin
private fun binary(expr: BinaryExprNode): IrValue {
    ...
    return binaryOp(expr.op, model.typeOf(expr.left), left, right)
}

/** 二元运算指令发射；普通二元表达式与复合赋值共用。 */
private fun binaryOp(op: BinOp, type: Type, left: IrValue, right: IrValue): IrValue { ... }
```

**2. `assign()`**：

```kotlin
if (expr.op == AssignOp.ASSIGN) { // 普通赋值：先算右边，再算左边 place
    val value = lowerScalar(expr.value)
    if (builder.current.terminator != null) return null
    if (type == UnitType || type == NeverType) return null // 没有槽可写
    builder.store(type, value ?: throw IrUnsupported("cannot store a unit value"), place(expr.target))
    return null
}
// 复合赋值：先取 place 和旧值，再算右边
val slot = place(expr.target)
val current = builder.load(type, slot)
val rhs = lowerScalar(expr.value)
...
builder.store(type, binaryOp(binOpOf(expr.op), type, current, rhs), slot)
```

**3. `place()`**——设计文档里的 `lowerPlace` 的最小版：表达式 → 地址。目前只认局部变量（槽本身就是一个 `ptr`），后面 Phase 3/4 再扩成"根 + 投影链"（`x.f`、`a[i]`、`*p`）：

```kotlin
private fun place(expr: ExprNode): IrTemp = when (expr) {
    is PathExprNode -> when (val binding = model.bindingOf(expr)) {
        is PathBinding.LocalValue -> slots.getValue(binding.symbol)
        else -> throw IrUnsupported("place ${binding::class.simpleName} is not implemented yet")
    }
    else -> throw IrUnsupported("place ${expr::class.simpleName} is not implemented yet")
}
```

**4. `binOpOf`**：`AssignOp → BinOp` 的纯映射表，`ASSIGN` 走 `error()`（外层已分流）。

#### 生成的 IR

`fn bump(mut n: i32) -> i32 { n = n + 1; n += 1; n }`：

```llvm
define i32 @rx$bump(i32 %p0) {
entry:
  %t0 = alloca i32, align 4
  store i32 %p0, ptr %t0        ; 形参入槽（所以 n 可以被赋值）
  %t1 = load i32, ptr %t0
  %t2 = add i32 %t1, 1
  store i32 %t2, ptr %t0        ; n = n + 1
  %t3 = load i32, ptr %t0
  %t4 = add i32 %t3, 1
  store i32 %t4, ptr %t0        ; n += 1
  %t5 = load i32, ptr %t0
  ret i32 %t5
}
```

复合运算的 opcode 选择和 `binary()` 完全一致：`/=` 走 `sdiv`、`%=` 走 `srem`、`>>=` 走 `ashr`，`<<= 2` 还会先 `and i32 2, 31` 掩码。

几个边角都验证过：

- `mut` 参数可以重赋值——正因为形参在 entry 里有 alloca 槽，这条才能成立（当初"形参也开槽"的决定在这里兑现了价值）；
- `let mut u = (); u = ();` 这种 Unit 目标：`type == UnitType` 直接返回，**一条指令都不生成**；
- 10 种复合赋值 `+= -= *= /= %= &= |= ^= <<= >>=` 全部通过 `llvm-as`；
- 之前 7 个用例（t1/t2/g1/r1/r2/q2/q3）回归全绿。

#### 下一个：`as` 转换

最后一块了。规则在语义文档里已经定死：**目标是整数类型**（源可以是整数或 bool）。IR 层面很轻：同宽整数之间是"无操作"（直接交回原值），`bool as i32` 是 `zext i1 %v to i32`。唯一要小心的是"无操作"的写法——不能返回 null，得把原操作数原样返回，因为它仍然是那个值。要继续吗？

---

## 17. 2026-12-06 — 最后是as，请你先告诉我我应该要做什么操作

**你**

> 最后是as，请你先告诉我我应该要做什么操作

**Copilot**

先不动代码，把 `as` 要做的事情拆开讲。先确认一下语义层已经替我们定死了哪些规则：

语义层的规则已经写死在 `checkCast` 里，这决定了我们只需要处理两种组合：

1. **目标必须是整数类型**（4 种整数都行，不能是 `bool`）——所以 `as` 的"发射端"只有一个；
2. **源只能是整数或 `bool`**——所以只要区分"源是不是 bool"。

而 `Type.kt` 里四个整数 `i32/u32/isize/usize` 的 `bits` **全是 32**。这意味着任务比想象的还小。

#### 需要做的三件事

##### 1. `cast()`：一个分支处理全部情况

```kotlin
private fun cast(expr: CastExprNode): IrValue {
    val value = lowerScalar(expr.expr) ?: throw IrUnsupported("unit operand in cast")
    val source = model.typeOf(expr.expr)
    return if (source == BoolType) builder.zext(value, BoolType, model.typeRef(expr.targetType))
           else value   // 同宽整数之间：零指令，原样返回
}
```

两个要点：

- **同宽整数转换什么指令都不发**。LLVM 里 `i32` 就是 32 个比特，"有符号/无符号"不是值的属性，而是**指令的属性**（`sdiv` vs `udiv`、`icmp slt` vs `ult`）。`1 as u32` 只改变 Rx 层的类型标签，不改变任何一个比特。后续运算选哪个 opcode，靠的是 `model.typeOf(...)` 读到的语义类型（语义阶段已经把 cast 表达式的类型改成目标类型），所以原样返回操作数就够了。
- **"无操作"不能返回 null**。`as` 是有值的表达式，null 是留给 `()` 和 `!` 的。直接把源操作数交回去，它流向哪里都正确。
- 目标类型不要从 `expr.targetType` 的名字去猜，要用 `model.typeRef(expr.targetType)`——语义侧表的解析结果才是权威（这也是 IR 只读 `SemanticModel` 的原则）。

##### 2. `zext` 是一条"新形态"的指令，printer 目前打印不了

LLVM 语法是：

```llvm
%t2 = zext i1 %t1 to i32
```

而我们 printer 的通用分支是 `op 类型 操作数` 顺序，会印成 `zext to i32 i1 %t1`——**`to i32` 跑到前面去了**。所以：

- `IrBuilder` 加个小方法，把源类型放 `type`、目标类型文本放 `attrs`：

```kotlin
fun zext(value: IrValue, from: Type, to: Type): IrTemp {
    val result = temp(to)
    emit(IrInstr("zext", result = result, type = from, operands = listOf(value), attrs = listOf(llvmType(to))))
    return result
}
```

- `IrPrinter.instr` 里加一个和 `load`/`store`/`call` 并列的专门分支：

```kotlin
"zext" -> "  ${result}zext ${type} ${bare(i.operands[0])} to ${i.attrs[0]}"
```

以后 `sext`、`trunc`、`ptrtoint` 都按同样的套路扩展。

##### 3. 验证用例

```rx
fn main() {
    let b = true;
    let n = b as i32;                   // zext i1 → i32
    let m = 1 as u32;                   // 无指令，1 直接用
    let k = (2 as isize) + (b as i32);  // 混合：一个无操作 + 一个 zext
    println_i32(n + m + k);
}
```

期望的关键 IR：

```llvm
  %t1 = load i1, ptr %t0        ; b
  %t2 = zext i1 %t1 to i32      ; b as i32
  ...
  %t5 = add i32 2, %t2          ; (2 as isize) 就是常量 2 本身
```

验证点：`llvm-as` 通过 + 之前 8 个用例回归 + 确认 `u32` 参与 `/=` 时选的是 `udiv`（这是"类型标签虽无指令但真的起作用"的证据）。

改动量大约 20 行，两个文件。没有问题的话我就开始实现？

---

## 18. 2026-12-06 — ok，开始吧

**你**

> ok，开始吧

**Copilot**

`as` 完成，**Phase 1b 标量部分全部收尾** 🎉

#### 改动

**`Ir.kt`**（+8 行）：

```kotlin
/** `zext i1 %v to i32`：bool 转整数专用；同宽整数之间不需要任何指令。 */
fun zext(value: IrValue, from: Type, to: Type): IrTemp {
    val result = temp(to)
    emit(IrInstr("zext", result = result, type = from, operands = listOf(value), attrs = listOf(llvmType(to))))
    return result
}
```

printer 加专门分支（通用分支会把 `to i32` 印在错误位置）：

```kotlin
"zext" -> "  ${result}zext $type ${bare(i.operands[0])} to ${i.attrs[0]}"
```

**`IrLowering.kt`**（+8 行）：

```kotlin
/** `as`：同宽整数之间零操作（signedness 是 opcode 的属性，不是值的属性）；bool 源需要 zext。 */
private fun cast(expr: CastExprNode): IrValue {
    val value = lowerScalar(expr.expr) ?: throw IrUnsupported("unit operand in cast")
    val source = model.typeOf(expr.expr)
    return if (source == BoolType) builder.zext(value, BoolType, model.typeRef(expr.targetType))
    else value
}
```

#### 验证结果

```llvm
  %t6 = load i1, ptr %t0
  %t7 = zext i1 %t6 to i32      ; b as i32
  store i32 %t7, ptr %t1
  store i32 1, ptr %t2          ; 1 as u32 —— 没有 cast 指令
  %t8 = add i32 2, 3            ; (2 as isize) + (3 as isize) —— 常数值直接进 add
  ...
  %t19 = udiv i32 %t18, 3       ; u32 的 u /= 3 选 udiv
  %t21 = sdiv i32 %t20, 3       ; i32 的 s /= 3 选 sdiv
```

最有教学价值的是最后两行：`100 as u32` 和 `100` 生成的 IR **一模一样**（都是 `store i32 100`），但后续 `/= 3` 一个用 `udiv` 一个用 `sdiv`——这正好证明"同宽转换零指令"是安全的：**类型标签活在语义模型里，由指令选择来兑现**，不需要对值做任何改变。

顺带测试时撞到语义规则：`(2 as isize) + (b as i32)`、`n + m`（i32 + u32）都被拒——Rx 运算要求**两侧同型**，`as` 不会让运算符自动转换。这符合 Rust 的行为，也提醒我们 lowering 里 `binary()` 用 `model.typeOf(expr.left)` 取唯一类型是安全的。

8 个既有用例（t1/t2/g1/r1/r2/q2/q3/a1）全部回归通过，文档和笔记已更新。

#### Phase 1 完成情况小结

| 已完成 | 内容 |
|---|---|
| 表达式 | 字面量、路径、一元、二元（算术/位/移位/比较）、`as` |
| 语句 | `let`、表达式语句、`return`、赋值/复合赋值 |
| 函数 | 形参（alloca+store）、用户调用（含递归、前向引用）、main wrapper |
| 内建 I/O | `print_i32`/`println_i32`（printf）、`get_i32`（scanf） |

下一步是 **Phase 2：控制流**——`if`（含值语义）、`while`、`loop`、`break`/`continue`、`&&`/`||` 短路。这是 IR 里第一次出现**多个基本块和 `br` 跳转**，也是 `IrCondBr` 这个 Phase 0 就建好的类第一次派上用场。另外 `loop` 有值（`break 5` → 结果槽）会比 if 更绕一点。要继续吗？

---

## 19. 2026-12-06 — 接下来我们开始phase 2，这个里面会由关于if的部分，我希望先写这个…

**你**

> 接下来我们开始phase 2，这个里面会由关于if的部分，我希望先写这个，请你先给我描述一下if这个部分需要做些什么事情，尤其是现在出现了不止一个基本快之后有什么不一样

**Copilot**

好，先把 `if` 的图景讲清楚再动手。

#### 一、`if` 是表达式，生成的 IR 是“分叉 + 汇合”

以最简单的 `max` 为例：

```rx
fn max(a: i32, b: i32) -> i32 {
    if a > b { a } else { b }
}
```

它生成的 IR（这就是我们要产出的目标形态）：

```llvm
define i32 @rx$max(i32 %p0, i32 %p1) {
entry:
  %t0 = alloca i32, align 4          ; a 的槽
  %t1 = alloca i32, align 4          ; b 的槽
  %t2 = alloca i32, align 4          ; if 的“结果槽”
  store i32 %p0, ptr %t0
  store i32 %p1, ptr %t1
  %t3 = load i32, ptr %t0
  %t4 = load i32, ptr %t1
  %t5 = icmp sgt i32 %t3, %t4
  br i1 %t5, label %then0, label %else1     ; 分叉
then0:
  %t6 = load i32, ptr %t0
  store i32 %t6, ptr %t2                    ; 分支值写进结果槽
  br label %merge2                          ; 汇合
else1:
  %t7 = load i32, ptr %t1
  store i32 %t7, ptr %t2
  br label %merge2
merge2:
  %t8 = load i32, ptr %t2                   ; 汇合后取出 if 的值
  ret i32 %t8
}
```

控制流图像：

```mermaid
graph LR
  E[entry<br/>icmp + br] -->|true| T[then0<br/>store 槽 + br]
  E -->|false| L[else1<br/>store 槽 + br]
  T --> M[merge2<br/>load 槽]
  L --> M
```

#### 二、多基本块之后，五件新事情

##### ① “基本块”与 `br` 终结指令

到目前为止，每个函数只有一个 `entry` 块，从头到尾直线执行。现在开始一个函数里有多个块：

- **基本块 = 一段直线代码，必须以终结指令收尾**（`ret` / `br` / `unreachable`）；
- 块的边界由**标签**（`then0:`、`merge2:`）标记，`br label %merge2` 用标签跳转；
- `br i1 %cond, label %A, label %B` 是**条件跳转**——我们 Phase 0 建好的 `IrCondBr` 终于派上用场。

这带来一个纪律：**发射 `br` 之后再往同一个块里写任何指令都是非法的**。所以我们每处理完一个分支体，都要问一次“这个块是不是已经被 `return` 之类的终结了？”——没终结才补 `br merge`。这和上一轮 tail 的处理是同一个模式（先 lower、再查 `terminator`）。

##### ② 结果槽：不用 phi 的代价与收益

`if` 有值，两个分支各算各的，汇合点怎么拿到“刚才走的那条路的返回值”？

LLVM 的正统答案是 **phi 节点**：`%r = phi i32 [ %a, %then ], [ %b, %else ]`。但 phi 有个苛刻前提——每个前驱块必须恰好提供一条入边，而且名字必须在**支配**该位置的作用域内。一旦分支里再嵌套 `if`/`loop`/`return`，维护这些约束很容易出错。

我们的设计文档冻结的方案是 clang `-O0` 的土办法：**entry 里开一个结果槽，每个分支把自己的值 `store` 进去，merge 里 `load` 出来**。代价多两条内存指令，收益是：

- 不需要支配关系分析，多深的嵌套都不会错；
- 后面真实优化器跑 `mem2reg` 会把槽提升回 phi，零损失。

什么时候需要槽？**`if` 有 else 且值不是 `()`/`!`**。没有 else 的 `if` 语义强制值是 `()`（`requireAssignable(thenType, UnitType, "if without else")`），不需要槽，形状退化成两块：

```llvm
  br i1 %cond, label %then0, label %merge1
then0:
  ...语句...
  br label %merge1
merge1:
```

##### ③ Builder 要补三个小能力

现在 `IrBuilder` 只会“新建块并切过去”（`newBlock`），但 `if` 需要**先把三个块都建出来**（因为 entry 的 `br` 要引用 then/else 的标签，分支末尾的 `br` 要引用 merge 的标签，而它们此刻还没开始填内容）：

- `createBlock(hint)`：只创建、追加、**不切换**，返回 `IrBlock`；
- `switchTo(block)`：把 `current` 切到某个已存在的块；
- `br(label)` / `condBr(cond, true, false)`：两个终结指令的便捷方法。

建块的顺序决定打印顺序：`then → else → merge`，这样输出读起来就是自然的从上到下；LLVM 本身不关心块的出现顺序，但人看的时候在乎。

##### ④ 分支体 = 块表达式，需要抽一个 `lowerBlock`

`if` 的两个分支都是 `BlockExprNode`（`{ 语句...; 尾表达式 }`），lowering 规则和函数体完全一样：逐条 lower 语句（遇到终结就停），再 lower 尾表达式作为块的值。这段逻辑目前**内联在 `lower()` 里**，现在要被 `if`、`while`、`loop`、独立的块表达式一起复用，所以抽成：

```kotlin
private fun block(b: BlockExprNode): IrValue? {
    for (stmt in b.statements) {
        if (builder.current.terminator != null) break
        lowerStmt(stmt)
    }
    return if (builder.current.terminator != null) null else b.tail?.let { lowerScalar(it) }
}
```

函数体的 lowering 也可以顺势改成“`block(body)` + 补 ret”。

##### ⑤ 发散：分支里 `return` 了怎么办

```rx
fn f(c: bool) -> i32 { if c { return 1; } else { 2 } }
```

- `then` 块 lower 完 `return 1` 后**已经终结**（`ret i32 1`），不能再补 `br merge`；`else` 块照常 `store 2; br merge`；
- 两个分支**都** `return` 时（`if c { return 1 } else { return 2 }`），merge 块没有任何前驱。我们的选择：**照样建 merge、照样往里生成后续代码**——LLVM 允许没有前驱的块，那些代码是死代码但合法，函数体最后补 `ret`/`unreachable` 的逻辑会把它收尾。语义阶段的 `diverges` 标记只是告诉我们“后面不可达”，但不可达 ≠ 不能生成合法 IR。这样实现最简单，不需要传播“当前位置不可达”的状态。

##### ⑥ 两个小陷阱

- **条件是 `i1`**：`a > b` 的 `icmp` 结果就是 `i1`，bool 变量 `load` 出来也是 `i1`，直接喂给 `br i1`，不用任何转换。但如果条件表达式自身发散（`if return 1 { }`——语义允许 `!` 赋值给 bool 吗？大概率拒），lower 完条件要先看 `terminator`，发散了就整个 `if` 不生成。
- **`else if`**：`elseBranch` 的类型是 `ExprNode`，可能是 `BlockExprNode`（`else { }`）也可能是另一棵 `IfExprNode`（`else if`）。前者走 `block()`，后者直接递归 `lowerScalar()`——嵌套 `if` 会在 else 块里继续建自己的 then/else/merge，天然就对了。

#### 三、算法草图

```kotlin
private fun lowerIf(expr: IfExprNode): IrValue? {
    val cond = lowerScalar(expr.condition) ?: throw ...
    if (builder.current.terminator != null) return null      // 条件发散

    val type = model.typeOf(expr)
    val slot = if (type == UnitType || type == NeverType) null else builder.alloca(type, alignOf(type))

    val thenB = builder.createBlock("then")
    val elseB = builder.createBlock("else")
    val mergeB = builder.createBlock("merge")
    builder.condBr(cond, thenB.label, if (expr.elseBranch != null) elseB.label else mergeB.label)

    builder.switchTo(thenB)
    val thenValue = block(expr.thenblock)
    if (builder.current.terminator == null) {
        if (slot != null) builder.store(type, thenValue!!, slot)
        builder.br(mergeB.label)
    }

    if (expr.elseBranch != null) {
        builder.switchTo(elseB)
        val elseValue = if (expr.elseBranch is BlockExprNode) block(expr.elseBranch as BlockExprNode)
                        else lowerScalar(expr.elseBranch)
        if (builder.current.terminator == null) {
            if (slot != null) builder.store(type, elseValue!!, slot)
            builder.br(mergeB.label)
        }
    }

    builder.switchTo(mergeB)
    return slot?.let { builder.load(type, it) }
}
```

改动清单：`Ir.kt` 加 `createBlock`/`switchTo`/`br`/`condBr`（约 15 行），`IrLowering.kt` 加 `block()` 重构 + `lowerIf`（约 70 行），总共 90 行上下，远低于 300 行限制。

一个已知的暂缓项：语义在 `if` 条件、两个分支上都记录了 `adjustmentOf`（比如 `if &b` 的解引用），我们还没有“应用 adjustment”的机制，Phase 2 先只支持同型标量分支；等引用/聚合那块再来接。

确认没问题我就开始写。

---

## 20. 2026-12-06 — ok，我总体理解了，请你现在开始if功能的完成吧

**你**

> ok，我总体理解了，请你现在开始if功能的完成吧

**Copilot**

开始实现。先给 `IrBuilder` 补三个能力和一个 `unreachable`（两分支都发散时给 merge 收尾）：

`if` 完成，新增 ~75 行（`Ir.kt` 25 + `IrLowering.kt` 50）。

#### 实现要点

**`IrBuilder` 四个新能力**：

```kotlin
fun createBlock(hint: String): IrBlock   // 只创建追加，不切换
fun switchTo(block: IrBlock)             // 切换 current
fun br(target: String)
fun condBr(cond: IrValue, ifTrue: String, ifFalse: String)
fun unreachable()
```

**`block()` 抽取**——函数体的语句循环/尾表达式逻辑变成独立函数，`lower()` 简化为三行（`block(body)` + 补 ret），后继 `if`/`while`/`loop` 复用。

**`lowerIf`** 按上一轮的草图实现，两处值得注意：

- `reachesMerge` 标志：某个分支被 `return` 终结就不补 `br`；**两个分支都终结**时 merge 块没人跳进来，给它补一条 `unreachable`，同时返回 null——于是函数体尾部的 `ret(tail!!)` 因为 terminator 已存在而被跳过，避免 NPE（上一轮踩过的同类坑这次提前堵上了）。
- `elseBranch` 是 `ExprNode`：`else { }` 走 `block()`，`else if` 递归 `lowerScalar()`，两种写法零特殊处理。

#### 生成的 IR

**值 if**（`max`）——三块 + 结果槽：

```llvm
  %t4 = icmp sgt i32 %t2, %t3
  br i1 %t4, label %then0, label %else1
then0:
  %t6 = load i32, ptr %t0
  store i32 %t6, ptr %t5      ; 结果槽
  br label %merge2
else1:
  %t7 = load i32, ptr %t1
  store i32 %t7, ptr %t5
  br label %merge2
merge2:
  %t8 = load i32, ptr %t5
  ret i32 %t8
```

**两分支都 `return`**（`both`）——merge 无前驱，收 `unreachable`：

```llvm
entry:
  br i1 %t1, label %then0, label %else1
then0:
  ret i32 1
else1:
  ret i32 2
merge2:
  unreachable
```

**分支发散不均衡**（`div`）——then 直接 `ret`，else 落回 merge，merge 的 `load` 只会从 store 过的那条路到达：

```llvm
then0:
  ret i32 1
else1:
  store i32 2, ptr %t2
  br label %merge2
merge2:
  %t3 = load i32, ptr %t2
  ret i32 %t3
```

**无 else 的 if**——false 边直达 merge，没有结果槽：

```llvm
  br i1 %t2, label %then0, label %merge1
then0:
  %t3 = call i32 (ptr, ...) @printf(...)
  br label %merge1
merge1:
```

覆盖的场景：值 if、else-if 链、嵌套 if、无 else、单边发散、双边发散、`let x = if ...`，全部通过 `llvm-as`；11 个既有用例回归全绿。

下一个建议按 `while` → `loop`/`break`/`continue` → `&&`/`||` 的顺序做。`while` 的结构和 `if` 同源（`cond`/`body`/`end` 三块，body 末尾跳回 cond），但会引入**回边**和 `continue` 的目标问题；`loop` 带值 break 需要结果槽 + `LoopInfo`。继续吗？

---

## 21. 2026-12-06 — 先开始while吧

**你**

> 先开始while吧

**Copilot**

`while` 完成，只加了 ~25 行。

#### 实现

```kotlin
/** `while` 恒为 `()`：cond / body / end 三块，body 末尾跳回 cond（回边）。 */
private fun lowerWhile(expr: WhileExprNode): IrValue? {
    val condBlock = builder.createBlock("while.cond")
    val bodyBlock = builder.createBlock("while.body")
    val endBlock = builder.createBlock("while.end")
    builder.br(condBlock.label)

    builder.switchTo(condBlock)
    val cond = lowerScalar(expr.condition) ?: throw IrUnsupported("unit while condition")
    val condOk = builder.current.terminator == null
    if (condOk) builder.condBr(cond, bodyBlock.label, endBlock.label)

    builder.switchTo(bodyBlock)
    if (condOk) {
        block(expr.block)
        if (builder.current.terminator == null) builder.br(condBlock.label)
    } else {
        builder.unreachable() // 条件发散：循环体永远到不了
    }

    builder.switchTo(endBlock)
    return null
}
```

两个容易想错的地方：

1. **条件指令必须生成在 `cond` 块里，而不是入口块里**。因为它是每轮循环都要重新计算一次的；`body` 末尾的 `br cond` 这条**回边**让同一份指令被反复执行——这正是循环在 SSA 形式里的本质（值不"变"，是控制流"绕回来"）。
2. `let` 在循环体里的槽是**entry 里开的一份**，每轮迭代都会重新 `store`，所以语义上等价于"每轮新变量"。

#### 生成的 IR

`sumTo`——最标准的循环形状：

```llvm
entry:
  ...
  br label %while.cond0
while.cond0:                       ; ← 回边跳回这里
  %t3 = load i32, ptr %t1
  %t4 = load i32, ptr %t0
  %t5 = icmp slt i32 %t3, %t4
  br i1 %t5, label %while.body1, label %while.end2
while.body1:
  ...sum += i; i += 1...
  br label %while.cond0            ; 回边
while.end2:
  %t11 = load i32, ptr %t2
  ret i32 %t11
```

`find`——体内带 `return` 的循环：`while.body1` 分叉到 `then3`（`ret i32 %t7`）和 `merge4`（自增后 `br cond0`），`while.end2` 里是循环跑完后的 `-1`。因为 `while.end2` 是在 if 之前创建的，打印顺序上它出现在 `then3` 前面——**LLVM 不要求块按执行顺序排列**，标签才是真相。

`table`——嵌套循环：内层 `while.end5` 自增 `i` 后 `br` 外层 `cond0`，各层的 cond/body/end 块互不干扰（块名计数全局递增，`while.cond3`、`while.body4` 不会撞车）。

覆盖：计数循环、体内 `return`、嵌套 `while`、`while false {}`，`llvm-as` 全过；12 个用例回归全绿。

#### 下一块：`loop` + `break`/`continue`

这是 Phase 2 里最需要"上下文"的部分：

- 需要在 lowering 里维护一个**循环栈**（`LoopContext(continueTarget, breakTarget, resultSlot)`）；
- `break` → `br end`（如果 `loop` 是表达式形式 `let x = loop { break 5; }`，还要先把值 `store` 进结果槽）；
- `continue` → `br cond`（`while`）或 `br body`（`loop`，因为 `loop` 没有条件块）；
- `loop { }` 的 body 末尾无条件 `br body`（无限循环），除非所有出口都是 `break`/`return`——这时块链里会出现没有前驱的块，规则和 `if` 一样处理。

语义侧已经准备好了 `model.loopOf` / `model.breakTargetOf` / `model.continueTargetOf`。继续吗？

---

## 22. 2026-12-06 — ok

**你**

> ok

---

## 23. 2026-12-06 — 现在我们开始loop break continue，我已经明白了这个部分…

**你**

> 现在我们开始loop break continue，我已经明白了这个部分的基本思想，但是这个循环栈是做什么用的？请你具体解释一下

**Copilot**

循环栈正好是这轮最核心的机制，先讲透再写。

语义侧已经把"break/continue 属于哪个循环"解析好了（`model.breakTargetOf` 返回 `LoopInfo`），但 `LoopInfo` 里**没有 IR 标签**——那是 lowering 时才生成的。循环栈正是这两者之间的桥。具体讲：

#### 为什么需要循环栈

考虑嵌套：

```rx
while i < 3 {          // 外层：lowerWhile 建了 while.cond0 / while.body1 / while.end2
    loop {             // 内层：lowerLoop 建了 loop.body3 / loop.end4
        break;         // 这个 break 该跳 loop.end4
    }
    i += 1;
}
```

`lowerScalar` 是**深度递归**的：处理到 `BreakExprNode` 时，调用栈可能是 `lowerStmt → block → lowerScalar → lowerIf → lowerStmt → lowerScalar(break)`，中间隔了好几层。而 `loop.end4` 这个标签只存在于 `lowerLoop` 的局部变量里——**早在那层递归返回前就"看不到"了**。

语义给的 `LoopInfo` 告诉了我们"目标是哪个循环"（用引用相等能看出是内层还是外层），但不告诉我们"跳哪个块"。所以：

> **循环栈 = `LoopInfo → IR 标签` 的映射表，在 lowering 循环体期间一直可见。**

```kotlin
private class LoopContext(
    val info: LoopInfo,          // 语义身份，用来和 breakTargetOf/continueTargetOf 比对
    val continueTarget: String,  // continue 跳这
    val breakTarget: String,     // break 跳这
    val slot: IrTemp?,           // loop 的结果槽（while 没有）
) { var broken = false }
```

入循环体前 `push`，出循环体后 `pop`；`break` 时**从栈顶往下找** `it.info === model.breakTargetOf(expr)` 的那一项。栈深 = 嵌套深度，内层后入栈所以先被找到——嵌套语义自动正确。这也是 clang 的 `BreakContinueStack`、rustc 的 loop scope 队列的做法。

**为什么不把 ctx 作为参数一路传下去？** `lowerScalar` 被十几个地方递归调用（binary、call、if……），加一个参数要改所有签名；而"当前所在循环"本来就是一种**隐式上下文**，用栈最自然。

栈里三个字段各有用途，注意 `while` 和 `loop` 的 `continueTarget` 不同：

| | continue 跳转目标 | break 跳转目标 | 结果槽 |
|---|---|---|---|
| `while` | `while.cond`（重新检查条件） | `while.end` | 无（语义禁止 while 的 break 带值） |
| `loop` | `loop.body`（无条件开新一轮） | `loop.end` | 有（`break v` 先 store 再跳） |

还有一个 `broken` 标志：`loop` 结束后 end 块有没有前驱只能靠它判断——lowering 过一个指向本循环的 break 就置 true。没有 break 的 `loop {}` 是发散的（语义类型 `!`），end 要补 `unreachable`。

图景清楚了，开始写。

用户在 `lowerWhile` 里加了注释，我保留它们，接着把循环上下文接进去并补上三个新函数：

`loop` / `break` / `continue` 完成。你加在 `lowerWhile` 里的那两行注释我保留着，接着写完了三个新函数。

#### 代码

**循环栈**（前面讲过的 `LoopContext` + `ArrayDeque`）在两个循环里入栈/出栈：

```kotlin
// while：continue 跳到条件块，没有结果槽
val ctx = LoopContext(model.loopOf(expr), condBlock.label, endBlock.label, null)
loops.addLast(ctx)
block(expr.block)
loops.removeLast()
```

```kotlin
// loop：continue 跳回 body，break v 写结果槽
val ctx = LoopContext(info, bodyBlock.label, endBlock.label, slot)
```

**`break`/`continue` 靠"从栈顶向内匹配"定位目标块**：

```kotlin
private fun lowerBreak(expr: BreakExprNode): IrValue? {
    val ctx = loops.last { it.info === model.breakTargetOf(expr) }
    val value = expr.value?.let { lowerScalar(it) }
    if (builder.current.terminator != null) return null
    if (value != null) builder.store(ctx.info.resultType!!, value, ctx.slot!!)
    builder.br(ctx.breakTarget)
    ctx.broken = true
    return null
}
```

`slot!!` 是安全的：语义规定只有 `loop` 接受带值 break（`while` 会报 "does not accept a break value"），而 `loop` 只要有带值 break，`resultType` 就非 Unit，槽必然存在。

**`loop` 的收尾**：

```kotlin
if (builder.current.terminator == null) builder.br(bodyBlock.label) // 无限循环回边
builder.switchTo(endBlock)
if (!ctx.broken) { builder.unreachable(); return null }             // 没有 break ⇒ 发散
return slot?.let { builder.load(type, it) }
```

#### 生成的 IR

**带值 break**（`let x = loop { i += 1; if i*i > n { break i; } };`）：

```llvm
loop.body0:
  ...
  br i1 %t10, label %then2, label %merge3
then2:
  %t11 = load i32, ptr %t1
  store i32 %t11, ptr %t3      ; break 值 → loop 结果槽
  br label %loop.end1
merge3:
  br label %loop.body0         ; 本轮没 break，继续循环
loop.end1:
  %t12 = load i32, ptr %t3     ; loop 表达式的值
  store i32 %t12, ptr %t2      ; ...再进 x 的槽
```

注意有两跳存储（break → loop 槽 → x 槽），这是"表达式 + 结果槽"策略的自然结果，`mem2reg` 之后都会消失。

**`continue`**（`while` 里跳过本轮剩余部分）：`then3: br label %while.cond0`——直接跳回**条件块**，而不是 body，这样条件会被重新求值；如果是 `loop` 里的 `continue`，就会跳回 `loop.body`。

**无限循环**（`fn spin() { loop {} }`）：

```llvm
entry:
  br label %loop.body0
loop.body0:
  br label %loop.body0      ; 自己跳自己
loop.end1:
  unreachable               ; 没人 break，end 无前驱
```

验证通过：if 里的 break、带值 break、while 里的 continue、while+loop 嵌套（栈按内向外匹配）、无 break 的 loop，全部过 `llvm-as`；13 个用例回归全绿。

#### Phase 2 只剩最后一块：`&&` / `||`

这是唯一一个"**运算符需要基本块**"的表达式：`a && b` 必须保证 `a` 为 false 时**根本不求值 `b`**（短路），所以不能用 `and i1` 指令，而要：

```llvm
  %a = ...
  br i1 %a, label %rhs, label %merge     ; && ：a 为 true 才去算 b
rhs:
  %b = ...
  br label %merge
merge:
  ; && 用 phi 或结果槽合并：a ? b : false
```

用结果槽的话：merge 前先 `store false`（或 true），rhs 块算完再 `store b`。而且这里可以**真正省掉 phi**：因为我们本来就只用结果槽。要继续吗？

---

## 24. 2026-12-06 — 我没太明白这个 && 和 || ，这个是用在cond中吗？

**你**

> 我没太明白这个 && 和 || ，这个是用在cond中吗？

**Copilot**

不是的——**`&&`/`||` 是普通的布尔二元表达式**，cond 只是它最常见的出现位置。语义层的 `checkLogical` 也只要求"两侧都是 bool、结果 bool"，没有任何"只能出现在条件里"的限制。它能出现的地方例如：

```rx
if a && b { }              // 条件（最常见）
while i < n && a[i] > 0 { } // 条件
let ok = a && b;           // let 初始化器
f(a || b);                 // 函数实参
return a && b;             // 返回值
println_i32((a && b) as i32); // 转成整数
```

之所以它特殊、需要基本块，**不是因为出现的位置，而是因为"短路"**：

- `a && b`：`a` 为 false 时，`b` **根本不能求值**（`b` 里的 `get_i32()`、打印、函数调用都不能发生），结果直接是 false；
- `a || b`：`a` 为 true 时，`b` 根本不能求值，结果直接是 true。

这就意味着"要不要执行 b"本身是一次**控制流决策**——所以必须 `br`。不能用 LLVM 的 `and i1` 指令：那会无条件把两边都算出来；也不能用 `select`：LLVM 的 `select` 按语义同样会求值两个操作数。

#### IR 形状（结果槽，仍然不用 phi）

```llvm
  %a = <算 a>
  store i1 false, ptr %slot      ; 先放好"短路时的答案"
  br i1 %a, label %logic.rhs0, label %logic.merge1   ; &&：a 为真才算 b
logic.rhs0:
  %b = <算 b>
  store i1 %b, ptr %slot         ; 走了 b，答案就是 b
  br label %logic.merge1
logic.merge1:
  %r = load i1, ptr %slot
```

关键是**分支之前先把短路答案写进槽**：如果 `a` 为 false，直接到 merge 时槽里已经是 false。`||` 唯一的区别是初始存 `true`、条件分支的两个目标反过来（a 为 true 直接去 merge）。

放在 cond 里时，`&&` 的 merge 块里那个 `load` 出来的 `i1` 就是 `if`/`while` 的 `condBr` 要的条件；放在 `let`、实参、返回值位置时，它就是那个表达式的值——**同一套生成逻辑，位置无关**。

嵌套也是递归自然成立：`a && b && c` 左结合为 `(a && b) && c`，外层 lowering 时先算 `a && b`（它自己建一组块、最后停在它的 merge），再拿这个值当外层的"a"。

现在实现：

---

## 25. 2026-12-07 — ok，现在我们开始phase 3，你认为我们应该从哪里开始，是从stru…

**你**

> ok，现在我们开始phase 3，你认为我们应该从哪里开始，是从struct开始还是从结构体开始，请你给出理由

**Copilot**

先纠一个小误会：**struct 和"结构体"是同一个东西**（struct 就是结构体的英文）。所以真正要选的是：**先做引用（`&` / `*` / place）还是先做结构体**。

我的结论是：**先引用，再结构体，最后方法**。理由如下。

#### 1. 三者共用同一个底座：place（左值/地址）

Phase 3 的核心不是某个语法，而是"**一个表达式能不能算出地址**"这件事。看这几个东西在 IR 里本质是什么：

| Rx 写法 | 语义模型给的 | IR 要做的 |
|---|---|---|
| `&x` | `PlaceInfo(Local(x), [])` | 直接返回 `%x` 这个 alloca 的地址 |
| `*p` | `PlaceInfo(Local(p), [DerefRef])` | 从 `%p` 里 `load ptr` |
| `s.f` | `PlaceInfo(Local(s), [Field(owner, 2)])` | `gep %rx$S, ptr %s, 0, 2` |
| `self.f` | `PlaceInfo(Local(self), [DerefRef, Field(...)])` | load 出对象地址，再 GEP |

它们是**同一个函数的四种投影组合**。所以顺序问题的本质是：先把这个 `lowerPlace` 的哪一段做扎实。

#### 2. 为什么引用在前

```mermaid
graph LR
    P[lowerPlace 地址机制] --> R[&x / *p 引用]
    P --> F[struct 字段读写]
    R --> M[方法: &self + receiver 调整]
    F --> M
```

- **引用是最小、最纯的练习**：只用 `i32` 就能验收（`let p = &x; *p = 2;`），完全不碰结构体布局、聚合传参、sret 这些 ABI 问题。出了 bug，嫌疑人只有一个——地址算错了。
- **把变量都换成指针**：LLVM 里 `ptr` 就是 C++ 的 `T*`；`alloca` 相当于 `T x;`，`lowerPlace` 就是生成 `&x` 的那一步。用你已经熟悉的概念就能验证对错。
- 如果反过来先做 struct：字面量本身确实可以不碰 place，但**一读写字段就立刻需要 place**，等于绕一圈还是得先做它；更糟的是同时引入"字段布局对不对、聚合值怎么物化、结构体怎么传"三个变量，调试时会互相干扰（你没法判断是 GEP 下标错了还是 place 根算错了）。

#### 3. 为什么结构体第二、方法最后

- **结构体是给 place 增加一种投影**：等 `lowerPlace` 稳定后，`Field` 投影只是一条 `getelementptr`。而且语义阶段已经把 `FieldLayout`（字段下标、类型、布局）都算好了，IR 不需要自己数偏移——这和你熟悉的 `offsetof` 一样，但由 LLVM 帮你算。
- **方法是"拼装"**：`p.sum()` = 对 receiver 取地址（就是 `&p`）+ 按 mangled name 调函数 + 第 0 参数是 `self`（`&self` 时是 `ptr`）+ 按语义给的 adjustment 链（`DEREF_REF`/`BORROW_MUT`…）走一遍。前面零件齐了，方法几乎不剩新概念。
- 如果先做方法？它同时依赖字段访问和取地址，等于把最难的放最前面。

#### 4. 这个顺序下要守住的一条边界

Phase 3 的 struct **只做"住在栈上的结构体"**：局部变量、字面量、字段读写、`&self` 方法。
**按值传 struct / 返回 struct 推迟到 Phase 4**——那才涉及"调用方复制 + `sret`"，是真正麻烦的 ABI 部分。这样 Phase 3 每一步都能用小样例独立验证。

#### 5. 建议的下一轮具体动作

下一轮我们做 **`lowerPlace`（Local 根 + 零投影）+ `&e` + `*p`**，预计 100 行上下，验收样例：

```rx
fn main() {
    let mut x = 1;
    let p = &mut x;
    *p = 2;            // 通过指针写
    println_i32(*p);   // 通过指针读 → 2
}
```

跑通 `llvm-as` 之后，再进 struct 的类型/字面量/字段。常量（`Self::N`）是独立的小东西，可以最后顺手做掉。

同意的话我就开始写第一部分。

---

## 26. 2026-12-07 — 对，我就是想问引用，那请你先告诉我需要做哪些事情，确定一下整体

**你**

> 对，我就是想问引用，那请你先告诉我需要做哪些事情，确定一下整体

**Copilot**

好，那我们把"引用"这一块的整体方案定下来。先给结论：**这轮的核心不是"加两个操作符"，而是把 `place`（地址计算）从"只支持局部变量"升级成"按语义模型给的 root + projections 走"**。`&`、`*` 都只是它的两个使用方。

#### 一、这轮要做的四件事

| # | 能力 | 说明 |
|---|---|---|
| 1 | `lowerPlace(expr) -> 地址` | 表达式 → 存放它的内存地址（就是 C++ 里的 `&expr`） |
| 2 | `&e` / `&mut e` | 把地址当**值**用；IR 里零条指令（临时值除外） |
| 3 | `*p` | 当**左值**（place）时是"取 p 里存的地址"；当**右值**时再 `load` 一次 |
| 4 | `RefType` 当标量 | 引用可以当局部变量、参数、返回值；`alloca ptr` + `align 4` |

#### 二、语义模型已经替我们准备好了

不用再做任何名字解析，`model.placeOf(expr)` 直接给出结构（`PlaceInfo`）：

```
PlaceInfo(root, projections, type, mutable, underShared)
```

| 语义记录的位置 | 我们怎么用 |
|---|---|
| `&e`：语义把 **e** 登记成 place（非 place 的 `&mut 3` 登记为 `Temporary(e)`） | `reference()` 对 `e` 调 `lowerPlace` |
| `*p`：语义把 **`*p` 这个节点本身**登记成 place，projections 末尾是 `DerefRef` | `lowerPlace(*p 节点)` 直接可用 |
| root = `Local(symbol)` | 地址就是它的 `alloca` 槽（不用发指令） |
| root = `Temporary(expr)` | 把 `expr` 求值一次，`alloca` 一个临时槽存进去 |
| projection = `DerefRef` / `DerefBox` | 从当前地址 `load ptr`（两者在 IR 里完全同形） |
| projection = `Field` / `ArrayIndex` / `VecIndex` | 这轮不做（Field 是下一轮 struct 的内容） |

#### 三、IR 里到底长什么样

```rx
let mut x = 1;
let p = &mut x;
println_i32(*p);
*p = 2;
```

```
%x = alloca i32          ; entry
%p = alloca ptr          ; entry
store i32 1, ptr %x
store ptr %x, ptr %p     ; &x = x 的地址，零指令
%t = load ptr, ptr %p    ; *p 作为 place = p 里存的地址
%v = load i32, ptr %t    ; 作为值再 load 一层
store i32 2, ptr %t      ; *p = 2 写的是这个地址
```

关键点（和 Rust 一样）：

- `&x` 和 `&mut x` 生成的 IR **完全相同**，都是 `ptr`；可变性只是语义检查，不改变表示。
- `x` 作为值要 `load`，`&x` 不要；`*p` 当值要 `load` 两次（指针 + 值），当 place 只 `load` 一次（指针）。
- `&&x` 是"引用变量的槽的地址"，即 `&&i32`，**不是**自动解引用——自动解引用只出现在方法接收者和运算符的 adjustment 里，那是后面的事。

#### 四、代码改动清单

只动 `IrLowering.kt`，`Ir.kt` 一行不用改（`alloca/load/store`、参数和返回值的打印已经能处理 `RefType` → `ptr`）。

1. 新增 `lowerPlace(expr): IrValue?`
   - `Local` → `slots[symbol]`
   - `Temporary` → `lowerScalar` 一次 + `alloca` + `store`
   - 按 projections 逐个折叠，`DerefRef`/`DerefBox` → `load ptr`；其余 → `IrUnsupported`
2. 新增 `reference(expr)`：`lowerPlace(expr.operand)`；`&`/`&mut` 同一份代码
3. `unary()` 的 `DEREF`：`load(model.typeOf(expr), lowerPlace(expr)!!)`
4. `assign()` 里现有的 `place()` 整个替换成 `lowerPlace()`——`*p = v`、`*p += v` 自然就通了
5. `isScalar()` 加 `type is RefType`；`alignOf()` 加 `RefType → 4`

（现有 `place()` 只是 `lowerPlace` 的一个特例：只处理 Local、零投影，写死在赋值里。这次就是把它一般化。）

#### 五、这轮明确不做的边界

| 不做 | 放到 |
|---|---|
| `Field` / `ArrayIndex` / `VecIndex` 投影（GEP） | 下一轮 struct |
| 运算符操作数上的 adjustment（`&a + &b`、`p == q`、`-&x`） | Phase 4 `scalar-reference-operators` |
| 方法 receiver 的自动借用/重借用 | 方法那一轮 |
| `Box::new` 与 `DerefBox` 的真实用例 | Phase 5（代码同形，不急着测） |
| struct/数组按值传参、sret | Phase 4 |

#### 六、验收样例

```rx
// 1. 通过引用读写
let mut x = 1;
let p = &mut x;
*p = 2;
println_i32(*p);          // 2

// 2. 引用参数
fn inc(p: &mut i32) { *p += 1; }

// 3. 引用返回（会用到 if 结果槽存 ptr）
fn pick(a: &i32, b: &i32, first: bool) -> &i32 {
    if first { a } else { b }
}

// 4. 嵌套
let pp = &p;
println_i32(**pp);

// 5. 临时物化（官方 evaluation-order 用例会用到）
*dest(&mut x) = 10;       // *函数调用 作为赋值目标
```

验收流程照旧：`make compiler` → `./scripts/rxc --stage ir` → `llvm-as` → 回归 `/tmp/rx-p1b` 的全部老用例。

你确认这个方案的话，我就按 1→5 的顺序开始写，估计 60 行左右。

---

## 27. 2026-12-07 — 开始吧，写的时候注意在关键的地方加上注释，辅助我理解

**你**

> 开始吧，写的时候注意在关键的地方加上注释，辅助我理解

**Copilot**

结构体做完了，`make compiler` 通过，**27/27 用例通过 `llvm-as`**（14 个 Phase 1/2 回归 + 8 个引用 + 5 个 struct）。先回答你的问题：

#### "按顺序生成槽位来 alloca" —— 不是这样

结构体**只有一块 alloca**，类型是 `%rx$S`，不是每个字段一个槽：

```llvm
%rx$Inner = type { i32, i1 }
%rx$Outer = type { %rx$Inner, i32 }

%t1 = alloca %rx$Outer, align 4        ; 整个结构体一块
%t5 = getelementptr inbounds %rx$Outer, ptr %t1, i32 0, i32 0   ; .inner
%t7 = getelementptr inbounds %rx$Outer, ptr %t1, i32 0, i32 1   ; .n
```

- 字段偏移不用我们算：LLVM 根据 `%rx$S = type { ... }` 自己算，GEP 只要给 `i32 0, i32 字段下标`（和 C 的 `&s.field` 一样，由编译器算 offset）。
- **声明顺序**决定字段下标（语义的 `FieldLayout.index`）；LLVM 的结构体布局规则（bool 1 字节、i32 对齐 4、顺序排列）和语义 `LayoutPass` 的约定一致。
- 字面量的**求值顺序**是源码顺序（`S { y: [..], x: f() }` 先算 y 的字段），写进哪个位置看声明下标——所以"顺序"有两层含义，不要混。

#### 关键设计：聚合值在 IR 里就是一个"地址"

这和标量不一样，是这轮最重要的模型：

| | 标量 (`i32`/`bool`/引用) | 结构体 |
|---|---|---|
| 值是什么 | 寄存器里的一个值 | **指向存储的 `ptr`**（数据住在一段内存里） |
| 读 | `load i32` | 原样返回地址（不复制） |
| 写/赋值 | `store i32` | `load %S` + `store %S`（整体按位复制） |

代码里就是两个小函数 `readValue` / `writeValue`，`let`、`if`/`loop` 结果槽、`break` 载荷、赋值、`*p`、字段访问全都走它们。所以：

- `let b = a;`（struct 拷贝）→ 先 `load %rx$S` 再 `store`，`b.x = 8` 不会影响 `a`；
- `let t = if c { S{x:4} } else { S{x:5} };` 直接可用——`if` 的结果槽就是一块 `%rx$S`；
- `&mut s.x` 也直接可用：`lowerPlace` 里 Field 投影就是一次 GEP。

#### 这轮加了什么

1. `Ir.kt`：`IrTypeDef` + `IrModule.typeDefs`（打印 `%rx$S = type { ... }`）；`IrBuilder.fieldPtr()`（GEP）及打印。
2. 类型定义按依赖顺序输出（struct 套 struct 时先输出被依赖者）；含 `Vec` 字段的结构体暂不输出——Vec 的命名类型是 Phase 5 的事。
3. `lowerPlace` 增加 `Projection.Field` → GEP；`lowerScalar` 增加字段访问和结构体字面量。
4. 字面量：开一块 `%rx$S` 槽 → 按源码顺序求值 → 按声明顺序写字段 → 返回槽地址。
5. 边界：**按值传 struct / 返回 struct** 需要调用方复制和 `sret`，明确报 `IrUnsupported`（退出码 3），留给 Phase 4。所以 `t14`（struct 参数）和 `t15`（struct 返回值）是故意失败的。

#### 验证

- 基础读写：`Point { x, y }`、`p.x = 10`、`p.y += 5`；
- 嵌套：`Outer { inner: Inner { ... }, n }`，`o.inner.a` 生成两段 GEP；
- 引用字段：`let p = &mut s.x; *p = 9;`；
- `if` 产出 struct、临时值 `S { x: 2 }.x`、struct 整体赋值；
- 官方 `structs-and-fields` 用例仍卡在 Phase 4 的"按值传参/返回 + 数组字段下标"，符合预期。

文档和仓库记忆已更新。

#### 下一步：方法

方法其实只差"拼装"，需要做：

1. 函数内部的 `self`：`&self` 是第 0 个参数（`ptr`），`self.x` 的 `PlaceInfo` 是 `Local(self) + [DerefRef, Field]`——现有机制直接能翻；
2. 定义侧：`impl S { fn f(&self, ...) }` 的 mangled name（语义已给）和 `selfParam` 不再拒绝；
3. 调用侧：`MethodCallExprNode` 用 `model.methodTargetOf(call)` 拿目标 + receiver adjustment 链（`BORROW_SHARED`/`BORROW_MUT`/`DEREF_REF`），先算 receiver 地址再当第 0 个实参；
4. 先只支持 `&self`/`&mut self`，按值 `self` 归 Phase 4。

要开始方法吗？

---

## 28. 2026-12-07 — fieldPtr返回的是什么，请你举个例子说明

**你**

> fieldPtr返回的是什么，请你举个例子说明

**Copilot**

先把"方法"这个概念的外壳剥掉：**IR 里没有"方法"这种东西，它就是一个普通函数，只是第 0 个参数固定是 `self`**。`impl` 块的作用只是把函数名挂到某个结构体的名字空间里，并决定 `self` 的形态。下面分四层说明。

#### 1. Rx 里的方法长什么样

```rx
struct Counter { value: i32 }

impl Counter {
    fn new() -> Self { Self { value: 0 } }        // 关联函数：没有 self
    fn value(&self) -> i32 { self.value }         // 只读方法
    fn add(&mut self, x: i32) { self.value += x; } // 可写方法
    fn owned(self) -> i32 { self.value }          // 按值方法
}
```

三种 `self` 和 C++ 对照：

| Rx | 含义 | C++ 类比 | IR 表示 |
|---|---|---|---|
| `fn value(&self)` | 只读借用 | `const Counter* this` | `ptr`（标量） |
| `fn add(&mut self, ...)` | 可写借用 | `Counter* this` | `ptr`（和上面一样） |
| `fn owned(self)` | 按值拿走整个对象 | `Counter self` 值传递 | 聚合，Phase 4 |
| `fn new()` | 关联函数 | 静态成员函数 | 就是普通函数 |

注意第二列：`&self` 和 `&mut self` 在 IR 里**完全一样**，都是 `ptr`；可变性只影响语义检查（能不能写、能不能同时存在别的借用）。

#### 2. 点调用是语法糖

```rx
c.add(4);
Counter::add(&mut c, 4);   // 完全等价，官方用例两种都出现了
```

- `c.add(4)` → 语义给出 `MethodTarget.Inherent(owner, symbol, signature, adjustment)`；
- `Counter::add(&mut c, 4)`（UFCS）→ 语义给出 `CallTarget.AssociatedFunction(..., explicitSelf = true)`，签名里 self 已经被摊成第一个普通参数。
- 两种最终都调用同一个符号：`Counter::add` 的 mangled name 是 `rx$Counter$add`（`$` 在 LLVM 标识符里合法，用户标识符里不会出现，所以不会撞名）。

#### 3. 语义已经替我们算好的四样东西

这轮 IR 基本是"消费"这些信息，不需要重新做名字解析：

1. **目标**：`model.methodTargetOf(call)`，里面带 owner、函数符号、签名；
2. **签名**：`signature.paramTypes` **不含 self**，`signature.selfParam` 告诉你 self 是值还是 `&`/`&mut`；
3. **符号名**：`model.functionOf(symbol.node).mangledName`，以及方法体的 `FunctionInfo.selfLocal`；
4. **receiver adjustment**：`adjustment.steps`，从 receiver 表达式走到 self 形参的"路线图"。

第 4 点最关键，举官方用例里的真实例子：

| 调用 | receiver 类型 | self 形参 | steps |
|---|---|---|---|
| `c.add(4)` | `Counter` | `&mut Counter` | `[BORROW_MUT]` |
| `r.add(2)` | `&mut Counter` | `&mut Counter` | `[REBORROW_MUT]`（重新借，不搬走） |
| `b.add(1)` | `Box<Counter>` | `&mut Counter` | `[DEREF_BOX, BORROW_MUT]` |
| `r.value()` | `&mut Counter` | `&Counter` | `[DEREF_REF, BORROW_SHARED]` |

这五种 step 只有三种机器动作：

- `DEREF_REF` / `DEREF_BOX`：当前手里是"地址的地址"，`load ptr` 一层；
- `BORROW_SHARED` / `BORROW_MUT`：要的是对象的地址，而地址我们本来就有（place 的地址），零指令；
- `REBORROW_MUT`：把指针值本身当实参传出去。

所以 IR 侧写一个小的"按 steps 走"的循环就够了，不用理解借用检查。

#### 4. IR 这轮实际要改什么

**定义侧**（方法体）：

- 去掉 `selfParam != null` 的拒绝，函数参数变成 `self + paramTypes`：`&self`/`&mut self` 就是 `ptr %p0`，照旧搬进 alloca 槽；
- 方法体里 `self.value` 的 `PlaceInfo` 是 `Local(self) + [DerefRef, Field]`（`&self`）或 `Local(self) + [Field]`（按值 self）——**现有 `lowerPlace` 已经能翻译，一行新机制都不用加**；
- `self` 在语义里已经是 `FunctionInfo.locals` 的第 0 个，槽位顺序天生正确。

**调用侧**：

- 新增 `MethodCallExprNode` 分支：先求值 receiver，按 `steps` 得到 self 实参，再从左到右求值显式实参，然后 `call` mangled name（求值顺序：receiver 先，实参后）；
- 已有的 `call()` 加一个 `CallTarget.AssociatedFunction` 分支即可——它的签名已经把 self 摊进第一个参数，和普通调用没区别；
- `Self::START` 这类关联常量：`path()` 增加 `AssociatedValue` → 常量值即可。

#### 5. 边界（这轮不做的）

| 不做 | 原因 |
|---|---|
| 按值 `self`（`owned`/`changed`） | 需要"复制整个结构体再传"，是 Phase 4 的聚合 ABI |
| `Box<Counter>` 上的方法 | 需要 Box 构造/`DerefBox` 的真实使用（`steps` 里已有 `DEREF_BOX`，代码同形，但没法创建 Box） |
| `derive(Clone)` / `PartialEq` 方法 | 需要生成函数体（Phase 5） |
| 数组 `.len()`、Vec 方法 | Phase 4/5 |

所以这轮的最小验收就是：

```rx
struct C { v: i32 }
impl C {
    fn new() -> Self { C { v: 7 } }
    fn get(&self) -> i32 { self.v }
    fn inc(&mut self) { self.v += 1; }
}
fn main() {
    let mut c = C::new();
    c.inc();
    println_i32(c.get());          // 8
    println_i32(C::get(&c));       // 8（UFCS）
}
```

要按这个范围开始写吗？大概需要改 `lower()` 的 self 参数处理、`methodCall()`、`CallTarget.AssociatedFunction` 三处，100 行以内。

---

## 29. 2026-12-08 — 好的，现在请你处理一下这一部分

**你**

> 好的，现在请你处理一下这一部分

**Copilot**

方法这块接通了，`make compiler` 通过，**32/32 用例通过 `llvm-as`**（14 个旧回归 + 8 引用 + 5 结构体 + 5 方法）。另外两个按设计退出 3。

#### 改了什么

**定义侧**

- `self` 成为第 0 个参数：`allParams = selfLocal + params`，`&self`/`&mut self` 都是 `ptr p0`；
- 方法体里 `self.x` 直接复用现有的 `lowerPlace`（`Local(self) + [DerefRef, Field]`），没有加任何新机制；
- 名字用语义给的 `rx$C$get`。

**调用侧**

- 新增 `MethodCallExprNode → methodCall()`：先求值 receiver，按语义的 `adjustment.steps` 得到 self 实参，再从左到右求值显式实参；
- steps 的翻译只有三种动作：
  - `DEREF_REF` / `DEREF_BOX` → `load ptr`；
  - `BORROW_SHARED` / `BORROW_MUT` → 当前地址（零指令）；
  - `REBORROW_MUT` / steps 为空 → 取指针值（`load ptr`）。
- UFCS `C::add(&mut c, 2)` 走 `CallTarget.AssociatedFunction`，和普通函数共用一个 `directCall`（语义已把 self 摊成第一个参数）；
- `Self::K` / `C::K` 走 `PathBinding.AssociatedValue`，读常量值。

#### 看真实 IR（m1）

```llvm
define i32 @rx$C$get(ptr %p0) {
entry:
  %t0 = alloca ptr, align 4
  store ptr %p0, ptr %t0        ; self 和普通参数一样搬进槽
  %t1 = load ptr, ptr %t0       ; self 是一个指针
  %t2 = getelementptr inbounds %rx$C, ptr %t1, i32 0, i32 0
  %t3 = load i32, ptr %t2
  ret i32 %t3
}
```

调用侧：

| Rx 写法 | 生成的调用 |
|---|---|
| `c.inc()`（c: `C`，收 `&mut`） | `call void @rx$C$inc(ptr %t0)` — BORROW 零指令 |
| `r.inc()`（r: `&mut C`） | `%t6 = load ptr, ptr %r` + `call @rx$C$inc(ptr %t6)` — REBORROW_MUT |
| `r.get()`（收 `&self`） | 只需一次 `load ptr` — DEREF_REF+BORROW_SHARED 合并 |
| `s.get()`（s: `&C`） | `load ptr` — steps 为空 |
| `C::add(&mut c, 2)` | `call void @rx$C$add(ptr %t0, i32 2)` |

#### 验证

- m1：基本方法 + 显式 self 字段写入 + UFCS + 复合赋值；
- m2：`&mut C` 调 `&mut self`（重借用）和 `&self`（解引用+再借用）、`&C` 直接调用；
- m3：`Self::K` 和 `C::K` 关联常量；
- m4：方法体内 while + `self.sum += i`；
- m5：临时 receiver `C { v: 9 }.get()`（Temporary place 物化）；
- `fail/m6`（按值 `self`）、`fail/m7`（返回 `Self`）按设计退出 3，留给 Phase 4。

另外把测试套件从 `/tmp` 挪到了 `dev/ir-tests/`（gitignored）——`/tmp` 被清理过两次，现在不会再丢。

#### 现在的缺口

官方 `methods-and-self` 用例卡在 `Counter::new() -> Self`（按值返回 struct），`structs-and-fields` 卡在按值 struct 参数/返回 + 数组字段下标——**都指向 Phase 4 的聚合 ABI**：

1. 按值 struct 参数：调用方复制，传 `ptr`；
2. 按值返回：隐藏 `sret` 参数，函数返回 `void`；
3. 按值 `self` 同 1；
4. 数组类型/字面量/下标（顺带）。

下一步建议进 Phase 4 的聚合 ABI，做完这两个官方用例大概率能过 IR 阶段。要继续吗？

---

## 30. 2026-12-08 — 请你为我解释一下ReceiverStep.DEREF_REF是用在那里了…

**你**

> 请你为我解释一下ReceiverStep.DEREF_REF是用在那里了，这里的selfArgument这个函数如何进行，请你具体用一个例子让我理解一下

**Copilot**

好，用 `m2.rx` 里的 `r.get()` 走一遍，这是 `DEREF_REF` 最典型的场景。

#### 1. `DEREF_REF` 是谁、在哪产生的

它来自语义的 `receiverSteps`（`ExprChecker` 里）：从 receiver 的**值类型**走到 self 形参的类型，路上遇到引用就记一条 `DEREF_REF`，最后再补一条 `BORROW_*`。

以 `r.get()` 为例：

```
r 的类型      = &mut Counter      （sourceType）
get 的 self   = &Counter          （byReference=true, mutable=false → actualSelf = &Counter）
```

语义的推导：

1. `sourceType(&mut Counter) != actualSelf(&Counter)`，也不是 `Counter`；
2. 当前是引用 → 记 `DEREF_REF`，当前类型变成 `Counter`；
3. `Counter == target` 且 self 是引用 → 记 `BORROW_SHARED`。

所以 `adjustment.steps = [DEREF_REF, BORROW_SHARED]`。

**注意区分**：`AdjustmentStep.DEREF_REF`（普通表达式的 coercion，比如 `&a + &b`）是另一张表，我们还没实现；`ReceiverStep.DEREF_REF` 只服务于方法 receiver，现在已经实现了。

#### 2. `selfArgument` 的不变量

函数里只有两个游标：

- `address`：**当前值住在哪**（一个地址）；
- `type`：**当前值是什么类型**。

`builder.load(type, address)` 就是"读出当前值"。

每一步对游标的操作：

| step | 含义 | 动作 |
|---|---|---|
| `DEREF_REF` | 当前值是个引用，它指向的对象就是新的当前值 | `address = load(type, address)`；`type = inner` |
| `DEREF_BOX` | 同上，只是解 Box | 同上，`type = element` |
| `BORROW_SHARED` / `BORROW_MUT` | 要的就是"当前值的地址" | 直接 `return address`，零指令 |
| `REBORROW_MUT` | 要的是"当前值本身"（一个 `&mut` 指针） | `return load(type, address)` |
| 循环走完 | receiver 值已经是 self 形参的样子（如 `&C` 对 `&self`） | `return load(type, address)` |

#### 3. 具体走一遍 `r.get()`

内存长这样：

```
%t0 = alloca %rx$C        ← c 的存储
%t1 = alloca ptr          ← r 的存储，里面放的是 c 的地址
store ptr %t0, ptr %t1    ← let r = &mut c;
```

调用 `r.get()`：

```
初始：address = %t1, type = &mut Counter
        （lowerPlace(r) 给的是 r 的槽，不是 c 的地址！）

step 1: DEREF_REF
        %t7 = load ptr, ptr %t1     ← 从 r 的槽里读出 c 的地址
        address = %t7, type = Counter

step 2: BORROW_SHARED
        要的就是当前值的地址 → return %t7（零指令）

结果：call i32 @rx$C$get(ptr %t7)
```

真实输出正是这样：

```llvm
%t7 = load ptr, ptr %t1        ; DEREF_REF：拿到 c 的地址
%t8 = call i32 @rx$C$get(ptr %t7)   ; BORROW_SHARED：地址直接当实参
```

关键理解：**`DEREF_REF` 那条 `load` 不是多余的**——`r` 是变量，槽里存的是指针；要拿到 `c` 的地址，必须先把指针从槽里读出来。读出来之后，"借用一个地址"本来就不需要任何指令，所以 `BORROW_SHARED` 是免费的。

#### 4. 和另外三种情况对比（同一份 m2）

| 调用 | steps | 生成的指令 |
|---|---|---|
| `r.get()`（`&mut C` 调 `&self`） | `[DEREF_REF, BORROW_SHARED]` | 一次 `load ptr`（DEREF_REF），BORROW 免费 |
| `r.inc()`（`&mut C` 调 `&mut self`） | `[REBORROW_MUT]` | 一次 `load ptr`（把指针值重新传出去） |
| `s.get()`（`&C` 调 `&self`） | `[]` | 一次 `load ptr`（循环外最后那行） |
| `c.inc()`（`C` 调 `&mut self`） | `[BORROW_MUT]` | 零指令，直接传 `%c` 的槽地址 |

再加一个能体现"链式"的例子（等 Box 可用后就会出现）：`r: &Box<C>` 调 `&self` 时 steps 是 `[DEREF_REF, DEREF_BOX, BORROW_SHARED]`——先 `load ptr` 拿到 Box 值，再 `load ptr` 拿到堆上 C 的地址，最后借用免费。

#### 5. 一句话总结

`address/type` 始终表示"当前值住在哪、是什么类型"；`DEREF_REF` 把"住在 address 的那个指针值"变成新的 address（所以要 `load`），`BORROW_*` 要地址（已有），`REBORROW_MUT` 和空 steps 要值（要 `load`）。语义给的 steps 把所有 borrow-check 的复杂度都消化掉了，IR 只是照着走一遍。

---

## 31. 2026-12-08 — 现在开始阶段4，这个阶段4需要做哪些工作？

**你**

> 现在开始阶段4，这个阶段4需要做哪些工作？

**Copilot**

Phase 4 的目标一句话：**让聚合（struct/数组）能按值传递和返回、数组能索引读写、引用能在运算符位置自动解引用**。下面按依赖顺序拆成四块。

#### 总览

| 块 | 内容 | 解锁的官方用例 |
|---|---|---|
| A | 聚合 ABI：按值参数、`sret` 返回、按值 `self` | `methods-and-self`、`structs-and-fields` 的 ABI 部分 |
| B | 数组：类型、字面量、下标、`.len()` | `arrays`、`aggregate-arguments-and-reference-fields` |
| C | 应用 adjustment：引用参与运算/比较/coercion | `scalar-reference-operators`、`reference-coercions`、`reference-lub` |
| D | 临时物化收尾 + 综合用例 | `comprehensive-*`、`evaluation-order-and-temporaries` |

#### A. 聚合 ABI（最先做）

现在 struct 只能"住在函数自己的栈上"，一旦跨函数就 exit 3。要做三件事：

1. **按值参数**：调用方复制，传指针；被调方把参数指针**直接当存储**用。
   ```
   调用方: %copy = alloca %rx$S
           load/store 复制实参 → %copy
           call @f(ptr %copy, ...)
   被调方: define void @f(ptr %p0) { ... }   ; %p0 就是 s 的存储，s.x 直接 GEP
   ```
   实现上：`slots` 从 `HashMap<LocalSymbol, IrTemp>` 改成 `IrValue`；聚合参数不放 alloca，直接映射到 `IrParamRef`；标量参数照旧 alloca+store。
2. **按值返回（sret）**：函数改成返回 `void`，多一个**最后一个**参数 `ptr %sret`；函数里所有返回点把值 `load+store` 到 `%sret`；调用方先分配结果槽，把它的地址当最后一个实参传进去，表达式值就是这块槽的地址（符合我们"聚合值=地址"的约定）。
3. **按值 `self`**：和 1 完全同一条路——调用方复制对象、传指针；方法体里 `self.x` 就是 `Local(self)+[Field]`（语义的 self 类型是 `S`，不再有 `DerefRef`）。

顺带把 `readValue`/`writeValue` 从"只认 StructType"泛化成"聚合（StructType / ArrayType）"，为 B 做准备。

#### B. 数组

- `[T; N]` 类型：`llvmType` 已经能打印 `[N x T]`，类型定义/字段/局部变量直接可用；
- 数组字面量：`[a, b, c]` 逐元素存入槽；`[x; N]` 只求值一次，再复制 N 份（N 从 `model.typeOf(lit) as ArrayType` 拿，不需要再算常量表达式）；
- 下标 place：`getelementptr inbounds [N x T], ptr %base, i32 0, i32 %idx`；
- `.len()`：`MethodTarget.ArrayLen`，长度直接从 receiver 的 `ArrayType.length` 得到；
- 数组整体拷贝（`let b = a;`）走 A 里泛化好的 `writeValue`。

这里有一个**必须做的重构**：现在的 `lowerPlace` 完全按 `PlaceInfo.projections` 走，而 `Projection.ArrayIndex` 里**没有下标表达式**（只有"这一步是下标"这个标记），所以 `a[i]`、尤其是 `a[i].b[j]` 没法翻。方案是把 `lowerPlace` 改成按 AST 结构递归（Path/Field/Index/Deref 各一个分支，`PlaceInfo` 只用来识别 Temporary 根），这是 Phase 4 里唯一动到已有代码结构的地方。

#### C. 应用 adjustment（引用运算符）

语义已经把所有 coercion 站点记进 `model.adjustmentOf(expr)`（`TypeAdjustment(from, target, steps)`），比如：

- `&a + &b`、`-&x`、`p == q`、`x += &y` → 操作数上记 `DEREF_REF`；
- `&mut T → &T` → `MUT_REF_TO_SHARED`（IR 里是零操作）；
- `Box<T> → T` → `DEREF_BOX`。

做法：新增 `lowerValue(expr) = lower 原值 + 按 steps 应用`，然后把所有**值位置**（运算符操作数、实参、返回、分支、字段值、数组元素……）从 `lowerScalar` 换成它；运算符的 opcode 选择要用调整后的目标类型（否则 `&a + &b` 会按 `ptr` 选 opcode）。

这块做完，`scalar-reference-operators` 和大部分 `reference-coercions` 就通了，之前"引用运算符 exit 3"的守卫可以删掉。

#### D. 收尾

- `f().x` 的临时物化已有（Temporary root），`make_array()[i]` 会在 B 之后自动可用；
- 复制策略先用整块 `load/store`（LLVM 会优化），`memcpy` 只在需要时再加；
- 逐个大综合用例跑，按缺口补。

#### 需要你确认的两个约定

1. **sret 放最后一个参数**（保持方法的 `p0 = self` 不变）；
2. **聚合实参永远先复制**，不把调用方变量的地址直接传进去（被调方可能修改参数，语义上必须是独立副本）。

#### 建议的推进方式

先做 **A（聚合 ABI）**，预计 120～150 行：`slots` 类型调整、聚合参数、sret、按值 self、以及把 `fail/m6`、`fail/m7` 变成通过。A 稳定后再做 B 的 `lowerPlace` 重构（那是最容易把已有用例改坏的一步，单独一轮做、跑全量回归）。

按这个顺序开始 A 吗？

---

## 32. 2026-12-08 — ok，我明白这个第一步如何返回一个整体的值了，请你对我的代码进行修改，其…

**你**

> ok，我明白这个第一步如何返回一个整体的值了，请你对我的代码进行修改，其实本质上还是要申请新的地址然后传递指针，然后在新地方进行修改对吗

**Copilot**

对，你理解得完全正确：**聚合跨函数传递的本质就是"谁需要值，谁就准备好一块存储，然后把指针传过去，由另一方在那块存储上读/写"**。只是有两个不同的"新地方"：

- **返回值**：调用方分配结果槽，把槽地址作为隐藏参数传给被调方，被调方把结果写进去；
- **按值参数**：调用方把实参**复制**到一块新槽，把副本地址传进去，被调方改的是副本，不会影响调用方的原变量。

这两条都已经实现了。

#### 具体改动

**被调方（定义侧）**

- `slots` 从 `IrTemp` 改成 `IrValue`：标量还是 alloca 槽；**聚合形参（含按值 `self`）直接映射到参数指针**，不再 alloca、不再 store——参数 ptr 就是它的存储；
- 聚合返回：`IrFunction.returnType = null`，参数表末尾多一个 `ptr %sret`；函数体尾表达式和 `return e` 都先 `writeValue` 到 `%sret`，再 `ret void`；
- 按值 `self` 和解引用链一起处理：steps 走完后复制一份，传副本地址。

**调用方（调用侧）**

- `callArguments`：实参从左到右求值，**聚合实参一律先复制**（`copyAggregate`：新 alloca + 整块 load/store）；
- `emitCall`：聚合返回值就新开结果槽、把槽地址作为最后一个实参、调用后表达式值 = 槽地址；
- `directCall`（普通函数/UFCS）和 `methodCall` 共用这两步；
- `isAggregate` 从"只认 StructType"泛化成 `StructType | ArrayType`，`alignOf(ArrayType)` 取元素对齐——为下一块数组提前铺路。

#### 真实 IR（m6 / m8）

```llvm
; fn owned(self) -> i32：参数 ptr 直接当对象存储
define i32 @rx$C$owned(ptr %p0) {
entry:
  %t0 = getelementptr inbounds %rx$C, ptr %p0, i32 0, i32 0
  %t1 = load i32, ptr %t0
  ret i32 %t1
}

; fn changed(mut self) -> Self：副本 + sret
define void @rx$C$changed(ptr %p0, ptr %sret) {
entry:
  %t0 = getelementptr inbounds %rx$C, ptr %p0, i32 0, i32 0
  %t1 = load i32, ptr %t0
  %t2 = add i32 %t1, 10
  store i32 %t2, ptr %t0        ; 改的是调用方复制出来的副本
  %t3 = load %rx$C, ptr %p0
  store %rx$C %t3, ptr %sret    ; 结果写进调用方给的槽
  ret void
}
```

调用处（`b.changed()`）：

```llvm
%t14 = load %rx$C, ptr %t1
store %rx$C %t14, ptr %t13     ; 复制一份给被调方
call void @rx$C$changed(ptr %t13, ptr %t15)
%t16 = load %rx$C, ptr %t15    ; 从结果槽取值
store %rx$C %t16, ptr %t2      ; d = 结果
```

按值参数也一样：`fn sum(s: S)` → `define i32 @rx$sum(ptr %p0)`，函数体里 `s.x` 就是 `GEP %p0`。

#### 验证

- **37/37 通过**：14 个旧回归 + 8 引用 + 5 结构体 + 10 方法；
- 新覆盖：按值 `self`（`owned`）、`mut self` + 返回 `Self`（`changed`）、`fn new() -> Self`、按值 struct 参数/返回、UFCS 按值调用、嵌套 struct 参数；
- 官方 `methods-and-self` 现在**只卡在 `Box<Counter>`**（Phase 5），`structs-and-fields` / `arrays` 卡在数组下标——正好是下一块。

有一点小冗余可以以后优化：`let d = b.changed()` 会先把 sret 槽复制到 `d` 的槽（两次拷贝）。现在正确优先，mem2reg/后续优化会消掉。

下一步是 **B：数组**，其中最需要小心的是 `lowerPlace` 要改成按 AST 递归（`PlaceInfo.ArrayIndex` 里没有下标表达式）。要现在开始吗？

---

## 33. 2026-12-08 — private fun ret现在这个函数有什么用？我只看到在 Retu…

**你**

> private fun ret现在这个函数有什么用？我只看到在 ReturnExprNode 这里有应用，但是所有的return都是来自于函数，然而函数在fun lower(): IrFunction这个函数中已经完全处理了，似乎完全到不了这个函数啊？

**Copilot**

（注：本回合的回复未写入会话日志，未收录。）

---

## 34. 2026-12-09 — 接下来是什么部分

**你**

> 接下来是什么部分

**Copilot**

下一块是 **Phase 4 之二：数组**。文档里 Phase 4 剩下的工作按这个顺序排：

| 工作 | 内容 | 说明 |
|---|---|---|
| 1. `ArrayLitNode` | `[a, b, c]` 和 `[x; N]` | alloca 一个 `[N x T]` 槽，逐个元素 store；`[x; N]` 只求值 `x` 一次，然后重复写 N 份 |
| 2. `array index` | `a[i]` 的读和写 | `getelementptr inbounds [N x T], ptr %arr, i32 0, i32 %i` |
| 3. `lowerPlace` 重构 | 递归走 AST | **唯一有风险的一步**，单独做、跑全套回归 |
| 4. `.len()` | `MethodTarget.ArrayLen` | 编译期长度，零指令，直接给常量 |
| 5. 数组复制 | 已经能工作 | 数组属于聚合，`writeValue` 的整块 load/store 自动覆盖 |

**为什么第 3 步要单独做、而且有风险：**

`lowerPlace` 现在只靠语义的 `PlaceInfo`（根 + 投影列表）干活。但 `Projection.ArrayIndex` 里**只记了"这里有个下标"和元素类型，没记下标表达式本身**——语义检查时下标是什么类型已经验证过了，所以它不需要留下表达式。IR 不行：要算地址就必须真的把 `i` 求值出来。所以 `lowerPlace` 得从"读 `PlaceInfo`"改成"沿 AST 递归"：

- `PathExprNode` → 查 `slots`
- `FieldExprNode` → 递归 base + `fieldPtr`
- `IndexExprNode` → 递归 base + 求值 index + `indexPtr`
- `DerefExprNode` → 递归操作数 + `load ptr`

`PlaceInfo` 只留一个用途：判断根是不是 `Temporary`（比如 `[1,2,3][i]` 要先物化）。这会把 struct/ref/method 三条路的现有代码全碰到，所以做完先不加速度，直接跑 37 条回归确认没退化。

**建议分两小步走**（也符合每轮 ≤300 行的约定）：

1. **Round A**：`indexPtr` 助手 + `ArrayLitNode`（列表 + 重复形式）+ 几个数组字面量测试
2. **Round B**：`lowerPlace` 递归重构（单独验证 37/37）+ 下标读写 + `.len()` + 官方 `arrays`/`structs-and-fields` 冒烟

顺带说一句 Rust 对照：Rust 的数组 `[T; N]` 就是**值类型**，赋给变量是整块复制，`arr[i]` 只是算偏移——和我们现在"聚合 = ptr to storage + 整块 load/store"的约定完全一致，这也是为什么第 5 项什么都不用写。

要从 Round A 开始吗？

---

## 35. 2026-12-09 — 开始roundA吧

**你**

> 开始roundA吧

**Copilot**

开始 Round A：先加 `indexPtr` GEP 助手，再实现数组字面量。

形状全部正确。跑一遍全套回归确认没碰坏旧路径：

Round A 全绿。更新一下文档里 Phase 4 的进度：

Round A 完成。做了两件事：

**1. GEP 助手统一（`Ir.kt`）**

原来 `fieldPtr` 把下标藏在 `attrs` 字符串里。数组下标需要用 `IrValue`（可能是变量 `%i`，也可能常量），所以把 GEP 统一成「基址 + 下标操作数」：

```kotlin
private fun gep(type: Type, base: IrValue, index: IrValue, resultType: Type): IrTemp =
    // operands = [base, i32 0, index]
```

两个下标的分工（这是 GEP 最容易晕的地方）：

- 第一个 `i32 0`：**顺着指针本身走**，不移动——因为 `base` 已经是指向数组的 `ptr`；
- 第二个 `index`：**在数组内部移动**，单位是元素。

`indexPtr` 和 `fieldPtr` 现在都是这个助手的薄包装，打印出来和以前完全一样。

**2. 数组字面量（`IrLowering.kt`）**

`arrayLit()` 沿用结构体的套路：alloca 一块 `[N x T]`，逐个 `writeValue` 进去，返回槽地址。两种形式：

- `[a, b, c]`：从左到右求值，按下标写入；
- `[x; N]`：**`x` 只求值一次**，同一个值写 N 份。N 直接从语义给的字面量类型里拿（`ArrayType.length`），不需要重新算。

验证重点是 `[elem(); 3]`（元素带副作用），IR 里 `elem()` 确实只调用了一次：

```llvm
%t2 = call i32 @rx$elem()          ; 只求值一次
%t3 = getelementptr inbounds [3 x i32], ptr %t1, i32 0, i32 0
store i32 %t2, ptr %t3
%t4 = getelementptr inbounds [3 x i32], ptr %t1, i32 0, i32 1
store i32 %t2, ptr %t4             ; 写的是同一个值
%t5 = getelementptr inbounds [3 x i32], ptr %t1, i32 0, i32 2
store i32 %t2, ptr %t5
```

新增 5 条测试（`dev/ir-tests/arr/`）：

| 用例 | 覆盖 |
|---|---|
| a1 | 列表字面量 + sret 返回数组 |
| a2 | `[x; 3]` 只求值一次 |
| a3 | 嵌套 `[[1,2],[3,4]]`（聚合元素整块复制） |
| a4 | struct 的数组字段 |
| a5 | `#[derive(Clone, Copy)]` 结构体重复 |

结果：**42/42 全过**（14 reg + 8 ref + 5 st + 10 method + 5 arr），`llvm-as` 全部接受。文档和记忆已更新。

Round B 就是真正有风险的那一步：把 `lowerPlace` 从「读 `PlaceInfo`」改成「沿 AST 递归」（`Path`/`Field`/`Index`/`Deref`），完成后加下标读写和 `.len()`，再碰官方 `structs-and-fields` 和 `arrays`。要开始吗？

---

## 36. 2026-12-09 — 我的理解是这个地方需要把这个place=这个520行这里主要修改？请你修…

**你**

> 我的理解是这个地方需要把这个place=这个520行这里主要修改？请你修改一下，加小标读写和.len应该是很简单的

**Copilot**

先看一下你改动后的文件现状，以及 AST 里字段/下标的节点结构：

明白了，你说的就是 `lowerPlace`。不过它现在**照抄语义的 `PlaceInfo`**，而 `Projection.ArrayIndex` 里没留下下标表达式，所以想加下标读写，必须把这里改成「沿 AST 递归」。同时注意语义的 `containerPlace` 会对字段/下标的接收者**自动解引用**（`r.field`、`&arr[0]`），递归版也要照做。

先改 `lowerPlace`：

全部正确。更新文档和记忆：

完成，49/49 全过。你的判断没错，核心就是 `lowerPlace`，但改动比想象中多一层：

**1. `lowerPlace` 改成沿 AST 递归**

旧版照抄语义的 `PlaceInfo`，但 `Projection.ArrayIndex` 只记了"这里有个下标"，**没留下下标表达式**——不知道 `i` 是什么就没法算地址。所以改成按节点递归：

| AST 节点 | 处理 |
|---|---|
| `PathExprNode` | 查 `slots` |
| `FieldExprNode` | 递归 receiver → gep 字段（owner/下标仍从 `placeOf(...).projections.last()` 拿） |
| `IndexExprNode` | 递归 receiver → 求值下标 → `indexPtr` |
| `*e` | 递归 operand → `load ptr` |
| 其它（字面量/调用/if） | `materialize` 进临时槽 |

**2. 一个容易漏的坑：自动解引用**

语义的 `containerPlace` 会先剥掉接收者外层的 `&T`/`Box<T>` 再投影（`r.field`、`&arr[0]` 都合法）。所以递归版加了一个 `stripToContainer`，逐层 `load ptr` 直到看见 `StructType`/`ArrayType`——照抄语义的行为，不然 `&arr[0]` 会把 `&[i32;3]` 当成数组类型去 GEP，llvm-as 直接报错。

**3. 下标右值**

`lowerScalar` 原来没有 `IndexExprNode` 分支（旧版下标根本没实现），补了 `indexValue()` = `lowerPlace` + `readValue`：元素是标量就 `load`，元素是数组（`grid[1]`）就返回地址。

**4. `.len()`**

`MethodTarget.ArrayLen` 一行解决：长度在 `ArrayType.length` 里，直接给常量。但 receiver 还是要 `lowerScalar` 求值一次——`f().len()` 里 `f()` 的副作用必须发生。

验证时最漂亮的是 b4（官方用例的简化版）：

```llvm
define void @rx$edit(ptr %p0, ptr %sret) {
entry:
  %t0 = getelementptr inbounds [3 x i32], ptr %p0, i32 0, i32 1
  store i32 20, ptr %t0          ; 被调方直接改调用方的副本，无 alloca
  %t1 = load [3 x i32], ptr %p0
  store [3 x i32] %t1, ptr %sret ; 整块写回
  ret void
}
```

另外 b6 的 `&mut s.a[1]` 生成了完整的 gep 链（struct 字段 → 数组元素），`*p = 7` 是 `load ptr` + `store`；b5 的临时数组 `[7,8,9][2]` 也正常物化。

新增 7 条测试（`arr/b1–b7`）：读写、变量下标 + 复合赋值、`.len()`、按值数组参数+sret、嵌套 `grid[1][0]`、`&mut` 数组元素、struct 数组元素字段。**官方 `arrays` 现在只剩 `Box::<i32>::new` 卡住（Phase 5）**，说明数组部分全通了。

下一步是 **Phase 4 之三：引用调整**——把语义记录的 `adjustmentOf`（`&T → T` 的 DEREF_REF 等）真正应用到运算符、实参、返回处，解除 `operators on references are not implemented yet` 的守卫，解锁 `scalar-reference-operators` 和 `reference-coercions`。要继续吗？

---

## 37. 2026-12-09 — 我记得这个引用调整我在语义记录中已经记录了，是不是我们只需要按照记录好的…

**你**

> 我记得这个引用调整我在语义记录中已经记录了，是不是我们只需要按照记录好的东西，写一下IR对应的IR指令就可以了，比如load或者gep

**Copilot**

对，你说到点子上了——语义阶段已经把「哪里需要调整、怎么调整」算好并记进侧表了，IR 只需要**照单执行**。先确认一下记录的格式和现在文件的现状：

语义记录的是 `TypeAdjustment(from, to, steps)`，steps 只有几种：`KEEP`、`MUT_REF_TO_SHARED`、`DEREF_REF`、`DEREF_BOX`——在 IR 里几乎都是零成本操作。现在把它接进 lowering：

对——Box 是最合理的下一步：它只是一个 `ptr`，一接通 `Box::new`，`methods-and-self` 和 `reference-coercions` 就能动。先确认语义侧 `Box::new` 的记录方式，以及设计文档里约定的分配方式：

设计文档约定用 `malloc(size)`（REIMU 的 libc 有，`RuntimeNames.MALLOC` 也指向它；`__rx_alloc` 只是参考实现包装，REIMU 没有）。开始写 Phase 5 之一：

是，而且已经做完了。Box 的关键洞察是：**它在 IR 里就是一个 `ptr`**，和引用长得一模一样，区别只在语义（拥有 vs 借用）。所以大部分工作不是写新代码，而是"让现有路径接受它"：

**1. 把 `BoxType` 加进 `isScalar`**

这一行改完，局部变量、形参、返回值、赋值、字段全自动支持 Box——因为它们本来就复用标量路径（alloca `ptr` + `load`/`store`）。

**2. `Box::<T>::new(v)` = `malloc` + `store`**

- 模块里声明 `declare ptr @malloc(i32)`（REIMU 的 libc 有 `malloc`；设计文档里的 `__rx_alloc` 只是参考实现的包装，我们没有）；
- 新增 `sizeOf(type)`：bool 1，整数/引用/Box 4，struct 查 `layout.size`，数组 = 长度 × 元素大小；
- `CallTarget.BuiltinContainer` → `containerCall()`：`malloc(sizeOf(T))` 拿到堆地址，`writeValue` 把参数写进去，表达式值就是堆地址。

不调 `free`——规范明确允许泄漏，运行时在程序结束时回收堆。

**3. 解引用零新代码**

`*b`、`*b = v`、`**b`、`p.field` 全部走已有路径，因为你之前写的 `lowerPlace`/`stripToContainer` 已经把 `BoxType` 当指针处理了。d2 的 `**b` 就是天然的三个 load：

```llvm
%t1 = call ptr @malloc(i32 4)
store i32 3, ptr %t1
%t2 = call ptr @malloc(i32 4)
store ptr %t1, ptr %t2     ; 外层 Box 的内容是内层句柄
store ptr %t2, ptr %t0
...
%t3 = load ptr, ptr %t0    ; b    → 外层句柄
%t4 = load ptr, ptr %t3    ; *b   → 内层句柄
%t5 = load i32, ptr %t4    ; **b  → 值
```

**验证结果**：

- 全套 **58/58 PASS**（新增 `box/d1–d4`：读写、嵌套、struct 字段、参数/返回+move）
- 官方 **`methods-and-self` 通过**、**`reference-coercions` 通过**（`read(&b)` 里 `&Box<Box<i32>> → &i32` 的两层 `load ptr` 正好是 `applyAdjustment` 的 Box 分支）、`expected-types` 通过
- 官方 codegen 从 32/60 → **37/60**，剩余失败全是 Vec/clone/derive

**下一个自然是 `Box::clone`**（`box-and-moves` 就卡在这里）：深拷贝 = 新 `malloc` + 克隆内容。标量内容直接 `load`/`store`；struct/数组内容要么逐字段递归，要么对 `Copy` 类型位拷贝。这一步也会顺带把 `derive(Clone)` 的框架搭起来。要继续吗？

---

## 38. 2026-12-09 — ok继续

**你**

> ok继续

**Copilot**

`Box::<T>::clone(&b)` 走 `CallTarget.BuiltinContainer`，`b.clone()` 走 `MethodTarget.Builtin`——两条路都通向同一个「深拷贝」。实现：

搞定。`Box::clone` 是**深拷贝**，语义要求 `Box<T>: Clone` 当且仅当 `T: Clone`，所以 `Box<P>` 里 P 需要 `#[derive(Clone)]`（语义会检查）。

**入口有两条，汇到同一个函数**：

| 写法 | 语义目标 | 实参 |
|---|---|---|
| `Box::<i32>::clone(&a)` | `CallTarget.BuiltinContainer` | `args[0]` 就是 `&Box<i32>` |
| `b.clone()` | `MethodTarget.Builtin` | `selfArgument` 给出盒子存储的地址 |

两条路拿到的都是「盒子所在存储的地址」，于是共用：

```
cloneBox(selfAddr) = load ptr 出旧句柄 → malloc(size(T)) → cloneInto(T, 旧句柄, 新堆) → 返回新句柄
```

**`cloneInto` 的递归规则**（这是核心）：

| 类型 | 动作 |
|---|---|
| 标量 / 引用 | `load` + `store`（引用直接复制指针，和 Rust 一样） |
| `Box<U>` | 读出旧句柄 → 再 `malloc` → 递归 U → 把新句柄存进 dst |
| struct | 逐字段：`fieldPtr(src)` / `fieldPtr(dst)` 递归下沉 |
| 数组 | 按长度展开：两边 `indexPtr` 递归 |
| Vec | 留到下一步 |

e2（`Box<P>` 里两个 `Box<i32>` 字段）的 IR 能清楚看到两层独立分配：

```llvm
%t12 = call ptr @malloc(i32 8)      ; 新的 P
%t15 = load ptr, ptr %t13           ; 旧 P.left 句柄
%t16 = call ptr @malloc(i32 4)      ; 新的 left 内容
%t17 = load i32, ptr %t15
store i32 %t17, ptr %t16
store ptr %t16, ptr %t14            ; 新 P.left = 新句柄
...
```

之后 `*p.left = 10` 只改旧堆，`*q.left` 仍是 1——两层都真正独立。

**验证**：

- 全套 **61/61 PASS**（新增 `box/e1–e3`：UFCS clone、两层深拷贝、`Box<[i32;3]>` 数组 clone）
- 官方 **`box-and-moves` 通过**，codegen 38/60

下一块是 **Vec**：`Vec::<T>::new()`（12 字节头部 `{ptr, i32, i32}` 清零）、`push`（满了翻倍 + malloc 新缓冲 + 逐元素拷贝）、`len`/`is_empty`、下标（含 Vec 的借用投影）、`remove`。Vec 比 Box 复杂的地方在于它是**内联的 3 字值**（不是指针），要决定它按聚合还是按标量处理。要继续吗？

---

## 39. 2026-12-09 — 接下来是Vec，请你说明是如何做的

**你**

> 接下来是Vec，请你说明是如何做的

**Copilot**

Vec 比 Box 复杂一档，核心原因是**它不是指针，而是内联的 3 字值**。语义的 `LayoutPass` 已经定好了：`Vec<T>` = 12 字节、align 4，头部是 `{data: ptr, len: i32, cap: i32}`——和 Rust 的 Vec 完全一致。下面说清楚每一步打算怎么做。

#### 1. 表示方式：当成 struct 处理

Box 的表示是"一个 ptr"。Vec 不一样，它的**值**是 12 字节的头部本身：

```
%rx$Vec$i32 = type { ptr, i32, i32 }    ; data, len, cap
```

所以 IR 里把 `VecType` 加进 `isAggregate`，让它走结构体的整套约定：

- 值 = 指向存储的指针（`readValue` 原样返回地址，`writeValue` 整块 load/store）；
- 按值参数 → 传 `ptr`（调用方复制），返回 → 隐藏 `sret`；
- `let w = v;` 的移动就是 12 字节位拷贝——**所有权是语义的故事，IR 只搬字节**（和 Rust 一致）。

这一步几乎不用写新代码，let/赋值/参数/返回/if 全部自动打通。另外补 `sizeOf(VecType)=12`、`alignOf=4`。

#### 2. 先补类型发射（现在缺这个）

`llvmType(VecType)` 早就预留了名字 `%rx$Vec$i32`，但**这个名字还没定义**；而且 `structTypeDefs` 的 `printable()` 现在拒绝 VecType，含 Vec 字段的 struct 会被跳过。所以要：

- 扫一遍 model（局部变量、形参、返回值、struct 字段、数组元素、Box/Vec 元素递归），收集所有用到的 `VecType`；
- 按元素类型单态化发 `%rx$Vec$T = type { ptr, i32, i32 }`，嵌套的 `Vec<Vec<i32>>` 名字是 `%rx$Vec$Vec$i32`；
- `printable(VecType)` 改成"对应名字已发过就 true"，struct 的 fixpoint 循环自然处理依赖顺序。

#### 3. 各操作的 IR 形态

**`Vec::<T>::new()`**：和 structLit 一样——开一个 12 字节槽，`data=null`、`len=0`、`cap=0`，返回槽地址。头部字段用新的 `vecFieldPtr`（就是现有 `gep` 助手换掉类型）。

**`v[i]` 读/写**：两次 GEP，这是和数组不一样的地方：

```llvm
%data = load ptr, ptr %v.data           ; 头部的 data 字段
%p    = getelementptr inbounds i32, ptr %data, i32 %i
```

注意第二次 GEP **没有前导 `i32 0`**——因为 `data` 已经指向第一个元素，不是指向"数组对象"。`lowerPlace` 的 Index 分支加一个 VecType case 即可，读写复用 `readValue`/`writeValue`。

**`.len()` / `.is_empty()`**：`MethodTarget.Builtin`，`selfArgument` 拿到头部地址后 `load` 字段 1；`is_empty` 再 `icmp eq 0`。

**`push(&mut v, x)`**（最复杂的一个）：

```
len = load v.len; cap = load v.cap
if len == cap {
    newCap = cap == 0 ? 4 : cap * 2          ; select，纯计算可以放心用
    newData = malloc(newCap * sizeOf(T))
    memcpy(newData, data, len * sizeOf(T))   ; 位拷贝 = 搬家，不深拷贝
    v.data = newData; v.cap = newCap
}
store x at data[len]                          ; data 要重新 load（可能刚换过）
v.len = len + 1
```

两个要点：

- **增长必须走运行时分支**，用现有的 `condBr`/block 机制（和 `lowerIf` 同款），不用 phi；
- **memcpy 是位拷贝**，对 `Vec<Box<i32>>` 也是对的——元素所有权跟着字节搬到新缓冲，旧缓冲直接泄漏（规范允许）。

#### 4. 分两轮，避免一轮超 300 行

| Round | 内容 | 能解锁的官方用例 |
|---|---|---|
| 1 | 类型发射 + `VecType` 进聚合 + `new` + `len`/`is_empty` + 下标读写 | `vec-index-mutability` 的一部分 |
| 2 | `push`（增长 + memcpy）、`remove`（memmove + 移位） | `vec-operations` |
| 后面 | `clone`（运行时循环 + 深拷贝）、`eq`、derive | `copy-clone-and-equality` 等 |

`remove` 和 `clone` 放到最后，是因为它们需要**运行时循环**（长度不是编译期常量），比 push 又高一档。

#### 5. 要小心的坑

- `data` 在增长分支里被改写过，push 后半段必须**重新 load**，不能复用 `len==cap` 判断前的指针；
- 语义的 Vec 下标是**借用投影**（写要求 `v` 是 mut），IR 不做检查，但 `lowerPlace` 的 VecType case 要记得 data 是 `load ptr` 出来的，不是地址算术；
- `%rx$Vec$...` 的命名必须和 `llvmType`/`typeName` 已有的拼法一致，否则 struct 字段引用会指向未定义类型。

要按这个顺序开始 Round 1 吗？

---

## 40. 2026-12-09 — 先写第一部分吧

**你**

> 先写第一部分吧

**Copilot**

Round 1 开始。先确认 `FunctionInfo` / `FunctionSignature` 的字段，然后动手：

Round 1 完成，65/65 全过。

**改了这些**：

1. **`%rx$Vec$T` 命名类型终于发出来了**。`structTypeDefs()` 现在先递归收集所有用到的 `VecType`（函数签名、局部变量、struct 字段，`Box`/数组/Vec 嵌套都往下钻），按元素类型单态化：

```llvm
%rx$Vec$i32 = type { ptr, i32, i32 }
%rx$Holder  = type { %rx$Vec$i32 }   ; 含 Vec 字段的 struct 也能发了
```

`printable(VecType)` 改成"对应名字已发过就 true"，struct 的 fixpoint 循环自动排好依赖。

2. **`VecType` 进 `isAggregate`**。这一行让 let/赋值/参数/返回/if 结果槽全部复用"值 = 地址"约定：`Vec` 按值传参自动变 `ptr`（调用方复制），返回自动走 `sret`。f3 里 `fn make() -> Vec<i32>` 直接生成 `define void @rx$make(ptr %sret)`，没有额外代码。

3. **`Vec::new` = 头部清零**：

```llvm
%t1 = getelementptr inbounds %rx$Vec$i32, ptr %t0, i32 0, i32 0
store ptr null, ptr %t1        ; data
store i32 0, ptr %t2           ; len
store i32 0, ptr %t3           ; cap
```

4. **`v[i]` 的两次 GEP**（这是和数组最不一样的地方）：

```llvm
%t6 = getelementptr inbounds %rx$Vec$i32, ptr %t4, i32 0, i32 0   ; 头部字段 data
%t7 = load ptr, ptr %t6
%t8 = getelementptr inbounds i32, ptr %t7, i32 %t5                ; 堆上元素，无前导 0
store i32 %t3, ptr %t8
```

第二次 GEP 只有一个下标，因为 `data` 已经指向首元素。新加的 `elemPtr` 就是干这个的。

5. **`.len()` / `.is_empty()`**：load 头部字段 1，`is_empty` 再加一条 `icmp eq 0`。

**测试**（`vec/f1–f4`）：new+len/is_empty、`&mut Vec`/`&Vec` 下标读写、Vec 字段 + sret 返回、嵌套 `Vec<Vec<i32>>` 命名。其中 f2 是纯形状测试（没有 push，运行时是越界的，但语义不查边界，IR 形状是对的）。

**官方语料**：仍是 38/60，但失败原因变了——**22 条里约 19 条只剩 `Vec.push is not implemented`**，另外 3 条是 derive/PartialEq。

Round 2 就是 push：`len == cap` 时 `newCap = cap==0 ? 4 : cap*2`、`malloc(newCap * sizeOf(T))`、`memcpy` 搬家（位拷贝即所有权转移）、更新 data/cap；然后 `data[len] = x`、`len += 1`。需要给 builder 加 `icmp`/`select` 助手和 `declare void @memcpy(ptr, ptr, i32)`。要继续吗？

---

## 41. 2026-12-10 — 接下来我觉得push可以整体使用C的runtime，然后在IR里面dec…

**你**

> 接下来我觉得push可以整体使用C的runtime，然后在IR里面declare这个部分

**Copilot**

REIMU 的 libc 里 `realloc` 刚好完全够用（`realloc(null,n)` = malloc、增长时复制旧内容、`free` 本身就是空操作），所以增长可以简化成一句 `realloc`。但有个约束要说清楚：**REIMU 没有 `vec_push` 这种 Rx 专用函数**，评测机 IR 阶段只链接标准 libc，declare 一个不存在的符号会在后面的 REIMU 跑汇编时报错。所以正确做法是：**我们自己生成单态化的 push 函数**（`rx$Vec$i32$push`），调用点只发一条 `call`——这正是设计文档第 9 章的做法。

按你的思路做了，但有一个关键修正：**REIMU 只提供标准 libc，没有 `vec_push` 这种 Rx 专用函数**。所以"declare 一个外部符"是不行的——IR 阶段生成 `program.ll` 后是交给评测机的信任 REIMU 运行，链接不到我们自己写的 C 函数。

所以采用设计文档第 9 章的做法：**push 生成为单态化辅助函数**（`rx$Vec$i32$push`），调用点只发一条 `call`，逻辑每个元素类型只写一份。而且发现 REIMU 的 `realloc` 语义刚好完美匹配（我确认过 `vendor/REIMU/include/libc/memory.h`）：

- `realloc(null, n)` = `malloc(n)`（初始 cap=0 的情况直接覆盖）
- 增长时自动 `malloc` 新块 + `memcpy` 旧内容 + 释放旧块
- 所以**不用手写 memcpy**，增长就是一句 `realloc`

生成的函数长这样（`vec/g1` 实际输出）：

```llvm
define void @rx$Vec$i32$push(ptr %p0, i32 %p1) {
entry:
  %t3 = load i32, ptr %t1          ; len
  %t4 = load i32, ptr %t2          ; cap
  %t5 = icmp eq i32 %t3, %t4
  br i1 %t5, label %grow0, label %store1
grow0:
  %t6 = icmp eq i32 %t4, 0
  %t7 = mul i32 %t4, 2
  %t8 = select i1 %t6, i32 4, i32 %t7     ; newCap = cap==0 ? 4 : cap*2
  %t9 = mul i32 %t8, 4                     ; newCap * sizeOf(T)
  %t11 = call ptr @realloc(ptr %t10, i32 %t9)
  store ptr %t11, ptr %t0                  ; v.data = 新缓冲
  store i32 %t8, ptr %t2                   ; v.cap = newCap
  br label %store1
store1:
  %t12 = load ptr, ptr %t0                 ; 重新 load！增长分支刚换过 data
  %t13 = getelementptr inbounds i32, ptr %t12, i32 %t3
  store i32 %p1, ptr %t13
  store i32 %t14, ptr %t1                  ; len + 1
  ret void
}
```

两个细节值得注意：

1. **没有 phi**：`len` 在 entry 里定义、支配 store 块，两条路都一样；`data` 则在汇合后重新 `load`——这正是 Rust/LLVM 里最朴素也最稳的写法。
2. **聚合元素**（`Vec<P>`）的第二个参数变成 `ptr`（调用方复制好的副本地址），函数里整块 load/store；callsite 一行 `call void @rx$Vec$P$push(ptr %v, ptr %copy)`。

辅助函数用 `helpers: MutableMap<String, IrFunction>` 全模块共享，同名只生成一次，最后追加到 `module.definitions` 里。

**结果**：

- 全套 **68/68 PASS**（新增 `vec/g1–g3`：跨 4→8 增长、struct 元素、`&mut Vec` 参数里循环 push）
- 官方 codegen **38 → 48/60**
- 剩余 12 条：`Vec.remove` ×5、derive 系列（DerivedClone ×4 + CloneFallback ×1）、`Vec.clone` ×1、结构体 `==`（derive PartialEq）×1

下一步两条路：**`Vec.remove`**（memmove 移位，单态化函数，和 push 一个套路）或者 **derive**（生成 `rx$S$__derive$clone` / `partial_eq` 函数，一次解锁 4+2 条）。我建议先做 remove（和刚写的 push 模式完全一致，很快），再做 derive。要继续吗？

---

## 42. 2026-12-10 — 接下来开始remove吧，我觉得应该是类似的

**你**

> 接下来开始remove吧，我觉得应该是类似的

**Copilot**

和 push 同一个套路，但 remove 多两个点：移位要用 `memmove`（重叠区域安全）、返回元素要在移位**之前**先读出来。开始写：

还剩一个小坑：官方有用 **UFCS 形式的 `.len()`**（`Vec::<i32>::len(&v)`），`containerCall` 也得支持。补上：

又发现一个 UFCS 形式：`Vec::<i32>::push(&mut v, x)`。补上：

完成。`Vec.remove` 和 push 是同一个套路（单态化 helper），但有两个新细节：

**1. 先把返回值救出来，再移位**

```llvm
define i32 @rx$Vec$i32$remove(ptr %p0, i32 %p1) {
entry:
  %t2 = load ptr, ptr %t1            ; data
  %t3 = getelementptr inbounds i32, ptr %t2, i32 %p1
  %t4 = load i32, ptr %t3            ; ★ 先读返回值（memmove 会覆盖这个槽）
  %t5 = load i32, ptr %t0            ; len
  %t6 = add i32 %p1, 1
  %t7 = sub i32 %t5, %t6             ; 后面的元素个数
  %t8 = mul i32 %t7, 4               ; 字节数
  %t9  = getelementptr inbounds i32, ptr %t2, i32 %p1       ; dst
  %t10 = getelementptr inbounds i32, ptr %t2, i32 %t6       ; src
  %t11 = icmp eq i32 %t8, 0
  br i1 %t11, label %done1, label %move0
move0:
  call void @memmove(ptr %t9, ptr %t10, i32 %t8)
  br label %done1
done1:
  store i32 %t12, ptr %t0            ; len - 1
  ret i32 %t4
}
```

- 聚合元素（`Vec<P>`）时返回值走 sret：helper 签名变成 `(ptr %v, i32 %idx, ptr %sret) -> void`，先 load+store 整块再移位。
- **零字节保护**：删最后一个元素时 `src` 是"末尾后一个位置"，而 REIMU 的 `memmove` 会对指针做区域检查（我看了 `checked_get_areas` 的实现），所以用 `icmp eq 0` 跳过调用，避免误报越界。

**2. 顺手补齐了 UFCS 形式**

跑官方用例时发现还有 `Vec::<i32>::len(&v)`、`Vec::<i32>::push(&mut v, x)`、`Vec::<i32>::remove(&mut v, i)` 这种**显式 self** 的写法，走的是 `CallTarget.BuiltinContainer` 而不是方法目标。都补上了，len/is_empty 抽成 `vecLength()` 和 push/remove 共用。

**结果**：

- 本地全套 **72/72 PASS**（新增 `vec/h1–h4`：删中间、删到空、struct 元素 sret、UFCS + 跨增长边界）
- 官方 codegen **48 → 53/60**
- 剩余 7 条**全部是 derive/clone**：`DerivedClone` ×3、`Vec.clone` ×2、`CloneFallback` ×1、结构体 `==`（derive PartialEq）×1

下一块就是 derive：语义侧已经准备好（`DerivePlanner` 记录了 `DerivedMethodInfo`，`Mangler.derivedMethodName` 给出 `rx$S$__derive$clone` / `rx$S$__derive$partial_eq`），IR 需要**为每个 derive 的 struct 生成这两个函数**：

- `clone(ptr %dst, ptr %src)`：逐字段走已有的 `cloneInto`；
- `partial_eq(ptr %a, ptr %b) -> i1`：逐字段比较、Box 比较内容、数组循环比较。

然后 `CallTarget.DerivedClone` / `MethodTarget.DerivedClone` / `CloneFallback` 都变成一条 call。要继续吗？

---

## 43. 2026-12-10 — 最后是derive的相关内容，是不是只需要把对应的语句按顺序加到IR中即…

**你**

> 最后是derive的相关内容，是不是只需要把对应的语句按顺序加到IR中即可

**Copilot**

对——derive 的"计划"语义已经做完了（`DerivePlanner` 记录每个 struct 派生了什么），IR 要做的就是**按类型递归生成函数体**。先确认语义侧的数据结构和命名：

语义侧其实已经全都算好了：`DerivePlanner` 记录了每个 struct 派生什么、mangled 名是什么；IR 只要**按字段类型递归生成** clone/eq 的指令。先看一下当前 `comparison` 和 `methodCall` 的准确代码：

实现方式确认：**语义已经算好"哪个 struct 派生了什么"**，IR 做的就是把 clone/eq 的字段递归展开成指令。我把原来的 `cloneInto` 升级成统一的 `emitClone`/`emitEq`（内联展开，支持嵌套 Box/数组/Vec），再接上三条调用路径：

官方用例暴露了一个语义细节：共享引用的 `.clone()` 返回的是 **引用本身**（`&Opaque`），不是被指值。而我刚才的 `CloneFallback` 用了 `selfArgument`（那是给真实函数调用准备 self 参数的，会多 load 一层）。改成直接用 place 的地址读值：

58/60 了。看最后两条的具体错误：

最后两条是**递归类型**（`Node { next: Box<Node> }`）——内联展开会无限递归。这正是设计文档说 derive 要生成**命名函数**的原因：递归通过函数调用终止。改成生成 `rx$Clone$S` / `rx$Eq$S` 辅助函数：

`eqAt` 里用了 `readValue`，而它内部固定用**当前函数**的 builder——辅助函数里的 load 被发到主函数去了。改成显式用 `hb`：

官方 codegen **60/60 全过**了！看一眼递归类型的生成结果：

对，derive 本质上就是"按语义的计划，把递归的语句顺序展开"——但过程中有两个**不展开不行**的坑，正好印证了设计文档为什么要求生成函数。

**1. 递归类型必须用命名函数，不能内联**

`Node { next: Box<Node> }` 如果内联展开 clone，就会无限递归（编译器 StackOverflow，官方 `recursive-traits` 和 `owned-tree` 立刻炸了）。所以 struct 的 clone/eq 各生成一个函数，**先在 helpers 表里注册、再生成函数体**——递归时查表命中，直接发一条 call 终止展开：

```llvm
define void @rx$Clone$Node(ptr %dst, ptr %src) { ... }   ; 内部 Vec<Box<Node>> 循环体里
                                                          ; 调用 @rx$Clone$Node 自己
define i1 @rx$Eq$Node(ptr %p0, ptr %p1) { ... }
```

**2. 递归规则（所有类型统一走两个入口）**

| 类型 | `emitClone` | `emitEq` |
|---|---|---|
| Copy（标量/共享引用/数组/derive Copy） | 整块 `load+store` | `icmp eq` 或逐元素 and |
| struct | `call @rx$Clone$S` | `call @rx$Eq$S` |
| `Box<T>` | `malloc` + 递归内容 | 比盒中内容 |
| 数组 | 按长度展开 | 逐元素 `and` |
| `Vec<T>` | `malloc(len*size)`；Copy 元素 `memcpy`（空 vec 跳过），否则运行时循环 | 先比 len，再循环逐元素（`ok` 槽累加，无 phi） |

**3. 两个调用侧的细节**

- `MethodTarget.CloneFallback`（标量/数组/共享引用的 `.clone()`）**不能走 `selfArgument`**——那是给真函数调用准备 `&self` 参数的，会多 load 一层。直接用 receiver 的 place 地址：标量 `load`、数组 `copyAggregate`。官方用例里 `r.clone()`（`r: &Opaque`）就是靠这个返回引用本身。
- `emitEq` 在生成辅助函数时必须把 load 发到 helper 自己的 builder 上。第一版用了 `readValue`（内部固定用当前函数的 builder），结果 load 被发到主函数里，llvm-as 报 `use of undefined value %tNN`。

**结果**：

- 本地全套 **75/75 PASS**（新增 `derive/i1–i3`）
- 官方 codegen 语料 **60/60 全过**：`copy-clone-and-equality`（深克隆+忽略 padding 的结构相等）、`recursive-traits`（`Vec<Node>` 递归）、`comprehensive-owned-tree`（`Vec<Box<Node>>`）、`trait-dispatch-and-reference-equality` 全部转绿

**Phase 5 到此基本完成**。剩下的是 Phase 6 的收尾工作，按优先级：

1. **config.mk 接入 `IR = ... --stage ir {source} --output {output}`**，让评测机 IR stage 能跑；
2. `scripts/check_ir.py` 跑官方语料做回归（现在还是手动循环）；
3. 边界用例（零长数组、空 Vec clone/eq 已有覆盖）；
4. 端到端：装 clang-22 / REIMU，把 `.ll` 真的跑出程序输出验证（目前只验证到 `llvm-as` 语法层）。

要接着做哪一项？

---

## 44. 2026-12-10 — 直接Phase 6吧，全部做完

**你**

> 直接Phase 6吧，全部做完

**Copilot**

Phase 6 全做。先看 Phase 6 的具体清单、`config.mk` 和相关脚本：

环境确认：`clang-22` 和 REIMU 都没有，所以本地 IR 验证用 `llvm-as`（`scripts/test.py` 的 `STAGE=ir` 需要 clang+REIMU，留给有环境后跑）。开始 Phase 6：

（注：本回合的最终回复未写入会话日志，以下按对话原文补录。）

Phase 6 本地能做的全部完成。清单逐项：

**1. 官方 IR 语料全量验证：`scripts/check_ir.py`（新增）**

仿照 `check_semantic.py` 的结构，按每个目录的 `manifest.json` 跑 `--stage ir` + `llvm-as`：

```
ir: 60/60 passed   (21.7s)
SUMMARY: OK
```

逐目录统计（38 个目录全绿）、支持 `SUBSTR` 过滤和 `-v`、`LLVM_AS` 可指定路径、退出码 0/1/2。

**2. `config.mk` 接入 IR 阶段**

```make
IR = java -cp 'dist/rxc.jar:dist/lib/*' rx.MainKt --stage ir {source} -o {output}
```

评测机 IR 套件的流程是：跑我们的 `IR` 命令拿到 `program.ll` → 用**它自己的 clang-22** 编成 RV32 汇编 → 交给信任的 REIMU 跑 IO 对比。所以 `CODEGEN`/`RUN` 保持为空，只暴露 IR。

**3. 边界补测**

新增 `dev/ir-tests/edge/`：

| 用例 | 覆盖 |
|---|---|
| e1 | `let a: [i32; 0] = [];` 零长数组：`.len()`、整块复制 |
| e2 | 空 Vec：`clone`（不碰堆）、`a == b`（len 0 直接等）、`is_empty` |

本地全套 **77/77 PASS**；语义回归仍是 69/69 accept + 167/167 reject（顺带给 `check_semantic.py` 补了执行权限）。

**4. `dist/` 刷新**

本机没有 Maven，所以新增了 `make dist-jar`：把 `build/kotlin-classes` + `build/classes` 重打包成 `dist/rxc.jar`（复用现有 `dist/lib/`，去掉两边重复的 `.built` 标记文件）。效果：

- `dist/rxc.jar` 从 525KB（11月10日、只有语义阶段）→ **728KB**，包含 IR 阶段；
- 直接验证 dist jar：`--stage ir` 产出通过 `llvm-as`，`--stage semantic` 正常 accept/reject。

有 Maven 的机器仍用原来的 `make dist`，两者产物等价。

**5. 文档**

`docs/ir-design.md` 状态行 + Phase 6 进度（check_ir、config、dist-jar、边界、端到端说明）；`docs/online-judge.md` 的 config/dist/compiler.mk 表格同步更新。

**唯一没做的：端到端执行**。`make test STAGE=ir` 需要 `clang-22` 把 `.ll` 编成 RISC-V 汇编、再由 REIMU 执行并比对 IO，这台机器两者都没有（现在验证到"LLVM 语法 + SSA 合法性"这一层）。工具链就绪后直接 `make test STAGE=ir` 即可补上；评测机提交时选 **IR 套件** 就能实际跑起来。

至此整个 IR 阶段完成：**官方 codegen 语料 60/60、本地回归 77/77、语义无回归、评测配置与预编译产物就绪**。

---


## 附录：导出说明

- 本文件导出的是 2026-12-04 至 2026-12-10 的 IR 阶段实现对话（Phase 0 → Phase 6）。
- 工具调用、终端中间输出与检索过程未逐条收录；只保留结论、代码、配置与验证数据。
- 会话日志中留有若干 "Try Again" 重试记录，部分回合的中间叙述或请求文本未被日志捕获：
  - 第 33 节（`private fun ret` 的提问）的回复未写入日志，未收录；
  - 第 40 节（Vec Round 1）的最终回复未写入日志，已按对话原文补录；
  - 第 41 节（Vec.push 的请求）的提问未写入日志，已按对话原文补回；
  - 第 44 节（Phase 6）的最终回复未写入日志，已按对话原文补录。
- 排版：正文标题统一下沉两级；表格与代码块保持原样。
