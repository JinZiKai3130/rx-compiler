package rx.semantic

import rx.ast.*

/**
 * 符号：名字解析的产物，存进 [Scope] 的两个名字空间（类型 / 值）。
 *
 * WP0 只搭分类骨架；WP1 起补字段（函数签名、derive 集合、常量值、关联项的 owner 等）——
 * 字段加在具体子类上，不动本接口。
 */
sealed interface Symbol {
    val name: String
}

/** 结构体（类型名字空间）。 */
class StructSymbol(
    override val name: String,
    val node: StructNode,
) : Symbol {
    /** 方法和关联常量共享一个关联值名字空间，多个 impl 块共用这张表。 */
    val associatedValues: MutableMap<String, Symbol> = LinkedHashMap()

    /** 字段名 → 内部类型；LinkedHashMap 保持声明顺序（布局要用）。 */
    val fields: MutableMap<String, Type> = LinkedHashMap()
}

/** 解析后的函数签名（类型都已翻译成内部 Type）。 */
data class FunctionSignature(
    val paramTypes: List<Type>,   // 不含 self
    val returnType: Type,         // 没写 `-> T` 就是 UnitType
    val selfParam: SelfParam?,    // null = 普通函数 / 关联函数
)

/**
 * 函数或方法（值名字空间）。
 * [receiver] 非空 = `impl` 块里的方法/关联函数，存 impl 的目标类型写法；
 * 为空 = 顶层普通函数。
 */
class FunctionSymbol(
    override val name: String,
    val node: FnNode,
    val receiver: TypeRefNode? = null,
    val owner: StructSymbol? = null,
) : Symbol {
    /** 阶段 6 填充。 */
    var signature: FunctionSignature? = null
}

/** 常量（值名字空间）：顶层 `const`；impl 里的关联常量（WP1 接线时再补 owner）。 */
class ConstantSymbol(
    override val name: String,
    val node: ConstNode,
    val owner: StructSymbol? = null,   // 顶层常量 = null；impl 里 = 所属 struct
) : Symbol

/**
 * 局部变量与函数参数（值名字空间）。
 *
 * Phase 3 起它不只是“作用域里的临时条目”，而是 IR 能消费的持久符号：
 * - [id]：函数内唯一编号；shadowing 产生的同名变量靠它区分；
 * - [owner]：所属函数；顶层/关联函数都有 FunctionSymbol；
 * - [slot]：函数内第几个局部（self → 参数 → let），由 [SlotAllocator] 分配；
 *   具体栈偏移由 IR 根据布局计算，不在这里。
 */
class LocalSymbol(
    val id: Int,
    override val name: String,
    val mutable: Boolean,
    val type: Type,
    val span: Span?,
    val owner: FunctionSymbol?,
    var slot: Int = -1,
) : Symbol

// 包含i32、Box等等
enum class BuiltinTypeKind {
    I32, U32, ISIZE, USIZE, BOOL, BOX, VEC,
}

class BuiltinTypeSymbol(
    override val name: String,
    val kind: BuiltinTypeKind,
) : Symbol

// 包括print_i32等
class BuiltinFunctionSymbol(
    override val name: String,
    val paramTypes: List<Type>,
    val returnType: Type,
) : Symbol

/**
 * `self` 的类型：`S` / `&S` / `&mut S`。
 *
 * 两处共用：
 * - 方法体里的 `self` 局部绑定（[BodyChecker]）；
 * - UFCS 形式 `Type::method(receiver, args)` 的第一个显式实参类型。
 */
internal fun selfValueType(selfParam: SelfParam, owner: StructSymbol): Type {
    val selfStruct = StructType(owner.name, owner.node)
    return if (selfParam.byReference) {
        RefType(selfParam.mutable, selfStruct)
    } else {
        selfStruct
    }
}

