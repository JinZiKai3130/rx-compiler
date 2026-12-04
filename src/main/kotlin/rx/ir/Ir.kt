package rx.ir

import rx.ast.*

/** Phase 0 最小 IR 模型：值 / 指令 / 块 / 函数 / 模块。 */
sealed interface IrValue {
    val type: Type? // null = 这个位置不需要类型（如函数符号）
}

data class IrTemp(val name: String, override val type: Type) : IrValue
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
) {
    val blocks = mutableListOf<IrBlock>()

    /** 统一放在 entry 块最前面的 alloca（Phase 1 起使用）。 */
    val entryAllocas = mutableListOf<IrInstr>()
}

/** 整个 .ll 文件。Phase 0 还没有类型定义和全局变量。 */
class IrModule {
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

    fun newBlock(hint: String): IrBlock {
        val block = IrBlock("$hint${blockCount++}")
        function.blocks += block
        current = block
        return block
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

private fun typeName(type: Type): String = when (type) {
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

    private fun params(fn: IrFunction): String =
        fn.params.joinToString(", ") { "${llvmType(it.type)} %${it.name}" }

    private fun instr(i: IrInstr): String {
        val result = i.result?.let { "${it.name} = " } ?: ""
        val type = i.type?.let(::llvmType)
        return when (i.op) {
            "alloca" -> "  ${result}alloca $type${attrs(i)}"
            "load" -> "  ${result}load $type, ${operand(i.operands[0])}"
            "store" -> "  store $type ${bare(i.operands[0])}, ${operand(i.operands[1])}"
            "call" -> call(i)
            else -> "  $result${i.op}${attrs(i)} ${type?.let { "$it " } ?: ""}" +
                i.operands.joinToString(", ") { bare(it) }
        }
    }

    private fun call(i: IrInstr): String {
        val callee = i.operands.first() as IrGlobalRef
        val result = i.result?.let { "${it.name} = " } ?: ""
        val ret = i.type?.let(::llvmType) ?: "void"
        val args = i.operands.drop(1).joinToString(", ") { operand(it) }
        return "  ${result}call $ret @${callee.name}($args)"
    }

    private fun attrs(i: IrInstr): String =
        if (i.attrs.isEmpty()) "" else " " + i.attrs.joinToString(" ")

    private fun operand(v: IrValue): String = when (v) {
        is IrTemp -> "${llvmType(v.type)} ${v.name}"
        is IrGlobalRef -> v.type?.let { "${llvmType(it)} @${v.name}" } ?: "@${v.name}"
        is IrIntConst -> "${llvmType(v.type)} ${v.value}"
        is IrBoolConst -> "i1 ${if (v.value) "true" else "false"}"
        IrNull -> "ptr null"
        is IrUndef -> "${llvmType(v.type)} undef"
    }

    private fun bare(v: IrValue): String = when (v) {
        is IrTemp -> v.name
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
