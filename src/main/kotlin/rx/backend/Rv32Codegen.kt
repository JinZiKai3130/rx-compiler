package rx.backend

import rx.ir.IrFunction
import rx.ir.IrGlobalRef
import rx.ir.IrInstr
import rx.ir.IrIntConst
import rx.ir.IrModule
import rx.ir.IrRet
import rx.ir.IrTerminator
import rx.ir.IrUnsupported
import rx.semantic.SemanticModel

/**
 * Phase 0 后端骨架：把 IrModule 翻成 RV32IM 汇编。
 *
 * 目前只支持最简单的程序（如 `fn main() {}`）：没有参数、没有 alloca、
 * 只有无参 void 的 call 和 ret 常量。其它构造先抛 IrUnsupported（退出码 3）。
 */
class Rv32Codegen(private val model: SemanticModel, private val module: IrModule) {

    private val w = AsmWriter()

    fun emit(): String {
        w.directive(".text")
        w.directive(".globl main")
        w.blank()
        for (fn in module.definitions) emitFunction(fn)
        return w.toString()
    }

    private fun emitFunction(fn: IrFunction) {
        if (fn.params.isNotEmpty()) throw IrUnsupported("function '${fn.name}': parameters are not implemented yet")
        if (fn.entryAllocas.isNotEmpty()) throw IrUnsupported("function '${fn.name}': entryAllocas are not implemented yet")

        w.label(fn.name)
        // 最小 prologue：RISC-V 要求 call 时 sp 是 16 的倍数，至少存 4 字节 ra，向上取整到 16。
        w.ins("addi sp, sp, -16")
        w.ins("sw ra, 0(sp)")
        w.blank()

        for (block in fn.blocks) {
            // REIMU 没有局部标签，块标签必须带函数名前缀。
            w.label("${fn.name}\$cg\$${block.label}")
            for (instr in block.instructions) emitInstr(instr)
            emitTerminator(fn, block.terminator)
        }

        w.label("${fn.name}\$cg\$epilogue")
        w.ins("lw ra, 0(sp)")
        w.ins("addi sp, sp, 16")
        w.ins("ret")
        w.blank()
    }

    private fun emitInstr(instr: IrInstr) {
        when (instr.op) {
            "call" -> {
                val callee = instr.operands.firstOrNull() as? IrGlobalRef
                    ?: throw IrUnsupported("call: unsupported callee")
                if (instr.result != null) throw IrUnsupported("call: return values are not implemented yet")
                if (instr.operands.size > 1) throw IrUnsupported("call: arguments are not implemented yet")
                w.ins("call ${callee.name}")
            }
            else -> throw IrUnsupported("instruction '${instr.op}' is not implemented yet")
        }
    }

    private fun emitTerminator(fn: IrFunction, term: IrTerminator?) {
        when (term) {
            is IrRet -> {
                when (val v = term.value) {
                    null -> {}
                    is IrIntConst -> w.ins("li a0, ${v.value}")
                    else -> throw IrUnsupported("ret value ${v::class.simpleName} is not implemented yet")
                }
                // 不直接 ret：先跳统一出口，Phase 1 起出口处要恢复 ra/sp。
                w.ins("j ${fn.name}\$cg\$epilogue")
            }
            null -> throw IrUnsupported("block without terminator in '${fn.name}'")
            else -> throw IrUnsupported("terminator ${term::class.simpleName} is not implemented yet")
        }
    }
}
