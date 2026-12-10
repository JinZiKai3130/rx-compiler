package rx.ir

import rx.ast.*

/** Phase 0 最小 IR 模型：值 / 指令 / 块 / 函数 / 模块。 */
sealed interface IrValue {
    val type: Type? // null = 这个位置不需要类型（如函数符号）
}

data class IrTemp(val name: String, override val type: Type) : IrValue

/** 函数形参的引用；[name] 是不含 `%` 的局部名（生成名 `p0`/`p1`，避开 `%tN`）。 */
data class IrParamRef(val name: String, override val type: Type) : IrValue
data class IrGlobalRef(val name: String, override val type: Type? = null) : IrValue
data class IrIntConst(val value: Int, override val type: Type = I32Type) : IrValue
data class IrBoolConst(val value: Boolean, override val type: Type = BoolType) : IrValue

data object IrNull : IrValue {
    override val type: Type? = null
}

data class IrUndef(override val type: Type) : IrValue

/** op + 类型 + 操作数；call/gep 由 printer 专门格式化。 */
data class IrInstr(
    val op: String,
    val result: IrTemp? = null,
    val type: Type? = null,
    val operands: List<IrValue> = emptyList(),
    val attrs: List<String> = emptyList(),
)

sealed interface IrTerminator

data class IrBr(val target: String) : IrTerminator
data class IrCondBr(val cond: IrValue, val ifTrue: String, val ifFalse: String) : IrTerminator
data class IrRet(val value: IrValue? = null) : IrTerminator
data object IrUnreachable : IrTerminator

class IrBlock(val label: String) {
    val instructions = mutableListOf<IrInstr>()
    var terminator: IrTerminator? = null
}

data class IrParam(val name: String, val type: Type)

/** returnType = null 表示 void；isDefinition=false 时只打印 declare。 */
class IrFunction(
    val name: String,
    val returnType: Type?,
    val params: List<IrParam> = emptyList(),
    val isDefinition: Boolean = true,
    val vararg: Boolean = false,
) {
    val blocks = mutableListOf<IrBlock>()

    /** 统一放在 entry 块最前面的 alloca（Phase 1 起使用）。 */
    val entryAllocas = mutableListOf<IrInstr>()
}

data class IrGlobalString(val name: String, val value: String)

/** 命名结构体类型：`%rx$S = type { i32, i1 }`；[fields] 顺序 = 声明顺序。 */
data class IrTypeDef(val name: String, val fields: List<Type>)

/** 整个 .ll 文件。 */
class IrModule {
    val typeDefs = mutableListOf<IrTypeDef>()
    val globals = mutableListOf<IrGlobalString>()
    val declarations = mutableListOf<IrFunction>()
    val definitions = mutableListOf<IrFunction>()
}

/** lowering 遇到尚未实现的构造时抛这个，CLI 转成退出码 3。 */
class IrUnsupported(message: String) : RuntimeException(message)

/** 发指令的小工具：维护当前块和临时值/块编号。 */
class IrBuilder(private val function: IrFunction) {
    val entry = IrBlock("entry").also { function.blocks += it }
    var current = entry
        private set
    private var tempCount = 0
    private var blockCount = 0

    fun temp(type: Type): IrTemp = IrTemp("%t${tempCount++}", type)

    fun alloca(type: Type, align: Int): IrTemp {
        val slot = temp(RefType(false, type))
        function.entryAllocas += IrInstr("alloca", result = slot, type = type, attrs = listOf("align $align"))
        return slot
    }

    fun load(type: Type, ptr: IrValue): IrTemp {
        val value = temp(type)
        emit(IrInstr("load", result = value, type = type, operands = listOf(ptr)))
        return value
    }

    fun store(type: Type, value: IrValue, ptr: IrValue) {
        emit(IrInstr("store", type = type, operands = listOf(value, ptr)))
    }

    /**
     * GEP 统一表示：`getelementptr inbounds <类型>, ptr %base, i32 0, i32 <index>`。
     * 第一个下标 0 表示「顺着指针本身走」，第二个才是字段/元素下标。
     */
    private fun gep(type: Type, base: IrValue, index: IrValue, resultType: Type): IrTemp {
        val result = temp(RefType(false, resultType))
        emit(
            IrInstr(
                "gep", result = result, type = type,
                operands = listOf(base, IrIntConst(0), index),
            )
        )
        return result
    }

    /** 结构体字段地址：`getelementptr inbounds %rx$S, ptr %base, i32 0, i32 index`。 */
    fun fieldPtr(struct: StructType, base: IrValue, index: Int, fieldType: Type): IrTemp =
        gep(struct, base, IrIntConst(index), fieldType)

    /** 数组元素地址：`getelementptr inbounds [N x T], ptr %arr, i32 0, i32 %i`。 */
    fun indexPtr(array: ArrayType, base: IrValue, index: IrValue): IrTemp =
        gep(array, base, index, array.element)

    /** Vec 头部字段：`getelementptr inbounds %rx$Vec$T, ptr %base, i32 0, i32 index`。 */
    fun vecFieldPtr(vec: VecType, base: IrValue, index: Int, fieldType: Type): IrTemp =
        gep(vec, base, IrIntConst(index), fieldType)

    /** 堆缓冲第 i 个元素的地址：base 已指向首元素，只需要一个下标（没有前导 0）。 */
    fun elemPtr(element: Type, base: IrValue, index: IrValue): IrTemp {
        val result = temp(RefType(false, element))
        emit(IrInstr("gep", result = result, type = element, operands = listOf(base, index)))
        return result
    }

    fun binary(op: String, type: Type, left: IrValue, right: IrValue, attrs: List<String> = emptyList()): IrTemp {
        val result = temp(if (op == "icmp") BoolType else type)
        emit(IrInstr(op, result = result, type = type, operands = listOf(left, right), attrs = attrs))
        return result
    }

    /** `select i1 %c, T %a, T %b`：纯计算（两边都已求值）才能用；有副作用的值不行。 */
    fun select(cond: IrValue, ifTrue: IrValue, ifFalse: IrValue, type: Type): IrTemp {
        val result = temp(type)
        emit(IrInstr("select", result = result, type = type, operands = listOf(cond, ifTrue, ifFalse)))
        return result
    }

    /** `zext i1 %v to i32`：bool 转整数专用；同宽整数之间不需要任何指令。 */
    fun zext(value: IrValue, from: Type, to: Type): IrTemp {
        val result = temp(to)
        emit(IrInstr("zext", result = result, type = from, operands = listOf(value), attrs = listOf(llvmType(to))))
        return result
    }

    fun call(callee: IrGlobalRef, args: List<IrValue>, ret: Type, attrs: List<String> = emptyList()): IrTemp? {
        val result = if (ret == UnitType) null else temp(ret)
        emit(IrInstr("call", result = result, type = ret, operands = listOf(callee) + args, attrs = attrs))
        return result
    }


    /** 只创建并追加块，不切换当前块（if 要先占好分支/汇合块，再分别填内容）。 */
    fun createBlock(hint: String): IrBlock {
        val block = IrBlock("$hint${blockCount++}")
        function.blocks += block
        return block
    }

    fun switchTo(block: IrBlock) {
        current = block
    }

    fun br(target: String) { // 这里是无条件跳转
        check(current.terminator == null) { "terminator after terminator in ${current.label}" }
        current.terminator = IrBr(target)
    }

    fun condBr(cond: IrValue, ifTrue: String, ifFalse: String) { // 有条件跳转
        check(current.terminator == null) { "terminator after terminator in ${current.label}" }
        current.terminator = IrCondBr(cond, ifTrue, ifFalse)
    }

    fun unreachable() {
        check(current.terminator == null) { "terminator after terminator in ${current.label}" }
        current.terminator = IrUnreachable
    }

    fun emit(instr: IrInstr) {
        check(current.terminator == null) { "instruction after terminator in ${current.label}" }
        current.instructions += instr
    }

    fun ret(value: IrValue? = null) {
        check(current.terminator == null) { "terminator after terminator in ${current.label}" }
        current.terminator = IrRet(value)
    }
}

fun llvmType(type: Type): String = when (type) {
    is IntegerType -> "i${type.bits}"
    BoolType -> "i1"
    is RefType, is BoxType -> "ptr"
    is ArrayType -> "[${type.length} x ${llvmType(type.element)}]"
    is StructType -> "%rx\$${type.name}"
    is VecType -> "%rx\$Vec\$${typeName(type.element)}"
    UnitType, NeverType -> "void"
    UnknownType -> error("UnknownType cannot be printed")
}

/** 类型 → 单态化名字片段（`Vec<T>` 的命名类型要用：`%rx$Vec$i32`）。 */
fun typeName(type: Type): String = when (type) {
    is IntegerType -> type.toString()
    BoolType -> "bool"
    is StructType -> type.name
    is VecType -> "Vec\$${typeName(type.element)}"
    is BoxType -> "Box\$${typeName(type.element)}"
    is RefType -> "Ref\$${typeName(type.inner)}"
    is ArrayType -> "Array\$${type.length}\$${typeName(type.element)}"
    UnitType -> "unit"
    NeverType -> "never"
    UnknownType -> "unknown"
}

class IrPrinter {
    fun print(module: IrModule): String = buildString {
        appendLine("target datalayout = \"e-m:e-p:32:32-i64:64-n32-S128\"")
        appendLine("target triple = \"riscv32-unknown-none-elf\"")
        appendLine()
        for (t in module.typeDefs) appendLine("%rx\$${t.name} = type { ${t.fields.joinToString(", ") { llvmType(it) }} }")
        if (module.typeDefs.isNotEmpty()) appendLine()
        for (g in module.globals) appendLine(global(g))
        if (module.globals.isNotEmpty()) appendLine()
        for (fn in module.declarations) appendLine(declare(fn))
        if (module.declarations.isNotEmpty()) appendLine()
        for (fn in module.definitions) {
            append(define(fn))
            appendLine()
        }
    }

    private fun declare(fn: IrFunction): String =
        "declare ${retType(fn)} @${fn.name}(${params(fn)})"

    private fun define(fn: IrFunction): String = buildString {
        appendLine("define ${retType(fn)} @${fn.name}(${params(fn)}) {")
        for (block in fn.blocks) {
            appendLine("${block.label}:")
            if (block.label == "entry") {
                for (i in fn.entryAllocas) appendLine(instr(i))
            }
            for (i in block.instructions) appendLine(instr(i))
            appendLine(terminator(block.terminator))
        }
        appendLine("}")
    }

    private fun retType(fn: IrFunction): String = fn.returnType?.let(::llvmType) ?: "void"

    private fun params(fn: IrFunction): String {
        val base = fn.params.joinToString(", ") {
            if (it.name.isEmpty()) llvmType(it.type) else "${llvmType(it.type)} %${it.name}"
        }
        return if (!fn.vararg) base else if (base.isEmpty()) "..." else "$base, ..."
    }

    private fun instr(i: IrInstr): String {
        val result = i.result?.let { "${it.name} = " } ?: ""
        val type = i.type?.let(::llvmType)
        return when (i.op) {
            "alloca" -> "  ${result}alloca $type" +
                if (i.attrs.isEmpty()) "" else ", " + i.attrs.joinToString(" ")
            "load" -> "  ${result}load $type, ${operand(i.operands[0])}"
            "store" -> "  store $type ${bare(i.operands[0])}, ${operand(i.operands[1])}"
            "zext" -> "  ${result}zext $type ${bare(i.operands[0])} to ${i.attrs[0]}"
            "select" -> "  ${result}select i1 ${bare(i.operands[0])}, ${operand(i.operands[1])}, ${operand(i.operands[2])}"
            "gep" -> "  ${result}getelementptr inbounds $type, ${i.operands.joinToString(", ") { operand(it) }}"
            "call" -> call(i)
            else -> "  $result${i.op}${attrs(i)} ${type?.let { "$it " } ?: ""}" +
                i.operands.joinToString(", ") { bare(it) }
        }
    }

    private fun call(i: IrInstr): String {
        val callee = i.operands.first() as IrGlobalRef
        val result = i.result?.let { "${it.name} = " } ?: ""
        val ret = i.type?.let(::llvmType) ?: "void"
        val sig = if (i.attrs.isEmpty()) ret else i.attrs.joinToString(" ")
        val args = i.operands.drop(1).joinToString(", ") { operand(it) }
        return "  ${result}call $sig @${callee.name}($args)"
    }

    private fun global(g: IrGlobalString): String {
        val escaped = buildString {
            for (c in g.value) when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\22")
                '\n' -> append("\\0A")
                else -> append(c)
            }
            append("\\00")
        }
        return "@${g.name} = private unnamed_addr constant [${g.value.length + 1} x i8] c\"$escaped\""
    }

    private fun attrs(i: IrInstr): String =
        if (i.attrs.isEmpty()) "" else " " + i.attrs.joinToString(" ")

    private fun operand(v: IrValue): String = when (v) {
        is IrTemp -> "${llvmType(v.type)} ${v.name}"
        is IrParamRef -> "${llvmType(v.type)} %${v.name}"
        is IrGlobalRef -> v.type?.let { "${llvmType(it)} @${v.name}" } ?: "@${v.name}"
        is IrIntConst -> "${llvmType(v.type)} ${v.value}"
        is IrBoolConst -> "i1 ${if (v.value) "true" else "false"}"
        IrNull -> "ptr null"
        is IrUndef -> "${llvmType(v.type)} undef"
    }

    private fun bare(v: IrValue): String = when (v) {
        is IrTemp -> v.name
        is IrParamRef -> "%${v.name}"
        is IrGlobalRef -> "@${v.name}"
        is IrIntConst -> v.value.toString()
        is IrBoolConst -> if (v.value) "true" else "false"
        IrNull -> "null"
        is IrUndef -> "undef"
    }

    private fun terminator(t: IrTerminator?): String = when (t) {
        null -> error("basic block has no terminator")
        is IrBr -> "  br label %${t.target}"
        is IrCondBr -> "  br i1 ${bare(t.cond)}, label %${t.ifTrue}, label %${t.ifFalse}"
        is IrRet -> if (t.value == null) "  ret void" else "  ret ${operand(t.value)}"
        IrUnreachable -> "  unreachable"
    }
}
