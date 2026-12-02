package rx.semantic

import rx.ast.Derive
import rx.ast.FnNode
import rx.ast.Type

/**
 * 结构体布局（Phase 4 的 `LayoutPass` 填充）。
 *
 * - [size] / [align] 以字节为单位；
 * - [fields] 按声明顺序排列，`offset` 是相对结构体起点的字节偏移；
 * - IR 的字段访问只需要 `StructInfo.fieldIndex` + 这里的 `offset`，不用再查名字。
 */
class StructLayout(
    val size: Int,
    val align: Int,
    val fields: List<FieldLayout>,
)

/** 单个字段的布局信息。 */
class FieldLayout(
    val name: String,
    val type: Type,
    val index: Int,
    val offset: Int,
)

/**
 * 结构体的语义摘要。
 *
 * - [symbol] 是名字解析/关联项挂载的身份；
 * - [fieldIndex] 现在就能从声明顺序得到，IR 用它把字段名转成下标；
 * - [layout] 由 [LayoutPass] 在 Phase 4 填充；accepted program 中非 null。
 */
class StructInfo(
    val symbol: StructSymbol,
    val fieldIndex: Map<String, Int>,
    val layout: StructLayout? = null,
)

/**
 * 函数的语义摘要。
 *
 * - [symbol] 是全局/关联值名字空间里的身份；
 * - [node] 指回语法声明，IR 从这里读函数体；
 * - [owner] 非空表示这是 impl 里的方法/关联函数；
 * - [mangledName] 是 IR 里唯一的符号名（顶层 `rx$f`，方法 `rx$S$f`）；
 * - [signature] 在 `FunctionResolver` 之后可用；
 * - [params] / [selfLocal] / [locals] 在 Phase 3 填充：
 *   `locals` 的顺序就是 slot 顺序（self → 参数 → let）。
 */
class FunctionInfo(
    val symbol: FunctionSymbol,
    val node: FnNode,
    val owner: StructSymbol?,
    val mangledName: String,
    val signature: FunctionSignature?,
    val params: List<LocalSymbol> = emptyList(),
    val selfLocal: LocalSymbol? = null,
    val locals: List<LocalSymbol> = emptyList(),
)

/**
 * 常量的语义摘要。
 *
 * - [declaredType] 来自源码里写的类型（经 [SemanticContext.resolveType] 解析）；
 * - [value] 来自 [ConstEval]；accepted program 中所有常量都会被强制求值，
 *   因此正常路径下两者都非 null。保留可空是为了让“尚未求值”和“求值失败”
 *   在框架上可表达。
 */
class ConstantInfo(
    val symbol: ConstantSymbol,
    val owner: StructSymbol?,
    val declaredType: Type?,
    val value: ConstValue?,
)

/**
 * derive 生成的方法计划（Phase 7 由 [DerivePlanner] 填充）。
 *
 * 语义阶段只记录“要为哪个类型生成哪个 trait 的哪种方法、叫什么名字、
 * 签名是什么”，具体指令由 IR 按字段布局生成。
 *
 * - `Copy` 复用 `CLONE` 的计划；
 * - `Eq` 复用 `PARTIAL_EQ` 的 mangled name 与签名。
 */
class DerivedMethodInfo(
    val owner: StructSymbol,
    val trait: Derive,
    val mangledName: String,
    val signature: FunctionSignature,
)
