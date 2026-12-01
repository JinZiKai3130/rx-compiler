# AI_CHAT_8 —— 在线评测（rxoj.site）接入对话记录

- 导出日期：2026-11-10
- 仓库：`/home/kai/ACM_class_project/rx-compiler`
- 范围：2026-11-09 → 2026-11-10
- 内容：按时间顺序导出本会话中「你」与「Copilot」的对话文本。
- 说明：工具调用过程、终端中间输出与检索结果未逐条收录；代码、配置与日志按
  对话原文保留。中间有一次自动续跑指令（"Continue to iterate?"），未单独成节。
- 排版：为与导出文档自身的章节号区分，正文里的标题已整体下沉两级。

---

## 1. 2026-11-09 — 阅读评测机文档，如何修改才能提交

**你**

> [About · Rx Compiler Judge](https://rxoj.site/#about) 请你阅读这个网址，我现在
> 要将项目进行评测，请你看看如何修改使得我可以进行评测

**Copilot**

我先读完了评测机文档，并核对了它的开源实现
（`ACMClassCourse-2025/rx-online-judge`）与部署配置。结论：**仓库现在可以直接
提交 Semantic 套件**；需要把构建入口从本地 kotlinc 切换到评测机能执行的命令，并
补上语义语料里唯一一条新用例的检查。

### 1.1 评测机的真实要求

| 项目 | 要求 |
| --- | --- |
| 仓库 | 公开 HTTPS Git 仓库；**不会递归拉取子模块**（`tests/official`、`vendor/REIMU` 都不会出现在沙箱里） |
| 根目录 | 必须有 `config.mk`；评测机用 `make` 读取其中的 `BUILD`、`SEMANTIC`、`IR`、`CODEGEN` |
| 语言 | 必须选 **Java**：Java 镜像只有 OpenJDK 21 + Maven + Make + Python 3，**没有 kotlinc/ANTLR**；下拉框默认是 C / C++ |
| BUILD | 在离线沙箱执行一次；`{runtime}` 必须是普通文件（空文件可以） |
| SEMANTIC | 每个用例执行一次，必须 `exit 0`（accept）或 `exit 1`（reject） |
| RUN | 被评测机忽略；它总是使用自己信任的 REIMU 镜像 |
| 限制 | 依赖准备 180 秒 / 128 MiB；构建 120 秒；单用例编译 30 秒；源码 64 MiB / 1 万文件；构建后快照 256 MiB |

评测机的命令解析方式是：用 `make` include `/workspace/config.mk`，把
`{source}`、`{output}`、`{runtime}` 替换成绝对路径后交给 `sh -c` 执行。

### 1.2 当时的接入方案（Maven 现场构建）

| 文件 | 内容 |
| --- | --- |
| `pom.xml` | 用 Maven 从 Central 下载 Kotlin 2.1.0 与 ANTLR runtime；产出 `target/rxc.jar` + `target/lib/` |
| `config.mk` | `BUILD = mvn -B -ntp -DskipTests package && : > {runtime}`；`SEMANTIC = java -cp 'target/rxc.jar:target/lib/*' rx.MainKt --stage semantic {source}` |
| `src/main/java/rx/gen/` | 提交 6 个 ANTLR 生成文件，避免构建时再依赖 ANTLR tool 与 ICU（否则依赖快照会超过 128 MiB） |
| `compiler.mk` | 新增 `make maven-parser`：修改 `grammar/` 后重新生成并同步这 6 个 Java 文件 |
| `build.gradle.kts` | IDE 模型改用已提交的生成代码，避免重复类 |

本地验证结果：

- 依赖准备 `go-offline`：约 70 秒；快照 tar 120.7 MB（限 128 MiB）
- 离线构建（1 CPU / 512 MB 堆）：约 20 秒（限 120 秒）
- 本地 236 条语义用例：236/236
- 下载评测机当前 testcase commit `1abfeaef` 后实测：239/239（71 accept + 168 reject）

### 1.3 语义修正：发散性 ≠ 类型

评测机新语料里有一条本地子模块没有的 accept 用例：

```rx
use rx::core::*;

fn main() {
    let x: i32 = {
        {
            loop {};
            42
        };
    };
    println_i32(x);
}
```

规范原文：

> A block is considered to be diverging if all reachable control flow paths
> contain a diverging expression.
>
> - If the block has a tail expression, that expression determines the block's
>   type... A tail expression determines the block's type even if prior
>   statements diverge...
> - If the block has no tail expression and diverges, the block has the never
>   type `!`.

也就是说，`{ loop {}; 42 }` 的**类型是 i32**，但它**仍然是发散表达式**。原实现
用 `type == NeverType` 代替“是否发散”，因此外层无尾块被算成了 `()`，导致
`let x: i32` 报类型错误。

修复方式：

- `ExprNode` 新增 `var diverges: Boolean`
- `BodyChecker.checkBlock`：有尾表达式时块类型仍由尾表达式决定，但
  `block.diverges = 任一语句发散 || tail.diverges`
- `BodyChecker.checkStatement`：`let` 与表达式语句都用 `.diverges` 传播不可达性
- `ExprChecker.check`：复合表达式按子表达式计算发散性
- `if`：条件发散，或两个分支都发散（无 `else` 时只看条件）
- `while`：只看条件是否发散
- `loop`：没有 `break`，或所有 `break` 载荷都发散时才发散
- `return` / `break` / `continue`：恒发散

验证：本地 236/236 仍全过；评测机目录 239/239 全过；与规范冲突的 reject 用例
`loops-and-jumps/rej-loop-body-with-unreachable-non-unit-tail` 仍正确拒绝
（loop body 的类型仍由尾表达式 `42` 决定为 i32）。

### 1.4 提交步骤（当时）

1. 提交并推送改动。
2. 打开 <https://rxoj.site/>，填写：
   - Repository：`https://github.com/JinZiKai3130/rx-compiler.git`
   - Git ref：建议填完整 commit SHA
   - Language：**Java**
   - Suite：**Semantic**

---

## 2. 2026-11-09 — 第一次提交：`mvn: not found`

**你**

```
QUEUESubmitted 11月10日 01:06

STARTWorker started 11月10日 01:06

GITResolved HEAD → 329e2b2e33d1

BUILD
sh: 1: mvn: not found

JUDGEBuild exited 127.

DONEBuild error · 0 / 239 passed
```

**Copilot**

原因不是代码，而是**提交表单的 Language 选错了**。

判断依据：如果选的是 Java，评测机的构建日志会先出现：

```
Preparing maven dependencies…
```

因为根目录有 `pom.xml`。这份日志里没有这一行，说明评测机根本没有把仓库按
Java/Maven 处理，`BUILD` 是在 C / C++ 镜像里执行的——那个镜像没有 JDK/Maven，
所以 `sh: 1: mvn: not found`（exit 127）。

Language 下拉框默认选第一项 **C / C++**；Kotlin 代码必须选 **Java**，由 Java 21
镜像里的 Maven 下载 Kotlin 编译器来构建。

**解决办法**：用同一个 commit `329e2b2e33d1` 重新提交，只改表单：

- Language：**Java**
- Suite：**Semantic**

预期日志：

```
Preparing maven dependencies…
BUILD ... BUILD SUCCESS
... 239 / 239 passed
```

同一 commit 不需要改代码。

---

## 3. 2026-11-10 — 第二次提交：dependency preparation `time_limit`

**你**

```
Dependency preparation failed (time_limit).
Picked up JAVA_TOOL_OPTIONS: -XX:ActiveProcessorCount=1 -XX:ReservedCodeCacheSize=64m -Xms16m -Xmx512m
[INFO] Scanning for projects...
[INFO]
[INFO] ---------------------------< rx:rx-compiler >---------------------------
[INFO] Building Rx compiler 0.1.0
[INFO]   from pom.xml
[INFO] --------------------------------[ jar ]---------------------------------
[INFO]
[INFO] --- dependency:3.8.1:go-offline (default-cli) @ rx-compiler ---
```

**Copilot**

这次 Language 已经选对（日志出现了 `go-offline`），失败点是**依赖准备超时**，
不是编译错误。

评测机给 dependency preparation 的时限是 **180 秒**。`mvn dependency:go-offline`
要从 Maven Central 通过评测机代理下载 Kotlin 编译器、Kotlin 插件、ANTLR 等约
**120 MB** 依赖；本地测速约 70 秒，但评测机是单核 + 代理下载，实际超过 180 秒，
于是日志停在 go-offline 开头就被判 `time_limit`。

### 3.1 最终方案：提交预编译 `dist/`

不再让评测机现场跑 Maven：

- `.rx-oj.toml` 写入 `[dependencies] enabled = false`，评测机直接跳过依赖准备
- `dist/rxc.jar` + `dist/lib/`（共约 2.5 MB）是已编译好的编译器
- `config.mk` 改为：
  - `BUILD` 只检查 `dist/` 与 `java` 是否存在，然后创建空 `{runtime}`，不调用 Maven
  - `SEMANTIC` 直接用 `java -cp` 运行 `dist/` 里的编译器
- `compiler.mk` 新增 `make dist`：以后改源码时在本地重新生成 `dist/`

最终配置见附录 A。

### 3.2 验证

- 用 `dist/` 的 jar 跑评测机当前 239 条语料：**239/239 全部符合**（66 秒）
- 在完全没有 `mvn` 的 `PATH=/usr/bin:/bin` 下，按评测机的方式执行 `BUILD` 和
  `SEMANTIC`：全部通过
- 精确模拟了评测机的 `{source}` / `{runtime}` 替换和 `sh -c` 执行流程
- `.rx-oj.toml` 用 Python `tomllib` 解析确认得到 `{'enabled': False}`

### 3.3 下一步

提交并推送以下文件，然后用**新的 commit SHA**重新提交：

- `dist/`（新增，2.5 MB）
- `.rx-oj.toml`（新增）
- `config.mk`
- `compiler.mk`
- `docs/online-judge.md`

提交时仍然是 **Language = Java**、**Suite = Semantic**。这次不会再有
`Preparing maven dependencies…`，`BUILD` 会立即成功。

**注意**：以后只要改了 `src/main/kotlin` 或生成的 parser，必须先运行
`make dist`（本地 Maven 不在 PATH 时用 `MVN=/path/to/mvn make dist`），再把
`dist/` 一起提交，否则评测机运行的是旧二进制。

---

## 附录 A：最终文件状态

### A.1 `.rx-oj.toml`

```toml
# The compiler is submitted as the prebuilt distribution in dist/ (see
# compiler.mk `make dist`). Downloading the Kotlin compiler with Maven exceeds
# the judge's 180-second dependency-preparation limit, so preparation is
# disabled and BUILD only validates the runtime.
[dependencies]
enabled = false
```

### A.2 `config.mk`

```make
# Commands consumed by the online judge (and by scripts/test.py).
# See README-EN.md / README-ZH.md for the command contract.
#
# The judge prepares dependencies for at most 180 s, which is not enough to
# download the Kotlin compiler from Maven Central. The compiler is therefore
# submitted prebuilt under dist/ (built locally with `make dist`):
#   - .rx-oj.toml disables dependency preparation;
#   - BUILD only validates the runtime and creates {runtime};
#   - SEMANTIC runs dist/rxc.jar with its jars from dist/lib/.
#
# Local development can keep using `make compiler` (compiler.mk + kotlinc)
# or `make dist` (pom.xml + Maven). Rerun `make dist` and commit dist/ after
# changing compiler sources.

# Optional build step. {runtime} must be a regular file (an empty one is fine:
# this compiler embeds everything in each generated program).
BUILD = test -f dist/rxc.jar || { echo "dist/rxc.jar missing: run 'make dist' and commit dist/" >&2; exit 1; }; command -v java >/dev/null 2>&1 || { echo "java not found: set Language = Java on rxoj.site" >&2; exit 1; }; : > {runtime}

# Required for semantic tests: exit 0 to accept {source}, 1 to reject it.
SEMANTIC = java -cp 'dist/rxc.jar:dist/lib/*' rx.MainKt --stage semantic {source}

# Not implemented yet. The Semantic suite only uses SEMANTIC; suites that run
# IR/codegen/optimization will keep failing until these are filled in.
IR =
CODEGEN =
RUN =
```

### A.3 `compiler.mk` 新增的 `dist` 目标

```make
MVN ?= mvn

# Build the distribution committed for the online judge. The judge's dependency
# preparation is limited to 180 s, which is not enough to download the Kotlin
# compiler from Maven Central, so the judge runs this prebuilt jar directly
# (see .rx-oj.toml and config.mk). Rerun and commit dist/ after source changes:
#   make dist
#   git add dist && git commit ... && git push
# Pass MVN=/path/to/mvn if Maven is not on PATH.
dist:
	$(MVN) -B -ntp -DskipTests package
	rm -rf dist
	mkdir -p dist/lib
	cp target/rxc.jar dist/
	cp target/lib/*.jar dist/lib/
	@echo "[compiler] dist ready; commit dist/ with your changes"
```

### A.4 `dist/` 内容

| 文件 | 大小 |
| --- | ---: |
| `dist/rxc.jar` | 525,469 B |
| `dist/lib/kotlin-stdlib-2.1.0.jar` | 1,690,048 B |
| `dist/lib/antlr4-runtime-4.13.2.jar` | 326,307 B |
| `dist/lib/annotations-13.0.jar` | 17,536 B |

### A.5 语义修正的关键代码位置

- `src/main/kotlin/rx/ast/AstNode.kt`：`ExprNode.diverges`
- `src/main/kotlin/rx/semantic/BodyChecker.kt`：`checkBlock` 设置
  `block.diverges`；`checkStatement` 用 `.diverges` 传播不可达性
- `src/main/kotlin/rx/semantic/ExprChecker.kt`：`check` 计算复合表达式发散性；
  `checkIf` / `checkWhile` / `checkLoop` / `checkBreak` 设置各自规则
- `src/main/kotlin/rx/semantic/SemanticContext.kt`：`LoopContext.breakDiverges`

---

## 附录 B：导出说明

- 本文件导出的是 2026-11-09 至 2026-11-10 的在线评测接入对话。
- 工具调用、终端中间输出、网页检索过程未逐条收录；只保留结论、代码、配置、
  评测日志与验证数据。
- 时间来自终端记录与评测机日志；部分回合只保留日期。
- 第一次提交的 Maven 现场构建方案已被预编译 `dist/` 方案取代；阅读时以第 3 节
  和附录 A 的最终状态为准。
