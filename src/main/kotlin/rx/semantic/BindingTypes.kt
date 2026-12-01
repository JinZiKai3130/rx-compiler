package rx.semantic

import rx.ast.Type

/**
 * 一个 `PathExprNode` 解析出来的名字绑定。
 *
 * 这是“名字解析”的产物：IR 看到 `x` / `S::N` / `Vec::<i32>::new` 时，
 * 不需要再查作用域，而是直接读这张表。
 */
sealed interface PathBinding {
    /** 局部变量 / 参数 / self。 */
    data class LocalValue(val symbol: LocalSymbol) : PathBinding

    /** 顶层常量。 */
    data class GlobalConstant(val symbol: ConstantSymbol) : PathBinding

    /** 顶层函数（作为被调者时使用）。 */
    data class GlobalFunction(val symbol: FunctionSymbol) : PathBinding

    /** 内建函数（print_i32 / get_i32 / ...）。 */
    data class BuiltinFunction(val symbol: BuiltinFunctionSymbol) : PathBinding

    /** 结构体关联项：`S::N`、`Self::f` 等。 */
    data class AssociatedValue(val owner: StructSymbol, val symbol: Symbol) : PathBinding

    /**
     * derive 生成的 `clone` 没有源码里的 FunctionSymbol，
     * 用 owner 表示“这是某个 struct 的派生方法”。
     */
    data class DerivedClone(val owner: StructSymbol) : PathBinding

    /**
     * 内建容器路径：`Box::<T>::new` / `Vec::<T>::len`。
     * [element] 是显式写出的元素类型；缺省时为 null（规范里属于 UB 路径）。
     */
    data class BuiltinContainer(
        val kind: BuiltinTypeKind,
        val element: Type?,
        val item: String,
    ) : PathBinding
}

/**
 * 一个 `CallExprNode` 的调用目标。
 *
 * [explicitSelf] 表示这是 UFCS 形式（`S::method(&s, ...)`）：
 * self 由调用者显式写在实参里，不做 autoref。
 */
sealed interface CallTarget {
    data class UserFunction(
        val symbol: FunctionSymbol,
        val signature: FunctionSignature,
    ) : CallTarget

    data class BuiltinFunction(
        val symbol: BuiltinFunctionSymbol,
    ) : CallTarget

    data class AssociatedFunction(
        val owner: StructSymbol,
        val symbol: FunctionSymbol,
        val signature: FunctionSignature,
        val explicitSelf: Boolean,
    ) : CallTarget

    data class BuiltinContainer(
        val containerType: Type,
        val method: String,
        val signature: FunctionSignature,
        val explicitSelf: Boolean,
    ) : CallTarget

    data class DerivedClone(
        val owner: StructSymbol,
        val signature: FunctionSignature,
    ) : CallTarget
}

/**
 * 点调用（`x.m()`）解析出来的方法目标。
 *
 * [adjustment] 记录“从 receiver 表达式到 self 形参”的过程：
 * 解引用几层、是否需要 autoref。IR 直接按 steps 生成取地址/加载指令。
 *
 * Phase 2 只保证“目标是谁”正确；`adjustment.steps` 先在 Phase 2 留空，
 * 精确的 deref/autoref 链由 Phase 6（place/coercion）补全。
 */
sealed interface MethodTarget {
    data class Inherent(
        val owner: StructSymbol,
        val symbol: FunctionSymbol,
        val signature: FunctionSignature,
        val adjustment: ReceiverAdjustment,
    ) : MethodTarget

    data class DerivedClone(
        val owner: StructSymbol,
        val signature: FunctionSignature,
        val adjustment: ReceiverAdjustment,
    ) : MethodTarget

    data class Builtin(
        val containerType: Type,
        val method: String,
        val signature: FunctionSignature,
        val adjustment: ReceiverAdjustment,
    ) : MethodTarget

    data class ArrayLen(
        val adjustment: ReceiverAdjustment,
    ) : MethodTarget

    /**
     * 标量 / 数组 / 共享引用的 `.clone()` 兜底：
     * 没有源码方法，也没有 derive，只是复制值。
     */
    data class CloneFallback(
        val receiverType: Type,
        val signature: FunctionSignature,
        val adjustment: ReceiverAdjustment,
    ) : MethodTarget
}

/**
 * 方法 receiver 的调整链。
 *
 * 例如 `r.add(2)`，`r: &mut Box<Counter>`，`add(&mut self)`：
 * steps = [DEREF_REF, DEREF_BOX, BORROW_MUT]。
 */
data class ReceiverAdjustment(
    val sourceType: Type,
    val targetSelfType: Type,
    val steps: List<ReceiverStep>,
)

enum class ReceiverStep {
    /** `&T` / `&mut T` -> `T` */
    DEREF_REF,

    /** `Box<T>` -> `T` */
    DEREF_BOX,

    /** `T` -> `&T` */
    BORROW_SHARED,

    /** `T` -> `&mut T` */
    BORROW_MUT,

    /** `&mut T` -> `&mut T`（重借用） */
    REBORROW_MUT,
}

/**
 * 字段访问的解析结果：字段属于哪个 struct、在声明顺序里的下标、字段类型。
 *
 * 字节偏移不在这里，IR 通过 `StructInfo.layout.fields[index].offset` 取。
 */
data class FieldAccess(
    val owner: StructSymbol,
    val index: Int,
    val type: Type,
)

/**
 * 内建容器方法的分类（Phase 7 使用）。
 *
 * 保留成枚举而不是字符串，IR 生成时可以用 `when` 穷举，避免拼错名字。
 */
enum class BuiltinMethodKind {
    BOX_NEW,
    VEC_NEW,
    VEC_LEN,
    VEC_IS_EMPTY,
    VEC_PUSH,
    VEC_REMOVE,
    BOX_CLONE,
    VEC_CLONE,
    ARRAY_LEN,
}
