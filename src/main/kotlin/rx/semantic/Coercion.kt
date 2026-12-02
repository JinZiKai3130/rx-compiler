package rx.semantic

import rx.ast.*

/**
 * 类型可赋值性 / 公共类型（阶段 9 共用）。
 *
 * 这里只处理"类型 → 类型"的规则。"无后缀字面量按 expected 定型"发生在
 * [ExprChecker.check] 的 IntLitNode 分支，不在这里。
 *
 * 批次 A 只放必需的三条；批次 B–F 再按需扩展（引用层级、容器、结构体名义类型）。
 */

/** [from] 能否直接当作 [to] 使用。 */
internal fun assignable(from: Type, to: Type): Boolean = when {
    from == to -> true
    // `!` 可以出现在任何期望类型的位置（return / break / 发散块）
    from == NeverType -> true
    // 脚手架：尚未实现类型推导的表达式一律放行
    from == UnknownType || to == UnknownType -> true
    // 引用：可变性只能在**最外层**弱化（&mut T → &T）；一旦进入被指向的类型，
    // 就必须完全相同——否则 `&mut &mut i32` 会被悄悄改写成 `&mut &i32`
    // （rej-inner-reference-mutability-is-not-rewritten）。
    // 唯一允许的“内层例外”是 `&Box<...Box<T>>` → `&T` 的解引用收敛。
    from is RefType && to is RefType ->
        (!to.mutable || from.mutable) &&
            (from.inner == to.inner ||
                from.inner == UnknownType || to.inner == UnknownType ||
                boxDerefChainMatches(from.inner, to.inner))
    else -> false
}

/**
 * 解引用收敛：沿 `Box` 逐层解引用后能否到达 [to]。
 *
 * - `&Box<Box<i32>>` → `&i32` ✓（连续解盒）
 * - `&Vec<i32>` → `&i32` ✗（Vec 不参与）
 * - `Box<i32>` → `i32` ✗（不在引用层之下，不会被调用到）
 */
private fun boxDerefChainMatches(from: Type, to: Type): Boolean {
    var current = from
    while (current is BoxType) {
        current = current.element
        if (assignable(current, to)) return true
    }
    return false
}

/** [a]、[b] 的公共类型：`!` 与 `?` 都吸收到另一侧。 */
internal fun join(a: Type, b: Type, span: Span, what: String): Type = when {
    a == NeverType -> b
    b == NeverType -> a
    a == UnknownType -> b
    b == UnknownType -> a
    a == b -> a
    // 引用 LUB：`&mut T` 与 `&T` 的公共类型是 `&T`（只能弱化，不能加强）
    a is RefType && b is RefType ->
        RefType(a.mutable && b.mutable, join(a.inner, b.inner, span, what))
    else -> throw SemanticError(span, "$what: incompatible types $a vs $b")
}

/** 不满足 [assignable] 就报错。[what] 用于诊断措辞（如 "if condition"）。 */
internal fun requireAssignable(from: Type, to: Type, span: Span, what: String) {
    if (!assignable(from, to)) {
        throw SemanticError(span, "$what must have type $to, found $from")
    }
}

/**
 * 把使用点允许的类型调整翻译成 IR 需要执行的步骤。
 *
 * 返回 null = [from] 不能在该站点当作 [to] 使用（或还有 `?` 未定型）；
 * 返回空列表 = identity（同型 / `!` 不产生值）。
 *
 * 除了 [assignable] 覆盖的引用弱化 / Box 解引用收敛，还支持
 * “共享引用自动解引用”这一种运算符站点专用的调整：
 * `x += &y` 里 RHS 的 `&i32` → `i32`（[AdjustmentStep.DEREF_REF]）。
 * `REBORROW_MUT` 需要 place/权限上下文，仍然属于 receiver adjustment。
 */
internal fun planAdjustment(from: Type, to: Type): List<AdjustmentStep>? {
    if (from == UnknownType || to == UnknownType) return null
    if (assignable(from, to)) return adjustmentSteps(from, to)
    if (from is RefType && !from.mutable && from.inner == to) {
        return listOf(AdjustmentStep.DEREF_REF)
    }
    return null
}

private fun adjustmentSteps(from: Type, to: Type): List<AdjustmentStep> = when {
    from == to -> emptyList()
    from is RefType && to is RefType -> {
        val head = if (!to.mutable && from.mutable) {
            listOf(AdjustmentStep.MUT_REF_TO_SHARED)
        } else {
            emptyList()
        }
        head + adjustmentSteps(from.inner, to.inner)
    }
    // `&Box<...Box<T>> -> &T`：沿 Box 链逐层解引用；引用本身保留。
    from is BoxType -> listOf(AdjustmentStep.DEREF_BOX) + adjustmentSteps(from.element, to)
    // 经过 assignable 过滤后，剩下的只可能是 identity / `!`；
    // `!` 不产生值，所以也不需要额外步骤。
    else -> emptyList()
}

/**
 * 剥掉一层**共享**引用（`&T → T`）。
 *
 * 算术 / 位运算 / 移位 / 一元运算最多允许一层 `&`：
 * - `&mut T` 直接拒绝（`-&mut a` 就是用例）；
 * - `&&T` 剥一层后仍是 `&T`，后面的"必须是整数"检查自然会失败，不需要单独数层数。
 */
internal fun stripSharedRef(type: Type, span: Span, what: String): Type = when {
    type == UnknownType -> UnknownType
    type is RefType && !type.mutable -> type.inner
    type is RefType -> throw SemanticError(span, "$what does not accept a mutable reference")
    else -> type
}