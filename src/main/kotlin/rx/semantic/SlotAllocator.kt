package rx.semantic

import rx.ast.FnNode
import rx.ast.ImplNode
import rx.ast.ItemNode

/**
 * Phase 3：给每个函数的局部变量分配 slot。
 *
 * 槽位顺序固定为：
 *
 *     self → 参数（源码顺序）→ let（声明顺序）
 *
 * `slot` 只是“函数内第几个局部”，具体栈偏移由 IR 根据类型布局计算。
 * 这里不做任何类型/名字检查，只在 BodyChecker 已经把局部表填好后编号。
 */
class SlotAllocator(private val ctx: SemanticContext) {

    fun assign(items: List<ItemNode>) {
        for (item in items) {
            when (item) {
                is FnNode -> assignFunction(item)

                is ImplNode -> {
                    for (member in item.items) {
                        if (member is FnNode) assignFunction(member)
                    }
                }

                else -> Unit
            }
        }
    }

    private fun assignFunction(node: FnNode) {
        val locals = ctx.model.functionLocalsOf(node)
        for ((index, local) in locals.withIndex()) {
            local.slot = index
        }
    }
}
