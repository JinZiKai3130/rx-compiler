package rx.semantic

import rx.ast.*

/**
 * 检查 `SemanticModel` 的不变式是否完整。
 *
 * Phase 1 负责“类型”：
 * 1. 每个 `TypeRefNode`（字段/参数/返回/let/cast/数组元素/泛型实参）是否都有解析结果？
 * 2. 每个解析结果是否是具体类型（不能残留 [UnknownType]）？
 * 3. 每个产生值的表达式是否都有具体类型？
 *
 * Phase 2 负责“名字绑定”：
 * 4. 每个 `PathExprNode` 是否有 [PathBinding]？
 * 5. 每个 `CallExprNode` / `MethodCallExprNode` 是否有目标？
 * 6. 每个 `FieldExprNode` 是否有字段下标，且下标与声明顺序一致？
 * 7. 每个 `StructLitNode` 是否解析到了 `StructSymbol`？
 * 8. 每个 `LetNode` 是否登记了 `LocalSymbol`？
 *
 * Phase 3 负责“局部变量身份”：
 * 9. 每个函数的 `locals` 是否有唯一且连续的 `id` / `slot`？
 * 10. `params` / `selfLocal` 是否都在 `locals` 里？
 * 11. 每个局部（包括路径引用到的局部）是否已经有 slot？
 *
 * Phase 4 负责“常量与布局”：
 * 12. 每个 struct 是否有完整 layout，字段顺序/下标/offset 是否与声明一致？
 * 13. 每个常量是否有声明类型和求值结果，且值类型与声明类型一致？
 *
 * Phase 5 负责“控制流”：
 * 14. 每条语句是否有 stmtDiverges 记录？
 * 15. 每个 loop/while 是否有 LoopInfo，resultType 已定型且具体？
 * 16. 每个 break/continue 是否指向正确的 LoopInfo？裸 break 的载荷是否为 ()？
 *
 * Phase 6 负责“place 与 coercion”：
 * 17. 每个记录的 adjustment 是否 from == expr.type，且 steps 与 planAdjustment 一致？
 * 18. 每个 place 的 root/projection 链是否类型自洽，终点是否等于 expr.type？
 * 19. 字段/下标/解引用表达式是否有 place 信息？
 * 20. 方法 receiver 的 sourceType / targetSelfType / steps 是否自洽？
 *
 * Phase 7 负责“derive 与运行时映射”：
 * 21. 每个带 Clone/Copy 的 struct 是否有 CLONE 方法计划，签名/名字是否正确？
 * 22. 每个带 PartialEq/Eq 的 struct 是否有 PARTIAL_EQ 计划，EQ 是否复用同一符号？
 * 23. 用户 main 的入口符号是否是 `rx$main`？
 *
 * 两个例外：
 * - `CallExprNode.callee` 是“被调者 Path”，不是值位置；它的语义由调用目标表达，
 *   所以不要求 `callee.type`（但 Phase 2 仍要求它有 PathBinding）；
 * - 常量表达式（`ConstNode.value`、数组长度、repeat 长度）由 [ConstEval] 填写类型，
 *   它们仍然要满足“有具体类型”。
 *
 * 只对 accepted program 有意义：reject 在语义阶段就抛错，不会构造 model。
 * 返回问题列表而不是直接抛异常，方便 `--verify-model` 一次报告多处问题。
 * 注意：这里的检查是“语义阶段产物的后置条件”，不是第二次源码类型检查。
 */
object SemanticModelVerifier {

    fun verify(crate: CrateNode, model: SemanticModel): List<String> =
        Checker(model).also { it.checkCrate(crate) }.issues

    private class Checker(private val model: SemanticModel) {
        val issues = mutableListOf<String>()

        // ------------------------------------------------------------------
        // 声明层
        // ------------------------------------------------------------------

        fun checkCrate(crate: CrateNode) {
            crate.items.forEach(::checkItem)
            checkStructInfos()
            checkConstantInfos()
            checkDerivedMethods()
            checkEntryMangling()
        }

        private fun checkItem(item: ItemNode) {
            when (item) {
                is StructNode -> item.fields.forEach { checkTypeRef(it.type) }

                is FnNode -> {
                    for (param in item.params) {
                        if (param is FnParam) checkTypeRef(param.type)
                    }
                    item.returnType?.let(::checkTypeRef)
                    checkExpr(item.body)
                    checkFunctionLocals(item)
                }

                is ConstNode -> {
                    checkTypeRef(item.type)
                    checkExpr(item.value)
                }

                is ImplNode -> {
                    checkTypeRef(item.target)
                    item.items.forEach(::checkItem)
                }

                is UseNode -> Unit
                else -> issue(item.span, "unhandled item ${item::class.simpleName}")
            }
        }

        /** 函数的局部表必须是完整的：id/slot 唯一且连续，self/参数都在 locals 里。 */
        private fun checkFunctionLocals(fn: FnNode) {
            val info = model.functionOrNull(fn)
            if (info == null) {
                issue(fn.span, "function '${fn.name}' has no semantic info")
                return
            }

            val expectedParams = fn.params.count { it is FnParam }
            if (info.params.size != expectedParams) {
                issue(
                    fn.span,
                    "function '${fn.name}' has ${info.params.size} param symbol(s), " +
                        "expected $expectedParams",
                )
            }

            val hasSelf = fn.params.any { it is SelfParam }
            if (hasSelf != (info.selfLocal != null)) {
                issue(fn.span, "function '${fn.name}' self local mismatch")
            }

            val ids = info.locals.map { it.id }
            if (ids.size != ids.toSet().size) {
                issue(fn.span, "function '${fn.name}' has duplicate local ids: $ids")
            }
            if (ids != ids.indices.toList()) {
                issue(fn.span, "function '${fn.name}' local ids are not contiguous: $ids")
            }

            val slots = info.locals.map { it.slot }
            if (slots.any { it < 0 }) {
                issue(fn.span, "function '${fn.name}' has unassigned local slot")
            }
            if (slots.size != slots.toSet().size) {
                issue(fn.span, "function '${fn.name}' has duplicate local slots: $slots")
            }
            if (slots.isNotEmpty() && slots != slots.indices.toList()) {
                issue(fn.span, "function '${fn.name}' local slots are not contiguous: $slots")
            }

            for (param in info.params) {
                if (param !in info.locals) {
                    issue(fn.span, "function '${fn.name}' param '${param.name}' is not in locals")
                }
            }
            info.selfLocal?.let { self ->
                if (self !in info.locals) {
                    issue(fn.span, "function '${fn.name}' self is not in locals")
                }
            }
            if (info.locals.any { it.owner == null }) {
                issue(fn.span, "function '${fn.name}' has local without owner")
            }
        }

        // ------------------------------------------------------------------
        // 常量与布局（Phase 4）
        // ------------------------------------------------------------------

        /** 每个 struct 都要有布局，且布局与声明顺序一致。 */
        private fun checkStructInfos() {
            for (info in model.structs) {
                val span = info.symbol.node.span
                val name = info.symbol.name
                val layout = info.layout
                if (layout == null) {
                    issue(span, "struct '$name' has no layout")
                    continue
                }

                val declared = info.symbol.node.fields
                if (layout.fields.size != declared.size) {
                    issue(
                        span,
                        "struct '$name' layout has ${layout.fields.size} fields, " +
                            "expected ${declared.size}",
                    )
                }
                if (layout.align < 1) {
                    issue(span, "struct '$name' has invalid align ${layout.align}")
                }
                if (layout.size < 0) {
                    issue(span, "struct '$name' has invalid size ${layout.size}")
                }
                if (layout.align > 0 && layout.size % layout.align != 0) {
                    issue(
                        span,
                        "struct '$name' size ${layout.size} is not a multiple of " +
                            "align ${layout.align}",
                    )
                }
                if (info.fieldIndex.size != declared.size) {
                    issue(
                        span,
                        "struct '$name' fieldIndex has ${info.fieldIndex.size} entries, " +
                            "expected ${declared.size}",
                    )
                }
                for ((fieldName, index) in info.fieldIndex) {
                    if (declared.getOrNull(index)?.name != fieldName) {
                        issue(span, "struct '$name' field '$fieldName' has wrong index $index")
                    }
                }

                var previousOffset = 0
                for ((position, field) in layout.fields.withIndex()) {
                    if (field.index != position) {
                        issue(
                            span,
                            "struct '$name' field '${field.name}' index ${field.index}, " +
                                "expected $position",
                        )
                    }
                    val declaration = declared.getOrNull(position)
                    when {
                        declaration == null ->
                            issue(span, "struct '$name' layout has extra field '${field.name}'")
                        declaration.name != field.name ->
                            issue(
                                span,
                                "struct '$name' layout field $position is '${field.name}', " +
                                    "expected '${declaration.name}'",
                            )
                    }
                    if (field.type != info.symbol.fields[field.name]) {
                        issue(
                            span,
                            "struct '$name' field '${field.name}' layout type ${field.type} " +
                                "does not match the field table",
                        )
                    }
                    if (field.offset < previousOffset) {
                        issue(
                            span,
                            "struct '$name' field '${field.name}' offset ${field.offset} " +
                                "overlaps the previous field",
                        )
                    }
                    if (field.offset < 0 || field.offset > layout.size) {
                        issue(
                            span,
                            "struct '$name' field '${field.name}' offset ${field.offset} " +
                                "is outside the struct",
                        )
                    }
                    previousOffset = field.offset
                }
            }
        }

        /** 每个常量都要有声明类型和求值结果，且值类型与声明类型一致。 */
        private fun checkConstantInfos() {
            for (info in model.constants) {
                val span = info.symbol.node.span
                val name = info.symbol.name
                val declared = info.declaredType
                val value = info.value

                if (declared == null) {
                    issue(span, "constant '$name' has no declared type")
                }
                if (value == null) {
                    issue(span, "constant '$name' has no evaluated value")
                }
                if (declared != null && value != null && value.type != declared) {
                    issue(
                        span,
                        "constant '$name' value type ${value.type} does not match " +
                            "declared type $declared",
                    )
                }
                if (model.constValueOrNull(info.symbol) == null) {
                    issue(span, "constant '$name' is missing from constValues")
                }
            }
        }

        // ------------------------------------------------------------------
        // derive 与运行时映射（Phase 7）
        // ------------------------------------------------------------------

        private fun checkDerivedMethods() {
            for (info in model.structs) {
                val symbol = info.symbol
                val derives = symbol.node.derives.toSet()
                val selfType = StructType(symbol.name, symbol.node)

                if (Derive.CLONE in derives || Derive.COPY in derives) {
                    checkDerivedMethod(
                        symbol = symbol,
                        trait = Derive.CLONE,
                        expectedParams = emptyList(),
                        expectedReturn = selfType,
                    )
                }

                if (Derive.PARTIAL_EQ in derives || Derive.EQ in derives) {
                    val partialEq = checkDerivedMethod(
                        symbol = symbol,
                        trait = Derive.PARTIAL_EQ,
                        expectedParams = listOf(RefType(false, selfType)),
                        expectedReturn = BoolType,
                    )

                    if (Derive.EQ in derives) {
                        val eq = checkDerivedMethod(
                            symbol = symbol,
                            trait = Derive.EQ,
                            expectedParams = listOf(RefType(false, selfType)),
                            expectedReturn = BoolType,
                        )
                        if (partialEq != null && eq != null &&
                            partialEq.mangledName != eq.mangledName
                        ) {
                            issue(
                                symbol.node.span,
                                "derived Eq for '${symbol.name}' must reuse the " +
                                    "PartialEq symbol '${partialEq.mangledName}'",
                            )
                        }
                    }
                }
            }
        }

        private fun checkDerivedMethod(
            symbol: StructSymbol,
            trait: Derive,
            expectedParams: List<Type>,
            expectedReturn: Type,
        ): DerivedMethodInfo? {
            val info = model.derivedOf(symbol, trait)
            val span = symbol.node.span
            if (info == null) {
                issue(span, "struct '${symbol.name}' is missing derived ${traitName(trait)} method")
                return null
            }

            if (info.owner !== symbol) {
                issue(span, "derived ${traitName(trait)} has the wrong owner")
            }
            if (info.trait != trait) {
                issue(
                    span,
                    "derived method trait mismatch: recorded ${info.trait}, expected $trait",
                )
            }

            val expectedName = Mangler.derivedMethodName(symbol.name, trait)
            if (info.mangledName != expectedName) {
                issue(
                    span,
                    "derived ${traitName(trait)} has name '${info.mangledName}', " +
                        "expected '$expectedName'",
                )
            }

            val signature = info.signature
            if (signature.selfParam != SHARED_SELF) {
                issue(span, "derived ${traitName(trait)} must take &self")
            }
            if (signature.paramTypes != expectedParams) {
                issue(
                    span,
                    "derived ${traitName(trait)} params ${signature.paramTypes}, " +
                        "expected $expectedParams",
                )
            }
            if (signature.returnType != expectedReturn) {
                issue(
                    span,
                    "derived ${traitName(trait)} returns ${signature.returnType}, " +
                        "expected $expectedReturn",
                )
            }
            return info
        }

        private fun traitName(trait: Derive): String = when (trait) {
            Derive.COPY -> "Copy"
            Derive.CLONE -> "Clone"
            Derive.PARTIAL_EQ -> "PartialEq"
            Derive.EQ -> "Eq"
        }

        private fun checkEntryMangling() {
            val entry = model.entry ?: return
            if (entry.mangledName != Mangler.functionName(null, "main")) {
                issue(
                    entry.node.span,
                    "user main mangled name is '${entry.mangledName}', expected " +
                        "'${Mangler.functionName(null, "main")}'",
                )
            }
        }

        // ------------------------------------------------------------------
        // 语句层
        // ------------------------------------------------------------------

        private fun checkStmt(stmt: StmtNode) {
            if (model.stmtDivergesOrNull(stmt) == null) {
                issue(stmt.span, "statement has no divergence info")
            }

            when (stmt) {
                is LetNode -> {
                    stmt.declaredType?.let(::checkTypeRef)
                    checkExpr(stmt.initializer)
                    val local = model.letBindingOrNull(stmt)
                    if (local == null) {
                        issue(stmt.span, "let binding has no local symbol")
                    } else if (local.slot < 0) {
                        issue(stmt.span, "let local '${local.name}' has no slot")
                    }
                }

                is ExprStmtNode -> checkExpr(stmt.expr)

                else -> issue(stmt.span, "unhandled statement ${stmt::class.simpleName}")
            }
        }

        // ------------------------------------------------------------------
        // 表达式层
        // ------------------------------------------------------------------

        /**
         * [valuePosition] = false 只用于 `CallExprNode.callee`：
         * 被调者 Path 没有值类型，但仍然要检查它携带的泛型实参类型。
         */
        private fun checkExpr(expr: ExprNode, valuePosition: Boolean = true) {
            if (valuePosition) requireConcreteType(expr)
            checkExprAnnotations(expr)

            when (expr) {
                is IntLitNode, is BoolLitNode, is UnitLitNode -> Unit

                is PathExprNode -> {
                    // a::<T>::b 的泛型实参也是真正的 TypeRefNode。
                    expr.segments.forEach { segment ->
                        segment.genericArgs.forEach(::checkTypeRef)
                    }
                    val binding = model.pathBindingOrNull(expr)
                    if (binding == null) {
                        issue(expr.span, "path has no binding")
                    } else if (binding is PathBinding.LocalValue && binding.symbol.slot < 0) {
                        issue(expr.span, "local '${binding.symbol.name}' has no slot")
                    }
                }

                is BlockExprNode -> {
                    expr.statements.forEach(::checkStmt)
                    expr.tail?.let { checkExpr(it) }
                }

                is UnaryExprNode -> checkExpr(expr.operand)
                is ReferenceExprNode -> checkExpr(expr.operand)

                is BinaryExprNode -> {
                    checkExpr(expr.left)
                    checkExpr(expr.right)
                }

                is AssignExprNode -> {
                    checkExpr(expr.target)
                    checkExpr(expr.value)
                }

                is CallExprNode -> {
                    // 被调者不是值位置；调用目标由 callTargets 表达。
                    checkExpr(expr.callee, valuePosition = false)
                    expr.args.forEach { checkExpr(it) }
                    if (model.callTargetOrNull(expr) == null) {
                        issue(expr.span, "call has no target")
                    }
                }

                is MethodCallExprNode -> {
                    checkExpr(expr.receiver)
                    expr.name.genericArgs.forEach(::checkTypeRef)
                    expr.args.forEach { checkExpr(it) }
                    if (model.methodTargetOrNull(expr) == null) {
                        issue(expr.span, "method call has no target")
                    }
                }

                is FieldExprNode -> {
                    checkExpr(expr.receiver)
                    val access = model.fieldAccessOrNull(expr)
                    if (access == null) {
                        issue(expr.span, "field access has no resolved field")
                    } else {
                        val expected = access.owner.fields.keys.indexOf(expr.name)
                        if (expected < 0) {
                            issue(
                                expr.span,
                                "struct '${access.owner.name}' has no field '${expr.name}'",
                            )
                        } else if (expected != access.index) {
                            issue(
                                expr.span,
                                "field '${expr.name}' index mismatch: " +
                                    "recorded ${access.index}, expected $expected",
                            )
                        }
                    }
                }

                is IndexExprNode -> {
                    checkExpr(expr.receiver)
                    checkExpr(expr.index)
                }

                is ContinueExprNode -> {
                    if (model.continueTargetOrNull(expr) == null) {
                        issue(expr.span, "continue has no target loop")
                    }
                }

                is BreakExprNode -> {
                    expr.value?.let { checkExpr(it) }
                    if (model.breakTargetOrNull(expr) == null) {
                        issue(expr.span, "break has no target loop")
                    }
                }

                is ReturnExprNode -> expr.value?.let { checkExpr(it) }

                is CastExprNode -> {
                    checkExpr(expr.expr)
                    checkTypeRef(expr.targetType)
                }

                is LoopExprNode -> {
                    checkExpr(expr.block)
                    checkLoopInfo(expr, LoopKind.LOOP)
                }

                is WhileExprNode -> {
                    checkExpr(expr.condition)
                    checkExpr(expr.block)
                    checkLoopInfo(expr, LoopKind.WHILE)
                }

                is IfExprNode -> {
                    checkExpr(expr.condition)
                    checkExpr(expr.thenblock)
                    expr.elseBranch?.let { checkExpr(it) }
                }

                is ArrayLitNode -> {
                    expr.elements.forEach { checkExpr(it) }
                    expr.repeat?.let { repeat ->
                        checkExpr(repeat.element)
                        checkExpr(repeat.length)   // 常量上下文，ConstEval 已填类型
                    }
                }

                is StructLitNode -> {
                    expr.fields.forEach { checkExpr(it.value) }
                    if (model.structLiteralOrNull(expr) == null) {
                        issue(expr.span, "struct literal has no resolved struct")
                    }
                }

                else -> issue(expr.span, "unhandled expression ${expr::class.simpleName}")
            }
        }

        // ------------------------------------------------------------------
        // place / coercion（Phase 6）
        // ------------------------------------------------------------------

        /** 检查节点上登记的 adjustment / place 是否与 AST 和类型自洽。 */
        private fun checkExprAnnotations(expr: ExprNode) {
            model.adjustmentOf(expr)?.let { checkAdjustment(expr, it) }

            val place = model.placeOf(expr)
            if (place != null) {
                checkPlaceInfo(expr, place)
            } else if (isPlaceExpression(expr)) {
                issue(expr.span, "${expr::class.simpleName} has no place info")
            }

            if (expr is MethodCallExprNode) {
                val target = model.methodTargetOrNull(expr)
                if (target != null) checkMethodAdjustment(expr, target)
            }
        }

        private fun isPlaceExpression(expr: ExprNode): Boolean = when (expr) {
            is FieldExprNode, is IndexExprNode -> true
            is UnaryExprNode -> expr.op == UnOp.DEREF
            else -> false
        }

        private fun checkAdjustment(expr: ExprNode, adjustment: TypeAdjustment) {
            val from = expr.type
            if (from == null) {
                issue(expr.span, "adjustment has no source expression type")
                return
            }
            if (adjustment.from != from) {
                issue(
                    expr.span,
                    "adjustment source ${adjustment.from} does not match expression type $from",
                )
            }
            if (!isConcrete(adjustment.to)) {
                issue(expr.span, "adjustment target is non-concrete: ${adjustment.to}")
            }

            // planAdjustment 是 model 侧调整步骤的唯一权威：它既覆盖普通
            // assignable 引用弱化/Box 收敛，也覆盖 `&T -> T` 的运算符解引用。
            val expected = planAdjustment(adjustment.from, adjustment.to)
            if (expected == null) {
                issue(
                    expr.span,
                    "adjustment ${adjustment.from} -> ${adjustment.to} has no planned steps",
                )
            } else if (adjustment.steps != expected) {
                issue(
                    expr.span,
                    "adjustment steps ${adjustment.steps} do not match expected $expected",
                )
            }
        }

        /**
         * 从 root 开始重走投影链，验证每一步类型都吻合，
         * 且最终类型等于表达式自身的类型。
         */
        private fun checkPlaceInfo(expr: ExprNode, place: PlaceInfo) {
            val exprType = expr.type
            if (exprType == null) {
                issue(expr.span, "place expression has no type")
                return
            }
            if (place.type != exprType) {
                issue(
                    expr.span,
                    "place type ${place.type} does not match expression type $exprType",
                )
            }

            var current: Type = when (val root = place.root) {
                is PlaceRoot.Local -> {
                    if (root.symbol.owner == null) {
                        issue(expr.span, "place root local '${root.symbol.name}' has no owner")
                    }
                    if (root.symbol.slot < 0) {
                        issue(expr.span, "place root local '${root.symbol.name}' has no slot")
                    }
                    root.symbol.type
                }

                is PlaceRoot.Temporary -> {
                    val type = root.expr.type
                    if (type == null) {
                        issue(expr.span, "temporary place root has no type")
                        return
                    }
                    type
                }
            }

            for (projection in place.projections) {
                current = projectPlaceType(current, projection, expr.span) ?: return
            }

            if (current != place.type) {
                issue(
                    expr.span,
                    "place projection ends at $current, recorded ${place.type}",
                )
            }
        }

        private fun projectPlaceType(
            current: Type,
            projection: Projection,
            span: Span,
        ): Type? = when (projection) {
            is Projection.Field -> {
                val struct = current as? StructType
                if (struct == null) {
                    issue(span, "field projection requires a struct, found $current")
                    null
                } else if (struct.name != projection.owner.name) {
                    issue(
                        span,
                        "field projection owner ${projection.owner.name} does not match $current",
                    )
                    null
                } else {
                    val name = projection.owner.fields.keys.elementAtOrNull(projection.index)
                    if (name == null) {
                        issue(
                            span,
                            "field projection index ${projection.index} is out of range " +
                                "for '${projection.owner.name}'",
                        )
                        null
                    } else {
                        projection.owner.fields.getValue(name)
                    }
                }
            }

            Projection.ArrayIndex -> {
                val array = current as? ArrayType
                if (array == null) {
                    issue(span, "array index projection requires an array, found $current")
                    null
                } else {
                    array.element
                }
            }

            Projection.VecIndex -> {
                val vec = current as? VecType
                if (vec == null) {
                    issue(span, "Vec index projection requires Vec, found $current")
                    null
                } else {
                    vec.element
                }
            }

            Projection.DerefRef -> {
                val ref = current as? RefType
                if (ref == null) {
                    issue(span, "deref projection requires a reference, found $current")
                    null
                } else {
                    ref.inner
                }
            }

            Projection.DerefBox -> {
                val box = current as? BoxType
                if (box == null) {
                    issue(span, "Box deref projection requires Box, found $current")
                    null
                } else {
                    box.element
                }
            }
        }

        private fun checkMethodAdjustment(expr: MethodCallExprNode, target: MethodTarget) {
            val adjustment = when (target) {
                is MethodTarget.Inherent -> target.adjustment
                is MethodTarget.DerivedClone -> target.adjustment
                is MethodTarget.Builtin -> target.adjustment
                is MethodTarget.ArrayLen -> target.adjustment
                is MethodTarget.CloneFallback -> target.adjustment
            }

            if (adjustment.sourceType != expr.receiver.type) {
                issue(
                    expr.span,
                    "receiver adjustment source ${adjustment.sourceType} does not match " +
                        "receiver type ${expr.receiver.type}",
                )
            }
            if (!isConcrete(adjustment.targetSelfType)) {
                issue(
                    expr.span,
                    "receiver adjustment target is non-concrete: ${adjustment.targetSelfType}",
                )
            }

            // CloneFallback 没有真实 self 实参，steps 只表示“到达被克隆值”的路径；
            // 其类型本身可能等于 source（共享引用克隆），不做“必须 borrow”的要求。
            if (target is MethodTarget.CloneFallback) return

            val selfParam = when (target) {
                is MethodTarget.Inherent -> target.signature.selfParam
                is MethodTarget.DerivedClone -> target.signature.selfParam
                is MethodTarget.Builtin -> target.signature.selfParam
                is MethodTarget.ArrayLen -> SHARED_SELF
                is MethodTarget.CloneFallback -> null
            }
            val actualSelf = if (selfParam?.byReference == true) {
                RefType(selfParam.mutable, adjustment.targetSelfType)
            } else {
                adjustment.targetSelfType
            }

            if (adjustment.sourceType == actualSelf) {
                val expected = if (selfParam?.byReference == true && selfParam.mutable) {
                    listOf(ReceiverStep.REBORROW_MUT)
                } else {
                    emptyList()
                }
                if (adjustment.steps != expected) {
                    issue(
                        expr.span,
                        "receiver adjustment steps ${adjustment.steps} " +
                            "do not match expected $expected",
                    )
                }
            } else if (adjustment.steps.isEmpty()) {
                issue(expr.span, "receiver adjustment has no deref/borrow steps")
            }
        }

        // ------------------------------------------------------------------
        // 类型层
        // ------------------------------------------------------------------

        /** 循环必须有持久 LoopInfo，且 break 目标/裸 break 载荷自洽。 */
        private fun checkLoopInfo(node: ExprNode, expectedKind: LoopKind) {
            val info = model.loopInfoOrNull(node)
            if (info == null) {
                issue(node.span, "${node::class.simpleName} has no loop info")
                return
            }

            if (info.kind != expectedKind) {
                issue(node.span, "loop kind mismatch: recorded ${info.kind}, expected $expectedKind")
            }

            val result = info.resultType
            if (result == null) {
                issue(node.span, "loop result type is not resolved")
            } else if (!isConcrete(result)) {
                issue(node.span, "loop result type is non-concrete: $result")
            }

            for (breakInfo in info.breaks) {
                if (model.breakTargetOrNull(breakInfo.node) !== info) {
                    issue(breakInfo.node.span, "break is not registered to its own loop")
                }
                if (breakInfo.node.value == null && breakInfo.valueType != UnitType) {
                    issue(
                        breakInfo.node.span,
                        "bare break must carry (), found ${breakInfo.valueType}",
                    )
                }
            }
        }

        private fun checkTypeRef(ref: TypeRefNode) {
            val type = model.typeRefOrNull(ref)
            if (type == null) {
                issue(ref.span, "type reference was not resolved")
            } else if (!isConcrete(type)) {
                issue(ref.span, "type reference resolved to non-concrete type $type")
            }

            when (ref) {
                is UnitTypeNode -> Unit
                is RefTypeNode -> checkTypeRef(ref.inner)

                is ArrayTypeNode -> {
                    checkTypeRef(ref.element)
                    // 数组长度是常量表达式；ConstEval.requireUsize 会写回 type。
                    checkExpr(ref.length)
                }

                is PathTypeNode -> ref.segments.forEach { segment ->
                    segment.genericArgs.forEach(::checkTypeRef)
                }

                else -> issue(ref.span, "unhandled type reference ${ref::class.simpleName}")
            }
        }

        // ------------------------------------------------------------------
        // 工具
        // ------------------------------------------------------------------

        private fun requireConcreteType(expr: ExprNode) {
            val type = expr.type
            if (type == null) {
                issue(expr.span, "${expr::class.simpleName} has no type")
            } else if (!isConcrete(type)) {
                issue(expr.span, "${expr::class.simpleName} has non-concrete type $type")
            }
        }

        /** 具体类型：不能含 [UnknownType]；容器/引用递归检查。 */
        private fun isConcrete(type: Type): Boolean = when (type) {
            UnknownType -> false
            is RefType -> isConcrete(type.inner)
            is ArrayType -> isConcrete(type.element)
            is BoxType -> isConcrete(type.element)
            is VecType -> isConcrete(type.element)
            else -> true   // 整数 / bool / () / ! / struct
        }

        private fun issue(span: Span, message: String) {
            issues += "${span.startLine}:${span.startColumn + 1}: $message"
        }
    }
}
