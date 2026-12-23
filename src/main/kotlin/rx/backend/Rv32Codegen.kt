package rx.backend

import rx.ast.ArrayType
import rx.ast.BoolType
import rx.ast.BoxType
import rx.ast.IntegerType
import rx.ast.RefType
import rx.ast.StructType
import rx.ast.Type
import rx.ast.VecType
import rx.ir.IrBoolConst
import rx.ir.IrBr
import rx.ir.IrCondBr
import rx.ir.IrFunction
import rx.ir.IrGlobalRef
import rx.ir.IrInstr
import rx.ir.IrIntConst
import rx.ir.IrModule
import rx.ir.IrNull
import rx.ir.IrParamRef
import rx.ir.IrRet
import rx.ir.IrTemp
import rx.ir.IrTerminator
import rx.ir.IrUndef
import rx.ir.IrUnreachable
import rx.ir.IrUnsupported
import rx.ir.IrValue
import rx.semantic.SemanticModel

/**
 * RV32IM 后端。Phase 2：栈帧布局 + 标量存取/运算 + 简单函数调用。
 *
 * 所有值住栈上：每个参数、每条有结果的指令一个 4 字节私有槽；
 * 每个 alloca 一块按类型大小算出的对象区。函数开头 sp 一次性减去 frameSize。
 */
class Rv32Codegen(private val model: SemanticModel, private val module: IrModule) {

    private val w = AsmWriter()
    private val layout = Layout(model)

    fun emit(): String {
        emitGlobals()
        w.directive(".text")
        w.directive(".globl main")
        w.blank()
        for (fn in module.definitions) emitFunction(fn)
        return w.toString()
    }

    private fun emitGlobals() {
        if (module.globals.isEmpty()) return
        w.directive(".rodata")
        for (g in module.globals) {
            w.label(g.name)
            w.ins(".asciz \"${escape(g.value)}\"")
        }
        w.blank()
    }

    private fun escape(s: String): String = buildString {
        for (c in s) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            else -> append(c)
        }
    }

    /** 一个函数的栈帧布局（见 tutorial 3.2）。 */
    private inner class Frame(val fn: IrFunction) {
        val slots = HashMap<IrValue, Int>()               // IrTemp / IrParamRef → 4 字节槽
        val allocaOffsets = LinkedHashMap<IrInstr, Int>() // alloca → 对象区偏移
        val outArea: Int
        val raOff: Int
        val frameSize: Int

        private var labelCount = 0

        /** 函数内唯一的临时标签（REIMU 没有局部标签，必须带函数名前缀）。 */
        fun newLabel(hint: String): String = "${fn.name}\$cg\$$hint${labelCount++}"

        /** IR 基本块标签对应的汇编标签（entry、then0、merge1 ......）。 */
        fun blockLabel(name: String): String = "${fn.name}\$cg\$$name"

        init {
            val maxArgs = fn.blocks.flatMap { it.instructions }
                .filter { it.op == "call" }
                .maxOfOrNull { it.operands.size - 1 } ?: 0
            outArea = 4 * maxOf(0, maxArgs - 8)
            var cursor = outArea
            raOff = cursor // 这里是ra
            cursor += 4 // 这里的+4必然导致最小的align是16，就算是空函数也是16
            for (p in fn.params) {
                // 计算参数的个数，每个参数划分4
                slots[IrParamRef(p.name, p.type)] = cursor
                cursor += 4
            }
            for (instr in fn.entryAllocas + fn.blocks.flatMap { it.instructions }) {
                // 对于其中的IrTemp和ptr等提供位置，为SSA等要求保驾护航
                val result = instr.result ?: continue
                slots[result] = cursor
                cursor += 4
            }
            for (alloca in fn.entryAllocas) {
                // function内部真实申请代码中需要的内存数据
                val objType = alloca.type!!
                cursor = alignUp(cursor, maxOf(4, layout.alignOf(objType)))
                allocaOffsets[alloca] = cursor
                cursor += layout.sizeOf(objType)
            }
            frameSize = alignUp(cursor, 16) // 每次向16对齐
        }
    }

    private fun alignUp(value: Int, align: Int): Int = (value + align - 1) / align * align

    private fun emitFunction(fn: IrFunction) {
        val frame = Frame(fn)
        w.label(fn.name) // 先写出函数的名字

        // prologue：一次性划出整个栈帧。
        if (frame.frameSize <= 2047) w.ins("addi sp, sp, -${frame.frameSize}")
        else {
            w.ins("li t6, ${frame.frameSize}")
            w.ins("sub sp, sp, t6")
        }
        storeSlot("ra", frame.raOff) // ra存到所有slot之后，符合3.2中的栈帧布局
        // 参数：前 8 个在 a0~a7，其余在调用者 outArea（我们的 frameSize(sp) 起）。
        fn.params.forEachIndexed { i, p ->
            val slot = frame.slots.getValue(IrParamRef(p.name, p.type))
            if (i < 8) storeSlot("a$i", slot)
            else {
                loadSlot("t0", frame.frameSize + 4 * (i - 8)) // 找到对应的位置
                storeSlot("t0", slot) // 写
            }
        }
        // alloca：把对象区地址写进它自己的结果槽。
        for (alloca in fn.entryAllocas) {
            val off = frame.allocaOffsets.getValue(alloca)
            if (off <= 2047) w.ins("addi t0, sp, $off")
            else {
                w.ins("li t0, $off")
                w.ins("add t0, sp, t0")
            }
            storeSlot("t0", frame.slots.getValue(alloca.result!!))
        }
        w.blank()

        for (block in fn.blocks) {
            // REIMU 没有局部标签，块标签必须带函数名前缀。
            val label = frame.blockLabel(block.label)
            w.label(label)
            for (instr in block.instructions) emitInstr(frame, instr)
            emitTerminator(frame, block.terminator, label)
        }

        w.label(frame.blockLabel("epilogue"))
        loadSlot("ra", frame.raOff)
        // 函数结束了，直接释放栈帧的位置
        if (frame.frameSize <= 2047) w.ins("addi sp, sp, ${frame.frameSize}")
        else {
            w.ins("li t6, ${frame.frameSize}")
            w.ins("add sp, sp, t6")
        }
        w.ins("ret")
        w.blank()
    }

    private fun loadSlot(reg: String, off: Int) {
        if (off <= 2047) w.ins("lw $reg, $off(sp)")
        else {
            w.ins("li t6, $off")
            w.ins("add t6, sp, t6")
            w.ins("lw $reg, 0(t6)")
        }
    }

    private fun storeSlot(reg: String, off: Int) {
        if (off <= 2047) w.ins("sw $reg, $off(sp)")
        else {
            w.ins("li t6, $off")
            w.ins("add t6, sp, t6")
            w.ins("sw $reg, 0(t6)")
        }
    }

    private fun loadValue(frame: Frame, reg: String, value: IrValue) {
        when (value) {
            is IrTemp -> loadSlot(reg, frame.slots.getValue(value))
            is IrParamRef -> loadSlot(reg, frame.slots.getValue(value))
            is IrIntConst -> w.ins("li $reg, ${value.value}")
            is IrBoolConst -> w.ins("li $reg, ${if (value.value) 1 else 0}")
            is IrNull -> w.ins("li $reg, 0")
            is IrGlobalRef -> w.ins("la $reg, ${value.name}")
            is IrUndef -> w.ins("li $reg, 0")
        }
    }

    private fun storeResult(frame: Frame, instr: IrInstr, reg: String) {
        val result = instr.result ?: return
        storeSlot(reg, frame.slots.getValue(result))
    }

    private fun emitInstr(frame: Frame, instr: IrInstr) {
        when (instr.op) {
            "alloca" -> {} // prologue 已把对象地址写进结果槽
            "gep" -> emitGep(frame, instr)
            "load" -> {
                if (isAggregate(instr.type)) {
                    // 聚合值用地址代表：load 只是把源地址抄进结果槽，不复制内容
                    loadValue(frame, "t0", instr.operands[0])
                    storeResult(frame, instr, "t0")
                } else {
                    requireScalar(instr, "load") // 先判断当前的内容是可以load的东西
                    loadValue(frame, "t0", instr.operands[0]) // 先拿出地址
                    w.ins(if (instr.type == BoolType) "lbu t2, 0(t0)" else "lw t2, 0(t0)") // 这里loadword
                    storeResult(frame, instr, "t2") // 把寄存器中的内容写回内存
                }
            }
            "store" -> {
                if (isAggregate(instr.type)) {
                    // 聚合值整块拷贝：memcpy(a0=dst, a1=src, a2=size)；size=0 不能调（REIMU 会检查指针）
                    val size = layout.sizeOf(instr.type!!)
                    if (size > 0) {
                        loadValue(frame, "a0", instr.operands[1]) // dst
                        loadValue(frame, "a1", instr.operands[0]) // src（聚合临时值槽里就是地址）
                        w.ins("li a2, $size")
                        w.ins("call memcpy")
                    }
                } else {
                    requireScalar(instr, "store")
                    loadValue(frame, "t0", instr.operands[0]) // 被存储的值
                    loadValue(frame, "t1", instr.operands[1]) // 存储位置
                    w.ins(if (instr.type == BoolType) "sb t0, 0(t1)" else "sw t0, 0(t1)")
                }
            }
            "zext" -> {
                loadValue(frame, "t0", instr.operands[0])
                storeResult(frame, instr, "t0")
            }
            "call" -> emitCall(frame, instr)
            "icmp" -> emitIcmp(frame, instr)
            "select" -> emitSelect(frame, instr)
            else -> {
                val asmOp = binaryAsmOp(instr.op)
                    ?: throw IrUnsupported("instruction '${instr.op}' is not implemented yet")
                emitBinary(frame, instr, asmOp)
            }
        }
    }

    /** IR 二元运算 op → RV32 指令助记符；不是二元运算返回 null。 */
    private fun binaryAsmOp(op: String): String? = when (op) {
        "add" -> "add"
        "sub" -> "sub"
        "mul" -> "mul"
        "sdiv" -> "div"
        "udiv" -> "divu"
        "srem" -> "rem"
        "urem" -> "remu"
        "and" -> "and"
        "or" -> "or"
        "xor" -> "xor"
        "shl" -> "sll"
        "lshr" -> "srl"
        "ashr" -> "sra"
        else -> null
    }

    private fun emitBinary(frame: Frame, instr: IrInstr, asmOp: String) {
        loadValue(frame, "t0", instr.operands[0])
        loadValue(frame, "t1", instr.operands[1])
        w.ins("$asmOp t2, t0, t1")
        storeResult(frame, instr, "t2")
    }

    /** icmp：attrs[0] 是条件（eq/ne/slt/ult/sle/ule/sgt/ugt/sge/uge）。 */
    private fun emitIcmp(frame: Frame, instr: IrInstr) {
        loadValue(frame, "t0", instr.operands[0])
        loadValue(frame, "t1", instr.operands[1])
        when (val cond = instr.attrs[0]) {
            "eq" -> {
                w.ins("xor t2, t0, t1")
                w.ins("seqz t2, t2")
            }
            "ne" -> {
                w.ins("xor t2, t0, t1")
                w.ins("snez t2, t2")
            }
            "slt" -> w.ins("slt t2, t0, t1")
            "ult" -> w.ins("sltu t2, t0, t1")
            "sgt" -> w.ins("slt t2, t1, t0")
            "ugt" -> w.ins("sltu t2, t1, t0")
            "sle" -> {
                w.ins("slt t2, t1, t0")
                w.ins("xori t2, t2, 1")
            }
            "ule" -> {
                w.ins("sltu t2, t1, t0")
                w.ins("xori t2, t2, 1")
            }
            "sge" -> {
                w.ins("slt t2, t0, t1")
                w.ins("xori t2, t2, 1")
            }
            "uge" -> {
                w.ins("sltu t2, t0, t1")
                w.ins("xori t2, t2, 1")
            }
            else -> throw IrUnsupported("icmp condition '$cond' is not implemented yet")
        }
        storeResult(frame, instr, "t2")
    }

    /** select cond, a, b：cond 非 0 取 a，否则取 b（内部两个标签分支）。 */
    private fun emitSelect(frame: Frame, instr: IrInstr) {
        val trueLabel = frame.newLabel("select_true")
        val endLabel = frame.newLabel("select_end")
        loadValue(frame, "t0", instr.operands[0])
        w.ins("bnez t0, $trueLabel")
        loadValue(frame, "t2", instr.operands[2]) // 假分支：b
        w.ins("j $endLabel")
        w.label(trueLabel)
        loadValue(frame, "t2", instr.operands[1]) // 真分支：a
        w.label(endLabel)
        storeResult(frame, instr, "t2")
    }

    private fun isAggregate(t: Type?): Boolean = t is StructType || t is ArrayType || t is VecType

    /**
     * gep 两种形态（tutorial 3.5）：
     * - 3 操作数 [base, 0, index]：type 是容器（struct/数组/Vec），算字段或元素地址；
     * - 2 操作数 [base, index]：type 是元素类型，按 sizeOf(type) 步进（堆上 Vec 元素）。
     */
    private fun emitGep(frame: Frame, instr: IrInstr) {
        val container = instr.type!!
        val threeOperands = instr.operands.size == 3
        val index = if (threeOperands) instr.operands[2] else instr.operands[1]
        loadValue(frame, "t0", instr.operands[0]) // base 地址

        if (threeOperands && container is StructType) {
            // 结构体字段：下标是常量，偏移必须查 Layout（字段间可能有 padding）
            val fieldIndex = (index as? IrIntConst)?.value
                ?: throw IrUnsupported("gep struct field index must be constant")
            addOffset(layout.fieldOffset(container, fieldIndex))
        } else {
            val elementSize = when {
                threeOperands && container is VecType -> 4 // data/len/cap 三个 4 字节字段
                threeOperands && container is ArrayType -> layout.sizeOf(container.element)
                !threeOperands -> layout.sizeOf(container)
                else -> throw IrUnsupported("gep on '$container' is not implemented yet")
            }
            if (index is IrIntConst) {
                addOffset(index.value * elementSize)
            } else {
                loadValue(frame, "t1", index)
                if (elementSize == 1) {
                    w.ins("add t0, t0, t1")
                } else {
                    w.ins("li t2, $elementSize")
                    w.ins("mul t2, t1, t2")
                    w.ins("add t0, t0, t2")
                }
            }
        }
        storeResult(frame, instr, "t0")
    }

    /** t0 += offset（常量偏移超 12 位立即数时用 li+add）。 */
    private fun addOffset(offset: Int) {
        when {
            offset == 0 -> {}
            offset <= 2047 -> w.ins("addi t0, t0, $offset")
            else -> {
                w.ins("li t2, $offset")
                w.ins("add t0, t0, t2")
            }
        }
    }

    private fun requireScalar(instr: IrInstr, what: String) { // 检查是否是标准的数据类型，可以用于load和store
        val t: Type? = instr.type
        val scalar = t is IntegerType || t == BoolType || t is RefType || t is BoxType
        if (!scalar) throw IrUnsupported("$what of type '$t' is not implemented yet")
    }

    private fun emitCall(frame: Frame, instr: IrInstr) {
        val callee = instr.operands.first() as IrGlobalRef
        val args = instr.operands.drop(1)
        // 第 9 个及以后的参数写到 outArea：0(sp), 4(sp), ...
        for (i in 8 until args.size) {
            loadValue(frame, "t0", args[i])
            storeSlot("t0", 4 * (i - 8))
        }
        // 前 8 个参数放进 a0~a7，然后 call。
        for (i in 0 until minOf(8, args.size)) loadValue(frame, "a$i", args[i])
        w.ins("call ${callee.name}")
        // 最后在a0处写一个返回值
        if (instr.result != null) storeSlot("a0", frame.slots.getValue(instr.result))
    }

    /** 终结指令：br / condBr / ret / unreachable。if/while 已在 IR lowering 里拆成这些块。 */
    private fun emitTerminator(frame: Frame, term: IrTerminator?, blockLabel: String) {
        when (term) {
            is IrRet -> {
                term.value?.let { loadValue(frame, "a0", it) }
                w.ins("j ${frame.blockLabel("epilogue")}")
            }
            is IrBr -> w.ins("j ${frame.blockLabel(term.target)}")
            is IrCondBr -> {
                loadValue(frame, "t0", term.cond)
                // 条件分支射程只有 ±4KiB：先跳到紧挨着的跳板（8 字节），再用 j 跳远目标。
                val falseTramp = frame.newLabel("false")
                w.ins("beqz t0, $falseTramp")
                w.ins("j ${frame.blockLabel(term.ifTrue)}")
                w.label(falseTramp)
                w.ins("j ${frame.blockLabel(term.ifFalse)}")
            }
            is IrUnreachable -> w.ins("j $blockLabel") // 永远不会到：自旋，防止落进下一个块
            null -> throw IrUnsupported("block without terminator in '${frame.fn.name}'")
        }
    }
}
