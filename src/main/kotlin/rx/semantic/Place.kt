package rx.semantic

import rx.ast.Type

/**
 * 检查期使用的 place 结果。
 *
 * 除了“能不能写”的权限信息，还保存从 root 到当前值的投影链：
 * - 路径 → `Local`；
 * - 临时值 → `Temporary`；
 * - 字段/下标/解引用分别追加一个 [Projection]。
 *
 * [toPlaceInfo] 把它转成持久侧表里的 [PlaceInfo]；IR 只读侧表，不需要
 * 重新从 AST 推导地址路径。
 */
internal class Place(
    val type: Type,
    val mutable: Boolean,
    val underShared: Boolean, // 用来规避&&mut的情况
    val root: PlaceRoot,
    val projections: List<Projection>,
) {
    fun toPlaceInfo(): PlaceInfo =
        PlaceInfo(root, projections, type, mutable, underShared)
}