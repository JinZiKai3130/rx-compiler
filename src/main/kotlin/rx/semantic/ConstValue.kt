package rx.semantic

import rx.ast.BoolType
import rx.ast.IntegerType
import rx.ast.Type

/**
 * 常量求值结果（阶段 4 的 [ConstEval] 产生）。
 *
 * 之前这个类型嵌在 [ConstEval] 里面，外部拿不到；现在提升为顶层类型，
 * 让 `SemanticModel` / IR 可以直接消费。
 *
 * - [IntValue]：整数常量。`value` 用 Long 承载，正负都有；具体宽度由 [type] 决定
 *   （Rx 的四种整数都是 32 位，IR 生成时再截断/解释）。
 * - [BoolValue]：true / false。
 */
sealed interface ConstValue {
    val type: Type

    data class IntValue(
        override val type: IntegerType,
        val value: Long,
    ) : ConstValue

    data class BoolValue(
        val value: Boolean,
    ) : ConstValue {
        override val type: Type get() = BoolType
    }
}
