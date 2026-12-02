package rx.semantic

import rx.ast.*

/**
 * Phase 7：derive 方法计划。
 *
 * 这里不生成 IR，也不复制/比较字段；只把“这个 struct 需要哪个 derive 方法、
 * 方法叫什么名字、签名是什么”写进 `derivedMethods` 侧表。
 *
 * 生成规则：
 * - `Clone` / `Copy` → 一个 clone 方法；`Copy` 复用同一个计划，
 *   IR 可以根据 `isCopy(owner)` 决定是否退化成按位复制；
 * - `PartialEq` / `Eq` → 一个相等性方法；`Eq` 只是 `PartialEq` 的别名，
 *   与 `PartialEq` 共用 mangled name 和签名；
 * - 字段级递归（字段是 `Box`/`Vec`/数组/struct 时继续展开）由 IR 按
 *   `StructInfo.layout` 和字段类型完成，不在这里生成指令。
 */
internal class DerivePlanner(private val ctx: SemanticContext) {

    fun run(items: List<ItemNode>) {
        for (item in items) {
            if (item is StructNode) planStruct(item)
        }
    }

    private fun planStruct(node: StructNode) {
        val symbol = ctx.globals.lookupType(node.name) as? StructSymbol ?: return
        val derives = node.derives.toSet()
        val selfType = StructType(symbol.name, symbol.node)

        if (Derive.CLONE in derives || Derive.COPY in derives) {
            val signature = FunctionSignature(
                paramTypes = emptyList(),
                returnType = selfType,
                selfParam = SHARED_SELF,
            )
            ctx.model.recordDerivedMethod(
                symbol,
                Derive.CLONE,
                DerivedMethodInfo(
                    owner = symbol,
                    trait = Derive.CLONE,
                    mangledName = Mangler.derivedMethodName(symbol.name, Derive.CLONE),
                    signature = signature,
                ),
            )
        }

        if (Derive.PARTIAL_EQ in derives || Derive.EQ in derives) {
            val signature = FunctionSignature(
                paramTypes = listOf(RefType(mutable = false, inner = selfType)),
                returnType = BoolType,
                selfParam = SHARED_SELF,
            )
            val partialEq = DerivedMethodInfo(
                owner = symbol,
                trait = Derive.PARTIAL_EQ,
                mangledName = Mangler.derivedMethodName(symbol.name, Derive.PARTIAL_EQ),
                signature = signature,
            )
            ctx.model.recordDerivedMethod(symbol, Derive.PARTIAL_EQ, partialEq)

            // Eq 没有额外操作；用一个同名同签名的计划表示“复用 PartialEq”。
            if (Derive.EQ in derives) {
                ctx.model.recordDerivedMethod(
                    symbol,
                    Derive.EQ,
                    DerivedMethodInfo(
                        owner = symbol,
                        trait = Derive.EQ,
                        mangledName = partialEq.mangledName,
                        signature = signature,
                    ),
                )
            }
        }
    }
}
