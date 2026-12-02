package rx.semantic

import rx.ast.*

/**
 * 阶段 9（一）：函数体骨架。
 *
 * 只管"语句层"：函数体作用域、参数绑定、块作用域进出、`let` 的声明。
 * 表达式的一切判定（名字解析、可调用性，将来的类型 / place）在 [ExprChecker]。
 *
 * 块本身也是表达式（[BlockExprNode]），所以 [ExprChecker] 会回调 [checkBlock]：
 * 语句层管作用域，表达式层管值，两边互相持有引用是刻意的。
 *
 * 已完成（批次 A）：
 * - `currentReturnType`：`return` 载荷与函数体类型都对着它检查；
 * - 块类型：尾表达式为值，块内出现发散语句（`!`）时整块为 `!`；
 * - 无分号的 block-like 语句必须是 `()`。
 *
 * 待接入：循环栈由 [ExprChecker] 自己 push/pop，本类无需维护。
 */
class BodyChecker(private val ctx: SemanticContext) {

    private val exprs = ExprChecker(ctx, this)

    /** 当前正在检查的函数；局部变量登记需要它作为 model 的 key。 */
    private var currentFunction: FnNode? = null

    /** 当前函数对应的值符号；局部变量的 owner。 */
    private var currentFunctionSymbol: FunctionSymbol? = null

    fun check(items: List<ItemNode>) {
        for (item in items) {
            when (item) {
                is FnNode -> checkFunctionBody(item, owner = null)

                is ImplNode -> {
                    val owner = implOwner(item)
                    for (member in item.items) {
                        if (member is FnNode) checkFunctionBody(member, owner)
                    }
                }

                // 不含运行时表达式，由别的阶段负责：
                is UseNode -> Unit      // use 语义上完全丢弃
                is StructNode -> Unit   // 字段类型：阶段 5 StructResolver
                is ConstNode -> Unit    // 初值：阶段 4 ConstEval（受限常量形式）
            }
        }
    }

    /** impl 目标在阶段 2 已校验为 struct；这里重新解析一次只为拿到符号。 */
    private fun implOwner(node: ImplNode): StructSymbol? {
        val target = ctx.resolveType(node.target) as? StructType ?: return null
        return ctx.globals.lookupType(target.name) as? StructSymbol
    }

    /** 顶层函数去全局作用域找；方法去所属 struct 的关联项表找。 */
    private fun functionSymbolOf(node: FnNode, owner: StructSymbol?): FunctionSymbol? =
        if (owner == null) {
            ctx.globals.lookupValue(node.name) as? FunctionSymbol
        } else {
            owner.associatedValues[node.name] as? FunctionSymbol
        }

    /**
     * [owner] 为 null = 顶层函数；非空 = impl 方法/关联函数。
     * 方法体里 `self` 是一个真正的局部绑定（类型来自签名：`S` / `&S` / `&mut S`），
     * `Self` 由 [SemanticContext.currentSelfType] 指向所属 struct。
     */
    private fun checkFunctionBody(node: FnNode, owner: StructSymbol?) {
        val savedScope = ctx.currentScope
        val savedHasSelf = ctx.currentHasSelfParam
        val savedSelfType = ctx.currentSelfType
        val savedReturnType = ctx.currentReturnType
        val savedFunction = currentFunction
        val savedFunctionSymbol = currentFunctionSymbol

        // 进入新的一个scope
        ctx.currentScope = ctx.globals.child()   // 函数作用域：放 self/参数/let
        ctx.currentHasSelfParam = node.params.any { it is SelfParam }
        ctx.currentSelfType = owner
        currentFunction = node
        currentFunctionSymbol = functionSymbolOf(node, owner)

        try {
            ctx.currentReturnType =
                node.returnType?.let { ctx.resolveType(it) } ?: UnitType

            // 槽位顺序固定为 self → 参数 → let，保证 IR 输出稳定。
            // `self` 也是局部绑定：类型由签名给出（S / &S / &mut S）。
            // 可写性看**类型**（`&mut S` 的字段可写），绑定本身不可再赋值。
            val selfParam = node.params.filterIsInstance<SelfParam>().firstOrNull()
            if (selfParam != null && owner != null) {
                val local = LocalSymbol(
                    id = ctx.model.newLocalId(node),
                    name = "self",
                    mutable = selfParam.mutable && !selfParam.byReference,
                    type = selfValueType(selfParam, owner),
                    span = null,
                    owner = currentFunctionSymbol,
                )
                ctx.currentScope.declareValue(local)
                ctx.model.recordFunctionSelf(node, local)
            }

            // 普通参数按源码顺序登记到函数作用域和 model。
            for (param in node.params) {
                if (param is FnParam) {
                    val local = LocalSymbol(
                        id = ctx.model.newLocalId(node),
                        name = param.name,
                        mutable = param.mutable,
                        type = ctx.resolveType(param.type),
                        span = null,
                        owner = currentFunctionSymbol,
                    )
                    ctx.currentScope.declareValue(local)
                    ctx.model.recordFunctionParam(node, local)
                }
            }

            // 这里开始检查函数体，进入checkblock
            val bodyType = checkBlock(node.body, ctx.currentReturnType)
            requireAssignable(
                bodyType,
                ctx.currentReturnType,
                node.body.span,
                "function body",
            )
            exprs.recordAdjustment(node.body, ctx.currentReturnType)
        } finally {
            ctx.currentScope = savedScope
            ctx.currentHasSelfParam = savedHasSelf
            ctx.currentSelfType = savedSelfType
            ctx.currentReturnType = savedReturnType
            currentFunction = savedFunction
            currentFunctionSymbol = savedFunctionSymbol
        }
    }

    /** 块作用域：进入压一层、退出弹回。表达式层处理块表达式时回调这里。 */
    internal fun checkBlock(block: BlockExprNode, expected: Type? = null): Type {
        val savedScope = ctx.currentScope
        ctx.currentScope = savedScope.child()

        try {
            // 有尾表达式时，块类型由尾表达式决定——即使前面的语句已经发散
            // （不可达的尾表达式仍要做类型检查，unreachable-checks）。
            // 没有尾表达式时：发散 ⇒ !，否则 ⇒ ()。
            // 两种情况都要把“是否发散”记录到 block.diverges：
            // `{ loop {}; 42 }` 的类型是 i32，但它仍然是发散表达式。
            var diverges = false
            for (stmt in block.statements) {
                if (checkStatement(stmt)) diverges = true
            }

            val tail = block.tail
            val result = if (tail != null) {
                val tailType = exprs.check(tail, expected)
                block.diverges = diverges || tail.diverges
                tailType
            } else {
                block.diverges = diverges
                if (diverges) NeverType else UnitType
            }

            // 函数体块不会经过 ExprChecker.check（BodyChecker 直接调用这里），
            // 所以块类型必须在这里写回，保证“每个值表达式都有 type”的不变式。
            block.type = result
            return result
        } finally {
            ctx.currentScope = savedScope
        }
    }

    /** 返回 true 表示这条语句之后不可达（语句的值类型是 `!`）。 */
    private fun checkStatement(stmt: StmtNode): Boolean {
        when (stmt) {
            is LetNode -> {
                // 先解析 declaredType，再把它当 expected 传给 initializer
                val declared = stmt.declaredType?.let { ctx.resolveType(it) }
                val initType = exprs.check(stmt.initializer, declared)
                if (declared != null) {
                    requireAssignable(
                        initType,
                        declared,
                        stmt.initializer.span,
                        "let initializer",
                    )
                    exprs.recordAdjustment(stmt.initializer, declared)
                }
                // 只读位置上的 `&mut` 不能被搬进新变量（只能重借用成 `&T`）
                exprs.requireMovable(stmt.initializer, declared, initType, "let initializer")

                // 先建立 LocalSymbol，再登记到作用域和 model：
                // - 作用域负责后续 PathExprNode 的名字解析；
                // - letBindings 让 IR 从 LetNode 直接找到这个绑定；
                // - recordFunctionLet 把它放进函数的局部表（后续分配 slot）。
                val function = currentFunction
                    ?: error("internal: let statement outside a function body")
                val local = LocalSymbol(
                    id = ctx.model.newLocalId(function),
                    name = stmt.name,
                    mutable = stmt.mutable,
                    type = declared ?: initType,
                    span = stmt.span,
                    owner = currentFunctionSymbol,
                )
                ctx.currentScope.defineLocal(local)
                ctx.model.recordLetBinding(stmt, local)
                ctx.model.recordFunctionLet(function, local)

                // 初始化器发散（如 `let x = loop {};`）会让后面的语句不可达。
                val diverges = initType == NeverType || stmt.initializer.diverges
                ctx.model.recordStmtDiverges(stmt, diverges)
                return diverges
            }

            is ExprStmtNode -> {
                // 带分号：值被丢弃，任意类型都行；不带分号：必须 ()
                val expected = if (stmt.hasSemicolon) null else UnitType
                val type = exprs.check(stmt.expr, expected)
                if (!stmt.hasSemicolon) {
                    requireAssignable(type, UnitType, stmt.span, "block statement")
                    exprs.recordAdjustment(stmt.expr, UnitType)
                }
                // 发散不等于类型为 !：`{ loop {}; 42 };` 的类型是 i32，
                // 但它发散，所以外层块的后续代码同样不可达。
                val diverges = type == NeverType || stmt.expr.diverges
                ctx.model.recordStmtDiverges(stmt, diverges)
                return diverges
            }

            else -> return false
        }
    }
}
