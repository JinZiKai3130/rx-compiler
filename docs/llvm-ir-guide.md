# 从语义检查到 LLVM IR：Rx 编译器 IR 阶段讲义

> 适用对象：已经写完 semantic check、准备把 `ExprNode.type` 变成 `.ll` 的你。
> 目标不是学完 LLVM，而是学完**够你把 Rx 程序翻译成可编译 IR** 的那一小块，并且知道为什么这么翻译。

---

## 读之前：你手里已经有什么

按你仓库现在的状态（`rx-compiler`，Kotlin + ANTLR），semantic 阶段跑完以后，你实际上拿到了这些东西：

| 产物 | 在哪里 | 状态 |
| --- | --- | --- |
| 每个表达式的类型 | `ExprNode.type: Type?` | ✅ 已填 |
| 表达式是否发散 | `ExprNode.diverges: Boolean` | ✅ 已填 |
| 结构体字段名与类型（保序） | `StructSymbol.fields`（`LinkedHashMap`） | ✅ |
| 函数/方法签名 | `FunctionSymbol.signature: FunctionSignature` | ✅ |
| `self` 的形态（`S` / `&S` / `&mut S`） | `FunctionSignature.selfParam` | ✅ |
| derive 能力（Copy/Clone/PartialEq） | `Capabilities.kt` 里的 `isCopy` / `supportsClone` / … | ✅ |
| 常量值 | `ConstEval.values`（private） | ⚠️ 取不到，要开个口子 |
| "这个名字到底绑定到哪个符号" | 没有回填到 AST | ❌ 最大缺口 |
| "这次方法调用到底调哪个函数" | 没有回填到 AST | ❌ 第二大缺口 |

IR 阶段本质上就是**只做翻译，不再做判断**。所以上面两个 ❌ 最好在语义阶段补两行字段（后面第 10 章会说怎么补），否则你的 lowering 里会重新写一遍名字解析和方法查找——那是重复劳动，而且很容易和 semantic 的规则漂移。

### 怎么读这份文档

- **第一次读**：第 0 → 1 → 3 → 4 → 5 章。先建立"整体形状 → 类型 → 指令 → 地址"的骨架，第 1 章的 `.ll` 要亲手跑一遍。
- **动手写 lowering 时**：第 6、7 章当手册查，第 8 章决定调用约定，第 9 章照抄容器实现。
- **卡住时**：第 11 章按症状查，附录 A/B 查 AST 与指令的映射。
- **第 10 章**是"落到你仓库"的部分，可以最后看；但 10.3 的两个口子建议现在就补，越晚补越痛。

---

## 第 0 章 先建立三个直觉

### 0.1 IR 是什么

一句话：**LLVM IR 是一种"带类型、带结构、但已经是扁平指令"的程序表示**。

- 它比源码低：没有 `if`、没有 `for`、没有"变量"，只有指令和跳转。
- 它比汇编高：有类型（`i32`、`%Point`）、有函数、有名字，不用管寄存器。
- 它是 SSA 形式：每个"临时值"只被赋值一次，用名字引用。
- 它有文本形式 `.ll` 和内存形式 `Module`，两者一一对应。你写的是文本，但**心里要按内存结构去组织**。

编译器的位置：

```text
源码 .rx
  │ lex / parse
  ▼
AST（语法树）
  │ semantic
  ▼
带类型的 AST        ← 你现在在这里
  │ lowering（本讲义）
  ▼
IR（基本块 + 指令）  ← 下一步
  │ 你自己的 RV32 后端（或先用 clang 验证）
  ▼
RISC-V 汇编 .s
```

### 0.2 三个必须完成的转变

**转变一：树 → 图。**
源码里 `if` 是嵌套的；IR 里没有 `if`，只有"基本块 + 跳转"。所以 lowering 的核心动作是：把一棵嵌套的表达式树，铺平成一串基本块，块之间用 `br` 连起来。

```text
     if c { A } else { B }            entry:
                                       br i1 %c, label %then, label %else
   ┌──────────────┐                 then:
   │  c?  ──yes──► A                %a = ...
   │   │                            br label %end
   │   no                           else:
   └──►B                            %b = ...
                                    br label %end
                                    end:
```

**转变二：名字 → 值 / 槽位。**
源码里的"变量"在 IR 里**不存在**。SSA 值（`%t0`）是"一次性的临时结果"；可变变量必须落到内存槽位（`alloca`），每次读用 `load`、每次写用 `store`。这是初学 IR 最反直觉的一点，第 4 章会用例子把它讲透。

**转变三：类型 → 布局。**
源码类型（`&mut [Point; 3]`）在 IR 里变成"LLVM 类型 + 大小 + 对齐 + 字段偏移"。`getelementptr`（GEP）就是"按类型算地址"的指令。你按规范算出来的偏移和 LLVM 的布局规则是**同一套规则**（声明顺序、自然对齐、尾部补齐），这点可以放心。

### 0.3 你只需要 IR 的一个子集

别被 LLVM LangRef 的几百页吓到。一个 Rx 编译器真正用到的指令大约 25 条：

```text
内存：   alloca  load  store  getelementptr
算术：   add sub mul sdiv udiv srem urem
位运算： and or xor shl lshr ashr
比较：   icmp  zext  trunc  select
控制：   br  ret  unreachable
调用：   call
可选：   phi  memcpy/memmove  intrinsic
```

其余（异常、原子、向量、调试信息、varargs、GC、coroutine）**一个都用不到**。第 11 章会列一个"先别碰"的清单。

### 0.4 立刻可验证的闭环

在写任何代码之前，先确认这条链路是通的（这是你未来的调试命脉）：

```sh
# 1. 你的编译器生成 IR（后面要实现 --stage ir）
./scripts/rxc --stage ir -o /tmp/a.ll tests/official/ir/xxx/xxx.rx

# 2. clang 把 IR 变成 RV32 汇编
clang --target=riscv32-unknown-elf -march=rv32im -mabi=ilp32 \
      -O0 -S /tmp/a.ll -o /tmp/a.s

# 3. 编译运行时（本仓库的 src/runtime-example.c）
clang --target=riscv32-unknown-elf -march=rv32im -mabi=ilp32 \
      -O2 -fno-builtin -S src/runtime-example.c -o /tmp/runtime.s

# 4. 丢进 REIMU 跑
reimu --file=/tmp/a.s,/tmp/runtime.s --memory=256M --stack=1M --output=/tmp/a.out
```

你现在还没有 `--stage ir`，但可以**手写** `.ll` 先走通第 2–4 步。下面第 1 章就是一个可以立刻跑的例子。

---

## 第 1 章 先看一个完整的 `.ll`

学习顺序上，先看整头猪，再看解剖图。

### 1.1 源码

```rust
fn add(a: i32, b: i32) -> i32 {
    a + b
}

fn main() {
    print_i32(add(1, 2));
    println_i32(add(10, 20));
}
```

预期输出：`330` 加一个换行（第一个打印不带换行）。

### 1.2 完整 IR

```llvm
; ---------- 目标 ----------
target datalayout = "e-m:e-p:32:32-i64:64-n32-S128"
target triple = "riscv32-unknown-elf"

; ---------- 外部运行时（runtime-example.c 提供）----------
declare void @print_i32(i32)
declare void @println_i32(i32)

; ---------- 源码里的 add ----------
define i32 @_rx_add(i32 %a, i32 %b) {
entry:
  %sum = add i32 %a, %b
  ret i32 %sum
}

; ---------- 源码里的 main ----------
define void @_rx_main() {
entry:
  %t0 = call i32 @_rx_add(i32 1, i32 2)
  call void @print_i32(i32 %t0)
  %t1 = call i32 @_rx_add(i32 10, i32 20)
  call void @println_i32(i32 %t1)
  ret void
}

; ---------- 机器入口 ----------
define i32 @main() {
entry:
  call void @_rx_main()
  ret i32 0
}
```

### 1.3 逐行拆开看

**`target ...` 两行**：告诉 LLVM "这是给 32 位小端 RISC-V 编译的"。第二行里的 `p:32:32` 就是"指针 32 位"。这两行最稳妥的获取方式是让 clang 生成一份空 C 文件的 IR，然后抄前两行——不要凭记忆写：

```sh
printf 'int main(void){return 0;}\n' > /tmp/t.c
clang --target=riscv32-unknown-elf -march=rv32im -mabi=ilp32 -S -emit-llvm /tmp/t.c -o - | head -2
```

**`declare` 与 `define`**：`declare` 是"有这个东西，但代码在别处"（C 运行时、你自己的另一个函数）；`define` 是"我提供实现"。Rx 里没有函数指针，所以每个调用点的目标都必须是这两者之一。

**`@` 和 `%`**：`@` 是全局名字（函数、全局变量），`%` 是函数内部的局部名字（值、基本块）。注意 `%` 还用于**类型名**（`%Point = type {...}`），类型和值在 LLVM 里是两个命名空间，不会冲突。

**`entry:`**：基本块的标签。一个函数至少有一个块，块名随便起（`entry`、`bb0`、`while.cond` 都行）。

**指令三件套**：`%结果 = 操作码 类型 操作数`。比如 `%sum = add i32 %a, %b`：结果叫 `%sum`，操作是 `add`，类型 `i32`，两个操作数是 `%a` 和 `%b`。

**`ret`**：终结指令，一个块必须以它（或 `br` / `unreachable`）结尾，不能"掉出去"。

**`@main` 包装器**：规范要求机器符号 `main` 是 C ABI 的 `int main(void)`，而源码 `main` 是 `fn main() -> ()`。所以源码 `main` 被改名成 `@_rx_main`，再写一个薄壳子调用它并 `ret i32 0`。这一步不能省：REIMU 从 `main` 开始跑，且期望返回值在 `a0`。

### 1.4 编译并运行

```sh
clang --target=riscv32-unknown-elf -march=rv32im -mabi=ilp32 -O0 -S hello.ll -o hello.s
clang --target=riscv32-unknown-elf -march=rv32im -mabi=ilp32 -O2 -fno-builtin -S src/runtime-example.c -o runtime.s
reimu --file=hello.s,runtime.s --memory=256M --stack=1M --output=hello.out
cat hello.out     # 期望看到 330 和换行
```

如果这一步成功，说明你手写的 IR 语法是对的，后面的学习就有了"参考答案"。

> 你机器上没有 `clang`/`reimu` 时，可以先把这份 `.ll` 存着；等到了课程环境（或 WSL 里装了 LLVM 22）再验证。**IR 一定要验证**，肉眼检查会漏掉类型错误。

---

## 第 2 章 模块的骨架

一个 `.ll` 文件就是一个 `Module`，里面固定是这几类东西：

```text
Module
├── target datalayout / target triple
├── 类型定义      %Point = type { i32, i32 }
├── 全局变量      @g = global i32 0        （Rx 基本用不到）
├── 函数声明      declare void @print_i32(i32)
└── 函数定义      define ... { ... }
```

顺序基本自由，只有两条硬规则：

1. 名字先声明后使用（函数可以在使用之后定义，因为 `declare` 或 `define` 都算声明）。
2. 类型定义要能被解析。递归类型因为 `ptr` 已经打断了环，类型之间不会有真正的循环依赖；不过为了少踩坑，**按包含关系拓扑排序打印**（被包含的类型先打印），不要依赖解析器的前向引用。

### 2.1 命名：给你自己定一套规则

IR 里的名字只是给人看的，但**必须唯一**。建议从第一天就定死：

| 种类 | 规则 | 例子 |
| --- | --- | --- |
| 顶层函数 | `@_rx_<name>` | `@_rx_add` |
| 源码 main | `@_rx_main` | |
| 方法 | `@_rx_<Struct>.<method>` | `@_rx_Point.sum` |
| 容器方法（单态化） | `@_rx_Vec.<元素>.push` | `@_rx_Vec.i32.push` |
| 生成函数（clone/eq） | `@_rx_<Struct>.clone` | `@_rx_Point.eq` |
| 结构体类型 | `%<Struct>` | `%Point` |
| 容器类型 | `%Vec.<元素>` | `%Vec.i32` |
| 局部值 | `%t0`、`%t1`…（统一计数器） | |
| 槽位 | `%<名字>.addr` | `%x.addr` |
| 基本块 | 定义时 `<语义>:`，引用时 `%<语义>` | `entry:`、`br label %entry` |

分隔符用 `.` 是安全的：Rx 的标识符里不允许 `.`，所以不会和源码名字撞车。`@_rx_` 前缀则保证不会和 `main`、`print_i32`、`__rx_alloc` 这些外部符号冲突。

### 2.2 最小骨架

以后每个 `.ll` 都可以从这个模板开始：

```llvm
target datalayout = "e-m:e-p:32:32-i64:64-n32-S128"
target triple = "riscv32-unknown-elf"

; 需要时再打开：
; declare ptr @__rx_alloc(i32, i32)
; declare void @llvm.memcpy.p0.p0.i32(ptr, ptr, i32, i1)
; declare void @llvm.memmove.p0.p0.i32(ptr, ptr, i32, i1)

define void @_rx_main() {
entry:
  ret void
}

define i32 @main() {
entry:
  call void @_rx_main()
  ret i32 0
}
```

注意：**函数体不能为空**。哪怕什么都不做，也要写 `entry: ret void`。

---

## 第 3 章 类型：把你的 `Type` 翻译过去

你的 `rx/ast/Type.kt` 里已经有完整的内部类型；这一章是把它们一个一个映射到 LLVM 类型。

### 3.1 最重要的认知：LLVM 的 `i32` 不分有符号

Rx 有 `i32`、`u32`、`isize`、`usize` 四种整数类型；LLVM 只有 `i32` 一种。

**符号性不体现在类型上，而体现在"你选哪条指令"上**：

| 运算 | `i32` / `isize` | `u32` / `usize` |
| --- | --- | --- |
| `<` `<=` `>` `>=` | `icmp slt/sle/sgt/sge` | `icmp ult/ule/ugt/uge` |
| `/` `%` | `sdiv` / `srem` | `udiv` / `urem` |
| `>>` | `ashr`（算术右移） | `lshr`（逻辑右移） |

所以 lowering 时，**每个二元运算都要看一眼操作数类型**再决定指令——源码里的"类型"信息，到了 IR 阶段就只剩下影响"指令选择"这一个用途了。

推论：`x as u32` 这种同宽整数转换在 IR 里**什么都不用做**——值本身就是 `i32`，直接拿去用。只有 `bool as i32` 需要一条 `zext i1 ... to i32`。

### 3.2 映射表

| Rx 类型 | LLVM 类型 | 说明 |
| --- | --- | --- |
| `i32` `u32` `isize` `usize` | `i32` | 32 位，符号性靠指令 |
| `bool` | `i1` | 内存里占 1 字节，对齐 1 |
| `()` | 无（`void`） | 不产生值 |
| `&T` `&mut T` | `ptr` | 可变性只存在于编译期 |
| `[T; N]` | `[N x T]` | 例如 `[3 x i32]` |
| `struct S` | `%S = type { ... }` | 字段按声明顺序 |
| `Box<T>` | `ptr` | 指向堆上的 `T` |
| `Vec<T>` | `%Vec.<T> = type { ptr, i32, i32 }` | data / len / cap |
| `!`（Never） | 无 | 发散，不产生值，代码走不到 |

`Box<T>` 和 `&T` 都是 `ptr`，在 IR 层面**完全一样**。区别只在你的 lowering 里：解引用 `Box` 之后那块内存是"你拥有的"，解引用引用则是"借来的"。这个区别不会写进类型，只会写进你的代码生成逻辑。

### 3.3 `bool` 到底用 `i1` 还是 `i8`？

两种都行，选一种，**全局统一**。

- 用 `i1`：和 `icmp` 的返回值天然一致，`br i1` 直接用，代码最干净。内存里 LLVM 会把 `i1` 存成 1 字节（值只能是 0/1）。
- 用 `i8`：clang 生成 C `_Bool` 时的做法，好处是和 C 运行时交互时"内存里就是个字节"，但每次进条件都要 `icmp ne i8 %b, 0`。

**建议：全程 `i1`。** 你唯一的跨语言边界是 `print_i32(i32)`，在那里显式 `zext i1 %b to i32` 就行。注意不要"半个程序用 i1、半个程序用 i8"，那会制造一堆 `store i32` 到 `i1` 槽位的类型错误。

### 3.4 结构体：不要自己算 padding，但要会验证

```rust
struct Mixed {
    a: bool,
    b: i32,
    c: bool,
}
```

```llvm
%Mixed = type { i1, i32, i1 }
```

LLVM 的布局规则是：字段按声明顺序、每个字段放在满足自身对齐的第一个位置、整体大小向上取整到最大对齐。这套规则和规范里"Reference aggregate layout"那张表**完全一致**，所以：

| 字段 | 偏移 | 大小 |
| --- | ---: | ---: |
| `a` | 0 | 1 |
| （padding） | 1–3 | 3 |
| `b` | 4 | 4 |
| `c` | 8 | 1 |
| （padding） | 9–11 | 3 |

`sizeof(Mixed) = 12`，`alignof = 4`。你可以用 GEP 验证：

```llvm
%o0 = getelementptr inbounds %Mixed, ptr %p, i32 0, i32 0   ; +0
%o1 = getelementptr inbounds %Mixed, ptr %p, i32 0, i32 1   ; +4
%o2 = getelementptr inbounds %Mixed, ptr %p, i32 0, i32 2   ; +8
```

**你需要在 lowering 里算 size/align 的地方**只有：`__rx_alloc` 的参数、`Vec` 扩容的字节数、`memcpy` 的长度。其余寻址一律用 GEP，让 LLVM 自己算——手算偏移再 `inttoptr` 是自找麻烦。

### 3.5 递归类型

```rust
struct Node {
    value: i32,
    next: Box<Node>,
}
```

```llvm
%Node = type { i32, ptr }
```

`Box` 变成 `ptr`，环就断了。同理 `Vec<Node>` 也是 `ptr`，不会无限展开。规范里"按值包含环 = 编译错误"的检查你已经做了，IR 这边只需要保证**不要真的按值展开**。

### 3.6 `Vec` 的表示

```llvm
%Vec.i32 = type { ptr, i32, i32 }
```

三个字段：数据指针、长度、容量。为什么需要容量：`push` 要知道什么时候扩容；容量对源码不可见，所以怎么定都行（参考实现是 0 → 4 → 翻倍）。

`Vec` 本身是 12 字节的聚合，按第 8 章的约定放在内存里。**空 Vec 的数据指针用 `null`**（容量 0、长度 0，永远不解引用它）。

---

## 第 4 章 指令：一次只做一件事

### 4.1 一条指令的解剖

```text
%结果 = 操作码 类型 操作数1, 操作数2
  │       │     │      │
  │       │     │      └─ 可以是常量、%名字
  │       │     └──────── 结果的类型（大多数指令必须写）
  │       └────────────── add / load / icmp / call ...
  └────────────────────── 名字，可省（省了就自动编号 %0 %1）
```

`call` 和 `store` 不产生结果，所以没有 `%结果 =` 前缀：

```llvm
call void @print_i32(i32 %x)
store i32 %x, ptr %slot, align 4
```

### 4.2 SSA：为什么没有"变量"

SSA 的意思是 **Static Single Assignment：每个值只定义一次**。所以下面这种"给同一个名字赋两次"在 IR 里是非法的：

```llvm
; 错误！
%y = mul i32 %x, 2
%y = add i32 %y, 1     ; %y 被定义了两次
```

正确的写法有两条路：

**路线 A（推荐给你）：每个局部变量一个 `alloca` 槽位。**

```llvm
%y = alloca i32, align 4
%t0 = mul i32 %x, 2
store i32 %t0, ptr %y, align 4       ; y = x * 2
%t1 = load i32, ptr %y, align 4
%t2 = add i32 %t1, 1
store i32 %t2, ptr %y, align 4       ; y = y + 1
%t3 = load i32, ptr %y, align 4      ; 读 y
```

**路线 B（进阶）：用 `phi` 在汇合点合并值。** 需要构造支配树、处理循环，先不要碰。

路线 A 的好处是**你不需要理解 SSA 构造算法**：源码里每个 `let` 就是一个槽位，读就是 `load`，写就是 `store`。编译器课程里管这叫 "stack-slot baseline"，规范也明确允许（"A stack-slot baseline is valid"）。

代价是慢。但这门课第一阶段是正确性，优化放到后面（或者交给 clang `-O2`，但那不算你的后端）。

> `alloca` 一律放在 `entry` 块的开头。放进循环里会导致每次迭代都申请栈空间，栈会一直长。

### 4.3 内存三件套

```llvm
%x = alloca i32, align 4          ; 在栈上要一块能放 i32 的空间，返回 ptr
store i32 42, ptr %x, align 4     ; 往这个地址写 42
%v = load i32, ptr %x, align 4    ; 从这个地址读出来
```

`alloca` 返回的是 `ptr`（不透明指针：LLVM 15 起默认使用，17 起彻底移除了 `i32*` 这类写法，所以你在 LLVM 22 上只能用 `ptr`）。`align` 可以省略，但写上更清楚，也方便你以后检查布局。

聚合类型也能 `alloca` / `load` / `store`：

```llvm
%p = alloca %Point, align 4
store %Point %tmp, ptr %p, align 4
%q = load %Point, ptr %p, align 4
```

本讲义建议**聚合只 `alloca`，不用 `load %Point`**（原因见 4.3.1），但你要知道这是合法的，看 clang 输出时会遇到。

#### 4.3.1 本讲义的核心约定：标量走 SSA，聚合走内存

你的语义阶段已经有 place 的概念；IR 阶段把它变成一条简单规则：

> **约定 R**：`i1` / `i32` / `ptr` 这三种标量产生 SSA 值；结构体、数组、`Vec` 这些聚合**没有 SSA 值，只有"地址"**。

于是：

- 读一个聚合 = 拿到它的地址（`ptr`），要用的时候再去 GEP + `load` 字段。
- 写一个聚合 = 往地址里 `store` 字段，或者整体复制。
- 传一个聚合 = 传地址（调用约定见第 8 章）。

为什么这么定？三个理由：

1. **贴合你的 `Place` 分析**。你的语义阶段本来就在算"这是不是一个可赋值地点"，约定 R 让 lowering 和它一一对应。
2. **后端好写**。你最终要自己写 RV32 后端；只有 `i1/i32/ptr` 的 `load/store`，比支持"聚合值传参/返回"的 ABI 简单一个数量级。
3. **不会踩 ABI 的坑**。聚合按值传参在 psABI 里有"多大走寄存器、多大走内存"的规则，让 clang 处理没问题，但你自己实现会很痛。

### 4.4 算术与位运算

```llvm
%a = add i32 %x, %y        ; +
%s = sub i32 %x, %y        ; -
%m = mul i32 %x, %y        ; *
%d = sdiv i32 %x, %y       ; / （i32/isize）
%r = srem i32 %x, %y       ; % （i32/isize）
%ud = udiv i32 %x, %y      ; / （u32/usize）
%ur = urem i32 %x, %y      ; % （u32/usize）
```

**绝对不要加 `nsw` / `nuw`**。规范说得很直接：加减乘和取负都是二补数回绕，并且"LLVM overflow flags must not assert non-overflow unless the compiler has proved it"。`add nsw` 的意思是"我保证不溢出"，一旦溢出就是未定义行为（poison）——你会得到一个只在溢出时错的程序，极难查。

取负没有专门的指令：

```llvm
%neg = sub i32 0, %x       ; -x
```

位运算：

```llvm
%and = and i32 %x, %y      ; &
%or  = or  i32 %x, %y      ; |
%xor = xor i32 %x, %y      ; ^
%not = xor i32 %x, -1      ; !x（整数按位取反）
```

`bool` 的 `&` `|` `^` `!` 用同样的指令，只是类型换成 `i1`：

```llvm
%and = and i1 %a, %b
%not = xor i1 %a, true
```

### 4.5 移位：必须自己 mask

这是 Rx 特有的坑。规范规定：**移位的位数按低 5 位截断**（`x << 35` 等价于 `x << 3`）。而 LLVM 规定：移位位数 ≥ 位宽时结果是 **poison**（不是回绕！）。

所以每条移位都要先 `and` 一下：

```llvm
%amt = and i32 %y, 31       ; 只取低 5 位
%s   = shl i32 %x, %amt     ; <<
```

`>>` 看左操作数的类型：`i32/isize` 用 `ashr`（算术右移，保留符号），`u32/usize` 用 `lshr`（逻辑右移，补 0）：

```llvm
%a = ashr i32 %x, %amt      ; i32 >> 
%l = lshr i32 %x, %amt      ; u32 >>
```

右操作数可以是别的整数类型（规范允许两边类型不同），但在 LLVM 里它们都是 `i32`，所以不用转换。

### 4.6 比较、布尔与转换

`icmp` 返回 `i1`：

```llvm
%eq  = icmp eq  i32 %x, %y     ; ==  （不分符号）
%ne  = icmp ne  i32 %x, %y     ; !=
%slt = icmp slt i32 %x, %y     ; <   （i32/isize）
%ult = icmp ult i32 %x, %y     ; <   （u32/usize）
```

`slt/sle/sgt/sge` 是有符号，`ult/ule/ugt/uge` 是无符号。选错了不会报错，只会在负数/大数时算错——这是最常见的静默 bug 之一。

`bool` 之间的比较：`icmp eq i1 %a, %b` 没问题；`<` 之类的排序（`false < true`）建议先 `zext` 到 `i32` 再 `icmp slt`，别去纠结 `i1` 上的有符号比较。

转换：

```llvm
%i = zext i1 %b to i32      ; bool -> i32（false=0, true=1）
%t = trunc i32 %x to i1     ; 取最低位（Rx 不允许 int as bool，所以基本用不到）
```

整数之间（`i32` ↔ `u32` ↔ `isize` ↔ `usize`）**没有指令**，因为 LLVM 类型是同一个 `i32`。

`select` 是"无分支的三目运算"，两个操作数都会被求值，所以**不能**用来实现 `&&` / `||`：

```llvm
%max = select i1 %cmp, i32 %a, i32 %b     ; cmp ? a : b
```

### 4.7 控制流指令

```llvm
br label %next                    ; 无条件跳转
br i1 %cond, label %then, label %else   ; 条件跳转
ret i32 %v                        ; 返回一个值
ret void                          ; 返回（函数返回类型是 void）
unreachable                       ; "这里永远到不了"
```

三条纪律：

1. 每个基本块**必须以且仅以一个终结指令结尾**。
2. 终结指令之后不能还有指令（同一个块里）。
3. `unreachable` 一旦被执行就是未定义行为，所以只能放在语义上确实到不了的地方。

### 4.8 `call`

```llvm
%r = call i32 @_rx_add(i32 1, i32 2)     ; 有返回值
call void @print_i32(i32 %r)             ; 没有返回值
call void @_rx_main()                    ; 无参数
```

参数按顺序写，类型必须和函数签名**逐字匹配**（`i32` 不能传 `i1`，`ptr` 不能传 `i32`）。

### 4.9 常量、`undef`、`poison`

```llvm
i32 42
i32 -1
i1 true
i1 false
ptr null
```

`undef` 表示"这个值无关紧要"，`poison` 表示"用了就是 UB"。正常代码里你只在两种情况下会碰到：发散表达式之后的占位值（用 `undef`），以及越界/溢出的结果。**不要主动生成 poison**。

---

## 第 5 章 地址与 GEP：唯一需要动脑的指令

`getelementptr`（GEP）是 LLVM 里被误解最多的指令。记住一句话：

> **GEP 只算地址，不访问内存。** 它等价于 C 里的 `&p->field` 或 `&arr[i]`，不产生 `load`。

### 5.1 语法

```text
%addr = getelementptr <基类型>, ptr <基地址>, <下标1>, <下标2>, ...
```

- **基类型**：指针"指向什么"，比如 `%Point`、`[3 x i32]`、`i32`。
- **基地址**：一个 `ptr`。
- **下标**：可以有多个。第一个下标几乎总是 `0`，意思是"不跳过整个对象，就在这个对象里面走"。

### 5.2 三种典型场景

**（1）结构体字段**

```llvm
%Point = type { i32, i32 }

%fx = getelementptr inbounds %Point, ptr %p, i32 0, i32 1   ; &p->y
```

第一个 `0`：不要跨过 `%Point` 对象。第二个 `1`：跳到第 1 个字段（从 0 数）。

**（2）数组元素（数组本身有名字）**

```llvm
%arr = alloca [3 x i32], align 4

%e1 = getelementptr inbounds [3 x i32], ptr %arr, i32 0, i32 1   ; &arr[1]
```

第一个 `0`：不跨过整个数组；第二个 `1`：第 1 个元素。

**（3）通过元素指针做指针运算**

```llvm
%e = getelementptr inbounds i32, ptr %base, i32 %i   ; base + i*4
```

这里没有"第一个 0"，因为 `%base` 本身指向一个 `i32`，`i` 就是要跳过几个 `i32`。**Vec 的索引、数组的运行时下标都走这条**。

### 5.3 一条链：嵌套聚合

```rust
struct Wrap { p: Point, n: i32 }
```

```llvm
; &w.p.y
%pp = getelementptr inbounds %Wrap,  ptr %w, i32 0, i32 0   ; &w.p（类型 %Point）
%py = getelementptr inbounds %Point, ptr %pp, i32 0, i32 1  ; &w.p.y
```

GEP 可以链式做，每一步都用"当前指针的基类型"。

### 5.4 常见错误

| 写法 | 问题 |
| --- | --- |
| `getelementptr %Point, ptr %p, i32 1` | 少了第一个 0，语义变成"跳到下一个 Point"，偏移变成 8 |
| `getelementptr i32, ptr %p, i32 1` 然后当字段用 | 基类型错了，偏移是 4 而不是字段偏移 |
| 下标写成 `i64` | 32 位目标上能用，但和 GEP 的指针宽度不匹配时容易出怪问题；统一用 `i32` |
| 对 `[N x T]` 用 `gep T, ptr %arr, i32 %i` | 会把数组当成"T 的数组"来算，只有 `%arr` 已经是 `&arr[0]` 时才等价 |
| 用 GEP 之后忘了 `load` | GEP 只给地址，读到的是指针不是值 |

### 5.5 练习

给 `%Mixed = type { i1, i32, i1 }`，写出访问三个字段的 GEP，并回答：`getelementptr inbounds %Mixed, ptr %p, i32 0, i32 2` 的字节偏移是多少？（答案：8。）

---

## 第 6 章 表达式 lowering：一个函数搞定一棵树

前面都是零件。这一章开始组装。

### 6.1 四个入口函数

按约定 R，你的 lowering 对外只需要四个函数：

```kotlin
/** 求一个标量表达式的值：返回 SSA 值名（类型是 i1/i32/ptr）。 */
fun lowerScalar(e: ExprNode): String

/** 把一个聚合表达式的值写进 dst（dst 是目标地址）。 */
fun lowerInto(e: ExprNode, dst: Addr)

/** 求一个 place 表达式的地址（&x、x.f、a[i]、*p）。 */
fun lowerPlace(e: ExprNode): Addr

/** 只要副作用（表达式语句、let 的初始化已经单独处理）。 */
fun lowerDiscard(e: ExprNode)
```

其中 `Addr` 就是：

```kotlin
data class Addr(val ptr: String, val type: Type)   // ptr 是 SSA 值名，type 是它指向的 Rx 类型
```

`lowerScalar` 与 `lowerInto` 的分工，就是"标量 vs 聚合"的分工。遇到 `NeverType` 或 `e.diverges == true`，两个函数都应该：把代码写到当前块（可能已经终结），然后返回一个占位值（`undef`），**不再往下发射**。

### 6.2 值有三种形态

```text
Scalar  —— 一个 SSA 值：%t3，类型 i32/i1/ptr
Addr    —— 一个地址：%p，指向某个聚合（或标量槽位）
Unit    —— 没有值：()
```

当一个地方需要"地址"而手上是 `Scalar` 时（比如对临时值取地址），就 `alloca` 一个临时槽、`store` 进去、把槽地址当结果。这个动作叫 **materialize**，整个 lowering 里只会出现在少数几个地方（第 6.5 节）。

### 6.3 一类一类来

下面每一条都遵循同一个模式：**先看 `e.type`，再决定走标量还是聚合，再按 AST 节点分派**。

#### 字面量

```rust
42          // IntLitNode
true        // BoolLitNode
()          // UnitLitNode
```

```llvm
; 不产生指令，直接在操作数位置写常量
i32 42
i1 true
```

注意负数字面量：AST 里是 `UnaryExprNode(NEG, IntLitNode(42))`，lowering 时既可以折叠成常量 `-42`，也可以生成 `sub i32 0, 42`。建议直接折叠（常量求值你已经有 `ConstEval` 了）。

#### 路径：局部变量与常量

```rust
x        // 局部
N        // 常量
```

- 局部变量：`lowerScalar` 时 `%v = load T, ptr %x.addr`；`lowerPlace` 时直接返回 `%x.addr`。
- 常量：从语义阶段拿值（`ConstEval`），直接当常量用，**不要**为它建全局变量。
- `self`：按值接收时，参数 `%self` 本身就是"那份副本的地址"，可以直接当 place 用；`&self` / `&mut self` 时它是一份引用**值**，要先 `load` 出指针，才是被指向对象的地址（正好是 6.4 的自动解引用）。

```llvm
%v = load i32, ptr %x.addr, align 4
```

#### 一元运算

```rust
-x      // NEG
!x      // NOT
*p      // DEREF
```

```llvm
%neg = sub i32 0, %x
%not = xor i32 %x, -1
%val = load i32, ptr %p, align 4      ; *p 作为右值
```

`*p` 作为 place 时不是 `load`，而是"`p` 里存的那个地址"（见 6.4 的自动解引用）。

#### 二元运算

先递归求左右（标量），再按类型选指令：

```rust
a + b          // i32: add
a < b          // i32: icmp slt；u32: icmp ult
a / b          // i32: sdiv；u32: udiv
a >> b         // i32: ashr；u32: lshr；都要先 and 31
```

**引用操作数**（规范允许 `&a + &b`、`&a < &b`）要先解一层引用：

```llvm
; &a + &b
%pa = load ptr, ptr %a.addr, align 4
%va = load i32, ptr %pa, align 4
%pb = load ptr, ptr %b.addr, align 4
%vb = load i32, ptr %pb, align 4
%sum = add i32 %va, %vb
```

`==` / `!=` 比较引用时，**比较的是被指向的值而不是地址**（规范明确要求）。所以 `&a == &b` 也要先 load 再 `icmp eq`，不能直接比 `ptr`。

#### 逻辑与 / 或：必须短路

```rust
a && b
```

```llvm
  ; 先算 %a
  %a = ...
  %r = alloca i1, align 1
  store i1 %a, ptr %r, align 1
  br i1 %a, label %and.rhs, label %and.end
and.rhs:
  %b = ...                        ; 只在需要时求值，副作用不会提前发生
  store i1 %b, ptr %r, align 1
  br label %and.end
and.end:
  %v = load i1, ptr %r, align 1
```

`||` 同理，只是初始值存 `%a`、条件分支反过来。**不能用 `and i1` 直接合并**，因为右侧可能有副作用（函数调用），必须真的跳过。

#### 赋值

```rust
x = e;          // AssignOp.ASSIGN
x += e;         // ADD_ASSIGN
```

```llvm
; 先求左值的地址（只求一次！）
%addr = ...            ; lowerPlace(target)
%v = ...               ; lowerScalar(value)
store i32 %v, ptr %addr, align 4

; 复合赋值：load → 算 → store
%old = load i32, ptr %addr, align 4
%new = add i32 %old, %v
store i32 %new, ptr %addr, align 4
```

**左值地址只能算一次**：`a[i] += 1` 里的 `i` 如果有副作用（`a[f()] += 1`），求两次就错了。这也和规范里复合赋值的求值顺序一致。

如果目标类型是聚合：

```rust
s = other;      // 结构体赋值
```

```llvm
%dst = lowerPlace(s)          ; 目标地址
lowerInto(other, %dst)        ; 把值写进去
```

#### 借用与解引用

```rust
&x          // 共享借用
&mut x      // 可变借用
```

```llvm
%addr = ...          ; lowerPlace(x)，直接就是结果
```

借用**不产生任何指令**，只是把"地址"当成 `ptr` 标量返回。`&mut` 和 `&` 在 IR 里完全相同（可变性只在语义阶段存在）。

```rust
*p          // p: &T 或 Box<T>
```

作为右值：`%addr = load ptr, ptr %p.addr; %v = load T, ptr %addr`。
作为左值：`lowerPlace` 返回 `%addr`，不 load。

#### 字段访问

```rust
p.x
```

```llvm
; p: Point（本地）
%addr = getelementptr inbounds %Point, ptr %p.addr, i32 0, i32 <fieldIndex>

; p: &Point（自动解引用）
%pp = load ptr, ptr %p.addr, align 4
%addr = getelementptr inbounds %Point, ptr %pp, i32 0, i32 <fieldIndex>
```

`fieldIndex` 来自 `StructSymbol.fields` 的**声明顺序**（`LinkedHashMap` 的顺序正好就是它）。这就是为什么你的语义阶段要把 `fields` 保序存下来。

如果 `p` 是临时值（比如 `f().x`），先 `materialize` 成临时槽（见 6.5）。

#### 索引

**数组**（`[T; N]`，长度是常量）：

```llvm
; a[i]，a: [3 x i32] 的地址
%addr = getelementptr inbounds [3 x i32], ptr %a.addr, i32 0, i32 %i
```

**Vec**（长度是运行时值）：

```llvm
%datap = getelementptr inbounds %Vec.i32, ptr %v.addr, i32 0, i32 0
%base  = load ptr, ptr %datap, align 4
%addr  = getelementptr inbounds i32, ptr %base, i32 %i
```

注意数组的 GEP 有两个下标（`0, i`），Vec 的 GEP 只有一个（`i`）——因为 `%base` 已经是指向首元素的指针了。

#### 调用

```rust
f(a, b)
```

```llvm
; 标量参数：直接求值
%a1 = ...
%b1 = ...
%r = call i32 @_rx_f(i32 %a1, i32 %b1)
```

聚合参数按第 8 章的约定传地址。关键点：**在求值点就把值复制到一个归被调方所有的临时槽**，否则后面的参数如果修改了同一块内存，被调方会看到新值（违反按值语义）。用 `lowerInto` 直接构造到临时槽最省事。

```llvm
%arg0 = alloca %Point, align 4
lowerInto(p, %arg0)                 ; 复制一份
%r = call i32 @_rx_f(ptr %arg0, i32 %x)
```

#### 方法调用

```rust
p.sum()
```

IR 里方法就是普通函数，`self` 是第 0 个参数。前提是你已经把"解析到哪个方法、接收者要不要自动取引用"记在了 AST 上（见 10.3）。

```llvm
; fn sum(&self) -> i32
%r = call i32 @_rx_Point.sum(ptr %p.addr)

; fn area(self) -> i32（按值接收）
%tmp = alloca %Point, align 4
lowerInto(p, %tmp)
%r = call i32 @_rx_Point.area(ptr %tmp)
```

规则是：先把接收者规约成"对象地址"，再传这个地址。`p` 是 `Point` 局部时地址就是 `%p.addr`；`p` 是 `&Point` 时先 `load ptr` 得到对象地址；`self` 按值接收时，传的是那份副本的地址。

#### 结构体字面量

```rust
Point { x: 1, y: 2 }
```

```llvm
%tmp = alloca %Point, align 4
%fx = getelementptr inbounds %Point, ptr %tmp, i32 0, i32 0
store i32 1, ptr %fx, align 4
%fy = getelementptr inbounds %Point, ptr %tmp, i32 0, i32 1
store i32 2, ptr %fy, align 4
```

**字段按源码顺序求值**（规范要求从左到右）。如果你有 `lowerInto(expr, dst)`，更优雅的做法是直接往 `dst` 里写，省掉一次复制：

```kotlin
lowerInto(StructLitNode, dst) {
    for ((name, valueExpr) in fields 按源码顺序) {
        val fieldAddr = gep(dst, fieldIndex(name))
        if (fieldType 是标量) store(lowerScalar(valueExpr), fieldAddr)
        else lowerInto(valueExpr, fieldAddr)
    }
}
```

#### 数组字面量

```rust
[1, 2, 3]
[0; 4]
```

```llvm
%tmp = alloca [3 x i32], align 4
%p0 = getelementptr inbounds [3 x i32], ptr %tmp, i32 0, i32 0
store i32 1, ptr %p0, align 4
; ... 依次写 1、2、3
```

`[e; N]` 先求一次 `e`，再写 N 遍（N 是常量；规范要求 N>1 时 `e` 是 `Copy`，所以复制语义没问题）。

#### `as` 转换

```rust
x as u32        // 无指令，值直接复用
b as i32        // zext i1 %b to i32
```

#### `if` / `while` / `loop` / `break` / `continue` / `return`

见第 7 章。

### 6.4 自动解引用

Rx 允许在引用和 `Box` 上直接做字段、索引、方法、借用操作。lowering 里把它收敛成一个函数：

```kotlin
/** 求 e 所指数值的地址，路上自动穿过 &T / &mut T / Box<T>。 */
fun addrOf(e: ExprNode): Addr {
    val t = e.type!!

    // 第一步：拿到"当前这一层对象"的地址
    var addr =
        if (t is RefType || t is BoxType) {
            // 引用 / Box 的"值"本身就是地址，不需要再对它取地址
            Addr(lowerScalar(e), pointeeOf(t))
        } else {
            // 结构体 / 数组：place 就取它的地址，右值就落一个临时槽
            materialize(e)
        }

    // 第二步：指向的东西如果还是引用或 Box（&&T、Box<&T>），继续穿
    while (addr.type is RefType || addr.type is BoxType) {
        val p = emitLoadPtr(addr.ptr)          // load ptr, ptr %addr
        addr = Addr(p, pointeeOf(addr.type))
    }
    return addr
}
```

这里最容易绕晕的是第一步：

- 对于 `r: &Point`，`r` 的**值**就是 `%p`，`%p` 就是 `Point` 的地址；如果先 `lowerPlace(r)` 拿到"`r` 这个槽的地址"，再 `load`，才是绕了一圈又回到 `%p`。
- 对于 `p: Point`（本地），它没有"值"，只有地址，所以走 `materialize`。
- 对于 `f()` 返回 `&Point`，它也不是 place，但仍然有"值"（一个 `ptr`），所以走第一条分支。

于是下面的写法全都收敛到同一条路：

```llvm
; r.x   (r: &Point)
%p = load ptr, ptr %r.addr, align 4
%fx = getelementptr inbounds %Point, ptr %p, i32 0, i32 0

; f().x  (f() -> &Point)
%p2 = call ptr @_rx_f()
%fx2 = getelementptr inbounds %Point, ptr %p2, i32 0, i32 0

; p.x   (p: Point 本地)
%fx3 = getelementptr inbounds %Point, ptr %p.addr, i32 0, i32 0
```

`lowerPlace` 只对**真正的 place** 有意义（局部、字段、索引、解引用）；`addrOf` 是"不管你是不是 place，都给我一个地址"的宽松版本。字段、索引、方法接收者、借用，统一调 `addrOf`。

### 6.5 什么时候需要临时槽

只有三种：

1. 聚合字面量需要落地（结构体/数组字面量）。
2. 对非 place 的表达式取地址（`f().x`、`f().method()`）。
3. 传聚合参数时需要一份副本。

统一走：

```kotlin
fun materialize(e: ExprNode): Addr {
    if (e is place 表达式) return lowerPlace(e)
    val slot = alloc(e.type)
    lowerInto(e, slot)
    return slot
}
```

注意第 1 条：如果你实现了 `lowerInto(e, dst)`，聚合字面量可以**直接构造到最终目的地**，连临时槽都省了。这既快又简单，建议一开始就这么写。

还有一个实现细节很重要：`alloc()` 不要往"当前块"里插 `alloca`，而是把 alloca 记到函数级的 `entryAllocas` 列表里，打印时统一放在 `entry:` 的最前面。否则你在循环体里 materialize 一次，每轮迭代都会往栈上要一块新空间，1 MiB 的栈很快就不够用了。

### 6.6 求值顺序

规范规定：二元运算、调用参数、结构体字段、数组元素、`let` 初始化都是**从左到右**求值。你的 lowering 只要按 AST 的字段顺序递归，天然就是对的。唯一要小心的是 6.3 里说的"聚合参数要提前复制"。

方法调用是"先接收者、再实参"：先把接收者规约成地址（`&self`）或一份副本（`self`），再从左到右求实参。这也是 `v.push(v.len())` 能工作的原因——push 拿到的是 `v` 的地址，`v.len()` 只是通过同一个地址读一下长度，不冲突。

---

## 第 7 章 控制流 lowering：把嵌套变成图

### 7.1 画图的方法

每个控制流结构都对应一组块：

```text
if c { A } else { B }        while c { B }           loop { B }
                                                    
entry:                       entry:                 entry:
  br c ? then : else           br while.cond          br loop.body
then:                        while.cond:            loop.body:
  A                            br c ? body : end      B
  br end                     while.body:              br loop.body
else:                          B                    loop.end:
  B                            br while.cond           （break 跳到这里）
  br end                     while.end:
end:
```

`break` 跳到 `end`，`continue` 跳到 `while.cond`（注意不是 `body`！）。嵌套循环时用一个栈记住"当前层的 break/continue 目标"。

### 7.2 `if` 带值：用槽位把结果带出来

```rust
fn max(a: i32, b: i32) -> i32 {
    let m = if a > b { a } else { b };
    m
}
```

```llvm
define i32 @_rx_max(i32 %a, i32 %b) {
entry:
  %m = alloca i32, align 4
  %cmp = icmp sgt i32 %a, %b
  br i1 %cmp, label %if.then, label %if.else

if.then:
  store i32 %a, ptr %m, align 4
  br label %if.end

if.else:
  store i32 %b, ptr %m, align 4
  br label %if.end

if.end:
  %r = load i32, ptr %m, align 4
  ret i32 %r
}
```

规则：

- `let m = if ...` 先给 `m` 分配槽位，两个分支都往同一个槽位写。
- 没有 `else` 的 `if` 类型是 `()`，不需要结果槽位。
- 某个分支发散（`return` / `break` / `loop {}`）时，那个分支的块**不会** `br` 到 `if.end`，`if.end` 的前驱少一个，完全正常。

### 7.3 `while`

```rust
fn sum_to(n: u32) -> u32 {
    let mut i: u32 = 0;
    let mut s: u32 = 0;
    while i < n {
        s = s + i;
        i = i + 1;
    }
    s
}
```

```llvm
define i32 @_rx_sum_to(i32 %n) {
entry:
  %n.addr = alloca i32, align 4
  store i32 %n, ptr %n.addr, align 4
  %i = alloca i32, align 4
  store i32 0, ptr %i, align 4
  %s = alloca i32, align 4
  store i32 0, ptr %s, align 4
  br label %while.cond

while.cond:
  %t0 = load i32, ptr %i, align 4
  %t1 = load i32, ptr %n.addr, align 4
  %cmp = icmp ult i32 %t0, %t1          ; u32 → ult！
  br i1 %cmp, label %while.body, label %while.end

while.body:
  %t2 = load i32, ptr %s, align 4
  %t3 = load i32, ptr %i, align 4
  %t4 = add i32 %t2, %t3
  store i32 %t4, ptr %s, align 4
  %t5 = load i32, ptr %i, align 4
  %t6 = add i32 %t5, 1
  store i32 %t6, ptr %i, align 4
  br label %while.cond

while.end:
  %t7 = load i32, ptr %s, align 4
  ret i32 %t7
}
```

注意几点：

- `while` 的条件是**每轮重算**的，所以条件块必须独立。
- `while` 本身的类型是 `()`，不产生值。
- `continue` 应该 `br label %while.cond`，不是 `body`。

### 7.4 `loop` 与 `break` 带值

`loop` 是唯一能 `break value` 的循环。结果同样用槽位：

```rust
fn first_over(limit: i32) -> i32 {
    let mut x = 0;
    let r = loop {
        x = x + 3;
        if x > limit { break x; }
    };
    r
}
```

```llvm
define i32 @_rx_first_over(i32 %limit) {
entry:
  %x = alloca i32, align 4
  store i32 0, ptr %x, align 4
  %r = alloca i32, align 4
  br label %loop.body

loop.body:
  %t0 = load i32, ptr %x, align 4
  %t1 = add i32 %t0, 3
  store i32 %t1, ptr %x, align 4
  %cmp = icmp sgt i32 %t1, %limit
  br i1 %cmp, label %loop.break, label %loop.body

loop.break:
  store i32 %t1, ptr %r, align 4        ; break 的值写进结果槽
  br label %loop.end

loop.end:
  %v = load i32, ptr %r, align 4
  ret i32 %v
}
```

如果 `loop` 里根本没有 `break`，那 `loop.end` 永远到不了，应该在 `loop.end` 里放 `unreachable`，而不是让它空着（空块没有终结指令，clang 会报错）。

### 7.5 发散、`return` 之后、`unreachable`

你的语义阶段已经算好了 `ExprNode.diverges`。lowering 里只需要维护一个状态：

```kotlin
var currentBlock: Block?     // 当前块
var terminated: Boolean      // 当前块是否已经有终结指令
```

规则：

- `return e`：求 `e`，`ret`，把 `terminated = true`。
- `break` / `continue`：`br` 到目标块，`terminated = true`。
- 之后再有语句要发射指令：**直接丢弃**（语义已经检查过，只是不可达）。
- 如果函数体结束时 `terminated == false`：补 `ret` 或 `unreachable`。

```rust
fn f() -> i32 {
    return 1;
    2          // 不可达，但语义仍要检查
}
```

```llvm
define i32 @_rx_f() {
entry:
  ret i32 1
  ; 后面的 2 直接被丢弃，不能出现在 ret 后面
}
```

如果某个块需要"有终结指令但确实到不了"（比如无 `break` 的 `loop` 的出口块），用 `unreachable`。

### 7.6 一个完整例子

```rust
fn fizz(n: i32) -> i32 {
    let mut i = 1;
    let mut acc = 0;
    while i <= n {
        if i % 3 == 0 {
            acc = acc + i;
        }
        i = i + 1;
    }
    acc
}
```

留作练习：自己画出块图，再写 `.ll`，用第 1 章的命令验证。重点检查：`% 3` 用的是 `srem`（`i32`），`<=` 用的是 `sle`，`if` 没有 `else` 所以不需要结果槽。

---

## 第 8 章 函数、调用与 ABI

### 8.1 定义与声明

```llvm
define i32 @_rx_add(i32 %a, i32 %b) { ... }     ; 有实现
declare void @print_i32(i32)                     ; 只有签名
```

返回 `()` 用 `void`。返回聚合（结构体/数组/Vec）**没有直接的值返回**（约定 R 的后果），见 8.3。

`()` 不占位置：签名里的 `()` 参数直接省略（调用点也省略），`()` 类型的局部变量也不需要槽位。它是"没有数据"，不是"一个零字节的值"。

### 8.2 调用约定：标量按值，聚合按"拥有权的指针"

| 参数类型 | 传什么 | 谁负责复制 |
| --- | --- | --- |
| `i32` / `bool` / `&T` / `Box<T>` | SSA 值 | 不需要（值语义天然满足） |
| `struct` / `[T; N]` / `Vec<T>` | `ptr`，指向一份**被调方可以随便用**的副本 | 调用方在求值点复制 |

最后一行是关键。为什么调用方要复制：Rx 的按值语义要求"参数是调用时刻的值的一份拷贝"，被调方修改参数不能影响调用方。如果直接传调用方变量的地址，被调方一写就把调用方的值改了。

```rust
fn clear(mut a: [i32; 3]) {
    a[0] = 0;
}

fn main() {
    let arr = [1, 2, 3];
    clear(arr);
    print_i32(arr[0]);     // 必须还是 1
}
```

```llvm
define void @_rx_clear(ptr %a) {
entry:
  %p0 = getelementptr inbounds [3 x i32], ptr %a, i32 0, i32 0
  store i32 0, ptr %p0, align 4
  ret void
}

define void @_rx_main() {
entry:
  %arr = alloca [3 x i32], align 4
  ; ... 初始化 arr ...
  %arg = alloca [3 x i32], align 4
  ; 把 arr 复制到 %arg（这一步不能省）
  call void @_rx_clear(ptr %arg)
  ; arr[0] 仍然是 1
  ret void
}
```

被调方**不需要**再复制一次：它拿到的 `%arg` 已经是一份孤立的副本，可以当自己的局部变量用。这就是 LLVM 里 `byval` 的含义，你只是手写了出来。

> 如果你将来发现"参数复制"开销大，可以做一个优化：当实参本身就是一个临时值（结构体字面量、函数返回的临时量），直接把那个临时槽的所有权让给被调方，省掉复制。`lowerInto` 直接构造到参数槽就是这条路。

### 8.3 返回聚合：隐藏的返回槽（sret）

约定 R 下聚合没有值，所以"返回一个结构体"要变成"调用方给一块内存，被调方写进去"：

```rust
impl Point {
    fn new(x: i32, y: i32) -> Point {
        Point { x: x, y: y }
    }
}
```

```llvm
%Point = type { i32, i32 }

; 返回类型变成 void，多了第 0 个参数 %ret
define void @_rx_Point.new(ptr %ret, i32 %x, i32 %y) {
entry:
  %fx = getelementptr inbounds %Point, ptr %ret, i32 0, i32 0
  store i32 %x, ptr %fx, align 4
  %fy = getelementptr inbounds %Point, ptr %ret, i32 0, i32 1
  store i32 %y, ptr %fy, align 4
  ret void
}
```

调用方：

```llvm
%p = alloca %Point, align 4
call void @_rx_Point.new(ptr %p, i32 3, i32 4)
```

这里直接把 `let p` 的槽位当返回槽，一次复制都不用。这就是"构造直接落到目的地"的好处。

- 有多个 `return` 时，每条 `return e` 都 `lowerInto(e, retSlot)` 然后 `ret void`。
- 函数尾表达式同理。
- `()` 返回值时不需要返回槽，直接 `ret void`。

### 8.4 方法就是普通函数

`self` 是第 0 个参数：

| 源码 | IR 参数 |
| --- | --- |
| `fn m(&self)` | `ptr %self` |
| `fn m(&mut self)` | `ptr %self` |
| `fn m(self)` | `ptr %self`（指向一份副本） |
| `fn new(...)`（关联函数） | 没有 self |

`&self` / `&mut self` 时，`self` 是一个引用**值**，`self.x` 直接在它上面 GEP（因为它已经指向对象）；按值 `self` 时，参数 `%self` 本身就是那份副本的地址，字段访问的写法一模一样。只有把 `self` 本身当值用时（比如 `let s = self;`）才需要区分：引用方法里是复制一个 `ptr`，按值方法里是复制整个结构体。

### 8.5 单态化：`Vec<i32>` 和 `Vec<u32>` 是两份代码

Rx 没有真正的泛型，`Box`/`Vec` 的类型实参都是具体的。所以每个 `Vec<T>` 的 `push` 都要生成一份专门的函数：

```text
@_rx_Vec.i32.push    操作 4 字节元素
@_rx_Vec.Point.push  操作 8 字节元素（Point 的大小）
@_rx_Vec.Vec.i32.push
```

命名里的元素部分用一个 `mangle(Type)` 函数生成，保证唯一且稳定。

### 8.6 外部函数

```llvm
declare i32 @get_i32()
declare void @print_i32(i32)
declare void @println_i32(i32)
declare ptr @__rx_alloc(i32, i32)
```

这些是 C ABI 的，clang 生成汇编时会按 psABI 处理好寄存器；你不需要在 IR 里做任何特殊标注。

### 8.7 递归与前向引用

IR 里函数可以互相调用、可以自递归，不需要提前声明（同一个模块内）。源码里 `main` 递归调用自己时，目标必须是 `@_rx_main` 而不是 `@main`（否则会绕过源码语义、直接进机器入口）。

---

## 第 9 章 堆与容器：`Box` 和 `Vec` 的 IR 长什么样

### 9.1 分配器

```llvm
declare ptr @__rx_alloc(i32, i32)     ; (size, align) -> ptr
```

- `size` 和 `align` 都是字节数，`align` 只可能是 1 或 4。
- 不用 `free`：规范允许泄漏，程序结束时堆由运行时回收。
- 零尺寸对象（`Box<()>`、`Vec<()>`）在有效测试里不会出现。

### 9.2 `Box<T>`

**构造** `Box::<i32>::new(v)`：

```llvm
%p = call ptr @__rx_alloc(i32 4, i32 4)     ; size(T), align(T)
store i32 %v, ptr %p, align 4
```

`Box<T>` 的值就是 `%p`，一个 `ptr` 标量。放在局部槽位里就是 `store ptr %p, ptr %box.addr`。

**解引用** `*b`：

```llvm
; *b 作为左值：只需要地址
%box = load ptr, ptr %b.addr, align 4     ; 读出堆对象地址

; *b 作为右值：再读内容
%v = load i32, ptr %box, align 4
```

注意 `Box` 是**非空**的，所以不需要判空。

**深拷贝** `b.clone()`：分配一块新的，把内容克隆进去：

```llvm
%newp = call ptr @__rx_alloc(i32 4, i32 4)
; 对 T 递归 emitClone(dst=%newp, src=%box)
```

### 9.3 `Vec<T>`

```llvm
%Vec.i32 = type { ptr, i32, i32 }   ; data, len, cap
```

**`Vec::new()`**：

```llvm
define void @_rx_Vec.i32.new(ptr %ret) {
entry:
  %dp = getelementptr inbounds %Vec.i32, ptr %ret, i32 0, i32 0
  store ptr null, ptr %dp, align 4
  %lp = getelementptr inbounds %Vec.i32, ptr %ret, i32 0, i32 1
  store i32 0, ptr %lp, align 4
  %cp = getelementptr inbounds %Vec.i32, ptr %ret, i32 0, i32 2
  store i32 0, ptr %cp, align 4
  ret void
}
```

**`len` / `is_empty`**：

```llvm
%lp = getelementptr inbounds %Vec.i32, ptr %self, i32 0, i32 1
%len = load i32, ptr %lp, align 4
%empty = icmp eq i32 %len, 0
```

**`push`**（完整版，注意控制流和 GEP）：

```llvm
define void @_rx_Vec.i32.push(ptr %self, i32 %value) {
entry:
  %lp = getelementptr inbounds %Vec.i32, ptr %self, i32 0, i32 1
  %len = load i32, ptr %lp, align 4
  %cp = getelementptr inbounds %Vec.i32, ptr %self, i32 0, i32 2
  %cap = load i32, ptr %cp, align 4
  %full = icmp eq i32 %len, %cap
  br i1 %full, label %grow, label %put

grow:
  %iszero = icmp eq i32 %cap, 0
  %doubled = mul i32 %cap, 2
  %newcap = select i1 %iszero, i32 4, i32 %doubled
  %bytes = mul i32 %newcap, 4
  %buf = call ptr @__rx_alloc(i32 %bytes, i32 4)
  %dp = getelementptr inbounds %Vec.i32, ptr %self, i32 0, i32 0
  %old = load ptr, ptr %dp, align 4
  %oldbytes = mul i32 %len, 4
  %hasold = icmp ne i32 %oldbytes, 0
  br i1 %hasold, label %copy, label %after.copy

copy:
  call void @llvm.memcpy.p0.p0.i32(ptr align 4 %buf, ptr align 4 %old, i32 %oldbytes, i1 false)
  br label %after.copy

after.copy:
  store ptr %buf, ptr %dp, align 4
  store i32 %newcap, ptr %cp, align 4
  br label %put

put:
  %dp2 = getelementptr inbounds %Vec.i32, ptr %self, i32 0, i32 0
  %base = load ptr, ptr %dp2, align 4
  %slot = getelementptr inbounds i32, ptr %base, i32 %len
  store i32 %value, ptr %slot, align 4
  %newlen = add i32 %len, 1
  store i32 %newlen, ptr %lp, align 4
  ret void
}
```

几个值得注意的点：

- `%dp` 定义在 `grow` 块里，**不能**在 `put` 块里用（不支配），所以 `put` 里重新 GEP 了一次（`%dp2`）。这就是支配关系在实践中的样子。
- `memcpy` 的长度是**字节数**（`len * 4`），不是元素个数。
- 空 Vec 的 `data` 是 `null`，所以复制前要判断 `len != 0`。
- `select` 在这里是安全的，因为两个操作数都没有副作用。

**索引** `v[i]`：

```llvm
%dp = getelementptr inbounds %Vec.i32, ptr %v.addr, i32 0, i32 0
%base = load ptr, ptr %dp, align 4
%slot = getelementptr inbounds i32, ptr %base, i32 %i
%elem = load i32, ptr %slot, align 4
```

赋值 `v[i] = e` 就是最后一步换成 `store`。规范保证 `i < len`，所以不需要边界检查。

**`remove(i)`**：

```text
1. 把第 i 个元素读/复制到一个临时槽（返回值）
2. memmove(&v[i], &v[i+1], (len-i-1) * size(T))
3. len -= 1
```

**必须用 `memmove` 而不是 `memcpy`**：源和目标区间重叠（`dst < src` 且范围相交），`memcpy` 对重叠区间是未定义行为。规范里也专门提醒了这一点。

### 9.4 深拷贝与相等（derive 生成的函数）

先说一个例外：**标量上的内建 trait 不要生成函数调用**。`i32`、`bool`、`&T` 的 `clone()` 就是"值本身"（零指令），`==` 就是一条 `icmp`。只有结构体、数组、`Box`、`Vec` 才需要生成 `@_rx_S.clone` / `@_rx_S.eq` 这样的函数。这样你也不用为"标量右值取地址"发愁。

`Clone` / `PartialEq` 是递归的，建议为每个具体类型生成一对函数：

```llvm
define void @_rx_Point.clone(ptr %dst, ptr %src)     ; 把 *src 克隆到 *dst
define i1   @_rx_Point.eq(ptr %a, ptr %b)            ; 比较两个对象
```

规则：

- 标量字段：`load` + `store`；相等则 `icmp`。
- 结构体：逐字段递归。
- 数组：对常量长度展开（或生成一个小循环）。
- `Box<T>`：clone 要分配新堆块再递归；eq 要比较指向的内容（不是地址！）。
- `Vec<T>`：clone 要分配 `len * size(T)` 再逐元素递归；eq 先比 `len`，再循环比元素。
- 引用：clone 就是复制指针；eq 比较**被指向的值**（规范要求）。

`Vec` 的 eq/clone 需要运行时循环，块图如下：

```text
entry → cond → body → cond ... → end
```

### 9.5 泄漏与别名

- 不用 `free`，但**别名规则仍然有效**：`Vec` 扩容后旧缓冲区里的引用失效；`remove` 后被移动元素的引用失效。这些是源码语义，你的 IR 只要不复用旧缓冲区就不会错。
- `Box` 的所有权转移（move）在 IR 里就是"复制那个 `ptr`"，不需要任何指令。所有权是编译期的故事。

---

## 第 10 章 落到你的代码：模块划分与调试

### 10.1 建议的包结构

```text
rx/ir/
  IrType.kt        IrI1 / IrI32 / IrPtr / IrArray / IrStruct + llvmType() 打印
  IrValue.kt       局部名、常量、undef
  IrInstr.kt       指令（opcode + 类型 + 操作数 + 结果）
  IrBlock.kt       标签 + 指令列表 + 终结指令
  IrFunction.kt    参数、基本块、返回类型
  IrModule.kt      类型表、声明、定义
  IrPrinter.kt     把上面这些打印成 .ll 文本
rx/lower/
  Layout.kt        sizeOf / alignOf / fieldOffset
  Mangle.kt        符号名与类型名
  Lowering.kt      AST -> IR 的主逻辑
  LowerExpr.kt     表达式（可以拆文件）
  LowerStmt.kt     语句与块
  LowerItem.kt     函数、方法、结构体、容器
```

**同一棵 IR 树，两个消费者**：

```text
                 ┌──► IrPrinter ──► .ll ──► clang ──► .s（用于验证前端）
AST ──► IR 树 ───┤
                 └──► 你的 RV32 后端 ──► .s（最终交付）
```

这是这套设计最大的好处：你现在为了"用 clang 验证前端"而建的树，将来就是你后端的输入。所以**不要边 lowering 边拼字符串**——那样你以后要重新解析自己的文本。建树、打印、消费，三件事分开。

顺便回答一个常见疑问：为什么不直接调 LLVM 的 C++ API？因为你的编译器是 Kotlin/JVM，没有稳定可用的 LLVM 绑定；而且规范要求的就是"能产出文本 IR"（`backend.md`："emit valid textual LLVM IR"）。文本形式反而是优势：clang 能读，你自己的后端也能读，中间没有黑盒。

### 10.2 指令对象怎么设计

对这么小的子集，最省事的是"一个通用指令 + 一个终结指令"：

```kotlin
data class Instr(
    val op: String,              // "add", "load", "getelementptr", "call", ...
    val type: String?,           // "i32" / "%Point" / null（store、call void）
    val operands: List<String>,  // 已经格式化好的操作数文本
    val result: String?,         // "%t3" 或 null
)
```

```kotlin
sealed interface Terminator {
    data class Br(val target: String) : Terminator
    data class CondBr(val cond: String, val ifTrue: String, val ifFalse: String) : Terminator
    data class Ret(val type: String?, val value: String?) : Terminator
    data object Unreachable : Terminator
}
```

打印就是字符串拼接，逻辑简单、可读性好。等你以后要写后端，再把这些字符串换成结构化操作数。

### 10.3 语义阶段要补的几个口子

前面说过，lowering 不应该重新做名字解析。最小改动：

**（1）给 `PathExprNode` 加绑定结果**

```kotlin
class PathExprNode(...) : ExprNode(span) {
    var resolved: Symbol? = null      // LocalSymbol / ConstantSymbol / FunctionSymbol / BuiltinFunctionSymbol
}
```

在 `ExprChecker` 解析路径的地方顺手填上。这样 lowering 拿到 `PathExprNode` 就知道：是局部（拿槽位）、是常量（拿值）、还是函数（拿符号名）。

**（2）给方法调用加解析结果**

```kotlin
class MethodCallExprNode(...) : ExprNode(span) {
    var resolved: FunctionSymbol? = null   // 解析到的具体方法
    var receiverAdjust: ReceiverAdjust? = null
}
```

否则你要在 lowering 里重写一遍"接收者自动取引用/自动解引用/候选方法选择"，那正是 semantic 里最复杂的一段。

**（3）常量值要能查**

`ConstEval.values` 现在是 private。加一个：

```kotlin
fun valueOf(symbol: ConstantSymbol): ConstValue
```

或者求值时把结果缓存回 `ConstantSymbol.value`。lowering 需要它在 `PathExprNode` 是常量时直接产出 `i32 42`。

**（4）`UnknownType` 兜底**

在 lowering 入口断言：

```kotlin
require(e.type != null && e.type !is UnknownType)
```

`UnknownType` 是语义阶段的脚手架，一旦漏到 IR 阶段就会出现"我不知道该生成什么类型"的崩溃。

### 10.4 CLI 与 `config.mk` 接线

```kotlin
// Main.kt
"--stage" -> ...   // 增加 "ir"
"-o" -> ...        // 输出文件
```

```kotlin
if (stage == "ir") {
    val module = Lowering().run(root)
    File(output).writeText(IrPrinter().print(module))
}
```

`config.mk`：

```make
IR = java -cp 'dist/rxc.jar:dist/lib/*' rx.MainKt --stage ir -o {output} {source}
```

`scripts/test.py` 的 IR 阶段会：跑你的命令生成 `program.ll` → 用 `clang -S -x ir` 编译 → 有 `io` 的用例再跑 REIMU。所以只要 IR 能被 clang 编译，你就能先拿到"前端正确"的反馈。

### 10.5 调试闭环

**第一层：clang 的语法检查。** 报错会带行号，直接看那一行。常见错误见第 11 章。如果你装了完整工具链，`llvm-as a.ll -o /dev/null` 会在解析+验证阶段就报错，比 clang 报得更早、更准。

**第二层：`clang -S` 看汇编。** 生成的 `.s` 里函数名还在（`_rx_add` 之类），可以对照确认"我的 IR 真的变成了这些指令"。

**第三层：最小用例二分。** 输出错了，先缩到"只有一个函数、没有调用"的版本，再逐步加回结构。IR 的问题通常和规模无关，缩到 10 行往往就现形了。

**第四层：对照 clang 的 C 输出。** 写一段等价的 C，`clang -S -emit-llvm` 看它怎么生成。注意它的 IR 是"聚合按值 + `phi` + 属性"的风格，**不要照抄**，只看你不确定的那条指令的写法。

### 10.6 分阶段实现顺序

| 里程碑 | 支持范围 | 验收程序 |
| --- | --- | --- |
| M1 | `i32` 字面量、四则、`print_i32`、`main` | `print_i32(1 + 2)` 输出 `3` |
| M2 | 局部变量、赋值、`if`/`while`、比较、`bool` | 循环求和、快排（无容器版） |
| M3 | 函数调用、递归、结构体、字段、方法 | 结构体 + 方法 + 递归 |
| M4 | 数组、`Box`、`Vec` | 动态数组、链表 |
| M5 | `clone`/`eq`、derive、边界语义 | 官方 IR 用例全量 |

每个里程碑都先手写一个 `.ll` 跑通，再写 lowering——**你手上永远有一份已知正确的参考答案**。

---

## 第 11 章 常见坑（速查）

### 11.1 先别碰这些

抄 clang 的输出时，下面这些特性会一起被抄进来，但它们对你现在没有好处：

| 特性 | 为什么先别用 |
| --- | --- |
| `phi` | 需要 SSA 构造和支配树；槽位方案已经够用，且你的后端也会更简单 |
| `nsw` / `nuw` / `exact` | 把"回绕"变成 UB；Rx 明确要求回绕，溢出时会静默出错 |
| 一等公民聚合（`load %S`、`%S` 当参数/返回值） | ABI 和后端复杂度陡增；约定 R 已经绕开了 |
| 属性组 `#0`、`nounwind`、`optnone`、`noalias` | 手写 IR 不需要，抄错了还会改变语义 |
| `invoke` / `landingpad` / 异常 | Rx 没有异常 |
| varargs、原子、向量、`freeze`、`inalloca` | Rx 没有对应语义 |
| 调试信息（`!dbg`、`!llvm.dbg.*`） | 等能跑通再考虑 |

### 11.2 症状对照表

| 现象 | 原因 | 修法 |
| --- | --- | --- |
| `expected instruction opcode` | 块里出现了裸标签/空行，或块没有终结指令 | 每块以 `br`/`ret`/`unreachable` 结尾 |
| `instruction does not dominate all uses` | 用了另一个分支里定义的值 | 在汇合点重新 `load`，或把定义提到 `entry` |
| `multiple definition of local value` | `%` 名字重复 | 全局计数器 `fresh()` |
| `stored value type does not match pointer operand type` | `i1` 槽存了 `i32`，或 `ptr` 槽存了 `i32` | 检查 `alloca` 的类型和 `store` 的类型 |
| `expected type` / GEP 报错 | GEP 下标或基类型写错 | 结构体要 `0, field`；数组要 `0, index` |
| `call parameter type does not match` | 聚合按值/按指针的约定不一致 | 统一用第 8 章的约定 |
| 打印出 `0`/`1` 但程序逻辑对 | `bool` 没有 `zext` 就传给 `print_i32` | `zext i1 %b to i32` |
| 大数变成负数 | 有符号/无符号指令选错 | 查 3.1 的表 |
| 移位结果莫名其妙 | 没 mask 31，LLVM 产生 poison | 先 `and i32 %amt, 31` |
| `remove` 后数据错乱 | 用了 `memcpy` 复制重叠区间 | 改 `llvm.memmove` |
| `push` 后旧元素丢了 | 扩容时忘了复制，或长度算成元素个数 | 复制 `len * size(T)` **字节** |
| 结构体字段读出垃圾 | GEP 少写第一个 `0`，偏移算到对象外 | `gep %S, ptr %p, i32 0, i32 <idx>` |
| `Terminator found in the middle of a basic block` | `return` 之后还在发射指令 | `terminated` 标志 + 丢弃后续 |
| 函数某条路径没有返回值 | 分支没有都 `ret` | 每个块都要有终结指令 |
| 程序跑飞/REIMU 报错 | 外部符号签名和 C 不一致 | 对照 8.6 的 `declare` |
| clang 接受但结果是错的 | 语义错误（按值传参没复制、引用比较比了地址） | 查第 8、9 章 |

---

## 附录 A：AST 节点 → lowering 策略

| AST 节点 | 标量路径 | 聚合路径 |
| --- | --- | --- |
| `IntLitNode` | 常量 `i32 n` | — |
| `BoolLitNode` | 常量 `i1 true/false` | — |
| `UnitLitNode` | 无值 | — |
| `PathExprNode`（局部） | `load` | 槽位地址 |
| `PathExprNode`（常量） | 常量 | — |
| `UnaryExprNode(NEG)` | `sub 0, x` | — |
| `UnaryExprNode(NOT)` | `xor -1` / `xor true` | — |
| `UnaryExprNode(DEREF)` | `load ptr` → `load` | 解引用后的地址 |
| `ReferenceExprNode` | 地址当 `ptr` 值 | — |
| `BinaryExprNode(算术/位)` | 按类型选指令 + 移位 mask | — |
| `BinaryExprNode(比较)` | `icmp`（注意符号） | — |
| `BinaryExprNode(AND/OR)` | 短路块 | — |
| `AssignExprNode` | `lowerPlace` + `store` | `lowerInto` |
| `CallExprNode` | `call` | `call` + 临时参数槽 |
| `MethodCallExprNode` | `call`（self 先算） | 同上 |
| `FieldExprNode` | `gep` + `load` | 字段地址 |
| `IndexExprNode` | 数组/Vec 的 `gep` + `load` | 元素地址 |
| `StructLitNode` | — | `alloca` + 逐字段 `store` |
| `ArrayLitNode` | — | `alloca` + 逐元素 `store` |
| `CastExprNode` | 同宽无操作；`zext` | — |
| `BlockExprNode` | 顺序 lowering，尾表达式定值 | 尾表达式 `lowerInto` |
| `IfExprNode` | 块图 + 结果槽 | 同 |
| `WhileExprNode` | cond/body/end 三块 | — |
| `LoopExprNode` | body/break/end + 结果槽 | 同 |
| `BreakExprNode` | `br` 到 break 块（带值先存槽） | 同 |
| `ContinueExprNode` | `br` 到 cond 块 | — |
| `ReturnExprNode` | `ret` / `lowerInto` 到返回槽 + `ret void` | 同 |
| `BlockExprNode`（发散） | 丢弃后续 + `unreachable` | 同 |

## 附录 B：Rx 运算 → LLVM 指令

| Rx | `i32`/`isize` | `u32`/`usize` |
| --- | --- | --- |
| `+` | `add` | `add` |
| `-` | `sub` | `sub` |
| `*` | `mul` | `mul` |
| `/` | `sdiv` | `udiv` |
| `%` | `srem` | `urem` |
| `&` | `and` | `and` |
| `\|` | `or` | `or` |
| `^` | `xor` | `xor` |
| `<<` | `shl`（先 `and 31`） | `shl`（先 `and 31`） |
| `>>` | `ashr`（先 `and 31`） | `lshr`（先 `and 31`） |
| `-x` | `sub 0, x` | `sub 0, x` |
| `!x` | `xor x, -1` | `xor x, -1` |
| `==` `!=` | `icmp eq/ne` | `icmp eq/ne` |
| `<` `<=` `>` `>=` | `icmp slt/sle/sgt/sge` | `icmp ult/ule/ugt/uge` |
| `as`（同宽） | 无指令 | 无指令 |
| `bool as i32` | `zext` | `zext` |

## 附录 C：最小可用模板

```llvm
target datalayout = "e-m:e-p:32:32-i64:64-n32-S128"
target triple = "riscv32-unknown-elf"

%Point = type { i32, i32 }
%Vec.i32 = type { ptr, i32, i32 }

declare i32 @get_i32()
declare void @print_i32(i32)
declare void @println_i32(i32)
declare ptr @__rx_alloc(i32, i32)
declare void @llvm.memcpy.p0.p0.i32(ptr, ptr, i32, i1)
declare void @llvm.memmove.p0.p0.i32(ptr, ptr, i32, i1)

define void @_rx_main() {
entry:
  call void @println_i32(i32 0)
  ret void
}

define i32 @main() {
entry:
  call void @_rx_main()
  ret i32 0
}
```

> `llvm.memcpy` 的声明如果被 verifier 抱怨属性不对，把 `clang -S -emit-llvm` 输出里的那一行原样抄过来即可。

## 附录 D：延伸阅读

- LLVM Language Reference（查语法，不要通读）：<https://llvm.org/docs/LangRef.html>
- LLVM 的 Kaleidoscope 教程（用 C++ API 建 IR，但概念通用）
- 你的规范：`src/backend.md`（目标、ABI、运行时）、`src/types.md`（布局）、`src/heap.md`（容器语义）
- 你仓库里的 `docs/semantic_design.md`（§2.3 已经计划了"解析结果回填 AST"，正好是第 10.3 节要补的东西）

---

## 最后：一张图记住全部

```text
                     ┌───────────────┐
  ExprNode ─────────►│  lowerScalar  │──► SSA 值（i1/i32/ptr）
                     ├───────────────┤
  ExprNode ─────────►│  lowerInto    │──► 写进目标地址（聚合）
                     ├───────────────┤
  place 表达式 ─────►│  lowerPlace   │──► Addr(ptr, type)
                     └───────────────┘
                              │
                    ┌─────────┴─────────┐
                    ▼                   ▼
              标量：load/store      聚合：GEP + 逐字段
                    │                   │
                    └─────────┬─────────┘
                              ▼
                     基本块（br/ret/unreachable）
                              ▼
                        IrPrinter → .ll
```

记住三句话就够了：

1. **标量走 SSA，聚合走内存。**
2. **每个局部一个槽，读用 `load`，写用 `store`。**
3. **控制流就是块 + `br`，结果用槽位带出来。**
