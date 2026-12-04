package rx.semantic

import rx.ast.*

/**
 * 阶段 9（二）：表达式检查。
 *
 * 核心是 [check]：`check(expr, expected) -> Type`，算完写回 [ExprNode.type]。
 *
 * 已实现：字面量、路径、块、控制流、运算符、调用/方法、字段/下标/解引用、
 * 强转、数组与结构体字面量。Phase 6 起还负责：
 * - 在 coercion 站点写 `adjustments`（[TypeAdjustment]）；
 * - 成功解析 place 时写 `places`（[PlaceInfo] / root + projection）；
 * - 填满方法调用 receiver 的 deref/autoref 调整链。
 *
 * 块也是表达式（[BlockExprNode]），但块的作用域与语句归 [BodyChecker] 管，
 * 这里只回调 `body.checkBlock`，两边互相调用所以持有它的引用。
 */
class ExprChecker(
    private val ctx: SemanticContext,
    private val body: BodyChecker,
) {

    /** 表达式入口：算出类型并写回 [ExprNode.type]。 */
    fun check(expr: ExprNode, expected: Type? = null): Type {
        val type = when (expr) {
            is IntLitNode -> intLiteralType(expr, expected)
            is BoolLitNode -> BoolType
            is UnitLitNode -> UnitType

            is PathExprNode -> checkPathExpr(expr)
            is BlockExprNode -> body.checkBlock(expr, expected)

            is IfExprNode -> checkIf(expr, expected)
            is WhileExprNode -> checkWhile(expr, expected)
            is LoopExprNode -> checkLoop(expr, expected)
            is BreakExprNode -> checkBreak(expr)
            is ContinueExprNode -> checkContinue(expr)
            is ReturnExprNode -> checkReturn(expr)

            is AssignExprNode -> {
                checkAssign(expr)
                UnitType                       // 赋值表达式的值恒为 ()
            }

            is CallExprNode -> checkCallExpr(expr)
            is StructLitNode -> checkStructLitExpr(expr)

            is UnaryExprNode -> checkUnary(expr)
            is ReferenceExprNode -> checkReference(expr)
            is BinaryExprNode -> checkBinary(expr, expected)
            // 字段/下标作为值时也要留下 place 信息：IR 可能直接按地址读取。
            is FieldExprNode -> checkPlace(expr)!!.type
            is IndexExprNode -> checkPlace(expr)!!.type
            is MethodCallExprNode -> checkMethodCall(expr)
            is CastExprNode -> checkCast(expr)
            is ArrayLitNode -> checkArrayLit(expr, expected)

            // 不可达：ExprNode 不是 sealed，编译器要求一个 else
            else -> UnknownType
        }

        expr.type = type
        // 发散性与类型分开计算（规范：发散表达式不一定是 !，例如 { loop {}; 42 }）。
        expr.diverges = when (expr) {
            // 这几个节点在各自的 check 函数里已经算好。
            is BlockExprNode, is IfExprNode, is WhileExprNode, is LoopExprNode -> expr.diverges
            is ReturnExprNode, is BreakExprNode, is ContinueExprNode -> true
            is UnaryExprNode -> expr.operand.diverges
            is ReferenceExprNode -> expr.operand.diverges
            is BinaryExprNode -> expr.left.diverges || expr.right.diverges
            is AssignExprNode -> expr.target.diverges || expr.value.diverges
            is CallExprNode -> expr.callee.diverges || expr.args.any { it.diverges }
            is MethodCallExprNode -> expr.receiver.diverges || expr.args.any { it.diverges }
            is FieldExprNode -> expr.receiver.diverges
            is IndexExprNode -> expr.receiver.diverges || expr.index.diverges
            is CastExprNode -> expr.expr.diverges
            is ArrayLitNode -> expr.elements.any { it.diverges } ||
                (expr.repeat?.let { it.element.diverges || it.length.diverges } == true)
            is StructLitNode -> expr.fields.any { it.value.diverges }
            else -> false
        }
        return type
    }

    /**
     * 记录一个 coercion 站点：表达式的自身类型 → 使用点目标类型。
     *
     * identity（`from == to`）不写侧表；IR 读不到 adjustment 就按原值使用。
     * `?` 尚未定型的脚手架路径也跳过；accepted program 不会留下这种记录。
     */
    internal fun recordAdjustment(expr: ExprNode, target: Type) {
        val from = expr.type ?: return
        if (from == target) return
        val steps = planAdjustment(from, target) ?: return
        ctx.model.recordAdjustment(expr, TypeAdjustment(from, target, steps))
    }

    /**
     * 需要地址、但语法上不是 place 的值表达式（`&mut 3` 的操作数、
     * `Vec::new().push(..)` 的 receiver）物化为 `Temporary` place。
     *
     * 这只在借用/方法接收者这类**确实需要地址**的位置调用；
     * 普通值读取不记录，避免 places 表膨胀。
     */
    private fun recordTemporaryPlace(expr: ExprNode) {
        val type = expr.type ?: return
        if (type == UnknownType) return
        ctx.model.recordPlace(
            expr,
            PlaceInfo(
                root = PlaceRoot.Temporary(expr),
                projections = emptyList(),
                type = type,
                mutable = true,
                underShared = false,
            ),
        )
    }

    private fun intLiteralType(node: IntLitNode, expected: Type?): Type = when (node.suffix) {
        "i32" -> I32Type
        "u32" -> U32Type
        "isize" -> IsizeType
        "usize" -> UsizeType
        null -> expected as? IntegerType ?: I32Type   // 期望类型 → 默认 i32
        else -> throw SemanticError(node.span, "invalid integer suffix '${node.suffix}'")
    }

    private fun checkIf(node: IfExprNode, expected: Type?): Type {
        val condType = check(node.condition, BoolType)
        requireAssignable(condType, BoolType, node.condition.span, "if condition")
        recordAdjustment(node.condition, BoolType)

        val thenType = body.checkBlock(node.thenblock, expected)
        val elseBranch = node.elseBranch
        if (elseBranch == null) { // 没有else分支，直接走
            requireAssignable(thenType, UnitType, node.thenblock.span, "if without else")
            recordAdjustment(node.thenblock, UnitType)
            // 没有 else 时 false 路径会继续执行，只有条件发散才让 if 发散。
            node.diverges = node.condition.diverges
            return UnitType
        }

        val elseType = check(elseBranch, expected)
        node.diverges = node.condition.diverges ||
            (node.thenblock.diverges && elseBranch.diverges)

        // 有外层期望时，两个分支都向它靠拢；否则用 LUB。
        // 记录在**分支结果**上，而不是 if 节点上：IR 在每个分支末尾调整。
        val result = if (expected != null &&
            assignable(thenType, expected) &&
            assignable(elseType, expected)
        ) {
            expected
        } else {
            join(thenType, elseType, node.span, "if branches")
        }
        recordAdjustment(node.thenblock, result)
        recordAdjustment(elseBranch, result)
        return result
    }

    private fun checkWhile(node: WhileExprNode, expected: Type?): Type {
        // while 的条件在任何循环之外求值：条件里的 break/continue 不能指向任何循环
        val savedLoops = ctx.loopStack.toMutableList()
        ctx.loopStack.clear()
        val condType = try {
            check(node.condition, BoolType)
        } finally {
            ctx.loopStack.addAll(savedLoops)
        }
        requireAssignable(condType, BoolType, node.condition.span, "while condition")

        // 这里才进入循环体；LoopInfo 是 break/continue 共同指向的持久目标。
        val info = LoopInfo(
            id = ctx.model.newLoopId(),
            kind = LoopKind.WHILE,
            node = node,
            resultType = UnitType,
        )
        ctx.model.recordLoopInfo(node, info)
        ctx.loopStack.addLast(
            LoopContext(info = info, acceptsValue = false, expected = expected, span = node.span)
        )
        try {
            val bodyType = body.checkBlock(node.block, UnitType)
            requireAssignable(bodyType, UnitType, node.block.span, "while body")
        } finally {
            ctx.loopStack.removeLast()
        }
        // while 只有条件发散时才发散；循环体可能一次都不执行。
        node.diverges = node.condition.diverges
        return UnitType                       // while 恒 ()
    }

    private fun checkLoop(node: LoopExprNode, expected: Type?): Type {
        val info = LoopInfo(
            id = ctx.model.newLoopId(),
            kind = LoopKind.LOOP,
            node = node,
            resultType = null,           // 循环体检查结束后才能定型
        )
        ctx.model.recordLoopInfo(node, info)
        val loop = LoopContext(info, acceptsValue = true, expected = expected, span = node.span)
        ctx.loopStack.addLast(loop)
        try {
            val bodyType = body.checkBlock(node.block, UnitType)
            requireAssignable(bodyType, UnitType, node.block.span, "loop body")
        } finally {
            ctx.loopStack.removeLast()
        }

        // 有外层期望时，所有 break 载荷都向它调整；否则取载荷的 LUB。
        // 没有任何 break 的 loop 仍然是 `!`（外层 expected 不影响发散性）。
        val result = if (expected != null &&
            info.breaks.isNotEmpty() &&
            info.breaks.all { assignable(it.valueType, expected) }
        ) {
            expected
        } else {
            var joined: Type = NeverType
            for (breakInfo in info.breaks) {
                joined = join(joined, breakInfo.valueType, node.span, "break values")
            }
            joined
        }
        info.resultType = result
        // break 的载荷也要向 loop 的最终结果类型调整（例如 &mut T → &T）。
        for (breakInfo in info.breaks) {
            breakInfo.node.value?.let { recordAdjustment(it, result) }
        }
        // 没有 break ⇒ 永不结束；有 break 时，只有所有 break 载荷都发散才发散。
        node.diverges = info.breaks.isEmpty() || info.breaks.all { it.diverges }
        return result
    }

    private fun checkBreak(node: BreakExprNode): Type {
        val loop = ctx.loopStack.lastOrNull()
            ?: throw SemanticError(node.span, "`break` outside a loop")

        val value = node.value
        if (value != null) {
            if (!loop.acceptsValue) {
                throw SemanticError(node.span, "`while` does not accept a break value")
            }
            val valueType = check(value, loop.expected)
            loop.expected?.let {
                requireAssignable(valueType, it, value.span, "break value")
            }
            loop.info.breaks += BreakInfo(node, valueType, value.diverges)
        } else {
            // 裸 break 的隐式载荷是 ()，不是“没有载荷”；这决定 loop 的结果类型。
            loop.info.breaks += BreakInfo(node, UnitType, false)
        }
        ctx.model.recordBreakTarget(node, loop.info)
        return NeverType
    }

    private fun checkContinue(node: ContinueExprNode): Type {
        val loop = ctx.loopStack.lastOrNull()
            ?: throw SemanticError(node.span, "`continue` outside a loop")
        ctx.model.recordContinueTarget(node, loop.info)
        return NeverType
    }

    private fun checkReturn(node: ReturnExprNode): Type {
        val valueType = node.value?.let { check(it, ctx.currentReturnType) } ?: UnitType
        requireAssignable(valueType, ctx.currentReturnType, node.span, "return value")
        node.value?.let { recordAdjustment(it, ctx.currentReturnType) }
        return NeverType
    }
    
    /**
     * `&expr` / `&mut expr`：先通过 checkPlace 记录 place（如果是 place），
     * 再检查 `&mut` 的写权限；非 place 操作数物化成 Temporary place。
     */
    private fun checkReference(node: ReferenceExprNode): Type {
        val place = checkPlace(node.operand)          // 永远先检查/定型（共用 & 和 &mut）
        // `&mut 3` / `&make()`：操作数不是 place，但需要物化成临时存储。
        if (place == null) recordTemporaryPlace(node.operand)
        val inner = node.operand.type!!

        // 仅仅是&
        if (!node.mutable) return RefType(false, inner)   // &e：只要表达式合法即可

        // &mut
        if (place != null && !place.mutable) {
            throw SemanticError(node.operand.span, "cannot mutably borrow an immutable place")
        }
        return RefType(true, inner)
    }

    private fun checkUnary(node: UnaryExprNode): Type = when (node.op) {
        UnOp.NEG -> { // 负号
            val operand = stripSharedRef(
                check(node.operand),
                node.operand.span,
                "unary '-' operand",
            )
            // 共享引用在算术/位运算里按被指值使用：给 IR 记一条 DEREF_REF。
            recordAdjustment(node.operand, operand)
            if (operand != UnknownType) {
                val integer = operand as? IntegerType
                    ?: throw SemanticError(
                        node.operand.span,
                        "unary '-' requires an integer, found $operand",
                    )
                if (!integer.signed) {
                    throw SemanticError(
                        node.operand.span,
                        "unary '-' requires a signed integer, found $operand",
                    )
                }
            }
            operand
        }

        UnOp.NOT -> { // !的处理
            val operand = stripSharedRef(
                check(node.operand),
                node.operand.span,
                "unary '!' operand",
            )
            // 与 NEG 相同：引用操作数按被指值参与位运算。
            recordAdjustment(node.operand, operand)
            if (operand != UnknownType && operand !is IntegerType && operand != BoolType) {
                throw SemanticError(
                    node.operand.span,
                    "unary '!' requires an integer or bool, found $operand",
                )
            }
            operand
        }

        // `*p` 是 place：走 checkPlace 才能把 root/projection 记进 model。
        UnOp.DEREF -> checkPlace(node)!!.type
    }

    private fun checkBinary(node: BinaryExprNode, expected: Type?): Type = when (node.op) {
        BinOp.ADD, BinOp.SUB, BinOp.MUL, BinOp.DIV, BinOp.MOD -> checkArithmetic(node, expected)
        BinOp.BIT_AND, BinOp.BIT_OR, BinOp.BIT_XOR -> checkBitwise(node, expected)
        BinOp.SHL, BinOp.SHR -> checkShift(node, expected)
        BinOp.AND, BinOp.OR -> checkLogical(node)
        BinOp.EQ, BinOp.NE -> checkEquality(node, expected)
        BinOp.LT, BinOp.LE, BinOp.GT, BinOp.GE -> checkOrdering(node, expected)
    }

    private fun checkArithmetic(node: BinaryExprNode, expected: Type?): Type {
        val left = stripSharedRef(check(node.left, expected), node.left.span, "left operand")
        recordAdjustment(node.left, left)
        val right = stripSharedRef(
            check(node.right, left.takeIf { it is IntegerType }),   // 用剥过引用的左类型当期望
            node.right.span,
            "right operand",
        )
        recordAdjustment(node.right, right)

        val type = mergeOperandTypes(left, right, node.span)
        if (type != UnknownType && type !is IntegerType) {
            throw SemanticError(node.span, "arithmetic requires integers, found $type")
        }
        return type
    }

    private fun checkBitwise(node: BinaryExprNode, expected: Type?): Type {
        val left = stripSharedRef(check(node.left, expected), node.left.span, "left operand")
        recordAdjustment(node.left, left)
        val right = stripSharedRef(
            check(node.right, left.takeIf { it is IntegerType || it == BoolType }),
            node.right.span,
            "right operand",
        )
        recordAdjustment(node.right, right)

        val type = mergeOperandTypes(left, right, node.span)
        if (type != UnknownType && type !is IntegerType && type != BoolType) {
            throw SemanticError(node.span, "bitwise operators require integers or bool, found $type")
        }
        return type
    }

    private fun checkShift(node: BinaryExprNode, expected: Type?): Type {
        val left = stripSharedRef(check(node.left, expected), node.left.span, "shift left operand")
        recordAdjustment(node.left, left)
        val count = stripSharedRef(check(node.right), node.right.span, "shift count")
        recordAdjustment(node.right, count)

        if (left != UnknownType && left !is IntegerType) {
            throw SemanticError(node.left.span, "shift left operand must be an integer, found $left")
        }
        // 计数只需是整数，**不要求**与左操作数同型（3i32 << 33u32 是合法用例）
        if (count != UnknownType && count !is IntegerType) {
            throw SemanticError(node.right.span, "shift count must be an integer, found $count")
        }
        return left
    }

    private fun checkLogical(node: BinaryExprNode): Type {
        // && / || 没有引用变体：这里**不**剥引用
        val left = check(node.left, BoolType)
        val right = check(node.right, BoolType)
        val op = if (node.op == BinOp.AND) "&&" else "||"

        requireAssignable(left, BoolType, node.left.span, "left operand of '$op'")
        requireAssignable(right, BoolType, node.right.span, "right operand of '$op'")
        return BoolType
    }

    private fun checkEquality(node: BinaryExprNode, expected: Type?): Type {
        val left = check(node.left, expected)
        val right = check(node.right, left)

        if (!assignable(right, left) && !assignable(left, right)) {
            throw SemanticError(
                node.span,
                "equality operands must have the same type: $left vs $right",
            )
        }
        requireEquatable(left, node.span)
        return BoolType
    }

    /**
     * `==` / `!=` 的能力检查：引用比较被指对象，所以 `&T` / `&mut T`
     * 都要求 `T: PartialEq`；其余类型按 [supportsPartialEq] 递归
     * （容器看元素，结构体看 derive）。IR 对引用操作数必须解引用后比较。
     */
    private fun requireEquatable(type: Type, span: Span) {
        if (!supportsPartialEq(type)) {
            throw SemanticError(
                span,
                "equality requires PartialEq, but '$type' does not implement it",
            )
        }
    }

    private fun checkOrdering(node: BinaryExprNode, expected: Type?): Type {
        // 比较是**不对称**的：左边先定型，右边向左边调整
        val left = check(node.left, expected)
        val right = check(node.right, left)

        requireAssignable(right, left, node.right.span, "right operand")
        requireComparable(left, node.left.span, "left operand")
        return BoolType
    }

    /** 去掉全部引用层后必须是整数或布尔。 */
    private fun requireComparable(type: Type, span: Span, what: String) {
        if (type == UnknownType) return
        var base: Type = type
        while (base is RefType) base = base.inner
        if (base !is IntegerType && base != BoolType) {
            throw SemanticError(span, "$what cannot be ordered: $type")
        }
    }

    /** 两侧必须同型；任一侧未知时整表达式未知（避免误伤未实现节点的类型）。 */
    private fun mergeOperandTypes(left: Type, right: Type, span: Span): Type = when {
        left == UnknownType || right == UnknownType -> UnknownType
        left == right -> left
        else -> throw SemanticError(span, "operands must have the same type: $left vs $right")
    }

    private fun checkCast(node: CastExprNode): Type {
        val target = ctx.resolveType(node.targetType)
        if (target !is IntegerType) {
            throw SemanticError(
                node.targetType.span,
                "casts must target an integer type, found $target",
            )
        }

        val source = check(node.expr)
        if (source != UnknownType && source !is IntegerType && source != BoolType) {
            throw SemanticError(
                node.expr.span,
                "only integers and bool can be cast, found $source",
            )
        }
        return target
    }

    private fun checkAssign(node: AssignExprNode): Type {
        val place = checkPlace(node.target)
            ?: throw SemanticError(node.target.span, "assignment target is not a place")
        if (!place.mutable) {
            throw SemanticError(node.target.span, "cannot assign to an immutable place")
        }

        if (node.op == AssignOp.ASSIGN) {
            val valueType = check(node.value, place.type)        // 让无后缀字面量按目标定型
            requireAssignable(valueType, place.type, node.value.span, "assignment")
            recordAdjustment(node.value, place.type)
            return UnitType
        }
        // 复合赋值 ↓
        checkCompoundAssignment(node, place.type)
        return UnitType
    }

    private fun checkCompoundAssignment(node: AssignExprNode, targetType: Type) {
        if (targetType == UnknownType) {
            check(node.value)
            return
        }

        val rhs = stripSharedRef(
            check(node.value, targetType.takeIf { it is IntegerType || it == BoolType }),
            node.value.span,
            "right operand of compound assignment",
        )

        when (node.op) {
            AssignOp.ADD_ASSIGN, AssignOp.SUB_ASSIGN, AssignOp.MUL_ASSIGN,
            AssignOp.DIV_ASSIGN, AssignOp.MOD_ASSIGN -> {
                if (targetType !is IntegerType) {
                    throw SemanticError(
                        node.target.span,
                        "arithmetic compound assignment requires an integer destination, found $targetType",
                    )
                }
                requireSameOperandType(rhs, targetType, node)
                recordAdjustment(node.value, targetType)

            }

            AssignOp.BIT_AND_ASSIGN, AssignOp.BIT_OR_ASSIGN, AssignOp.BIT_XOR_ASSIGN -> {
                if (targetType !is IntegerType && targetType != BoolType) {
                    throw SemanticError(
                        node.target.span,
                        "bitwise compound assignment requires an integer or bool destination, found $targetType",
                    )
                }
                requireSameOperandType(rhs, targetType, node)
                recordAdjustment(node.value, targetType)
            }

            AssignOp.SHL_ASSIGN, AssignOp.SHR_ASSIGN -> { // 左移 右移
                if (targetType !is IntegerType) {
                    throw SemanticError(
                        node.target.span,
                        "shift compound assignment requires an integer destination, found $targetType",
                    )
                }
                // 计数只要是整数即可，不要求同型
                if (rhs != UnknownType && rhs !is IntegerType) {
                    throw SemanticError(
                        node.value.span,
                        "shift count must be an integer, found $rhs",
                    )
                }
                // 计数按剥掉共享引用后的整数使用，与左操作数同型无关。
                recordAdjustment(node.value, rhs)
            }

            AssignOp.ASSIGN -> Unit
        }
    }

    /** RHS 与 LHS 必须同型；RHS 是脚手架 `?` 时放行。 */
    private fun requireSameOperandType(rhs: Type, lhs: Type, node: AssignExprNode) {
        if (rhs != UnknownType && rhs != lhs) {
            throw SemanticError(
                node.value.span,
                "compound assignment operands must have the same type: $lhs vs $rhs",
            )
        }
    }

    private fun checkPlace(expr: ExprNode): Place? {
        val place = when (expr) {
            is PathExprNode   -> placeOfPath(expr)
            is UnaryExprNode  -> if (expr.op == UnOp.DEREF) placeOfDeref(expr)
                                else { check(expr); null }
            is FieldExprNode  -> placeOfField(expr)
            is IndexExprNode  -> placeOfIndex(expr)
            else              -> { check(expr); null }   // 字面量 / 二元 / 调用 / 块 / 强转…
        }
        // 每个成功的 place 都写入侧表；重复 check 同一节点时，
        // PlaceInfo 是 data class，相同内容不会触发 ModelBuilder 的冲突检查。
        if (place != null) ctx.model.recordPlace(expr, place.toPlaceInfo())
        return place
    }

    private fun placeOfPath(node: PathExprNode): Place? {
        val type = check(node)
        val segment = node.segments.singleOrNull() ?: return null
        val symbol = ctx.currentScope.lookupValue(segment.name) as? LocalSymbol ?: return null
        return Place(
            type = type,
            mutable = symbol.mutable,
            underShared = false,
            root = PlaceRoot.Local(symbol),
            projections = emptyList(),
        )
    }

    private fun placeOfDeref(node: UnaryExprNode): Place {
        val base = checkPlace(node.operand)          // 保证 operand.type 已写回
        val operandType = node.operand.type!!        // 契约：checkPlace 后非 null
        val root = base?.root ?: PlaceRoot.Temporary(node.operand)
        val projections = base?.projections ?: emptyList()

        if (operandType == UnknownType) {            // 脚手架通配，见下
            node.type = UnknownType                  // 契约：checkPlace 返回后 type 必须非 null
            return Place(UnknownType, mutable = true, underShared = false, root, projections)
        }

        val place = when (operandType) {
            is RefType -> {
                val inherited = base?.underShared ?: false
                Place(
                    type = operandType.inner,
                    mutable = operandType.mutable && !inherited,
                    underShared = inherited || !operandType.mutable,
                    root = root,
                    projections = projections + Projection.DerefRef,
                )
            }
            // Box<T> 的解引用是"投影"：可写性跟盒子本身走；
            // 盒子里装的是 &mut T 时，写权限来自那层 &mut（下一层 * 再算）
            is BoxType -> Place(
                type = operandType.element,
                mutable = base?.mutable ?: true,
                underShared = base?.underShared ?: false,
                root = root,
                projections = projections + Projection.DerefBox,
            )
            else -> throw SemanticError(node.span, "cannot dereference a value of type $operandType")
        }
        node.type = place.type        // ← 契约：checkPlace 返回后 type 一定非 null
        return place
    }

    /**
     * 投影的共同第一步：剥掉接收者类型外层的引用，得到"容器本身"与
     * "到达容器时手里的权限"。引用层会**覆盖**继承来的权限：
     *
     *   `&T`     → 只读，并且毒化后续（里面的 `&mut` 是假的）
     *   `&mut T` → 可写（绑定是不是 `mut` 无关：`let r: &mut T` 也能写）
     *
     * 每剥一层都追加一个投影。receiver 不是 place（`make().field`）时，
     * 以 [baseExpr] 为 `Temporary` root：IR 先求值一次再投影。
     */
    private fun containerPlace(
        base: Place?,
        baseType: Type,
        baseExpr: ExprNode,
    ): Pair<Type, Place> {
        var type = baseType
        var place = base ?: Place(
            type = baseType,
            mutable = true,
            underShared = false,
            root = PlaceRoot.Temporary(baseExpr),
            projections = emptyList(),
        )
        while (true) {
            when (type) {
                is RefType -> {
                    val inherited = place.underShared
                    place = Place(
                        type = type.inner,
                        mutable = type.mutable && !inherited,
                        underShared = inherited || !type.mutable,
                        root = place.root,
                        projections = place.projections + Projection.DerefRef,
                    )
                    type = type.inner
                }

                is BoxType -> {
                    // `*Box` 也是拥有权下移：`values[0]` 里的 `values: Box<Vec<T>>`
                    // 等价于对盒子内容取下标，权限照抄盒子本身，不毒化。
                    place = Place(
                        type = type.element,
                        mutable = place.mutable,
                        underShared = place.underShared,
                        root = place.root,
                        projections = place.projections + Projection.DerefBox,
                    )
                    type = type.element
                }

                else -> return type to place
            }
        }
    }

    /**
     * 拥有权直接下移的投影（struct 字段 / 数组元素 / `*Box`）：
     * 里面的东西本来就是你的，所以权限原样继承，**不**毒化后续。
     *
     * 这就是 `fn f(values: [&mut i32; 1]) { *values[0] = 2; }` 合法、
     * 而 `fn f(values: Vec<&mut i32>) { *values[0] = 2; }` 非法的差别来源。
     */
    private fun ownedProjection(
        type: Type,
        container: Place,
        projection: Projection,
    ): Place = Place(
        type = type,
        // 接收者是临时值（`make().field`）时 container.mutable 已在
        // containerPlace 里设为 true，归我们所有 → 可写。
        mutable = container.mutable,
        underShared = container.underShared,
        root = container.root,
        projections = container.projections + projection,
    )

    /**
     * 借用型投影（Vec 元素）：元素是"借"出来的，要碰它就得先能可变地借到
     * 容器本身。容器只读时，元素位置只读，且其中的 `&mut` 一并失效。
     */
    private fun borrowingProjection(
        type: Type,
        container: Place,
        projection: Projection,
    ): Place {
        val writable = container.mutable
        return Place(
            type = type,
            mutable = writable,
            underShared = container.underShared || !writable,
            root = container.root,
            projections = container.projections + projection,
        )
    }

    private fun placeOfField(node: FieldExprNode): Place {
        val base = checkPlace(node.receiver)          // ← 权限在这一行接到链上
        val (containerType, container) = containerPlace(
            base,
            node.receiver.type!!,
            node.receiver,
        )

        // 解析字段归属与类型；owner 保留下来写 FieldAccess。
        var fieldOwner: StructSymbol? = null
        val fieldType = when (containerType) {
            UnknownType -> UnknownType
            is StructType -> {
                val owner = ctx.globals.lookupType(containerType.name) as? StructSymbol
                    ?: throw SemanticError(
                        node.span,
                        "unresolved struct type '${containerType.name}'",
                    )
                fieldOwner = owner
                owner.fields[node.name]
                    ?: throw SemanticError(
                        node.span,
                        "struct '${containerType.name}' has no field '${node.name}'",
                    )
            }

            else -> throw SemanticError(node.span, "type '$containerType' has no fields")
        }

        node.type = fieldType

        if (containerType == UnknownType) {
            return Place(
                type = UnknownType,
                mutable = container.mutable,
                underShared = container.underShared,
                root = container.root,
                projections = container.projections,
            )
        }

        val owner = fieldOwner
            ?: error("internal: resolved field without owner")
        // 字段名 → 声明顺序下标，IR 不再按名字查字段。
        val index = owner.fields.keys.indexOf(node.name)
        ctx.model.recordFieldAccess(node, FieldAccess(owner, index, fieldType))

        // 字段是拥有权下移的投影：可写性照抄容器，毒化状态也不变
        return ownedProjection(
            fieldType,
            container,
            Projection.Field(owner, index),
        )
    }

    private fun placeOfIndex(node: IndexExprNode): Place {
        val base = checkPlace(node.receiver)
        val (containerType, container) = containerPlace(
            base,
            node.receiver.type!!,
            node.receiver,
        )

        // 下标恒为 usize；传 expected，让无后缀字面量（a[0]）直接定成 usize
        // 下标类型检查
        val indexType = check(node.index, UsizeType)
        if (indexType != UnknownType && indexType != UsizeType) {
            throw SemanticError(node.index.span, "index must be usize, found $indexType")
        }

        // 数组中元素类型
        val elementType = when (containerType) {
            UnknownType -> UnknownType
            is ArrayType -> containerType.element
            is VecType -> containerType.element
            else -> throw SemanticError(node.span, "type '$containerType' is not indexable")
        }
        node.type = elementType

        // 返回container的类型，vec和[]不同
        return when (containerType) {
            UnknownType -> Place(
                type = UnknownType,
                mutable = container.mutable,
                underShared = container.underShared,
                root = container.root,
                projections = container.projections,
            )
            is ArrayType -> ownedProjection(     // 数组：直接投影
                elementType,
                container,
                Projection.ArrayIndex,
            )
            else -> borrowingProjection(         // Vec：借用投影
                elementType,
                container,
                Projection.VecIndex,
            )
        }
    }

    private fun checkPathExpr(node: PathExprNode): Type {
        val first = node.segments.firstOrNull()
            ?: throw SemanticError(node.span, "empty path")

        return if (node.segments.size == 1) {
            checkSingleSegmentValuePath(node, first)
        } else {
            checkMultiSegmentPath(node)
        }
    }

    private fun checkSingleSegmentValuePath(
        node: PathExprNode,
        segment: PathSegment,
    ): Type {
        val name = segment.name

        if (name == "self") {
            if (!ctx.currentHasSelfParam) {
                throw SemanticError(node.span, "`self` is only allowed inside a method")
            }
            if (segment.genericArgs.isNotEmpty()) {
                throw SemanticError(node.span, "`self` takes no type arguments")
            }
            // 不再特殊返回：self 已由 BodyChecker 声明为 LocalSymbol，
            // 类型（S / &S / &mut S）跟着签名走，交给下面的普通查找。
        }

        val symbol = ctx.currentScope.lookupValue(name)
            ?: throw SemanticError(node.span, "unresolved value '$name'")

        if (segment.genericArgs.isNotEmpty()) {
            throw SemanticError(
                node.span,
                "functions and values have no type parameters",
            )
        }

        return when (symbol) {
            is LocalSymbol -> {
                ctx.model.recordPathBinding(node, PathBinding.LocalValue(symbol))
                symbol.type
            }

            is ConstantSymbol -> {
                ctx.model.recordPathBinding(node, PathBinding.GlobalConstant(symbol))
                ctx.resolveType(symbol.node.type)
            }

            is FunctionSymbol -> throw SemanticError(
                node.span,
                "function '$name' is not a value",
            )

            is BuiltinFunctionSymbol -> throw SemanticError(
                node.span,
                "builtin function '$name' is not a value",
            )

            else -> throw SemanticError(node.span, "value '$name' is not usable here")
        }
    }

    /**
     * 解析多段路径的第一段并完成整条路径的静态校验：
     * - `Self` → 当前 impl 的 struct；
     * - 结构体名 → 该 struct；
     * - `Box` / `Vec` 等内建类型 → null（没有成员表，调用解析单独处理）。
     *
     * 校验内容：第一段泛型实参的合法性、后续段不得带泛型实参、
     * 泛型实参里的类型名递归检查。取值（[checkMultiSegmentPath]）与
     * 调用解析共用这一份逻辑。
     */
    private fun resolvePathOwner(node: PathExprNode): StructSymbol? {
        val first = node.segments.first()
        val owner: StructSymbol?

        if (first.name == "Self") {
            owner = ctx.currentSelfType
                ?: throw SemanticError(node.span, "`Self` is not allowed here")
            if (first.genericArgs.isNotEmpty()) {
                throw SemanticError(node.span, "`Self` takes no type arguments")
            }
        } else {
            val symbol = ctx.currentScope.lookupType(first.name)
                ?: throw SemanticError(
                    node.span,
                    "unresolved path '${first.name}'",
                )

            owner = when (symbol) {
                is BuiltinTypeSymbol -> {
                    when (symbol.kind) {
                        BuiltinTypeKind.BOX,
                        BuiltinTypeKind.VEC -> {
                            // 表达式位置必须显式写出元素类型：
                            // `Box::new(7)` / `Vec::new()` 无法确定容器元素类型，
                            // 规范属于 UB；这里直接拒绝。
                            if (first.genericArgs.size != 1) {
                                throw SemanticError(
                                    node.span,
                                    "'${first.name}' requires exactly one type argument here",
                                )
                            }
                        }

                        else -> {
                            if (first.genericArgs.isNotEmpty()) {
                                throw SemanticError(
                                    node.span,
                                    "primitive type '${first.name}' takes no type arguments",
                                )
                            }
                        }
                    }
                    null
                }

                is StructSymbol -> {
                    if (first.genericArgs.isNotEmpty()) {
                        throw SemanticError(
                            node.span,
                            "struct '${first.name}' has no type parameters",
                        )
                    }
                    symbol
                }

                else -> throw SemanticError(
                    node.span,
                    "unresolved path '${first.name}'",
                )
            }
        }

        // 第二段及以后：关联函数/常量/方法都没有类型参数
        for (segment in node.segments.drop(1)) {
            if (segment.genericArgs.isNotEmpty()) {
                throw SemanticError(
                    node.span,
                    "associated items have no type parameters",
                )
            }
        }

        // 泛型实参里的类型名仍然要递归检查
        for (segment in node.segments) {
            for (arg in segment.genericArgs) {
                ctx.checkTypeRef(arg)
            }
        }

        return owner
    }

    private fun checkMultiSegmentPath(node: PathExprNode): Type {
        val owner = resolvePathOwner(node)
        val name = node.segments.last().name

        // owner == null：第一段是内建类型（Box / Vec，或 primitive）。
        // 这个函数只处理“路径作为值”的位置；构造器/方法必须出现在调用位置。
        if (owner == null) {
            val first = node.segments.first()
            val kind = (ctx.globals.lookupType(first.name) as? BuiltinTypeSymbol)?.kind
                ?: throw SemanticError(
                    node.span,
                    "type '${first.name}' has no associated items",
                )

            if (kind != BuiltinTypeKind.BOX && kind != BuiltinTypeKind.VEC) {
                throw SemanticError(
                    node.span,
                    "primitive type '${first.name}' has no associated items",
                )
            }

            val element = ctx.resolveType(first.genericArgs.single())
            val selfType = when (kind) {
                BuiltinTypeKind.BOX -> BoxType(element)
                BuiltinTypeKind.VEC -> VecType(element)
            }
            if (Builtins.builtinMethodSignature(selfType, name) == null) {
                throw SemanticError(
                    node.span,
                    "container type '$selfType' has no associated item '$name'",
                )
            }
            throw SemanticError(
                node.span,
                "associated function '$name' is not a value",
            )
        }

        return when (val member = owner.associatedValues[name]) {
            is ConstantSymbol -> {
                ctx.model.recordPathBinding(node, PathBinding.AssociatedValue(owner, member))
                ctx.resolveType(member.node.type)
            }

            is FunctionSymbol -> throw SemanticError(
                node.span,
                "function '$name' is not a value",
            )

            null -> {
                if (derivedMethodSignature(owner, name) != null) {
                    throw SemanticError(
                        node.span,
                        "derived function '$name' is not a value",
                    )
                }
                throw SemanticError(
                    node.span,
                    "no associated item '$name' in '${owner.name}'",
                )
            }

            else -> throw SemanticError(
                node.span,
                "associated item '$name' in '${owner.name}' is not a value",
            )
        }
    }

    /**
     * 调用表达式：先解析被调者，再用同一张参数表检查实参。
     * 调用位置不再把 callee 当"值"检查——函数在这门语言里不是值。
     */
    private fun checkCallExpr(node: CallExprNode): Type {
        val callee = node.callee
        if (callee !is PathExprNode) {
            check(callee)                                  // 先报子表达式自己的错
            throw SemanticError(callee.span, "expression is not callable")
        }
        if (callee.segments.isEmpty()) {
            throw SemanticError(callee.span, "empty path")
        }

        val resolved = resolveCallTarget(callee)

        // 调用目标与路径绑定都记下来：IR 不需要再查作用域/关联项表。
        ctx.model.recordCallTarget(node, resolved.target)
        checkArguments(node.args, resolved.signature, callee.span, describePath(callee))
        return resolved.signature.returnType
    }

    /** resolveCallTarget 的产物：调用签名 + 语义目标（二者一起记录进 model）。 */
    private data class ResolvedCall(
        val signature: FunctionSignature,
        val target: CallTarget,
    )
    

    /**
     * 路径 → 调用签名。
     * 非法调用（不可调用 / 无此成员）在这里直接报错；
     * accepted program 不会出现“没有目标的调用”。
     *
     * 注意 `Type::method(receiver, args)`：这是“把方法当关联函数调用”的形式，
     * self 由调用者显式传第一个实参，不做 autoref/autoderef，所以这里把
     * self 的类型前插到形参表，而不是拒绝。
     */
    private fun resolveCallTarget(callee: PathExprNode): ResolvedCall {
        // ---- 单段：普通函数 / 内建函数 ----
        if (callee.segments.size == 1) {
            val segment = callee.segments[0]
            if (segment.genericArgs.isNotEmpty()) {
                throw SemanticError(callee.span, "functions and values have no type parameters")
            }

            val symbol = ctx.currentScope.lookupValue(segment.name)
            return when (symbol) {
                null -> throw SemanticError(callee.span, "unresolved value '${segment.name}'")

                is FunctionSymbol -> {
                    val signature = symbol.signature
                        ?: throw SemanticError(callee.span, "function '${segment.name}' has no signature")
                    ctx.model.recordPathBinding(callee, PathBinding.GlobalFunction(symbol))
                    ResolvedCall(signature, CallTarget.UserFunction(symbol, signature))
                }

                is BuiltinFunctionSymbol -> {
                    val signature = FunctionSignature(symbol.paramTypes, symbol.returnType, null)
                    ctx.model.recordPathBinding(callee, PathBinding.BuiltinFunction(symbol))
                    ResolvedCall(signature, CallTarget.BuiltinFunction(symbol))
                }

                else -> throw SemanticError(callee.span, "'${segment.name}' is not callable")
            }
        }

        // ---- 多段：关联函数 / 构造器 ----
        val owner = resolvePathOwner(callee)               // 路径校验已经在这里完成
        val name = callee.segments.last().name
        val first = callee.segments.first()

        if (owner == null) {                               // Box / Vec 等内建类型
            val kind = (ctx.globals.lookupType(first.name) as? BuiltinTypeSymbol)?.kind
                ?: throw SemanticError(
                    callee.span,
                    "primitive type '${first.name}' has no associated items",
                )

            val element = ctx.resolveType(first.genericArgs.single())
            val selfType = when (kind) {
                BuiltinTypeKind.BOX -> BoxType(element)
                BuiltinTypeKind.VEC -> VecType(element)
                else -> throw SemanticError(
                    callee.span,
                    "primitive type '${first.name}' has no associated items",
                )
            }

            // new / clone / len / push / remove 共用一张内建方法表；
            // 找不到就是明确的语义错误，不再静默返回 UnknownType。
            val signature = Builtins.builtinMethodSignature(selfType, name)
                ?: throw SemanticError(
                    callee.span,
                    "container type '$selfType' has no associated item '$name'",
                )
            // 容器的 clone 要求元素 Clone（空容器也一样）
            if (name == "clone") requireCloneable(selfType, callee.span)

            // 显式 self 的 UFCS 调用：Vec::<T>::push(&mut v, x) 之类。
            val explicitSelf = signature.selfParam != null
            val effective = withExplicitSelf(signature, selfType)
            ctx.model.recordPathBinding(
                callee,
                PathBinding.BuiltinContainer(kind, element, name),
            )
            return ResolvedCall(
                effective,
                CallTarget.BuiltinContainer(selfType, name, effective, explicitSelf),
            )
        }

        val ownerType = StructType(owner.name, owner.node)
        val member = owner.associatedValues[name]
        if (member == null) {
            // derive 生成的方法不在 associatedValues 里，需要单独识别
            val derived = derivedMethodSignature(owner, name)
                ?: throw SemanticError(
                    callee.span,
                    "no associated item '$name' in '${owner.name}'",
                )
            val effective = withExplicitSelf(derived, ownerType)
            ctx.model.recordPathBinding(callee, PathBinding.DerivedClone(owner))
            return ResolvedCall(effective, CallTarget.DerivedClone(owner, effective))
        }

        return when (member) {
            is FunctionSymbol -> {
                val original = member.signature
                    ?: throw SemanticError(callee.span, "'$name' has no signature")
                val explicitSelf = original.selfParam != null
                val effective = withExplicitSelf(original, ownerType)
                ctx.model.recordPathBinding(callee, PathBinding.AssociatedValue(owner, member))
                ResolvedCall(
                    effective,
                    CallTarget.AssociatedFunction(owner, member, effective, explicitSelf),
                )
            }

            else -> throw SemanticError(callee.span, "'$name' is not callable")
        }
    }

    /**
     * `Type::method(receiver, args)`：self 变成显式的第一个实参。
     * 引用由调用者自己写（S / &S / &mut S），这里不做 autoref。
     */
    private fun withExplicitSelf(
        signature: FunctionSignature,
        selfType: Type,
    ): FunctionSignature {
        val selfParam = signature.selfParam ?: return signature
        val explicit = if (selfParam.byReference) {
            RefType(selfParam.mutable, selfType)
        } else {
            selfType
        }
        return FunctionSignature(
            paramTypes = listOf(explicit) + signature.paramTypes,
            returnType = signature.returnType,
            selfParam = null,                    // 已摊进 paramTypes
        )
    }

    /**
     * derive 自动生成的方法：目前只有 `clone(&self) -> Self`
     * （`derive(Clone)`；`Copy` 隐含 `Clone`）。
     */
    private fun derivedMethodSignature(
        owner: StructSymbol,
        name: String,
    ): FunctionSignature? {
        if (name != "clone") return null
        val derives = owner.node.derives
        if (derives.none { it == Derive.CLONE || it == Derive.COPY }) return null
        return FunctionSignature(
            paramTypes = emptyList(),
            returnType = StructType(owner.name, owner.node),
            selfParam = SelfParam(byReference = true, mutable = false),
        )
    }

    /** 所有调用共用的实参检查：先比数量，再逐个定型并校验可赋值性。 */
    private fun checkArguments(
        args: List<ExprNode>,
        signature: FunctionSignature,
        span: Span,
        what: String,
    ) {
        val params = signature.paramTypes
        if (args.size != params.size) {
            throw SemanticError(
                span,
                "$what expects ${params.size} argument(s), found ${args.size}",
            )
        }
        for ((index, arg) in args.withIndex()) {
            val expected = params[index]
            val actual = check(arg, expected)
            requireAssignable(actual, expected, arg.span, "argument ${index + 1} of $what")
            requireMovable(arg, expected, actual, "argument ${index + 1} of $what")
            recordAdjustment(arg, expected)
        }
    }

    /** 只有这几种语法形式能构成 place（`*p` 单独算一种）。 */
    private fun isPlaceShaped(expr: ExprNode): Boolean = when (expr) {
        is PathExprNode, is FieldExprNode, is IndexExprNode -> true
        is UnaryExprNode -> expr.op == UnOp.DEREF
        else -> false
    }

    /**
     * 值被**搬走**时的权限检查（实参传递 / let 初始化）。
     *
     * 只读位置里放着的 `&mut T` 不是你的（[Place.underShared]），它只能被
     * 重借用成 `&T` 交出去；原样传给 `&mut T` 形参、或原样初始化 `&mut T`
     * 变量，等于把那个 `&mut` 整体搬迁，需要可变权限。
     *
     * rej_example
     * let mut value = String::from("hello");
        let mut_ref = &mut value;
        let moved = *mut_ref;
        // 这里默认移动语义，导致value变成空，然后mut_ref指向空

     * 对照：
     *   `fn f(values: Vec<&mut i32>) { write(values[0]); }`      → 拒绝
     *   `fn f(values: [&mut i32; 1]) { write(values[0]); }`      → 允许（拥有权下移）
     *   `fn f(v: Vec<&mut C>) { let s: &C = v[0]; }`             → 允许（重借用为共享）
     */
    fun requireMovable(expr: ExprNode, expected: Type?, type: Type, what: String) {
        if (type !is RefType || !type.mutable) return          // 只有 `&mut` 会被搬走
        if (expected is RefType && !expected.mutable) return   // `&mut` → `&`：重借用，合法
        if (!isPlaceShaped(expr)) return                       // 普通右值：没有位置权限问题

        val place = checkPlace(expr) ?: return
        if (place.underShared) {
            throw SemanticError(
                expr.span,
                "$what cannot move a mutable reference out of a read-only place",
            )
        }
    }

    /** 只用于诊断的路径文本。 */
    private fun describePath(node: PathExprNode): String =
        node.segments.joinToString("::") { it.name }

    private fun checkMethodCall(node: MethodCallExprNode): Type {
        if (node.name.genericArgs.isNotEmpty()) {
            throw SemanticError(node.span, "method segments have no type parameters")
        }

        // 一次遍历：类型 + place（&mut self 判定要用）
        val place = checkPlace(node.receiver)
        // `Vec::new().push(..)` / `make().add(..)`：receiver 是值表达式，
        // 物化成临时 place，IR 才能对它取地址/借用。
        if (place == null) recordTemporaryPlace(node.receiver)
        val receiverType = node.receiver.type!!

        val resolution = resolveMethod(receiverType, node.name.name, node.span)
            ?: throw SemanticError(
                node.span,
                "type '$receiverType' has no method '${node.name.name}'",
            )
        val signature = resolution.signature

        val selfParam = signature.selfParam
            ?: throw SemanticError(node.span, "'${node.name.name}' is not a method")

        if (selfParam.byReference && selfParam.mutable &&
            !hasMutableAccess(receiverType, place)
        ) {
            throw SemanticError(
                node.receiver.span,
                "method '${node.name.name}' requires mutable access",
            )
        }

        val adjustment = ReceiverAdjustment(
            sourceType = receiverType,
            targetSelfType = resolution.selfType,
            steps = receiverSteps(receiverType, resolution),
        )
        ctx.model.recordMethodTarget(node, resolution.toTarget(adjustment))

        checkArguments(node.args, signature, node.span, "method '${node.name.name}'")
        return signature.returnType
    }

    /**
     * 点调用解析出的方法目标。
     * [selfType] 是 self 形参对应的类型（`S` / `&S` / `&mut S` 的底层类型），
     * 供 Phase 6 生成 receiver adjustment。
     */
    private sealed interface MethodResolution {
        val signature: FunctionSignature
        val selfType: Type

        data class Inherent(
            val owner: StructSymbol,
            val symbol: FunctionSymbol,
            override val signature: FunctionSignature,
        ) : MethodResolution {
            override val selfType: Type get() = StructType(owner.name, owner.node)
        }

        data class DerivedClone(
            val owner: StructSymbol,
            override val signature: FunctionSignature,
        ) : MethodResolution {
            override val selfType: Type get() = StructType(owner.name, owner.node)
        }

        data class Builtin(
            val containerType: Type,
            val method: String,
            override val signature: FunctionSignature,
        ) : MethodResolution {
            override val selfType: Type get() = containerType
        }

        data class ArrayLen(
            val arrayType: ArrayType,
            override val signature: FunctionSignature,
        ) : MethodResolution {
            override val selfType: Type get() = arrayType
        }

        data class CloneFallback(
            val receiverType: Type,
            override val signature: FunctionSignature,
        ) : MethodResolution {
            override val selfType: Type get() = receiverType
        }
    }

    private fun MethodResolution.toTarget(adjustment: ReceiverAdjustment): MethodTarget =
        when (this) {
            is MethodResolution.Inherent ->
                MethodTarget.Inherent(owner, symbol, signature, adjustment)

            is MethodResolution.DerivedClone ->
                MethodTarget.DerivedClone(owner, signature, adjustment)

            is MethodResolution.Builtin ->
                MethodTarget.Builtin(containerType, method, signature, adjustment)

            is MethodResolution.ArrayLen ->
                MethodTarget.ArrayLen(adjustment)

            is MethodResolution.CloneFallback ->
                MethodTarget.CloneFallback(receiverType, signature, adjustment)
        }

    /**
     * 从 receiver 表达式类型走到 self 形参的调整链。
     *
     * - `&mut T` 已经就是 `&mut self` 需要的参数时，用 [ReceiverStep.REBORROW_MUT]
     *   表示重新借一次，而不是把引用整体搬走；
     * - 其它情况先沿 `Ref` / `Box` 解引用到 self 的底层类型，再按
     *   `&self` / `&mut self` 追加 `BORROW_SHARED` / `BORROW_MUT`；
     * - clone 兜底没有真实的 self 实参，只保留到达“被克隆值”的解引用链。
     */
    private fun receiverSteps(
        sourceType: Type,
        resolution: MethodResolution,
    ): List<ReceiverStep> {
        val target = resolution.selfType

        if (resolution is MethodResolution.CloneFallback) {
            return derefSteps(sourceType, target)
        }

        val selfParam = resolution.signature.selfParam
        val byReference = selfParam?.byReference == true
        val actualSelf = if (byReference) {
            RefType(selfParam.mutable, target)
        } else {
            target
        }

        // 已经是最终形态：共享引用直接使用；可变引用需要重借用。
        if (sourceType == actualSelf) {
            return if (byReference && selfParam.mutable) {
                listOf(ReceiverStep.REBORROW_MUT)
            } else {
                emptyList()
            }
        }

        val steps = mutableListOf<ReceiverStep>()
        var current = sourceType
        while (current != actualSelf && current != target) {
            when (current) {
                is RefType -> {
                    steps += ReceiverStep.DEREF_REF
                    current = current.inner
                }

                is BoxType -> {
                    steps += ReceiverStep.DEREF_BOX
                    current = current.element
                }

                else -> break
            }
        }

        if (current == actualSelf) return steps
        if (current == target && byReference) {
            steps += if (selfParam.mutable) {
                ReceiverStep.BORROW_MUT
            } else {
                ReceiverStep.BORROW_SHARED
            }
        }
        return steps
    }

    /** 只沿 Ref/Box 解引用，直到到达 [target]；找不到时返回已走过的部分。 */
    private fun derefSteps(sourceType: Type, target: Type): List<ReceiverStep> {
        val steps = mutableListOf<ReceiverStep>()
        var current = sourceType
        while (current != target) {
            when (current) {
                is RefType -> {
                    steps += ReceiverStep.DEREF_REF
                    current = current.inner
                }

                is BoxType -> {
                    steps += ReceiverStep.DEREF_BOX
                    current = current.element
                }

                else -> break
            }
        }
        return steps
    }

    private fun resolveMethod(
        receiverType: Type,
        name: String,
        span: Span,
    ): MethodResolution? {
        var current: Type = receiverType
        var sharedRef: RefType? = null       // 走过的共享引用，clone 兜底要用

        while (true) {
            when (current) {
                UnknownType -> return null                       // 脚手架：整体 ?

                is RefType -> {
                    if (!current.mutable) sharedRef = current
                    current = current.inner                      // autoref 的 deref 部分
                }

                is StructType -> {
                    val owner = ctx.globals.lookupType(current.name) as? StructSymbol
                        ?: return null
                    structMethodLookup(owner, name, span)?.let { lookup ->
                        return if (lookup.symbol != null) {
                            MethodResolution.Inherent(owner, lookup.symbol, lookup.signature)
                        } else {
                            MethodResolution.DerivedClone(owner, lookup.signature)
                        }
                    }
                    break                                        // 没找到 → 走 clone 兜底
                }

                is VecType, is BoxType -> {
                    val found = Builtins.builtinMethodSignature(current, name)
                    if (found != null) {
                        if (found.selfParam == null) {
                            throw SemanticError(span, "'$name' is not a method")
                        }
                        // 容器的 clone 要求元素 Clone（空容器也一样）
                        if (name == "clone") requireCloneable(current, span)
                        return MethodResolution.Builtin(current, name, found)
                    }
                    if (current is BoxType) {
                        current = current.element                // Box 可以再解一层
                    } else {
                        break                                    // Vec 不可解引用
                    }
                }

                is ArrayType -> {
                    // 数组只有 len（元素能力检查留给批次 F）
                    if (name == "len") {
                        val signature = FunctionSignature(emptyList(), UsizeType, SHARED_SELF)
                        return MethodResolution.ArrayLen(current, signature)
                    }
                    break
                }

                else -> break
            }
        }

        // clone 兜底：标量 / 数组是 Copy；共享引用本身也可克隆
        if (name == "clone") {
            if (current is IntegerType || current == BoolType || current is ArrayType) {
                requireCloneable(current, span)          // 数组要求元素 Clone
                return MethodResolution.CloneFallback(
                    current,
                    FunctionSignature(emptyList(), current, SHARED_SELF),
                )
            }
            // 引用复制：被指向的类型可不可 clone 与此无关，直接豁免能力检查
            sharedRef?.let {
                return MethodResolution.CloneFallback(
                    it,
                    FunctionSignature(emptyList(), it, SHARED_SELF),
                )
            }
        }
        throw SemanticError(span, "type '$receiverType' has no method '$name'")
    }

    /** 内建容器 / 数组的 `clone` 要求元素 Clone（空容器也一样）。 */
    private fun requireCloneable(type: Type, span: Span) {
        if (!supportsClone(type)) {
            throw SemanticError(
                span,
                "clone requires Clone, but '$type' does not implement it",
            )
        }
    }

    /** struct 上的点调用查找结果；[symbol] 为 null 表示 derive 生成的方法。 */
    private data class StructMethodLookup(
        val signature: FunctionSignature,
        val symbol: FunctionSymbol?,
    )

    private fun structMethodLookup(
        owner: StructSymbol,
        name: String,
        span: Span,
    ): StructMethodLookup? {
        val member = owner.associatedValues[name]
        val signature = when (member) {
            is FunctionSymbol -> member.signature ?: return null
            null -> derivedMethodSignature(owner, name) ?: return null   // derive 生成
            else -> return null                                          // 常量不是方法
        }
        if (signature.selfParam == null) {
            throw SemanticError(span, "'$name' is not a method")          // 关联函数不能点调用
        }
        val symbol = when (member) {
            is FunctionSymbol -> member
            else -> null                                                  // derive 生成
        }
        return StructMethodLookup(signature, symbol)
    }

    private fun hasMutableAccess(type: Type, place: Place?): Boolean {
        var current = type
        var throughRef = false
        while (current is RefType) {
            if (!current.mutable) return false
            if (place?.underShared == true) return false
            throughRef = true
            current = current.inner
        }
        return if (throughRef) true else (place?.mutable ?: true)
    }

    private fun checkStructLitExpr(node: StructLitNode): Type {
        val name = node.path.lastOrNull()
            ?: throw SemanticError(node.span, "empty struct path")

        val symbol: StructSymbol = if (name == "Self") {
            ctx.currentSelfType
                ?: throw SemanticError(node.span, "`Self` is not allowed here")
        } else {
            val looked = ctx.currentScope.lookupType(name)
            if (looked !is StructSymbol) {
                throw SemanticError(node.span, "unresolved struct type '$name'")
            }
            looked
        }

        val seen = HashSet<String>()
        for (field in node.fields) {
            // ① 字段必须存在
            val declared = symbol.fields[field.name]
                ?: throw SemanticError(
                    field.value.span,
                    "struct '${symbol.name}' has no field '${field.name}'",
                )
            // ② 同名字段不能写两次
            if (!seen.add(field.name)) {
                throw SemanticError(
                    field.value.span,
                    "duplicate field '${field.name}' in '${symbol.name}'",
                )
            }
            // ③ 字段类型必须匹配（declared 当 expected，正好给字面量定型）
            val actual = check(field.value, declared)     // declared 当 expected，字面量才好定型
            requireAssignable(actual, declared, field.value.span, "field '${field.name}'")
            recordAdjustment(field.value, declared)
        }

        // 少了字段就是非法初始化（本语言没有 ..Default 之类的语法）
        val missing = symbol.fields.keys - seen
        if (missing.isNotEmpty()) {
            throw SemanticError(
                node.span,
                "missing field(s) ${missing.joinToString { "'$it'" }} in '${symbol.name}'",
            )
        }

        // `path.last()` 可能是 `Self`，语义结束后无法再从上下文推回 struct；
        // 这里把解析结果保存给 IR。
        ctx.model.recordStructLiteral(node, symbol)
        return StructType(symbol.name, symbol.node)
    }

    /**
     * 数组字面量。两种形式：
     *
     *   `[a, b, c]` → 元素取公共类型（[join]），长度 = 元素个数；
     *   `[e; n]`    → 同值重复 n 次，n > 1 时要求元素可以 Copy。
     *
     * 有 `[T; N]` 期望类型时，用它给元素定型（`1` 才能变成 `usize`），
     * 并校验元素个数——这就是形状比较的位点。
     */
    private fun checkArrayLit(node: ArrayLitNode, expected: Type?): Type {
        val expectedArray = expected as? ArrayType

        val repeat = node.repeat
        if (repeat != null) { // 第一种形式，用重复的方式定义
            val length = ctx.constEval.requireUsize(repeat.length)
            val hint = expectedArray?.takeIf { it.length == length }?.element
            val elementType = check(repeat.element, hint)

            // 如果这个数组长度大于一，要求赋值，则要满足isCopy否则直接throw
            if (length > 1 && !isCopy(elementType)) {
                throw SemanticError(
                    node.span,
                    "repeating an array more than once requires a Copy element type, found $elementType",
                )
            }
            return ArrayType(elementType, length)
        }
        
        // 第二种形式，无重复
        var elementType: Type? = null
        for (element in node.elements) { // 内部element类型要求统一
            val type = check(element, expectedArray?.element)
            elementType = elementType
                ?.let { join(it, type, element.span, "array elements") }
                ?: type
        }

        val length = node.elements.size.toLong()
        if (expectedArray != null && expectedArray.length != length) {
            throw SemanticError(
                node.span,
                "array literal has $length element(s), expected ${expectedArray.length}",
            )
        }

        // 空数组没有元素可用来推断时，只能依赖期望的 `[T; 0]`。
        // 两者都没有就是规范里的 UB 路径，直接拒绝，避免把 `[?; 0]` 留给 IR。
        val resultElement = elementType
            ?: expectedArray?.element
            ?: throw SemanticError(
                node.span,
                "cannot infer the element type of an empty array literal",
            )
        // `[&mut a, &b]`：每个元素都向数组的公共元素类型调整。
        for (element in node.elements) {
            recordAdjustment(element, resultElement)
        }
        return ArrayType(resultElement, length)
    }
}
