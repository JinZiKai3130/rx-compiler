package rx.lower

import rx.ast.*
import rx.ir.*
import rx.semantic.*

private const val FMT_INT = "rx\$fmt\$int"
private const val FMT_INTLN = "rx\$fmt\$intln"
private val PTR = RefType(false, UnitType)

/** 聚合返回值的隐藏参数名（`ptr %sret`）。 */
private const val SRET = "sret"

/** Phase 1a：标量表达式、局部变量和内建输出。 */
class IrLowering(private val model: SemanticModel) {

    fun lower(): IrModule {
        val module = IrModule()
        module.typeDefs += structTypeDefs()
        module.globals += IrGlobalString(FMT_INT, RuntimeNames.PRINT_I32_FORMAT)
        module.globals += IrGlobalString(FMT_INTLN, RuntimeNames.PRINTLN_I32_FORMAT)
        module.declarations += IrFunction(
            RuntimeNames.PRINTF,
            I32Type,
            listOf(IrParam("", PTR)),
            isDefinition = false,
            vararg = true,
        )
        module.declarations += IrFunction(
            RuntimeNames.SCANF,
            I32Type,
            listOf(IrParam("", PTR)),
            isDefinition = false,
            vararg = true,
        )
        // Box::new 用：REIMU libc 的 malloc(size)，RV32 上 size_t = i32。
        module.declarations += IrFunction(
            RuntimeNames.MALLOC,
            PTR,
            listOf(IrParam("", I32Type)),
            isDefinition = false,
        )
        // Vec.push 增长用：realloc(null, n) 等于 malloc；增长时自动复制旧内容。
        module.declarations += IrFunction(
            RuntimeNames.REALLOC,
            PTR,
            listOf(IrParam("", PTR), IrParam("", I32Type)),
            isDefinition = false,
        )
        // Vec.remove 移位用：memmove 处理重叠区域（dst 在 src 前面）。
        module.declarations += IrFunction(
            RuntimeNames.MEMMOVE,
            null,
            listOf(IrParam("", PTR), IrParam("", PTR), IrParam("", I32Type)),
            isDefinition = false,
        )
        // Vec 元素可以位拷贝时（Copy 元素）clone 用 memcpy。
        module.declarations += IrFunction(
            RuntimeNames.MEMCPY,
            PTR,
            listOf(IrParam("", PTR), IrParam("", PTR), IrParam("", I32Type)),
            isDefinition = false,
        )

        // Vec 的 push 按元素类型单态化，生成一次、调用多处（名字 → 函数）。
        val helpers = mutableMapOf<String, IrFunction>()
        for (info in model.functions) module.definitions += ScalarLowering(model, info, helpers).lower()
        module.definitions += helpers.values
        module.definitions += mainWrapper()
        return module
    }

    /**
     * 命名类型输出：先发 `%rx$Vec$T = type { ptr, i32, i32 }`（Vec 头部，
     * 元素类型只影响名字，不影响字段），再发结构体。结构体只输出字段都能
     * 直接打印的类型；依赖别的结构体时等被依赖者先输出（每轮至少能多输出一个）。
     */
    private fun structTypeDefs(): List<IrTypeDef> {
        val defs = mutableListOf<IrTypeDef>()
        // 收集所有用到的 VecType（含嵌套 Box/数组/Vec），按元素类型单态化。
        val vecs = linkedSetOf<VecType>()
        for (info in model.functions) {
            info.signature?.let { signature ->
                signature.paramTypes.forEach { collectVecTypes(it, vecs) }
                collectVecTypes(signature.returnType, vecs)
            }
            info.locals.forEach { collectVecTypes(it.type, vecs) }
        }
        for (info in model.structs) {
            info.layout?.fields?.forEach { collectVecTypes(it.type, vecs) }
        }
        // 这里重新全部重新放在defs中
        for (vec in vecs) defs += IrTypeDef("Vec$" + typeName(vec.element), listOf(PTR, I32Type, I32Type))

        var changed = true
        while (changed) {
            changed = false
            for (info in model.structs) {
                if (defs.any { it.name == info.symbol.name }) continue
                val layout = info.layout ?: continue
                if (!layout.fields.all { printable(it.type, defs) }) continue
                defs += IrTypeDef(info.symbol.name, layout.fields.map { it.type })
                changed = true
            }
        }
        return defs
    }

    /** 递归收集 VecType：元素或包在数组/Box/引用里的也要收集。 */
    private fun collectVecTypes(type: Type, out: MutableSet<VecType>) {
        when (type) {
            is VecType -> {
                out += type
                collectVecTypes(type.element, out)
            }
            is ArrayType -> collectVecTypes(type.element, out)
            is BoxType -> collectVecTypes(type.element, out)
            is RefType -> collectVecTypes(type.inner, out)
            else -> {}
        }
    }

    private fun printable(type: Type, defs: List<IrTypeDef>): Boolean = when (type) {
        is IntegerType, BoolType, is RefType, is BoxType -> true
        is VecType -> defs.any { it.name == "Vec$" + typeName(type.element) }
        is ArrayType -> printable(type.element, defs)
        is StructType -> defs.any { it.name == type.name }
        else -> false
    }

    private fun mainWrapper(): IrFunction {
        val fn = IrFunction(name = "main", returnType = I32Type)
        val builder = IrBuilder(fn)
        builder.call(IrGlobalRef("rx\$main"), emptyList(), UnitType)
        builder.ret(IrIntConst(0))
        return fn
    }
}

private class ScalarLowering(
    private val model: SemanticModel,
    private val info: FunctionInfo,
    private val helpers: MutableMap<String, IrFunction>, // 单态化辅助函数（Vec.push），全模块共享
) {
    private val signature = info.signature!!

    // 方法的 self 是第 0 个参数（语义把它放在 locals 最前面）；关联函数没有 self。
    private val allParams = listOfNotNull(info.selfLocal) + info.params

    // 聚合返回值不靠寄存器传：函数多一个最后的 ptr 参数，把值写进调用方给的槽。
    private val sretType = signature.returnType.takeIf { isAggregate(it) }
    private val fn = IrFunction(
        info.mangledName,
        if (sretType != null) null else signature.returnType.takeUnless { it == UnitType },
        // 这里先确定参数是否有聚合类，如果有聚合类，直接传地址，其它非聚合类类型传本身；
        // 然后确定返回值是否是聚合类，如是聚合类，则多加一个参数，用于传回返回值
        allParams.mapIndexed { i, param -> IrParam("p$i", if (isAggregate(param.type)) PTR else param.type) } +
            listOfNotNull(sretType?.let { IrParam(SRET, PTR) }),
    )
    private val builder = IrBuilder(fn)
    // 变量的“存储”：标量是 alloca 的槽；聚合形参直接用调用方传进来的 ptr。
    private val slots = HashMap<LocalSymbol, IrValue>()
    private val loops = ArrayDeque<LoopContext>()

    /** 循环栈项：把语义的 LoopInfo 映射到 lowering 期间才知道的 IR 标签。 */
    private class LoopContext(
        val info: LoopInfo,
        val continueTarget: String,
        val breakTarget: String,
        val slot: IrTemp?, // loop 的结果槽；while 没有
    ) {
        var broken = false // 本循环是否 lowering 过 break（决定 end 块有无前驱）
    }

    fun lower(): IrFunction {
        for (param in info.params) {
            if (param.type == UnitType) throw IrUnsupported("parameter '${param.name}': unit parameters are not implemented yet")
        }
        // 聚合形参（含按值 self）在 IR 里是 ptr：调用方已经复制好，参数指针直接当存储，
        // 所以既不开新槽、也不做 store。
        val aggregateParams = allParams.filter { isAggregate(it.type) }.toSet()
        for (local in info.locals) { // 先把需要复制到栈上的局部变量拿出来，进行alloca
            if (local.type == UnitType || local.type == NeverType) continue
            if (!isStorable(local.type)) throw IrUnsupported("local '${local.name}': type ${local.type} is not supported yet")
            if (local in aggregateParams) continue
            slots[local] = builder.alloca(local.type, alignOf(local.type))
        }
        // 标量形参从 SSA 值搬进栈槽；聚合形参的 ptr 本身就是存储。
        allParams.forEachIndexed { i, param ->
            val ref = IrParamRef("p$i", if (isAggregate(param.type)) PTR else param.type)
            if (isAggregate(param.type)) slots[param] = ref
            else builder.store(param.type, ref, slots.getValue(param))
        }

        val tail = block(info.node.body)
        // 函数体本身也是一个 coercion 站点（BodyChecker 在 body 节点上记了 adjustment）
        val tailValue = tail?.let { applyAdjustment(info.node.body, it) }
        // 这里是function的尾表达式(return)，如果是返回值为聚合类型，那么就进行srecType write，直接写进地址去，否则就按照正常的操作
        if (builder.current.terminator == null) {
            when {
                sretType != null -> {
                    writeValue(sretType, tailValue ?: throw IrUnsupported("missing return value"), IrParamRef(SRET, PTR))
                    builder.ret()
                }
                signature.returnType == UnitType -> builder.ret()
                else -> builder.ret(tailValue!!)
            }
        }
        return fn
    }

    private fun lowerStmt(stmt: StmtNode) {
        when (stmt) {
            is LetNode -> {
                val symbol = model.localOf(stmt)
                val value = lowerChecked(stmt.initializer)
                if (value != null) writeValue(symbol.type, value, slots.getValue(symbol))
            }
            is ExprStmtNode -> lowerScalar(stmt.expr)
            else -> throw IrUnsupported("statement ${stmt::class.simpleName} is not implemented yet")
        }
    }

    /** 块表达式：逐条 lower 语句直到块被终结，再 lower 尾表达式作为块的值。 */
    private fun block(expr: BlockExprNode): IrValue? {
        for (stmt in expr.statements) {
            if (builder.current.terminator != null) break // 不可达部分直接丢掉
            lowerStmt(stmt)
        }
        return if (builder.current.terminator != null) null else expr.tail?.let { lowerScalar(it) }
    }

    /** `if`：条件分叉 + 分支值写结果槽 + merge 处 load；不用 phi。 */
    private fun lowerIf(expr: IfExprNode): IrValue? {
        val cond = lowerScalar(expr.condition) ?: throw IrUnsupported("unit if condition")
        if (builder.current.terminator != null) return null // 条件发散，整个 if 不存在

        val type = model.typeOf(expr)
        val slot = if (type == UnitType || type == NeverType) null else builder.alloca(type, alignOf(type))
        val thenBlock = builder.createBlock("then")
        val elseBlock = expr.elseBranch?.let { builder.createBlock("else") }
        val mergeBlock = builder.createBlock("merge")
        builder.condBr(cond, thenBlock.label, elseBlock?.label ?: mergeBlock.label)

        var reachesMerge = false
        builder.switchTo(thenBlock)
        val thenValue = block(expr.thenblock)
        if (builder.current.terminator == null) {
            // 分支值也是 coercion 站点（if-LUB 的 adjustment 记在分支节点上）
            if (slot != null) writeValue(type, applyAdjustment(expr.thenblock, thenValue!!), slot)
            builder.br(mergeBlock.label)
            reachesMerge = true
        }

        val elseBranch = expr.elseBranch
        if (elseBranch != null) {
            builder.switchTo(elseBlock!!)
            val elseValue = if (elseBranch is BlockExprNode) block(elseBranch) else lowerScalar(elseBranch)
            if (builder.current.terminator == null) {
                if (slot != null) writeValue(type, applyAdjustment(elseBranch, elseValue!!), slot)
                builder.br(mergeBlock.label)
                reachesMerge = true
            }
        } else {
            reachesMerge = true // 没有 else 时 false 边直达 merge
        }

        builder.switchTo(mergeBlock)
        if (!reachesMerge) {
            builder.unreachable() // 两个分支都发散：merge 无前驱，补上终结指令
            return null
        }
        return slot?.let { readValue(type, it) }
    }

    /** `while` 恒为 `()`：cond / body / end 三块，body 末尾跳回 cond（回边）。 */
    private fun lowerWhile(expr: WhileExprNode): IrValue? {
        val condBlock = builder.createBlock("while.cond")
        val bodyBlock = builder.createBlock("while.body")
        val endBlock = builder.createBlock("while.end")
        builder.br(condBlock.label) // 先无条件跳转到cond的地方

        builder.switchTo(condBlock)
        val cond = lowerScalar(expr.condition) ?: throw IrUnsupported("unit while condition")
        val condOk = builder.current.terminator == null
        // 如果说没有人接控制流（break continue等），就必须回到cond
        // 这里是因为terminator前面可能会有问题
        if (condOk) builder.condBr(cond, bodyBlock.label, endBlock.label)

        builder.switchTo(bodyBlock)
        if (condOk) {
            val ctx = LoopContext(model.loopOf(expr), condBlock.label, endBlock.label, null)
            loops.addLast(ctx)
            block(expr.block)
            loops.removeLast()
            if (builder.current.terminator == null) builder.br(condBlock.label)
        } else {
            builder.unreachable() // 条件发散：循环体永远到不了
        }

        builder.switchTo(endBlock)
        return null
    }

    /** `loop`：body / end 两块，body 末尾无条件跳回自己；`break v` 先把值写结果槽。 */
    private fun lowerLoop(expr: LoopExprNode): IrValue? {
        val info = model.loopOf(expr)
        val type = info.resultType!!
        val slot = if (type == UnitType || type == NeverType) null else builder.alloca(type, alignOf(type))
        val bodyBlock = builder.createBlock("loop.body")
        val endBlock = builder.createBlock("loop.end")
        val ctx = LoopContext(info, bodyBlock.label, endBlock.label, slot)
        builder.br(bodyBlock.label)

        builder.switchTo(bodyBlock)
        loops.addLast(ctx)
        block(expr.block)
        loops.removeLast()
        if (builder.current.terminator == null) builder.br(bodyBlock.label) // 无限循环回边

        builder.switchTo(endBlock)
        if (!ctx.broken) { // 没有任何 break：loop 发散
            builder.unreachable()
            return null
        }
        return slot?.let { readValue(type, it) }
    }

    private fun lowerBreak(expr: BreakExprNode): IrValue? {
        val ctx = loops.last { it.info === model.breakTargetOf(expr) }
        val value = expr.value?.let { lowerChecked(it) } // 将break的取出来（按 LUB 类型调整）
        if (builder.current.terminator != null) return null

        // 将break的值直接存进slot
        if (value != null) writeValue(ctx.info.resultType!!, value, ctx.slot!!)
        builder.br(ctx.breakTarget)
        ctx.broken = true
        return null
    }

    private fun lowerContinue(expr: ContinueExprNode): IrValue? {
        val ctx = loops.last { it.info === model.continueTargetOf(expr) }
        builder.br(ctx.continueTarget)
        return null
    }

    private fun lowerScalar(expr: ExprNode): IrValue? = when (expr) {
        is IntLitNode -> IrIntConst(expr.value.toInt())
        is BoolLitNode -> IrBoolConst(expr.value)
        is UnitLitNode -> null
        is PathExprNode -> path(expr)
        is FieldExprNode -> field(expr)
        is IndexExprNode -> indexValue(expr)
        is StructLitNode -> structLit(expr)
        is ArrayLitNode -> arrayLit(expr)
        is MethodCallExprNode -> methodCall(expr)
        is UnaryExprNode -> unary(expr)
        is ReferenceExprNode -> reference(expr)
        is BinaryExprNode -> binary(expr)
        is CastExprNode -> cast(expr)
        is CallExprNode -> call(expr)
        is IfExprNode -> lowerIf(expr)
        is WhileExprNode -> lowerWhile(expr)
        is LoopExprNode -> lowerLoop(expr)
        is BreakExprNode -> lowerBreak(expr)
        is ContinueExprNode -> lowerContinue(expr)
        is BlockExprNode -> block(expr)
        is AssignExprNode -> assign(expr)
        is ReturnExprNode -> ret(expr)
        else -> throw IrUnsupported("expression ${expr::class.simpleName} is not implemented yet")
    }

    /** `return` 是终结指令：发完 `ret`（聚合返回先写进 sret），当前块就结束了。 */
    private fun ret(expr: ReturnExprNode): IrValue? {
        val value = expr.value?.let { lowerChecked(it) }
        if (builder.current.terminator != null) return null
        if (sretType != null) {
            writeValue(sretType, value ?: throw IrUnsupported("missing return value"), IrParamRef(SRET, PTR))
            builder.ret() // 直接返回void
        } else if (value == null) {
            builder.ret()
        } else {
            builder.ret(value)
        }
        return null
    }

    private fun path(expr: PathExprNode): IrValue? = when (val binding = model.bindingOf(expr)) {
        is PathBinding.LocalValue -> {
            val type = binding.symbol.type
            if (type == UnitType) null else readValue(type, slots.getValue(binding.symbol))
        }
        is PathBinding.GlobalConstant -> constant(binding.symbol)
        // `Self::N` / `S::N`：关联常量的符号里带 owner，但值一样在侧表里。
        is PathBinding.AssociatedValue -> when (val symbol = binding.symbol) {
            is ConstantSymbol -> constant(symbol)
            else -> throw IrUnsupported("associated value ${symbol::class.simpleName} is not implemented yet")
        }
        else -> throw IrUnsupported("path ${binding::class.simpleName} is not implemented yet")
    }

    private fun constant(symbol: ConstantSymbol): IrValue = when (val value = model.constValue(symbol)) {
        is ConstValue.IntValue -> IrIntConst(value.value.toInt(), value.type)
        is ConstValue.BoolValue -> IrBoolConst(value.value)
    }

    /** `s.x`：字段是 place，先算地址；标量字段 load，结构体字段返回地址。 */
    private fun field(expr: FieldExprNode): IrValue? {
        val address = lowerPlace(expr) ?: return null
        return readValue(model.typeOf(expr), address)
    }

    /** `a[i]` 当右值：先算元素地址，再读（标量 load；数组元素这类聚合返回地址）。 */
    private fun indexValue(expr: IndexExprNode): IrValue? {
        val address = lowerPlace(expr) ?: return null
        return readValue(model.typeOf(expr), address)
    }

    /** 结构体字面量：开一块 `%rx$S` 槽，按源码顺序求值、按声明顺序写字段，返回槽地址。 */
    private fun structLit(expr: StructLitNode): IrValue? {
        val symbol = model.structOf(expr)
        val type = model.typeOf(expr) as StructType
        val layout = model.layoutOf(symbol)
        val index = model.structInfoOf(symbol).fieldIndex
        val slot = builder.alloca(type, layout.align) // 开一个大小为align区域
        for (field in expr.fields) {
            val value = lowerChecked(field.value) ?: throw IrUnsupported("unit value in struct literal")
            if (builder.current.terminator != null) return null
            val i = index.getValue(field.name)
            // 写每一个field当中的值，进行store
            writeValue(layout.fields[i].type, value, builder.fieldPtr(type, slot, i, layout.fields[i].type))
        }
        return slot
    }

    /**
     * 数组字面量：开一块 `[N x T]` 槽逐元素写入，返回槽地址（数组和结构体一样按「指针即值」）。
     *   `[a, b, c]` → 从左到右求值，按下标写入；
     *   `[x; N]`    → x 只求值一次，同一个值重复写 N 份（元素是聚合时每次整块复制）。
     */
    private fun arrayLit(expr: ArrayLitNode): IrValue? {
        val type = model.typeOf(expr) as ArrayType
        val slot = builder.alloca(type, alignOf(type))
        val repeat = expr.repeat
        if (repeat != null) { // 是repeat模式
            val value = lowerChecked(repeat.element) ?: throw IrUnsupported("unit value in array literal")
            if (builder.current.terminator != null) return null // 元素表达式发散
            for (i in 0 until type.length) {
                writeValue(type.element, value, builder.indexPtr(type, slot, IrIntConst(i.toInt())))
            }
            return slot
        }
        // 非repeat模式
        for ((i, element) in expr.elements.withIndex()) {
            val value = lowerChecked(element) ?: throw IrUnsupported("unit value in array literal")
            if (builder.current.terminator != null) return null
            writeValue(type.element, value, builder.indexPtr(type, slot, IrIntConst(i)))
        }
        return slot
    }

    private fun unary(expr: UnaryExprNode): IrValue? {
        // `*p` 当右值用：先用 place 算出它指向的地址，再 load 出被指的值。
        // 如果同一个 `*p` 出现在赋值左边，就不会走这里，而是 assign 直接拿地址。
        if (expr.op == UnOp.DEREF) {
            val address = lowerPlace(expr)
            if (builder.current.terminator != null) return null // 地址里的临时值发散
            return readValue(model.typeOf(expr), address!!)
        }
        val value = lowerChecked(expr.operand)
        if (builder.current.terminator != null) return null // 操作数发散（如 `-(return 1)`）
        if (value == null) throw IrUnsupported("unit operand in unary expression")
        // `-&x` / `!&x`：语义记了 DEREF_REF，上面 lowerChecked 已经执行完了。
        val type = useType(expr.operand)
        return when (expr.op) {
            UnOp.NEG -> builder.binary("sub", type, IrIntConst(0), value)
            UnOp.NOT -> if (type == BoolType) builder.binary("xor", type, value, IrBoolConst(true))
            else builder.binary("xor", type, value, IrIntConst(-1))
            UnOp.DEREF -> error("handled above")
        }
    }

    private fun binary(expr: BinaryExprNode): IrValue? = when (expr.op) {
        BinOp.AND, BinOp.OR -> logical(expr)
        // 相等/排序不做 adjustment：引用比的是被指对象，单独走 comparison()
        BinOp.EQ, BinOp.NE, BinOp.LT, BinOp.LE, BinOp.GT, BinOp.GE -> comparison(expr)
        else -> {
            // 算术/位运算/移位：语义给引用操作数记了 DEREF_REF，照着执行
            val left = lowerChecked(expr.left) ?: throw IrUnsupported("unit operand in binary expression")
            if (builder.current.terminator != null) return null // 左侧发散
            val right = lowerChecked(expr.right) ?: throw IrUnsupported("unit operand in binary expression")
            if (builder.current.terminator != null) return null // 右侧发散
            binaryOp(expr.op, useType(expr.left), left, right)
        }
    }

    /**
     * 相等/排序的引用规则：语义在这里**不**记 adjustment（`&a < &mut b` 直接比较被指值），
     * 但 IR 必须真的解引用：`&a` → load i32；`&&a` → load ptr 再 load i32。
     * 标量用 icmp；聚合（struct/数组/Vec/Box）走 emitEq 的结构相等。
     */
    private fun comparison(expr: BinaryExprNode): IrValue? {
        val left = lowerScalar(expr.left) ?: throw IrUnsupported("unit operand in comparison")
        if (builder.current.terminator != null) return null
        val right = lowerScalar(expr.right) ?: throw IrUnsupported("unit operand in comparison")
        if (builder.current.terminator != null) return null
        val (leftValue, type) = derefForCompare(left, model.typeOf(expr.left))
        val (rightValue, _) = derefForCompare(right, model.typeOf(expr.right))
        if (isScalar(type)) return binaryOp(expr.op, type, leftValue, rightValue)
        if (expr.op != BinOp.EQ && expr.op != BinOp.NE) throw IrUnsupported("ordering on aggregate $type")
        // 聚合只可能是 == / !=；!= 把相等结果翻转一下。
        val equal = emitEq(type, leftValue, rightValue)
        return if (expr.op == BinOp.EQ) equal
        else builder.binary("xor", BoolType, equal, IrBoolConst(true))
    }

    /** 逐层 load 掉引用，返回真正参与比较的值和它的类型。 */
    private fun derefForCompare(value: IrValue, type: Type): Pair<IrValue, Type> {
        var currentValue = value
        var currentType = type
        while (currentType is RefType) {
            val inner = currentType.inner
            currentValue = builder.load(inner, currentValue) // 存储里放的是 inner，不是引用本身
            currentType = inner
        }
        return currentValue to currentType
    }

    /**
     * 结构相等（`==` 的聚合版）：
     *   struct → 调用生成的 `rx$Eq$S(ptr, ptr) -> i1`（递归类型靠函数调用终止）；
     *   Box → 比内容；数组 → 逐元素 `and`；Vec → 先比 len 再循环；标量 → `icmp eq`。
     */
    private fun emitEq(type: Type, left: IrValue, right: IrValue, hb: IrBuilder = builder): IrValue = when (type) {
        is RefType -> eqAt(type.inner, left, right, hb) // 引用比被指对象
        is BoxType -> eqAt(type.element, left, right, hb) // Box 比盒中内容
        is StructType -> hb.call(
            IrGlobalRef(structEqHelper(type).name), listOf(left, right), BoolType,
        )!!
        is ArrayType -> {
            var result: IrValue = IrBoolConst(true)
            for (i in 0 until type.length) {
                val index = IrIntConst(i.toInt())
                result = hb.binary(
                    "and", BoolType, result,
                    eqAt(type.element, hb.indexPtr(type, left, index), hb.indexPtr(type, right, index), hb),
                )
            }
            result
        }
        is VecType -> emitEqVec(type, left, right, hb)
        else -> hb.binary("icmp", type, left, right, listOf("eq")) // 整数 / bool
    }

    /** 从两个「存储地址」出发比较：标量先 load，聚合直接用地址（load 必须发到 hb 上）。 */
    private fun eqAt(type: Type, leftAddress: IrValue, rightAddress: IrValue, hb: IrBuilder = builder): IrValue =
        emitEq(
            type,
            if (isAggregate(type)) leftAddress else hb.load(type, leftAddress),
            if (isAggregate(type)) rightAddress else hb.load(type, rightAddress),
            hb,
        )

    /** 生成 `rx$Eq$S(ptr %a, ptr %b) -> i1`：逐字段 and。先注册再生成体，递归时直接复用。 */
    private fun structEqHelper(type: StructType): IrFunction {
        val name = "rx\$Eq\$${type.name}"
        helpers[name]?.let { return it }
        val fn = IrFunction(name, BoolType, listOf(IrParam("p0", PTR), IrParam("p1", PTR)))
        helpers[name] = fn
        val hb = IrBuilder(fn)
        val left = IrParamRef("p0", PTR)
        val right = IrParamRef("p1", PTR)
        val layout = model.structs.first { it.symbol.name == type.name }.layout!!
        var result: IrValue = IrBoolConst(true)
        for (field in layout.fields) {
            result = hb.binary(
                "and", BoolType, result,
                eqAt(
                    field.type,
                    hb.fieldPtr(type, left, field.index, field.type),
                    hb.fieldPtr(type, right, field.index, field.type),
                    hb,
                ),
            )
        }
        hb.ret(result)
        return fn
    }

    /** Vec 相等：先比 len，再循环逐元素比较（用 ok 槽累加，不用 phi）。 */
    private fun emitEqVec(vec: VecType, left: IrValue, right: IrValue, hb: IrBuilder = builder): IrValue {
        val lenA = hb.load(I32Type, hb.vecFieldPtr(vec, left, 1, I32Type))
        val lenB = hb.load(I32Type, hb.vecFieldPtr(vec, right, 1, I32Type))
        val sameLen = hb.binary("icmp", I32Type, lenA, lenB, listOf("eq"))
        val okSlot = hb.alloca(BoolType, 1)
        hb.store(BoolType, IrBoolConst(true), okSlot)
        val iSlot = hb.alloca(I32Type, 4)
        hb.store(I32Type, IrIntConst(0), iSlot)
        val leftData = hb.load(PTR, hb.vecFieldPtr(vec, left, 0, PTR))
        val rightData = hb.load(PTR, hb.vecFieldPtr(vec, right, 0, PTR))
        val cond = hb.createBlock("eq.cond")
        val body = hb.createBlock("eq.body")
        val end = hb.createBlock("eq.end")
        hb.br(cond.label)

        hb.switchTo(cond)
        val i = hb.load(I32Type, iSlot)
        val more = hb.binary("icmp", I32Type, i, lenA, listOf("slt"))
        hb.condBr(more, body.label, end.label)

        hb.switchTo(body)
        val equal = eqAt(
            vec.element,
            hb.elemPtr(vec.element, leftData, i),
            hb.elemPtr(vec.element, rightData, i),
            hb,
        )
        val ok = hb.load(BoolType, okSlot)
        hb.store(BoolType, hb.binary("and", BoolType, ok, equal), okSlot)
        hb.store(I32Type, hb.binary("add", I32Type, i, IrIntConst(1)), iSlot)
        hb.br(cond.label)

        hb.switchTo(end)
        return hb.binary("and", BoolType, sameLen, hb.load(BoolType, okSlot))
    }

    /** `&&`/`||`：短路 = 控制流。分支前先 store 短路答案，右侧求值完再覆盖。 */
    private fun logical(expr: BinaryExprNode): IrValue? {
        val isAnd = expr.op == BinOp.AND
        val left = lowerScalar(expr.left) ?: throw IrUnsupported("unit operand in '&&'/'||'")
        if (builder.current.terminator != null) return null // 左侧发散，整个表达式不存在

        val slot = builder.alloca(BoolType, 1)
        builder.store(BoolType, IrBoolConst(!isAnd), slot) // && 的短路答案是 false，|| 是 true
        val rhsBlock = builder.createBlock("logic.rhs")
        val mergeBlock = builder.createBlock("logic.merge")
        if (isAnd) builder.condBr(left, rhsBlock.label, mergeBlock.label) // 如果说左侧对，就要算rhs，否则就直接跳转mergeBlock（短路）
        else builder.condBr(left, mergeBlock.label, rhsBlock.label)

        builder.switchTo(rhsBlock)
        val right = lowerScalar(expr.right) ?: throw IrUnsupported("unit operand in '&&'/'||'")
        if (builder.current.terminator == null) {
            builder.store(BoolType, right, slot)
            builder.br(mergeBlock.label)
        }

        builder.switchTo(mergeBlock) // 短路边始终存在，merge 一定可达
        return builder.load(BoolType, slot)
    }

    /** 二元运算指令发射；普通二元表达式与复合赋值共用。 */
    private fun binaryOp(op: BinOp, type: Type, left: IrValue, right: IrValue): IrValue {
        return when (op) {
            BinOp.ADD -> builder.binary("add", type, left, right)
            BinOp.SUB -> builder.binary("sub", type, left, right)
            BinOp.MUL -> builder.binary("mul", type, left, right)
            BinOp.DIV -> builder.binary(if (signed(type)) "sdiv" else "udiv", type, left, right)
            BinOp.MOD -> builder.binary(if (signed(type)) "srem" else "urem", type, left, right)
            BinOp.SHL -> builder.binary("shl", type, left, mask(right, type))
            BinOp.SHR -> builder.binary(if (signed(type)) "ashr" else "lshr", type, left, mask(right, type))
            BinOp.BIT_AND -> builder.binary("and", type, left, right)
            BinOp.BIT_OR -> builder.binary("or", type, left, right)
            BinOp.BIT_XOR -> builder.binary("xor", type, left, right)
            BinOp.EQ -> builder.binary("icmp", type, left, right, listOf("eq"))
            BinOp.NE -> builder.binary("icmp", type, left, right, listOf("ne"))
            BinOp.LT -> builder.binary("icmp", type, left, right, listOf(if (signed(type)) "slt" else "ult"))
            BinOp.LE -> builder.binary("icmp", type, left, right, listOf(if (signed(type)) "sle" else "ule"))
            BinOp.GT -> builder.binary("icmp", type, left, right, listOf(if (signed(type)) "sgt" else "ugt"))
            BinOp.GE -> builder.binary("icmp", type, left, right, listOf(if (signed(type)) "sge" else "uge"))
            BinOp.AND, BinOp.OR -> error("handled above")
        }
    }

    /**
     * 有符号性只决定 opcode 的选择。bool 必须按无符号比：
     * i1 若按有符号解释，true(1) 是 -1，`false < true` 会算成 `0 < -1` = false。
     */
    private fun signed(type: Type) = (type as? IntegerType)?.signed ?: false

    private fun mask(value: IrValue, type: Type): IrValue =
        builder.binary("and", type, value, IrIntConst(31))

    /** `as`：同宽整数之间零操作（signedness 是 opcode 的属性，不是值的属性）；bool 源需要 zext。 */
    private fun cast(expr: CastExprNode): IrValue {
        val value = lowerScalar(expr.expr) ?: throw IrUnsupported("unit operand in cast")
        val source = model.typeOf(expr.expr)
        return if (source == BoolType) builder.zext(value, BoolType, model.typeRef(expr.targetType))
        else value
    }

    private fun assign(expr: AssignExprNode): IrValue? {
        val type = model.typeOf(expr.target)
        if (expr.op == AssignOp.ASSIGN) { // 普通赋值：先算右边，再算左边 place
            val value = lowerChecked(expr.value)
            if (builder.current.terminator != null) return null
            if (type == UnitType || type == NeverType) return null // 没有槽可写
            val address = lowerPlace(expr.target) ?: return null
            writeValue(type, value ?: throw IrUnsupported("cannot store a unit value"), address)
            return null
        }
        // 复合赋值：先取 place 和旧值，再算右边；目标地址只算一次
        val address = lowerPlace(expr.target) ?: return null
        val current = builder.load(type, address)
        val rhs = lowerChecked(expr.value)
        if (builder.current.terminator != null) return null
        val result = binaryOp(binOpOf(expr.op), type, current, rhs ?: throw IrUnsupported("unit value in compound assignment"))
        builder.store(type, result, address)
        return null
    }

    /** `&e` / `&mut e`：值就是一个地址；可变性在语义阶段检查，IR 里两者完全一样。 */
    private fun reference(expr: ReferenceExprNode): IrValue? = lowerPlace(expr.operand)

    /**
     * place（左值）→ 地址。沿 AST 递归，而不是照搬语义的 PlaceInfo：
     * PlaceInfo 只记了「这里有一个下标投影」，没留下下标表达式，而算地址必须把下标真的求值出来。
     *   Path   → 局部变量/形参的存储；
     *   Field  → 递归 receiver，剥掉外层引用/Box，再 gep 到字段；
     *   Index  → 递归 receiver，剥引用/Box，求值下标，再 gep 到元素；
     *   *e     → 递归 operand，load 出指针；
     *   其它   → 求值一次物化到临时槽（对应 PlaceInfo 的 Temporary 根）。
     */
    private fun lowerPlace(expr: ExprNode): IrValue? = when (expr) {
        is PathExprNode -> when (val binding = model.bindingOf(expr)) {
            is PathBinding.LocalValue -> slots.getValue(binding.symbol)
            else -> throw IrUnsupported("path ${binding::class.simpleName} is not a place")
        }
        is FieldExprNode -> {
            val base = lowerPlace(expr.receiver) ?: return null
            val (address, container) = stripToContainer(base, model.typeOf(expr.receiver))
            // Field 投影一定排在 place 链末尾，语义已经算好了 owner 和声明顺序下标。
            val projection = model.placeOf(expr)!!.projections.last() as Projection.Field
            val fieldType = model.layoutOf(projection.owner).fields[projection.index].type
            builder.fieldPtr(container as StructType, address, projection.index, fieldType)
        }
        is IndexExprNode -> {
            val base = lowerPlace(expr.receiver) ?: return null
            val (address, container) = stripToContainer(base, model.typeOf(expr.receiver))
            val index = lowerScalar(expr.index) ?: throw IrUnsupported("unit array index")
            if (builder.current.terminator != null) return null
            when (container) {
                is ArrayType -> builder.indexPtr(container, address, index)
                is VecType -> {
                    // Vec 头部第 0 个字段是 data；堆上元素地址没有前导 0 下标。
                    val data = builder.load(PTR, builder.vecFieldPtr(container, address, 0, PTR))
                    builder.elemPtr(container.element, data, index)
                }
                else -> throw IrUnsupported("indexing ${container::class.simpleName} is not implemented yet")
            }
        }
        is UnaryExprNode -> {
            if (expr.op != UnOp.DEREF) throw IrUnsupported("unary ${expr.op.name} is not a place")
            val address = lowerPlace(expr.operand) ?: return null
            builder.load(model.typeOf(expr.operand), address) // 槽里存着指针，load 出来就是下一站地址
        }
        else -> materialize(expr) // 字面量/调用/if 等 rvalue 当 place：求值一次放进临时槽
    }

    /** 字段/下标的容器可能隔着引用/Box（`r.field`、`&arr[0]` 会自动解引用），逐层 load 到底。 */
    private fun stripToContainer(address: IrValue, type: Type): Pair<IrValue, Type> {
        var currentAddress = address
        var currentType = type
        while (true) {
            when (currentType) {
                is RefType -> {
                    currentAddress = builder.load(currentType, currentAddress)
                    currentType = currentType.inner
                }
                is BoxType -> {
                    currentAddress = builder.load(currentType, currentAddress)
                    currentType = currentType.element
                }
                else -> return currentAddress to currentType
            }
        }
    }

    /** 把值表达式求值一次写进临时槽，返回槽地址（`&mut 3`、`*f()` 这类写法需要）。 */
    private fun materialize(expr: ExprNode): IrValue? {
        val value = lowerScalar(expr) // 只求值一次
        if (builder.current.terminator != null) return null
        if (value == null) throw IrUnsupported("unit value has no address")
        val type = model.typeOf(expr)
        val slot = builder.alloca(type, alignOf(type))
        writeValue(type, value, slot)
        return slot
    }

    /**
     * 读取一个存储位置的值。标量直接 load；聚合（结构体/数组）在 IR 里用
     * 「指向存储的指针」表示，所以原样返回地址，不复制。
     */
    private fun readValue(type: Type, address: IrValue): IrValue =
        if (isAggregate(type)) address else builder.load(type, address)

    /**
     * 写入一个存储位置。标量直接 store；聚合先从源地址 load 出整个值，
     * 再 store 到目标（按位复制，等价于 C 的结构体赋值）。
     */
    private fun writeValue(type: Type, value: IrValue, address: IrValue) {
        if (isAggregate(type)) {
            builder.store(type, builder.load(type, value), address)
        } else {
            builder.store(type, value, address)
        }
    }

    /** 复制一份聚合：新开槽，整块 load/store。用于按值传参和按值 self。 */
    private fun copyAggregate(type: Type, value: IrValue): IrValue {
        val copy = builder.alloca(type, alignOf(type))
        writeValue(type, value, copy)
        return copy
    }

    /** 使用点的有效类型：语义记了 adjustment 就用调整后的目标类型，否则用表达式自己的类型。 */
    private fun useType(expr: ExprNode): Type =
        model.adjustmentOf(expr)?.to ?: model.typeOf(expr)

    /** 求值一个表达式并执行语义记下的类型调整（coercion）。 */
    private fun lowerChecked(expr: ExprNode): IrValue? {
        val value = lowerScalar(expr) ?: return null
        if (builder.current.terminator != null) return null
        return applyAdjustment(expr, value)
    }

    /**
     * 执行 [TypeAdjustment]。语义已经算好 from → to，IR 只需按同样结构走一遍：
     *   &mut T → &T      零指令（IR 里都是 ptr）；
     *   &T → T           readValue：标量 load，聚合的地址本身就是值；
     *   &Box<..> → &T    load 出 Box 句柄，沿 Box 链逐层重复。
     * 对应记录里的 steps：MUT_REF_TO_SHARED / DEREF_REF / DEREF_BOX / KEEP。
     */
    private fun applyAdjustment(expr: ExprNode, value: IrValue): IrValue {
        val adjustment = model.adjustmentOf(expr) ?: return value
        var current = value
        fun run(from: Type, to: Type) {
            if (from == to) return
            when {
                from is RefType && to is RefType -> run(from.inner, to.inner)
                from is BoxType -> { // 存储里放的是 Box 句柄
                    current = builder.load(from, current)
                    run(from.element, to)
                }
                from is RefType && !from.mutable && from.inner == to ->
                    current = readValue(to, current)
            }
        }
        run(adjustment.from, adjustment.to)
        return current
    }

    private fun binOpOf(op: AssignOp): BinOp = when (op) {
        AssignOp.ADD_ASSIGN -> BinOp.ADD
        AssignOp.SUB_ASSIGN -> BinOp.SUB
        AssignOp.MUL_ASSIGN -> BinOp.MUL
        AssignOp.DIV_ASSIGN -> BinOp.DIV
        AssignOp.MOD_ASSIGN -> BinOp.MOD
        AssignOp.BIT_AND_ASSIGN -> BinOp.BIT_AND
        AssignOp.BIT_OR_ASSIGN -> BinOp.BIT_OR
        AssignOp.BIT_XOR_ASSIGN -> BinOp.BIT_XOR
        AssignOp.SHL_ASSIGN -> BinOp.SHL
        AssignOp.SHR_ASSIGN -> BinOp.SHR
        AssignOp.ASSIGN -> error("plain assignment has no binary op")
    }

    private fun call(expr: CallExprNode): IrValue? = when (val target = model.callTargetOf(expr)) {
        is CallTarget.UserFunction -> directCall(model.functionOf(target.symbol.node), target.signature, expr.args)
        // UFCS：`S::method(receiver, args)`，语义已把 self 摊成第一个普通参数。
        is CallTarget.AssociatedFunction -> directCall(model.functionOf(target.symbol.node), target.signature, expr.args)
        is CallTarget.BuiltinFunction -> builtin(target.symbol.name, expr)
        is CallTarget.BuiltinContainer -> containerCall(expr, target)
        // `S::clone(&x)`：实参就是 &S，返回值按聚合约定是一块新存储的地址。
        is CallTarget.DerivedClone -> {
            val source = lowerChecked(expr.args[0]) ?: throw IrUnsupported("unit value in clone")
            if (builder.current.terminator != null) return null
            cloneStruct(target.owner, source)
        }
    }

    /**
     * `Box::<T>::new(v)`：`malloc(size(T))` 拿一块堆内存，把 v 写进去；
     * 表达式值就是那块堆地址（Box 在 IR 里就是 ptr）。规范允许泄漏，不调 free。
     * `Box::<T>::clone(&b)`（UFCS 形式）：实参本身就是 &Box<T>，直接深拷贝。
     */
    private fun containerCall(expr: CallExprNode, target: CallTarget.BuiltinContainer): IrValue? {
        val container = target.containerType
        if (container is VecType) {
            return when (target.method) {
                "new" -> {
                    // Vec::<T>::new()：头部三字清零（data=null、len=0、cap=0），表达式值是槽地址。
                    val slot = builder.alloca(container, alignOf(container))
                    builder.store(PTR, IrNull, builder.vecFieldPtr(container, slot, 0, PTR))
                    builder.store(I32Type, IrIntConst(0), builder.vecFieldPtr(container, slot, 1, I32Type))
                    builder.store(I32Type, IrIntConst(0), builder.vecFieldPtr(container, slot, 2, I32Type))
                    slot
                }
                // UFCS：Vec::<T>::remove(&mut v, i)
                "remove" -> {
                    val self = lowerChecked(expr.args[0]) ?: throw IrUnsupported("unit value in Vec::remove")
                    if (builder.current.terminator != null) return null
                    val index = lowerChecked(expr.args[1]) ?: throw IrUnsupported("unit value in Vec::remove")
                    if (builder.current.terminator != null) return null
                    callVecRemove(container, self, index)
                }
                // UFCS：Vec::<T>::len(&v) / is_empty(&v)
                "len", "is_empty" -> {
                    val self = lowerChecked(expr.args[0]) ?: throw IrUnsupported("unit value in Vec::${target.method}")
                    if (builder.current.terminator != null) return null
                    vecLength(container, self, target.method == "is_empty")
                }
                // UFCS：Vec::<T>::push(&mut v, x)
                "push" -> {
                    val self = lowerChecked(expr.args[0]) ?: throw IrUnsupported("unit value in Vec::push")
                    if (builder.current.terminator != null) return null
                    val value = lowerChecked(expr.args[1]) ?: throw IrUnsupported("unit value in Vec::push")
                    if (builder.current.terminator != null) return null
                    val arg = if (isAggregate(container.element)) copyAggregate(container.element, value) else value
                    builder.call(IrGlobalRef(vecPushHelper(container, helpers).name), listOf(self, arg), UnitType)
                    null
                }
                // UFCS：Vec::<T>::clone(&v)
                "clone" -> {
                    val self = lowerChecked(expr.args[0]) ?: throw IrUnsupported("unit value in Vec::clone")
                    if (builder.current.terminator != null) return null
                    val slot = builder.alloca(container, alignOf(container))
                    emitClone(container, slot, self)
                    slot
                }
                else -> throw IrUnsupported("Vec method '${target.method}' is not implemented yet")
            }
        }
        val box = container as? BoxType
            ?: throw IrUnsupported("container $container is not implemented yet")
        if (target.method == "clone") {
            val self = lowerChecked(expr.args[0]) ?: throw IrUnsupported("unit value in Box::clone")
            if (builder.current.terminator != null) return null
            return cloneBox(self, box)
        }
        if (target.method != "new") throw IrUnsupported("Box method '${target.method}' is not implemented yet")
        val value = lowerChecked(expr.args[0]) ?: throw IrUnsupported("unit value in Box::new")
        if (builder.current.terminator != null) return null
        val heap = builder.call(
            IrGlobalRef(RuntimeNames.MALLOC),
            listOf(IrIntConst(sizeOf(box.element))),
            target.containerType,
        )!!
        writeValue(box.element, value, heap)
        return heap
    }

    /** 内建容器方法：目前有 Box 的 `clone` 与 Vec 的 `len`/`is_empty`。 */
    private fun builtinMethod(expr: MethodCallExprNode, target: MethodTarget.Builtin): IrValue? {
        val vec = target.containerType as? VecType
        if (vec != null) {
            val self = selfArgument(expr.receiver, target.signature, target.adjustment) ?: return null
            return when (target.method) {
                "len", "is_empty" -> vecLength(vec, self, target.method == "is_empty")
                "push" -> {
                    // push 的主体在单态化辅助函数里，调用点只发一条 call。
                    val value = lowerChecked(expr.args[0]) ?: throw IrUnsupported("unit value in Vec::push")
                    if (builder.current.terminator != null) return null
                    val arg = if (isAggregate(vec.element)) copyAggregate(vec.element, value) else value
                    builder.call(IrGlobalRef(vecPushHelper(vec, helpers).name), listOf(self, arg), UnitType)
                    null
                }
                "remove" -> {
                    val index = lowerChecked(expr.args[0]) ?: throw IrUnsupported("unit value in Vec::remove")
                    if (builder.current.terminator != null) return null
                    callVecRemove(vec, self, index)
                }
                "clone" -> {
                    val slot = builder.alloca(vec, alignOf(vec))
                    emitClone(vec, slot, self)
                    slot
                }
                else -> throw IrUnsupported("Vec.${target.method} is not implemented yet")
            }
        }
        val box = target.containerType as? BoxType
        if (box != null && target.method == "clone") {
            // selfArgument 给出盒子所在存储的地址（&self 就是地址，零指令）。
            val self = selfArgument(expr.receiver, target.signature, target.adjustment) ?: return null
            return cloneBox(self, box)
        }
        throw IrUnsupported("${target.containerType}.${target.method} is not implemented yet")
    }

    /** Box 深拷贝：从 selfAddress 读出句柄 → malloc 新块 → 递归克隆内容 → 返回新句柄。 */
    private fun cloneBox(selfAddress: IrValue, box: BoxType): IrValue {
        val handle = builder.load(box, selfAddress) // load ptr：存储里是盒子句柄
        val heap = builder.call(
            IrGlobalRef(RuntimeNames.MALLOC),
            listOf(IrIntConst(sizeOf(box.element))),
            box,
        )!!
        emitClone(box.element, heap, handle)
        return heap
    }

    /** 按 derive(Clone/Copy) 的计划复制一个 struct：新槽 + 深拷贝字段，返回值 = 槽地址。 */
    private fun cloneStruct(owner: StructSymbol, source: IrValue): IrValue {
        val type = StructType(owner.name, owner.node)
        val slot = builder.alloca(type, alignOf(type))
        emitClone(type, slot, source)
        return slot
    }

    /**
     * 生成单态化的 `rx$Vec$<T>$push(ptr %v, T %x)` 辅助函数（每个元素类型一份）。
     * 调用点只发一条 call；函数体用 libc 的 realloc 增长：
     *   len == cap 时 newCap = cap == 0 ? 4 : cap*2，realloc(data, newCap*sizeOf(T))；
     * REIMU 里 realloc(null, n) = malloc(n)，增长时自动复制旧内容，所以不用手写 memcpy。
     * 两个分支汇合后必须**重新 load** data（增长分支可能刚换过），len 两条路相同。
     */
    private fun vecPushHelper(vec: VecType, helpers: MutableMap<String, IrFunction>): IrFunction {
        val name = "rx\$Vec\$${typeName(vec.element)}\$push"
        helpers[name]?.let { return it }
        val element = vec.element
        val valueType = if (isAggregate(element)) PTR else element
        val fn = IrFunction(name, null, listOf(IrParam("p0", PTR), IrParam("p1", valueType)))
        val hb = IrBuilder(fn)
        val header = IrParamRef("p0", PTR)
        val value = IrParamRef("p1", valueType)
        val dataPtr = hb.vecFieldPtr(vec, header, 0, PTR)
        val lenPtr = hb.vecFieldPtr(vec, header, 1, I32Type)
        val capPtr = hb.vecFieldPtr(vec, header, 2, I32Type)
        val len = hb.load(I32Type, lenPtr)
        val cap = hb.load(I32Type, capPtr)
        val full = hb.binary("icmp", I32Type, len, cap, listOf("eq"))
        val grow = hb.createBlock("grow")
        val store = hb.createBlock("store")
        hb.condBr(full, grow.label, store.label)

        hb.switchTo(grow)
        val empty = hb.binary("icmp", I32Type, cap, IrIntConst(0), listOf("eq"))
        val doubled = hb.binary("mul", I32Type, cap, IrIntConst(2))
        val newCap = hb.select(empty, IrIntConst(4), doubled, I32Type)
        val bytes = hb.binary("mul", I32Type, newCap, IrIntConst(sizeOf(element)))
        val oldData = hb.load(PTR, dataPtr)
        val newData = hb.call(IrGlobalRef(RuntimeNames.REALLOC), listOf(oldData, bytes), PTR)!!
        hb.store(PTR, newData, dataPtr)
        hb.store(I32Type, newCap, capPtr)
        hb.br(store.label)

        hb.switchTo(store)
        val data = hb.load(PTR, dataPtr)
        val slot = hb.elemPtr(element, data, len)
        if (isAggregate(element)) hb.store(element, hb.load(element, value), slot)
        else hb.store(element, value, slot)
        val newLen = hb.binary("add", I32Type, len, IrIntConst(1))
        hb.store(I32Type, newLen, lenPtr)
        hb.ret()
        helpers[name] = fn
        return fn
    }

    /** remove 的返回：标量直接 call；聚合按 sret 约定分配结果槽并作为最后一个参数。 */
    private fun callVecRemove(vec: VecType, self: IrValue, index: IrValue): IrValue? {
        val helper = vecRemoveHelper(vec, helpers)
        return if (isAggregate(vec.element)) {
            val slot = builder.alloca(vec.element, alignOf(vec.element))
            builder.call(IrGlobalRef(helper.name), listOf(self, index, slot), UnitType)
            slot
        } else {
            builder.call(IrGlobalRef(helper.name), listOf(self, index), vec.element)
        }
    }

    /** 头部字段 1 就是 len（usize 在 RV32 上也是 i32）；is_empty 再加一句 icmp。 */
    private fun vecLength(vec: VecType, self: IrValue, isEmpty: Boolean): IrValue {
        val len = builder.load(I32Type, builder.vecFieldPtr(vec, self, 1, I32Type))
        return if (isEmpty) builder.binary("icmp", I32Type, len, IrIntConst(0), listOf("eq")) else len
    }

    /**
     * 生成单态化的 `rx$Vec$<T>$remove(ptr %v, i32 %idx[, ptr %sret])`。
     * 步骤：先把要返回的元素读出来（聚合写进 sret），再 memmove 左移后面的元素，
     * 最后 len -= 1。删除最后一个元素时移位长度为 0，用一句 icmp 跳过 memmove，
     * 避免把“末尾后一个位置”交给 libc 做区域检查。
     */
    private fun vecRemoveHelper(vec: VecType, helpers: MutableMap<String, IrFunction>): IrFunction {
        val name = "rx\$Vec\$${typeName(vec.element)}\$remove"
        helpers[name]?.let { return it }
        val element = vec.element
        val sret = isAggregate(element)
        val params = mutableListOf(IrParam("p0", PTR), IrParam("p1", I32Type))
        if (sret) params += IrParam(SRET, PTR)
        val fn = IrFunction(name, if (sret) null else element, params)
        val hb = IrBuilder(fn)
        val header = IrParamRef("p0", PTR)
        val index = IrParamRef("p1", I32Type)
        val lenPtr = hb.vecFieldPtr(vec, header, 1, I32Type)
        val data = hb.load(PTR, hb.vecFieldPtr(vec, header, 0, PTR))

        // 先保存返回值：移位会覆盖这个槽。
        val slot = hb.elemPtr(element, data, index)
        val result = if (sret) {
            hb.store(element, hb.load(element, slot), IrParamRef(SRET, PTR))
            null
        } else {
            hb.load(element, slot)
        }
        val len = hb.load(I32Type, lenPtr)
        val next = hb.binary("add", I32Type, index, IrIntConst(1))
        val rest = hb.binary("sub", I32Type, len, next) // index 后面的元素个数
        val bytes = hb.binary("mul", I32Type, rest, IrIntConst(sizeOf(element)))
        val dst = hb.elemPtr(element, data, index)
        val src = hb.elemPtr(element, data, next)
        val noShift = hb.binary("icmp", I32Type, bytes, IrIntConst(0), listOf("eq"))
        val move = hb.createBlock("move")
        val done = hb.createBlock("done")
        hb.condBr(noShift, done.label, move.label)

        hb.switchTo(move)
        hb.call(IrGlobalRef(RuntimeNames.MEMMOVE), listOf(dst, src, bytes), UnitType)
        hb.br(done.label)

        hb.switchTo(done)
        hb.store(I32Type, hb.binary("sub", I32Type, len, IrIntConst(1)), lenPtr)
        if (result != null) hb.ret(result) else hb.ret()
        helpers[name] = fn
        return fn
    }

    /**
     * 深拷贝（内联展开 + 递归类型降级为函数调用）：把 src 指向的存储写到 dst。
     *   Copy 类型（标量/共享引用/数组/derive(Copy) 的 struct）→ 整块 load+store；
     *   struct → 调用生成的 `rx$Clone$S(ptr dst, ptr src)`（递归类型靠它终止）；
     *   Box<T> → 新 malloc + 递归内容；数组 → 按长度展开；
     *   Vec<T> → malloc(len*size)，Copy 元素用 memcpy，否则运行时循环逐元素深拷贝。
     * 规范允许泄漏，旧堆块不 free。
     */
    private fun emitClone(type: Type, dst: IrValue, src: IrValue, hb: IrBuilder = builder) {
        if (isCopy(type)) {
            hb.store(type, hb.load(type, src), dst)
            return
        }
        when (type) {
            is StructType -> hb.call(IrGlobalRef(structCloneHelper(type).name), listOf(dst, src), UnitType)
            is BoxType -> {
                val heap = hb.call(
                    IrGlobalRef(RuntimeNames.MALLOC),
                    listOf(IrIntConst(sizeOf(type.element))),
                    type,
                )!!
                emitClone(type.element, heap, hb.load(type, src), hb)
                hb.store(type, heap, dst)
            }
            is ArrayType -> for (i in 0 until type.length) {
                val index = IrIntConst(i.toInt())
                emitClone(type.element, hb.indexPtr(type, dst, index), hb.indexPtr(type, src, index), hb)
            }
            is VecType -> emitCloneVec(type, dst, src, hb)
            else -> throw IrUnsupported("cloning $type is not implemented yet")
        }
    }

    /** 生成 `rx$Clone$S(ptr %dst, ptr %src)`：逐字段深拷贝。先注册再生成体，递归时直接调用。 */
    private fun structCloneHelper(type: StructType): IrFunction {
        val name = "rx\$Clone\$${type.name}"
        helpers[name]?.let { return it }
        val fn = IrFunction(name, null, listOf(IrParam("dst", PTR), IrParam("src", PTR)))
        helpers[name] = fn
        val hb = IrBuilder(fn)
        val dst = IrParamRef("dst", PTR)
        val src = IrParamRef("src", PTR)
        val layout = model.structs.first { it.symbol.name == type.name }.layout!!
        for (field in layout.fields) {
            emitClone(
                field.type,
                hb.fieldPtr(type, dst, field.index, field.type),
                hb.fieldPtr(type, src, field.index, field.type),
                hb,
            )
        }
        hb.ret()
        return fn
    }

    /** Vec 深拷贝：Copy 元素一个 memcpy；其余元素用运行时循环逐元素深拷贝。空 vec 不碰堆。 */
    private fun emitCloneVec(vec: VecType, dst: IrValue, src: IrValue, hb: IrBuilder = builder) {
        val len = hb.load(I32Type, hb.vecFieldPtr(vec, src, 1, I32Type))
        val bytes = hb.binary("mul", I32Type, len, IrIntConst(sizeOf(vec.element)))
        val data = hb.call(IrGlobalRef(RuntimeNames.MALLOC), listOf(bytes), PTR)!!
        hb.store(PTR, data, hb.vecFieldPtr(vec, dst, 0, PTR))
        hb.store(I32Type, len, hb.vecFieldPtr(vec, dst, 1, I32Type))
        hb.store(I32Type, len, hb.vecFieldPtr(vec, dst, 2, I32Type))
        if (isCopy(vec.element)) {
            // 空 vec 的 data 是 null，零字节不交给 libc（它要做区域检查）。
            val empty = hb.binary("icmp", I32Type, bytes, IrIntConst(0), listOf("eq"))
            val copy = hb.createBlock("clone.copy")
            val done = hb.createBlock("clone.done")
            hb.condBr(empty, done.label, copy.label)
            hb.switchTo(copy)
            hb.call(
                IrGlobalRef(RuntimeNames.MEMCPY),
                listOf(data, hb.load(PTR, hb.vecFieldPtr(vec, src, 0, PTR)), bytes),
                PTR,
            )
            hb.br(done.label)
            hb.switchTo(done)
            return
        }
        val srcData = hb.load(PTR, hb.vecFieldPtr(vec, src, 0, PTR))
        val iSlot = hb.alloca(I32Type, 4)
        hb.store(I32Type, IrIntConst(0), iSlot)
        val cond = hb.createBlock("clone.cond")
        val body = hb.createBlock("clone.body")
        val end = hb.createBlock("clone.end")
        hb.br(cond.label)
        hb.switchTo(cond)
        val i = hb.load(I32Type, iSlot)
        val more = hb.binary("icmp", I32Type, i, len, listOf("slt"))
        hb.condBr(more, body.label, end.label)
        hb.switchTo(body)
        emitClone(vec.element, hb.elemPtr(vec.element, data, i), hb.elemPtr(vec.element, srcData, i), hb)
        hb.store(I32Type, hb.binary("add", I32Type, i, IrIntConst(1)), iSlot)
        hb.br(cond.label)
        hb.switchTo(end)
    }

    /** 普通函数与关联函数共用的直接调用：实参从左到右求值，某个实参发散则调用不存在。 */
    private fun directCall(callee: FunctionInfo, signature: FunctionSignature, args: List<ExprNode>): IrValue? {
        val values = callArguments(args) ?: return null
        return emitCall(callee.mangledName, values, signature.returnType)
    }

    /** 实参从左到右求值；聚合实参先复制一份再传指针（被调方改的是副本）。 */
    private fun callArguments(args: List<ExprNode>): MutableList<IrValue>? {
        val values = mutableListOf<IrValue>()
        for (arg in args) {
            // 实参也是 coercion 站点（`&mut → &`、共享引用自动解引用等）
            val value = lowerChecked(arg)
            if (builder.current.terminator != null) return null
            val v = value ?: throw IrUnsupported("cannot pass a unit value as an argument")
            val type = useType(arg)
            values += if (isAggregate(type)) copyAggregate(type, v) else v
        }
        return values
    }

    /** 发调用：聚合返回值通过隐藏的 sret 指针写回，表达式值就是那块槽的地址。 */
    private fun emitCall(name: String, args: MutableList<IrValue>, retType: Type): IrValue? {
        // 遇到聚合类的返回值，直接alloca一下这个地方
        if (isAggregate(retType)) {
            val slot = builder.alloca(retType, alignOf(retType))
            args += slot
            builder.call(IrGlobalRef(name), args, UnitType)
            return slot
        }
        return builder.call(IrGlobalRef(name), args, retType)
    }

    /** `x.m(args)`：receiver 先求值，按语义的 adjustment 链得到 self 实参，再求值显式实参。 */
    private fun methodCall(expr: MethodCallExprNode): IrValue? = when (val target = model.methodTargetOf(expr)) {
        is MethodTarget.Inherent -> {
            val callee = model.functionOf(target.symbol.node)
            val selfArg = selfArgument(expr.receiver, target.signature, target.adjustment) ?: return null
            val values = mutableListOf(selfArg)
            values += callArguments(expr.args) ?: return null
            emitCall(callee.mangledName, values, target.signature.returnType)
        }
        // `.len()`：长度就在数组类型里，编译期常量；但 receiver 的副作用依旧要求值。
        is MethodTarget.ArrayLen -> {
            lowerScalar(expr.receiver)
            if (builder.current.terminator != null) return null
            val array = stripRefTypes(model.typeOf(expr.receiver)) as ArrayType
            IrIntConst(array.length.toInt(), model.typeOf(expr))
        }
        is MethodTarget.Builtin -> builtinMethod(expr, target)
        // `x.clone()`：derive(Clone/Copy) 生成的 clone（&self，返回 S）。
        is MethodTarget.DerivedClone -> {
            val self = selfArgument(expr.receiver, target.signature, target.adjustment) ?: return null
            cloneStruct(target.owner, self)
        }
        // 标量 / 数组 / 共享引用的 `.clone()`：只是复制值，零递归。
        // 注意不能走 selfArgument（那是给函数调用准备 self 参数的，会多 load 一层），
        // 这里要的就是 receiver 表达式的值：标量 load，数组整块复制。
        is MethodTarget.CloneFallback -> {
            val address = lowerPlace(expr.receiver) ?: return null
            val type = target.receiverType
            if (isAggregate(type)) copyAggregate(type, address) else builder.load(type, address)
        }
    }

    /**
     * receiver → self 实参。语义的 steps 就是路线图：
     *   DEREF_REF / DEREF_BOX：当前存储里放的是指针，load 出来继续走；
     *   BORROW_SHARED / BORROW_MUT：要的是 current 的地址，地址本来就有；
     *   REBORROW_MUT：把指针值重新传出去；
     *   steps 为空：receiver 本身就是 self 形参（&self/&mut self 时取指针值）；
     *   按值 self：receiver 走到对象后复制一份，传它的地址。
     */
    private fun selfArgument(
        receiver: ExprNode,
        signature: FunctionSignature,
        adjustment: ReceiverAdjustment,
    ): IrValue? {
        val selfParam = signature.selfParam ?: error("selfArgument on a non-method")
        // 方法 receiver 在语义上一定是 place（值表达式已物化成 Temporary）。
        var address = lowerPlace(receiver) ?: return null
        var type = model.typeOf(receiver)
        for (step in adjustment.steps) {
            when (step) {
                ReceiverStep.DEREF_REF -> {
                    address = builder.load(type, address)
                    type = (type as RefType).inner
                }
                ReceiverStep.DEREF_BOX -> {
                    address = builder.load(type, address)
                    type = (type as BoxType).element
                }
                ReceiverStep.BORROW_SHARED, ReceiverStep.BORROW_MUT -> return address
                ReceiverStep.REBORROW_MUT -> return builder.load(type, address)
            }
        }
        // steps 为空：&self/&mut self 要指针值；按值 self 要一份副本的地址。
        return if (selfParam.byReference) builder.load(type, address) else copyAggregate(type, address)
    }

    private fun builtin(name: String, expr: CallExprNode): IrValue? = when (name) {
        "print_i32" -> {
            printf(FMT_INT, expr.args[0])
            null
        }
        "println_i32" -> {
            printf(FMT_INTLN, expr.args[0])
            null
        }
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
        else -> throw IrUnsupported("builtin '$name' is not implemented yet")
    }

    private fun printf(format: String, arg: ExprNode) {
        val value = lowerChecked(arg)
        if (builder.current.terminator != null) return // 实参发散，调用永远执行不到
        builder.call(
            IrGlobalRef(RuntimeNames.PRINTF),
            listOf(IrGlobalRef(format, PTR), value ?: throw IrUnsupported("cannot print a unit value")),
            I32Type,
            listOf("i32 (ptr, ...)"),
        )
    }

    // 引用和 Box 在 IR 里都是一个 ptr（RV32 上 4 字节），和 i32 一样属于「一个机器字」的标量。
    private fun isScalar(type: Type) =
        type is IntegerType || type == BoolType || type is RefType || type is BoxType

    // 聚合 = 住在一块存储里、按值使用时要整块复制的类型（Vec 头部是 12 字节内联值）。
    private fun isAggregate(type: Type) = type is StructType || type is ArrayType || type is VecType

    // 能开槽的类型：标量 + 聚合。
    private fun isStorable(type: Type) = isScalar(type) || isAggregate(type)

    /** 只看类型地剥掉外层引用/Box（`.len()` 算长度不需要真的 load）。 */
    private fun stripRefTypes(type: Type): Type = when (type) {
        is RefType -> stripRefTypes(type.inner)
        is BoxType -> stripRefTypes(type.element)
        else -> type
    }

    private fun alignOf(type: Type): Int = when (type) {
        BoolType -> 1
        is StructType -> model.structs.first { it.symbol.name == type.name }.layout!!.align
        is ArrayType -> alignOf(type.element) // 数组的 align 跟元素走
        else -> 4 // ptr 的 align 也是 4
    }

    /** 字节大小，malloc 需要：标量 1/4，聚合查模型布局（数组 = 长度 × 元素大小）。 */
    private fun sizeOf(type: Type): Int = when (type) {
        BoolType -> 1
        is StructType -> model.structs.first { it.symbol.name == type.name }.layout!!.size
        is ArrayType -> type.length.toInt() * sizeOf(type.element)
        is VecType -> 12 // 头部三字：data / len / cap
        else -> 4 // 整数 / 引用 / Box 都是 4 字节
    }
}
