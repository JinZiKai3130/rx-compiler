package rx.semantic

import rx.ast.BreakExprNode
import rx.ast.ExprNode
import rx.ast.Type

/**
 * 使用点上的类型调整（coercion / adjustment）。
 *
 * 表达式节点自己的类型仍然在 `ExprNode.type`；这里记录“它被当作哪个类型使用”。
 * 例如 `let a = [&mut 1, &123];` 的结果是 `[&i32; 2]`，
 * 第一个元素节点的 type 仍是 `&mut i32`，但 adjustment 会把它调整成 `&i32`。
 *
 * steps 为空表示 identity（同型，不需要生成额外指令）。
 */
data class TypeAdjustment(
    val from: Type,
    val to: Type,
    val steps: List<AdjustmentStep>,
)

enum class AdjustmentStep {
    /** 同型，保留值。 */
    KEEP,

    /** `&mut T` -> `&T` */
    MUT_REF_TO_SHARED,

    /** `&T` / `&mut T` -> `T` */
    DEREF_REF,

    /** `Box<T>` -> `T` */
    DEREF_BOX,

    /** `&mut T` -> `&mut T`（重借用） */
    REBORROW_MUT,
}

enum class LoopKind {
    LOOP,
    WHILE,
}

/**
 * 一个循环的语义信息。
 *
 * - [id] 在函数内唯一，IR 用它生成 label；
 * - [resultType] 是 `loop` 的 break 载荷合并结果；`while` 为 `()`；
 *   循环体检查结束时才确定，所以是 var；accepted program 中非 null。
 * - [resultSlot] 由 IR 分配，用来存放带值 break 的结果；
 * - [breaks] 记录所有指向本循环的 break（嵌套循环的 break 不会混进来）。
 */
class LoopInfo(
    val id: Int,
    val kind: LoopKind,
    val node: ExprNode,
    var resultType: Type?,
) {
    var resultSlot: Int = -1

    val breaks: MutableList<BreakInfo> = mutableListOf()
}

/** 单个 break 的信息；裸 `break;` 的 [valueType] 是 `()`。 */
class BreakInfo(
    val node: BreakExprNode,
    val valueType: Type,
    val diverges: Boolean,
)

/**
 * 一个 place 表达式的结构。
 *
 * [root] 是存储的起点（局部变量或临时值），[projections] 是从起点到目标值的路径。
 * IR 可以按 root 取基地址，再逐层套 projection；不需要再解析字段名。
 *
 * 由 [ExprChecker.checkPlace] 成功时写入侧表 `places`。需要地址的值表达式
 * （`&mut 3` 的操作数、`Vec::new().push(..)` 的 receiver）也会以
 * [PlaceRoot.Temporary] 的形式登记。
 */
data class PlaceInfo(
    val root: PlaceRoot,
    val projections: List<Projection>,
    val type: Type,
    val mutable: Boolean,
    val underShared: Boolean,
)

sealed interface PlaceRoot {
    data class Local(val symbol: LocalSymbol) : PlaceRoot

    /** 值表达式物化出来的临时存储（`&mut 3`、`make_array()[0]` 等）。 */
    data class Temporary(val expr: ExprNode) : PlaceRoot
}

sealed interface Projection {
    data class Field(val owner: StructSymbol, val index: Int) : Projection

    data object ArrayIndex : Projection

    data object VecIndex : Projection

    data object DerefRef : Projection

    data object DerefBox : Projection
}
