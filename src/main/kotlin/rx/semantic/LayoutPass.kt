package rx.semantic

import rx.ast.*

/**
 * 阶段 8：结构体布局（LayoutPass）。
 *
 * 把每个 struct 的字段翻译成字节布局，写进 `ModelBuilder` 的 `structLayouts` 侧表，
 * 最终由 [ModelBuilder.build] 放进 [StructInfo.layout]：
 *
 * - [StructLayout.size] / [StructLayout.align] 以字节为单位；
 * - 字段按声明顺序依次放置，每个字段先对齐到自己的 align；
 * - struct 的 align = 所有字段 align 的最大值；
 * - struct 的 size 向上对齐到 align（尾部 padding）。
 *
 * 布局规则（与 `docs/semantic-model.md` §10.1 一致）：
 *
 * | 类型 | size | align |
 * |---|---|---|
 * | `i32/u32/isize/usize` | 4 | 4 |
 * | `bool` | 1 | 1 |
 * | `&T` / `&mut T` / `Box<T>` | 4 | 4 |
 * | `Vec<T>`（内联 ptr+cap+len） | 12 | 4 |
 * | `()` / `!` | 0 | 1 |
 * | `[T; N]` | `size(T) * N` | `align(T)` |
 *
 * 必须在 [GlobalConstraints] 之后运行：那里已经拒绝无限大小的递归结构，
 * 这里只做防御性检查（真正撞到环说明阶段顺序被改动过）。
 */
class LayoutPass(private val ctx: SemanticContext) {
    private enum class State { IN_PROGRESS, DONE }

    private val states = HashMap<StructSymbol, State>()
    private val layouts = HashMap<StructSymbol, StructLayout>()

    fun run(items: List<ItemNode>) {
        for (item in items) {
            if (item !is StructNode) continue
            val symbol = ctx.globals.lookupType(item.name) as? StructSymbol ?: continue
            layoutOf(symbol)
        }
    }

    /** 递归计算布局；同一 struct 只算一次，结果写进 model。 */
    private fun layoutOf(symbol: StructSymbol): StructLayout {
        layouts[symbol]?.let { return it }
        if (states[symbol] == State.IN_PROGRESS) {
            throw SemanticError(symbol.node.span, "struct '${symbol.name}' has infinite size")
        }

        states[symbol] = State.IN_PROGRESS

        var offset = 0
        var align = 1
        val fields = mutableListOf<FieldLayout>()

        for ((index, entry) in symbol.fields.entries.withIndex()) {
            val (name, type) = entry
            val (size, fieldAlign) = sizeAlign(type, symbol.node.span)
            offset = alignUp(offset, fieldAlign)
            fields += FieldLayout(name, type, index, offset)
            offset += size
            align = maxOf(align, fieldAlign)
        }

        val layout = StructLayout(
            size = alignUp(offset, align),
            align = align,
            fields = fields,
        )
        layouts[symbol] = layout
        ctx.model.recordStructLayout(symbol, layout)
        states[symbol] = State.DONE
        return layout
    }

    /**
     * 任意类型的 size / align。
     *
     * struct 递归走 [layoutOf]（有缓存）；[span] 只用于“数组过大”这类布局错误，
     * 指向正在计算的结构体声明。
     */
    private fun sizeAlign(type: Type, span: Span): Pair<Int, Int> = when (type) {
        is IntegerType -> type.bits / 8 to type.bits / 8
        // LLVM 的 i1 在内存中占 1 字节、align 1；IR 可用 i1/i8 表示，布局必须与这里一致。
        BoolType -> 1 to 1
        UnitType, NeverType -> 0 to 1

        // 引用 / Box 是 1 个指针（RV32 4 字节）；指向的内容不在本 struct 内联。
        is RefType, is BoxType -> 4 to 4

        // 与 Rust 的 Vec<T> 一致：header（data/cap/len）内联在 Vec 值里，
        // 元素数组在堆上。RV32 上 3 个 word = 12 字节、align 4。
        is VecType -> 12 to 4

        is ArrayType -> {
            val (elementSize, elementAlign) = sizeAlign(type.element, span)
            if (elementSize > 0 && type.length > Int.MAX_VALUE / elementSize) {
                throw SemanticError(span, "array type '$type' is too large")
            }
            (elementSize * type.length).toInt() to elementAlign
        }

        is StructType -> {
            val symbol = ctx.globals.lookupType(type.name) as? StructSymbol
                ?: throw SemanticError(span, "unresolved struct type '$type'")
            val layout = layoutOf(symbol)
            layout.size to layout.align
        }

        UnknownType -> error("LayoutPass: cannot compute the layout of an unknown type")
    }

    private fun alignUp(value: Int, align: Int): Int =
        (value + align - 1) / align * align
}
