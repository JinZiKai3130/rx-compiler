package rx.lower

import rx.ast.I32Type
import rx.ast.UnitType
import rx.ir.IrBuilder
import rx.ir.IrFunction
import rx.ir.IrGlobalRef
import rx.ir.IrInstr
import rx.ir.IrIntConst
import rx.ir.IrModule
import rx.ir.IrUnsupported
import rx.semantic.FunctionInfo
import rx.semantic.SemanticModel

/** Phase 0：只 lowering 空函数体，并生成 main 包装器。 */
class IrLowering(private val model: SemanticModel) {

    fun lower(): IrModule {
        if (model.entry == null) throw IrUnsupported("no entry function 'main'")

        val module = IrModule()
        for (info in model.functions) {
            module.definitions += lowerFunction(info)
        }
        module.definitions += mainWrapper()
        return module
    }

    /** Phase 0 只接受空函数体；其他情况明确报“尚未实现”。 */
    private fun lowerFunction(info: FunctionInfo): IrFunction {
        val signature = info.signature
            ?: throw IrUnsupported("function '${info.node.name}' has no signature")
        if (info.params.isNotEmpty() || signature.selfParam != null) {
            throw IrUnsupported("function '${info.node.name}': parameters are not implemented yet")
        }
        if (info.node.body.statements.isNotEmpty() || info.node.body.tail != null) {
            throw IrUnsupported("function '${info.node.name}': body lowering is not implemented yet")
        }

        val fn = IrFunction(
            name = info.mangledName,
            returnType = signature.returnType.takeUnless { it == UnitType },
        )
        IrBuilder(fn).ret()
        return fn
    }

    /** 源码 main 已改名为 rx$main；这里生成机器入口 main。 */
    private fun mainWrapper(): IrFunction {
        val fn = IrFunction(name = "main", returnType = I32Type)
        val builder = IrBuilder(fn)
        builder.emit(
            IrInstr(
                op = "call",
                type = UnitType,
                operands = listOf(IrGlobalRef("rx\$main")),
            ),
        )
        builder.ret(IrIntConst(0))
        return fn
    }
}
