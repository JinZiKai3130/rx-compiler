package rx.semantic

import rx.ast.CrateNode

/**
 * 语义分析（2.5）总入口。
 *
 * 职责分两层：
 * 1. 按固定顺序调用检查阶段（和以前一样，fail-fast）；
 * 2. 在检查过程中把语义产物写进 [ModelBuilder]，最后构造只读的 [SemanticModel]，
 *    作为 IR 阶段的唯一输入契约。
 *
 * 每个检查阶段一个文件：
 *
 * | # | 文件               | 职责                                                  |
 * |---|--------------------|-------------------------------------------------------|
 * | 0 | [Builtins]         | 内建环境：原生类型、Box/Vec、I/O 函数                  |
 * | 1 | [CrateIndex]       | 声明收集：struct/fn/const → 全局作用域（支持前向引用） |
 * | 2 | [ImplRegistry]     | 结构体身份：impl 目标校验 + 关联项登记（名字层面）      |
 * | 3 | [EntryChecker]     | `main` 契约                                            |
 * | 4 | [ConstEval]        | 常量求值：const 初值 / 数组长度 / repeat 长度 + 环检测  |
 * | 5 | [StructResolver]   | 结构体字段类型（`Vec<Self>` 也在这里解析）              |
 * | 6 | [FunctionResolver] | 函数/方法签名类型                                       |
 * | 7 | [GlobalConstraints]| 全局约束：递归布局有限大小、derive 能力                  |
 * | 8 | [LayoutPass]        | 结构体布局：字段 offset / size / align（Phase 4）      |
 * | 9 | [BodyChecker]       | 函数体名字解析 + 表达式检查                             |
 * | 10| [SlotAllocator]     | 局部变量 slot（self → 参数 → let）                     |
 * | 11| [DerivePlanner]     | derive 方法计划 + 唯一符号名（Phase 7）                |
 *
 * 阶段顺序是硬约束：2 必须在 4/5/6/9 之前（关联项在那里登记），
 * 5/6 必须在 9 之前（body 检查要用字段表和签名）。
 * 7 必须在 8 之前：布局计算要求递归结构已经没有无限大小。
 *
 * Phase 0 建立了声明摘要（struct/function/constant）；
 * Phase 1 补上了类型侧表（`typeRefs`）和表达式/块的类型写回；
 * Phase 2 补上了路径/调用/方法/字段/结构体字面量的名字绑定；
 * Phase 3 补上了局部变量身份（id/owner）和函数局部表 + slot；
 * Phase 4 补上了常量声明类型/值导出和结构体字节布局；
 * Phase 5 补上了 LoopInfo、break/continue 目标和 stmtDiverges；
 * Phase 6 补上了 place 侧表、coercion 站点和 method receiver 调整链；
 * Phase 7 补上了 derive 方法计划、内部 mangling 和运行时符号表；
 * Phase 8 收紧了引用相等、未知关联项、函数作值和 UB 容器/空数组规则；
 * Phase 9 没有改变流水线，只新增 [SemanticDumper] 这一只读交接工具。
 *
 * 约定：fail-fast——第一个语义错误立即抛 [SemanticError]，CLI 捕获后 exit 1；
 * 因此只有 accepted program 才需要（也才会）返回完整的 model。
 */
class SemanticAnalyzer {

    fun analyze(crate: CrateNode): SemanticModel {
        // 一次分析一个 builder；所有阶段共享同一个写入入口。
        val builder = ModelBuilder()
        val ctx = SemanticContext(builder)

        Builtins.install(ctx.globals)                  // 0 内建环境

        CrateIndex(ctx).collect(crate.items)           // 1 声明收集
        ImplRegistry(ctx).register(crate.items)        // 2 结构体身份 + impl 头部
        EntryChecker.check(crate)                      // 3 入口契约
        ctx.constEval.evaluateAll(crate)               // 4 常量求值
        StructResolver(ctx).resolve(crate.items)       // 5 结构体字段
        FunctionResolver(ctx).resolve(crate.items)     // 6 函数签名
        GlobalConstraints(ctx).check(crate.items)      // 7 全局约束（递归布局 / derive 能力）
        LayoutPass(ctx).run(crate.items)               // 8 结构体布局
        BodyChecker(ctx).check(crate.items)            // 9 函数体 + 局部变量登记
        SlotAllocator(ctx).assign(crate.items)         // 10 局部变量 slot 编号
        DerivePlanner(ctx).run(crate.items)            // 11 derive 方法计划 + 符号名

        // 所有检查通过后，把语义产物整理成只读 model；IR 从这里开始接手。
        return builder.build(crate, ctx.globals, ctx.constEval)
    }
}
