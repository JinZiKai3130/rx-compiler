package rx.semantic

import rx.ast.*
import java.util.IdentityHashMap
import java.util.LinkedHashMap

/**
 * 语义阶段的唯一产物，也是 IR 的唯一输入契约。
 *
 * 设计要点（详见 `docs/semantic-model.md`）：
 *
 * - AST 保持纯语法；本类用**侧表**保存“名字绑定 / 字段下标 / 槽位 / 布局 /
 *   控制流 / place / coercion”等语义信息，避免 `rx.ast` 反向依赖 `rx.semantic`。
 * - 表达式自己的类型仍然放在 `ExprNode.type`（这是 AST 设计时就预留的槽位），
 *   侧表不重复保存；其余新产物都放在 [tables] 里。
 * - [tables] 在语义阶段由 [ModelBuilder] 填充；构造完成后对外只读。
 * - 查询方法在表项缺失时直接抛错：accepted program 的 model 必须是完整的，
 *   缺失说明语义阶段漏填，而不是 IR 该猜的东西。
 *
 * Phase 0–7 已建立：
 * - [structs] / [functions] / [constants] 按声明顺序的摘要；
 * - 类型侧表（`typeRefs`）、名字绑定侧表、局部变量表（id/owner/slot）；
 * - 常量值侧表（`constValues`）与结构体字节布局（`StructInfo.layout`）；
 * - 控制流侧表（`loopInfos` / `breakTargets` / `continueTargets` / `stmtDiverges`）；
 * - place 侧表（root + projection 链）与 use-site 类型调整（coercion /
 *   receiver adjustment）；
 * - derive 方法计划（`derivedMethods`），以及 [Mangler] / [RuntimeNames]
 *   提供的内部符号名、运行时符号名和 main wrapper 约定。
 *
 * Phase 8 没有再增加侧表，只收紧了语义规则：accepted program 中不应残留
 * `UnknownType`、未解析的调用/关联项，以及缺少类型实参的容器/空数组。
 * Phase 9 同样没有增加侧表，只新增 [SemanticDumper]（`--dump-semantic` /
 * `--dump-bindings`）作为 IR 交接前的调试输出。
 */
class SemanticModel internal constructor(
    val globals: Scope,
    val structs: List<StructInfo>,
    val functions: List<FunctionInfo>,
    val constants: List<ConstantInfo>,
    val entry: FunctionInfo?,
    internal val tables: Tables,
) {
    /** 取表达式类型；类型缺失是语义阶段的 bug。 */
    fun typeOf(expr: ExprNode): Type =
        expr.type ?: error("SemanticModel: ${expr::class.simpleName} at ${expr.span} has no type")

    /** 取 `TypeRefNode` 的解析结果。 */
    fun typeRef(ref: TypeRefNode): Type =
        typeRefOrNull(ref) ?: error("SemanticModel: type reference at ${ref.span} is unresolved")

    /** 取 `TypeRefNode` 的解析结果；未解析时返回 null（供 verifier/调试使用）。 */
    fun typeRefOrNull(ref: TypeRefNode): Type? = tables.typeRefs[ref]

    /** 取路径表达式的名字绑定。 */
    fun bindingOf(path: PathExprNode): PathBinding =
        pathBindingOrNull(path) ?: error("SemanticModel: path at ${path.span} has no binding")

    /** 取路径表达式的名字绑定；未绑定时返回 null（供 verifier/调试使用）。 */
    fun pathBindingOrNull(path: PathExprNode): PathBinding? = tables.pathBindings[path]

    /** 取调用表达式的目标。 */
    fun callTargetOf(call: CallExprNode): CallTarget =
        callTargetOrNull(call) ?: error("SemanticModel: call at ${call.span} has no target")

    /** 取调用目标；未解析时返回 null。 */
    fun callTargetOrNull(call: CallExprNode): CallTarget? = tables.callTargets[call]

    /** 取方法调用的目标与 receiver 调整链。 */
    fun methodTargetOf(call: MethodCallExprNode): MethodTarget =
        methodTargetOrNull(call)
            ?: error("SemanticModel: method call at ${call.span} has no target")

    /** 取方法目标；未解析时返回 null。 */
    fun methodTargetOrNull(call: MethodCallExprNode): MethodTarget? = tables.methodTargets[call]

    /** 取字段访问的字段下标/类型。 */
    fun fieldOf(field: FieldExprNode): FieldAccess =
        fieldAccessOrNull(field)
            ?: error("SemanticModel: field access at ${field.span} is unresolved")

    /** 取字段访问结果；未解析时返回 null。 */
    fun fieldAccessOrNull(field: FieldExprNode): FieldAccess? = tables.fieldAccesses[field]

    /** 取结构体字面量解析到的 struct。 */
    fun structOf(lit: StructLitNode): StructSymbol =
        structLiteralOrNull(lit)
            ?: error("SemanticModel: struct literal at ${lit.span} is unresolved")

    /** 取结构体字面量目标；未解析时返回 null。 */
    fun structLiteralOrNull(lit: StructLitNode): StructSymbol? = tables.structLiterals[lit]

    /** 取 `let` 绑定的局部符号。 */
    fun localOf(let: LetNode): LocalSymbol =
        letBindingOrNull(let)
            ?: error("SemanticModel: let binding at ${let.span} has no local symbol")

    /** 取 `let` 的局部符号；未登记时返回 null。 */
    fun letBindingOrNull(let: LetNode): LocalSymbol? = tables.letBindings[let]

    /** 取循环信息（`LoopExprNode` / `WhileExprNode`）。 */
    fun loopOf(node: ExprNode): LoopInfo =
        loopInfoOrNull(node) ?: error("SemanticModel: loop at ${node.span} has no info")

    /** 取循环信息；不是循环或未登记时返回 null。 */
    fun loopInfoOrNull(node: ExprNode): LoopInfo? = tables.loopInfos[node]

    /** `break` 指向哪个循环。 */
    fun breakTargetOf(node: BreakExprNode): LoopInfo =
        breakTargetOrNull(node)
            ?: error("SemanticModel: break at ${node.span} has no target loop")

    /** `break` 目标；未登记时返回 null。 */
    fun breakTargetOrNull(node: BreakExprNode): LoopInfo? = tables.breakTargets[node]

    /** `continue` 指向哪个循环。 */
    fun continueTargetOf(node: ContinueExprNode): LoopInfo =
        continueTargetOrNull(node)
            ?: error("SemanticModel: continue at ${node.span} has no target loop")

    /** `continue` 目标；未登记时返回 null。 */
    fun continueTargetOrNull(node: ContinueExprNode): LoopInfo? = tables.continueTargets[node]

    /** place 信息；非 place 表达式返回 null。 */
    fun placeOf(expr: ExprNode): PlaceInfo? = tables.places[expr]

    /** 使用点上的类型调整；没有记录时返回 null（IR 可按 identity 处理）。 */
    fun adjustmentOf(expr: ExprNode): TypeAdjustment? = tables.adjustments[expr]

    /** 语句之后是否不可达；未记录时按 false 处理。 */
    fun diverges(stmt: StmtNode): Boolean = stmtDivergesOrNull(stmt) ?: false

    /** 语句的发散信息；未记录时返回 null（供 verifier/调试使用）。 */
    fun stmtDivergesOrNull(stmt: StmtNode): Boolean? = tables.stmtDiverges[stmt]

    /** 常量的求值结果；未求值时返回 null（供 verifier/调试使用）。 */
    fun constValueOrNull(symbol: ConstantSymbol): ConstValue? = tables.constValues[symbol]

    /** 常量的求值结果。 */
    fun constValue(symbol: ConstantSymbol): ConstValue =
        constValueOrNull(symbol)
            ?: error("SemanticModel: constant '${symbol.name}' has no evaluated value")

    /** derive 生成的方法计划；没有生成时返回 null。 */
    fun derivedOf(owner: StructSymbol, trait: Derive): DerivedMethodInfo? =
        tables.derivedMethods[DeriveKey(owner, trait)]

    /** 由 `FnNode` 反查函数摘要。 */
    fun functionOf(node: FnNode): FunctionInfo =
        functionOrNull(node)
            ?: error("SemanticModel: function '${node.name}' has no semantic info")

    /** 由 `FnNode` 反查函数摘要；缺失时返回 null。 */
    fun functionOrNull(node: FnNode): FunctionInfo? = tables.functionByNode[node]

    /** 由 `StructSymbol` 反查结构体摘要。 */
    fun structInfoOf(symbol: StructSymbol): StructInfo =
        tables.structBySymbol[symbol]
            ?: error("SemanticModel: struct '${symbol.name}' has no semantic info")

    /** 结构体的字节布局；accepted program 中一定存在。 */
    fun layoutOf(symbol: StructSymbol): StructLayout =
        structInfoOf(symbol).layout
            ?: error("SemanticModel: struct '${symbol.name}' has no layout")

    /** 由 `ConstantSymbol` 反查常量摘要。 */
    fun constantOf(symbol: ConstantSymbol): ConstantInfo =
        tables.constantBySymbol[symbol]
            ?: error("SemanticModel: constant '${symbol.name}' has no semantic info")
}

/**
 * 侧表的实际存储。
 *
 * 所有以 AST 节点为 key 的表都用 [IdentityHashMap]：AST 节点没有重写 equals，
 * 这里要表达的是“同一个语法节点”，而不是“结构相同的另一个节点”。
 *
 * `internal`：只有 [ModelBuilder] / [SemanticModel] 能碰原始表；
 * 其他阶段一律走 [SemanticModel] 的查询方法。
 */
internal class Tables {
    // ---- 类型 ----
    val typeRefs = IdentityHashMap<TypeRefNode, Type>()

    // ---- 名字绑定 ----
    val pathBindings = IdentityHashMap<PathExprNode, PathBinding>()
    val callTargets = IdentityHashMap<CallExprNode, CallTarget>()
    val methodTargets = IdentityHashMap<MethodCallExprNode, MethodTarget>()
    val fieldAccesses = IdentityHashMap<FieldExprNode, FieldAccess>()
    val structLiterals = IdentityHashMap<StructLitNode, StructSymbol>()

    // ---- 局部变量 ----
    val letBindings = IdentityHashMap<LetNode, LocalSymbol>()
    val functionLocals = IdentityHashMap<FnNode, MutableList<LocalSymbol>>()
    val functionParams = IdentityHashMap<FnNode, MutableList<LocalSymbol>>()
    val functionSelfLocals = IdentityHashMap<FnNode, LocalSymbol>()
    val nextLocalIds = IdentityHashMap<FnNode, Int>()

    // ---- 控制流 ----
    val stmtDiverges = IdentityHashMap<StmtNode, Boolean>()
    val loopInfos = IdentityHashMap<ExprNode, LoopInfo>()
    val breakTargets = IdentityHashMap<BreakExprNode, LoopInfo>()
    val continueTargets = IdentityHashMap<ContinueExprNode, LoopInfo>()

    // ---- place / 类型调整 ----
    val places = IdentityHashMap<ExprNode, PlaceInfo>()
    val adjustments = IdentityHashMap<ExprNode, TypeAdjustment>()

    // ---- 常量 / 布局 / derive ----
    val constValues = HashMap<ConstantSymbol, ConstValue>()
    val structLayouts = HashMap<StructSymbol, StructLayout>()
    val derivedMethods = HashMap<DeriveKey, DerivedMethodInfo>()

    // ---- 声明摘要 ----
    val functionByNode = IdentityHashMap<FnNode, FunctionInfo>()
    val structBySymbol = HashMap<StructSymbol, StructInfo>()
    val constantBySymbol = HashMap<ConstantSymbol, ConstantInfo>()
}

/** `derivedMethods` 的 key：类型 + 要生成的 trait。 */
internal data class DeriveKey(
    val owner: StructSymbol,
    val trait: Derive,
)

/**
 * 语义阶段写入侧表的唯一入口。
 *
 * 每个 `recordXxx` 都做“同一个 key 不能记录出两个不同值”的一致性检查：
 * 语义阶段允许多次解析同一个节点（例如 `resolveType` 可能被重复调用），
 * 但结果必须一致；不一致说明阶段之间对同一节点产生了矛盾，属于编译器 bug。
 */
class ModelBuilder {
    internal val tables = Tables()

    /** 函数内唯一的循环编号；全局单调递增即可保证唯一性。 */
    private var nextLoopId = 0

    fun newLoopId(): Int = nextLoopId++

    // ---- 类型 ----
    fun recordTypeRef(ref: TypeRefNode, type: Type) =
        record(tables.typeRefs, ref, type, "resolved type")

    // ---- 名字绑定 ----
    fun recordPathBinding(path: PathExprNode, binding: PathBinding) =
        record(tables.pathBindings, path, binding, "path binding")

    fun recordCallTarget(call: CallExprNode, target: CallTarget) =
        record(tables.callTargets, call, target, "call target")

    fun recordMethodTarget(call: MethodCallExprNode, target: MethodTarget) =
        record(tables.methodTargets, call, target, "method target")

    fun recordFieldAccess(field: FieldExprNode, access: FieldAccess) =
        record(tables.fieldAccesses, field, access, "field access")

    fun recordStructLiteral(lit: StructLitNode, symbol: StructSymbol) =
        record(tables.structLiterals, lit, symbol, "struct literal symbol")

    // ---- 局部变量 ----
    fun recordLetBinding(let: LetNode, symbol: LocalSymbol) =
        record(tables.letBindings, let, symbol, "let binding")

    /** 分配函数内的下一个 LocalSymbol.id；顺序由 BodyChecker 的访问顺序决定。 */
    fun newLocalId(fn: FnNode): Int {
        val id = tables.nextLocalIds[fn] ?: 0
        tables.nextLocalIds[fn] = id + 1
        return id
    }

    /** 登记方法的 `self`；它总是函数局部表中的第一个符号。 */
    fun recordFunctionSelf(fn: FnNode, symbol: LocalSymbol) {
        check(tables.functionSelfLocals.put(fn, symbol) == null) {
            "SemanticModel: function '${fn.name}' already has a self local"
        }
        tables.functionLocals.getOrPut(fn) { mutableListOf() }.add(symbol)
    }

    /** 登记一个普通参数（同时进入 params 和 locals）。 */
    fun recordFunctionParam(fn: FnNode, symbol: LocalSymbol) {
        tables.functionParams.getOrPut(fn) { mutableListOf() }.add(symbol)
        tables.functionLocals.getOrPut(fn) { mutableListOf() }.add(symbol)
    }

    /** 登记一个 `let` 局部（只进入 locals；LetNode → LocalSymbol 由 recordLetBinding 负责）。 */
    fun recordFunctionLet(fn: FnNode, symbol: LocalSymbol) {
        tables.functionLocals.getOrPut(fn) { mutableListOf() }.add(symbol)
    }

    /** 函数局部表，顺序 = self → 参数 → let（= slot 顺序）。 */
    fun functionLocalsOf(fn: FnNode): List<LocalSymbol> =
        tables.functionLocals[fn] ?: emptyList()

    fun functionParamsOf(fn: FnNode): List<LocalSymbol> =
        tables.functionParams[fn] ?: emptyList()

    fun functionSelfLocalOf(fn: FnNode): LocalSymbol? = tables.functionSelfLocals[fn]

    // ---- 控制流 ----
    fun recordStmtDiverges(stmt: StmtNode, diverges: Boolean) =
        record(tables.stmtDiverges, stmt, diverges, "statement divergence")

    fun recordLoopInfo(node: ExprNode, info: LoopInfo) =
        record(tables.loopInfos, node, info, "loop info")

    fun recordBreakTarget(node: BreakExprNode, loop: LoopInfo) =
        record(tables.breakTargets, node, loop, "break target")

    fun recordContinueTarget(node: ContinueExprNode, loop: LoopInfo) =
        record(tables.continueTargets, node, loop, "continue target")

    // ---- place / 类型调整 ----
    fun recordPlace(expr: ExprNode, place: PlaceInfo) =
        record(tables.places, expr, place, "place info")

    fun recordAdjustment(expr: ExprNode, adjustment: TypeAdjustment) =
        record(tables.adjustments, expr, adjustment, "type adjustment")

    // ---- 常量 / 布局 / derive ----
    fun recordConstValue(symbol: ConstantSymbol, value: ConstValue) =
        record(tables.constValues, symbol, value, "constant value")

    fun recordStructLayout(symbol: StructSymbol, layout: StructLayout) =
        record(tables.structLayouts, symbol, layout, "struct layout")

    fun structLayoutOf(symbol: StructSymbol): StructLayout? = tables.structLayouts[symbol]

    fun recordDerivedMethod(owner: StructSymbol, trait: Derive, info: DerivedMethodInfo) =
        record(tables.derivedMethods, DeriveKey(owner, trait), info, "derived method")

    /**·
     * 构造只读 model。
     *
     * Phase 4 起声明摘要完整：
     * - struct：symbol + 字段名→下标 + 字节布局（[LayoutPass] 已跑过）；
     * - function：symbol + node + owner + mangled name + 已有签名 + 局部表；
     * - constant：symbol + owner + 声明类型 + 已求值结果（ConstEval 已跑过）。
     *
     * 遍历顺序就是 `crate.items` / `impl.items` 的声明顺序，保证 model 的列表稳定。
     */
    fun build(crate: CrateNode, globals: Scope, constEval: ConstEval): SemanticModel {
        val structs = mutableListOf<StructInfo>()
        val functions = mutableListOf<FunctionInfo>()
        val constants = mutableListOf<ConstantInfo>()

        fun addStruct(node: StructNode) {
            val symbol = globals.lookupType(node.name) as? StructSymbol ?: return
            val fieldIndex = LinkedHashMap<String, Int>()
            for ((index, field) in node.fields.withIndex()) {
                fieldIndex[field.name] = index
            }
            val info = StructInfo(symbol, fieldIndex, structLayoutOf(symbol))
            structs += info
            record(tables.structBySymbol, symbol, info, "struct info")
        }

        fun addFunction(node: FnNode, owner: StructSymbol?) {
            val symbol = if (owner == null) {
                globals.lookupValue(node.name) as? FunctionSymbol
            } else {
                owner.associatedValues[node.name] as? FunctionSymbol
            } ?: return

            val info = FunctionInfo(
                symbol = symbol,
                node = node,
                owner = owner,
                mangledName = Mangler.functionName(owner?.name, node.name),
                signature = symbol.signature,
                params = functionParamsOf(node).toList(),
                selfLocal = functionSelfLocalOf(node),
                locals = functionLocalsOf(node).toList(),
            )
            functions += info
            record(tables.functionByNode, node, info, "function info")
        }

        fun addConstant(node: ConstNode, owner: StructSymbol?) {
            val symbol = if (owner == null) {
                globals.lookupValue(node.name) as? ConstantSymbol
            } else {
                owner.associatedValues[node.name] as? ConstantSymbol
            } ?: return

            val value = constEval.evaluatedValue(symbol)
            if (value != null) recordConstValue(symbol, value)
            val info = ConstantInfo(symbol, owner, constEval.declaredTypeOf(symbol), value)
            constants += info
            record(tables.constantBySymbol, symbol, info, "constant info")
        }

        for (item in crate.items) {
            when (item) {
                is StructNode -> addStruct(item)
                is FnNode -> addFunction(item, owner = null)
                is ConstNode -> addConstant(item, owner = null)

                is ImplNode -> {
                    val owner = (item.target as? PathTypeNode)
                        ?.segments?.firstOrNull()?.name
                        ?.let { globals.lookupType(it) as? StructSymbol }
                        ?: continue

                    for (member in item.items) {
                        when (member) {
                            is FnNode -> addFunction(member, owner)
                            is ConstNode -> addConstant(member, owner)
                            else -> {}
                        }
                    }
                }

                is UseNode -> Unit   // use 在语义上整条丢弃
            }
        }

        val entry = functions.firstOrNull { it.owner == null && it.node.name == "main" }
        return SemanticModel(globals, structs, functions, constants, entry, tables)
    }

    /**
     * 写入一个侧表项，并检查一致性。
     *
     * 允许重复写入相同的值（同一节点被多个检查路径经过），
     * 但不允许同一个节点得到两个不同的结果。
     */
    private fun <K, V> record(map: MutableMap<K, V>, key: K, value: V, what: String) {
        val previous = map.put(key, value)
        check(previous == null || previous == value) {
            "SemanticModel: conflicting $what recorded for $key"
        }
    }
}

/**
 * IR 内部符号名生成。
 *
 * 只负责编译器生成的**内部**符号：用户函数、方法、derive 方法。
 * 外部 C/REIMU 函数名与入口 ABI 在 [RuntimeNames] 里。
 *
 * `$` 在 LLVM 标识符中可用，且用户源码标识符里不会出现，避免与用户函数重名。
 * derive 方法带 `__derive` 段，避免与用户显式定义的 `clone` / `eq` 撞名
 * （`generated clones bypass dot lookup` 依赖这一点）。
 */
internal object Mangler {
    fun functionName(owner: String?, name: String): String =
        if (owner == null) "rx\$$name" else "rx\$$owner\$$name"

    /** derive 生成的方法名；`EQ` 复用 `PARTIAL_EQ` 的符号。 */
    fun derivedMethodName(owner: String, trait: Derive): String = when (trait) {
        Derive.CLONE, Derive.COPY -> "rx\$$owner\$__derive\$clone"
        Derive.PARTIAL_EQ, Derive.EQ -> "rx\$$owner\$__derive\$partial_eq"
    }
}
