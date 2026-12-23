package rx.backend

import rx.ast.*
import rx.semantic.SemanticModel
import rx.semantic.StructLayout

/** 类型的大小/对齐和结构体布局查询（只读 SemanticModel，规则与 LayoutPass 一致）。 */
class Layout(private val model: SemanticModel) {

    fun sizeOf(t: Type): Int = when (t) {
        BoolType -> 1
        UnitType, NeverType -> 0
        is StructType -> structLayout(t).size
        is ArrayType -> t.length.toInt() * sizeOf(t.element)
        is VecType -> 12
        else -> 4 // 整数、引用、Box
    }

    fun alignOf(t: Type): Int = when (t) {
        BoolType -> 1
        UnitType, NeverType -> 1
        is StructType -> structLayout(t).align
        is ArrayType -> alignOf(t.element)
        else -> 4
    }

    /** 第 [index] 个字段的字节偏移（含 padding，必须查布局而不是自己加）。 */
    fun fieldOffset(t: StructType, index: Int): Int = structLayout(t).fields[index].offset

    private fun structLayout(t: StructType): StructLayout =
        model.structs.first { it.symbol.name == t.name }.layout!!
}
