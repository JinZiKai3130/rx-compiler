package rx.semantic

import rx.ast.*

/**
 * 语义模型调试打印（`rxc --dump-semantic` / `--dump-bindings`）。
 *
 * Phase 9 的交接工具：只读 [SemanticModel] 的公开查询接口，不写任何侧表。
 * 输出按声明顺序稳定排列（struct → function → const → derive），方便与 IR
 * 生成逐项核对；[dumpBindings] 按每个函数体做前序遍历，打印名字解析结果。
 */
class SemanticDumper(private val model: SemanticModel) {

    /** structs / layouts / functions / locals / consts / derive 摘要。 */
    fun dumpModel(): String {
        val out = StringBuilder()

        out.append("[structs]\n")
        for (info in model.structs) {
            val layout = model.layoutOf(info.symbol)
            out.append("struct ").append(info.symbol.name)
                .append(" size=").append(layout.size)
                .append(" align=").append(layout.align)
                .append('\n')
            for (field in layout.fields) {
                out.append("  field[").append(field.index).append("] ")
                    .append(field.name).append(": ").append(field.type)
                    .append(" @").append(field.offset).append('\n')
            }
        }

        out.append("[functions]\n")
        for (fn in model.functions) {
            out.append("fn ").append(fn.mangledName)
                .append(" (").append(displayName(fn.node.name, fn.owner)).append(')')
            fn.signature?.let { out.append(" sig=").append(renderSignature(it)) }
            out.append('\n')
            for (local in fn.locals) {
                val kind = when {
                    local === fn.selfLocal -> "self"
                    local in fn.params -> "param"
                    else -> "let"
                }
                out.append("  local id=").append(local.id)
                    .append(" slot=").append(local.slot)
                    .append(" kind=").append(kind)
                    .append(" name=").append(local.name)
                    .append(" type=").append(local.type)
                    .append(" mutable=").append(local.mutable)
                    .append('\n')
            }
        }

        out.append("[constants]\n")
        for (constant in model.constants) {
            out.append("const ").append(displayName(constant.symbol.name, constant.owner))
                .append(": ").append(constant.declaredType ?: "?")
                .append(" = ").append(renderConstValue(constant.value))
                .append('\n')
        }

        out.append("[derives]\n")
        for (info in model.structs) {
            for (trait in Derive.entries) {
                val plan = model.derivedOf(info.symbol, trait) ?: continue
                out.append("derive ").append(info.symbol.name)
                    .append(' ').append(trait)
                    .append(" -> ").append(plan.mangledName)
                    .append(" sig=").append(renderSignature(plan.signature))
                    .append('\n')
            }
        }

        return out.toString()
    }

    /** 按函数打印 Path / Call / Method / Field 绑定（前序，位置在行尾）。 */
    fun dumpBindings(): String {
        val out = StringBuilder()
        for (fn in model.functions) {
            out.append("fn ").append(fn.mangledName)
                .append(" (").append(displayName(fn.node.name, fn.owner)).append(")\n")
            BindingWalk(out).expr(fn.node.body)
        }
        return out.toString()
    }

    // ===== 摘要渲染 =====

    private fun displayName(name: String, owner: StructSymbol?): String =
        owner?.let { "${it.name}::$name" } ?: name

    private fun renderSignature(signature: FunctionSignature): String {
        val parts = mutableListOf<String>()
        val self = signature.selfParam
        if (self != null) {
            parts += when {
                !self.byReference -> "self"
                self.mutable -> "&mut self"
                else -> "&self"
            }
        }
        for (type in signature.paramTypes) parts += type.toString()
        return "(${parts.joinToString(", ")}) -> ${signature.returnType}"
    }

    private fun renderConstValue(value: ConstValue?): String = when (value) {
        null -> "?"
        is ConstValue.IntValue -> "${value.value}${value.type}"
        is ConstValue.BoolValue -> value.value.toString()
    }

    // ===== 绑定遍历 =====

    private inner class BindingWalk(private val out: StringBuilder) {

        fun expr(node: ExprNode) {
            when (node) {
                is BlockExprNode -> {
                    for (stmt in node.statements) statement(stmt)
                    node.tail?.let(::expr)
                }
                is IntLitNode, is BoolLitNode, is UnitLitNode, is ContinueExprNode -> Unit
                is UnaryExprNode -> expr(node.operand)
                is ReferenceExprNode -> expr(node.operand)
                is PathExprNode -> pathBinding(node)
                is BinaryExprNode -> {
                    expr(node.left)
                    expr(node.right)
                }
                is AssignExprNode -> {
                    expr(node.target)
                    expr(node.value)
                }
                is CallExprNode -> {
                    callTarget(node)
                    expr(node.callee)
                    node.args.forEach(::expr)
                }
                is MethodCallExprNode -> {
                    methodTarget(node)
                    expr(node.receiver)
                    node.args.forEach(::expr)
                }
                is FieldExprNode -> {
                    fieldAccess(node)
                    expr(node.receiver)
                }
                is IndexExprNode -> {
                    expr(node.receiver)
                    expr(node.index)
                }
                is BreakExprNode -> node.value?.let(::expr)
                is ReturnExprNode -> node.value?.let(::expr)
                is CastExprNode -> expr(node.expr)
                is LoopExprNode -> expr(node.block)
                is WhileExprNode -> {
                    expr(node.condition)
                    expr(node.block)
                }
                is IfExprNode -> {
                    expr(node.condition)
                    expr(node.thenblock)
                    node.elseBranch?.let(::expr)
                }
                is ArrayLitNode -> {
                    val repeat = node.repeat
                    if (repeat != null) {
                        expr(repeat.element)
                        expr(repeat.length)
                    } else {
                        node.elements.forEach(::expr)
                    }
                }
                is StructLitNode -> node.fields.forEach { expr(it.value) }
            }
        }

        private fun statement(node: StmtNode) {
            when (node) {
                is LetNode -> expr(node.initializer)
                is ExprStmtNode -> expr(node.expr)
            }
        }

        private fun pathBinding(node: PathExprNode) {
            val binding = model.pathBindingOrNull(node) ?: return
            line(node.span, "path ${renderPath(node)} -> ${renderPathBinding(binding)}")
        }

        private fun callTarget(node: CallExprNode) {
            val target = model.callTargetOrNull(node) ?: return
            val callee = (node.callee as? PathExprNode)?.let(::renderPath) ?: "<expr>"
            line(node.span, "call $callee -> ${renderCallTarget(target)}")
        }

        private fun methodTarget(node: MethodCallExprNode) {
            val target = model.methodTargetOrNull(node) ?: return
            val name = renderSegment(node.name)
            line(node.span, "method $name -> ${renderMethodTarget(target)}")
        }

        private fun fieldAccess(node: FieldExprNode) {
            val access = model.fieldAccessOrNull(node) ?: return
            line(
                node.span,
                "field ${node.name} -> ${access.owner.name}[${access.index}]: ${access.type}",
            )
        }

        private fun line(span: Span, text: String) {
            out.append("  ").append(text)
                .append(" @").append(span.startLine).append(':').append(span.startColumn + 1)
                .append('\n')
        }
    }

    private fun renderPath(node: PathExprNode): String =
        node.segments.joinToString("::") { renderSegment(it) }

    private fun renderSegment(segment: PathSegment): String {
        val args = segment.genericArgs
        if (args.isEmpty()) return segment.name
        val rendered = args.joinToString(", ") { model.typeRefOrNull(it)?.toString() ?: "?" }
        return "${segment.name}::<$rendered>"
    }

    private fun renderPathBinding(binding: PathBinding): String = when (binding) {
        is PathBinding.LocalValue ->
            "local id=${binding.symbol.id} slot=${binding.symbol.slot} type=${binding.symbol.type}"
        is PathBinding.GlobalConstant -> "const ${binding.symbol.name}"
        is PathBinding.GlobalFunction ->
            "fn ${Mangler.functionName(null, binding.symbol.name)}"
        is PathBinding.BuiltinFunction -> "builtin fn ${binding.symbol.name}"
        is PathBinding.AssociatedValue -> "associated ${binding.owner.name}::${binding.symbol.name}"
        is PathBinding.DerivedClone -> "derive clone ${binding.owner.name}"
        is PathBinding.BuiltinContainer ->
            "container ${renderContainer(binding.kind, binding.element)}::${binding.item}"
    }

    private fun renderCallTarget(target: CallTarget): String = when (target) {
        is CallTarget.UserFunction ->
            "fn ${Mangler.functionName(null, target.symbol.name)} sig=${renderSignature(target.signature)}"
        is CallTarget.BuiltinFunction -> "builtin ${target.symbol.name}"
        is CallTarget.AssociatedFunction ->
            "${target.owner.name}::${target.symbol.name} " +
                "explicitSelf=${target.explicitSelf} sig=${renderSignature(target.signature)}"
        is CallTarget.BuiltinContainer ->
            "${target.containerType}::${target.method} " +
                "explicitSelf=${target.explicitSelf} sig=${renderSignature(target.signature)}"
        is CallTarget.DerivedClone ->
            "derive clone ${target.owner.name} sig=${renderSignature(target.signature)}"
    }

    private fun renderMethodTarget(target: MethodTarget): String = when (target) {
        is MethodTarget.Inherent ->
            "${target.owner.name}::${target.symbol.name} " +
                "sig=${renderSignature(target.signature)} ${renderAdjustment(target.adjustment)}"
        is MethodTarget.DerivedClone ->
            "derive clone ${target.owner.name} " +
                "sig=${renderSignature(target.signature)} ${renderAdjustment(target.adjustment)}"
        is MethodTarget.Builtin ->
            "${target.containerType}::${target.method} " +
                "sig=${renderSignature(target.signature)} ${renderAdjustment(target.adjustment)}"
        is MethodTarget.ArrayLen ->
            "array len ${renderAdjustment(target.adjustment)}"
        is MethodTarget.CloneFallback ->
            "clone fallback ${target.receiverType} " +
                "sig=${renderSignature(target.signature)} ${renderAdjustment(target.adjustment)}"
    }

    private fun renderAdjustment(adjustment: ReceiverAdjustment): String {
        val steps = if (adjustment.steps.isEmpty()) {
            "[]"
        } else {
            adjustment.steps.joinToString(", ", "[", "]") { it.name }
        }
        return "adjust=${adjustment.sourceType}->${adjustment.targetSelfType} steps=$steps"
    }

    private fun renderContainer(kind: BuiltinTypeKind, element: Type?): String {
        val name = when (kind) {
            BuiltinTypeKind.BOX -> "Box"
            BuiltinTypeKind.VEC -> "Vec"
            else -> kind.name.lowercase()
        }
        return "$name<${element ?: "?"}>"
    }
}
