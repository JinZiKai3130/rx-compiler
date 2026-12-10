package rx.semantic

import rx.ast.I32Type
import rx.ast.Type

/**
 * Phase 7：运行时符号名与入口约定。
 *
 * 这里是编译器唯一的“外部符号字典”。IR 生成时不要自己写 `"printf"` /
 * `"malloc"`，而是统一从这里取：
 *
 * - `print_i32` / `println_i32` → REIMU 的 `printf`；
 * - `get_i32` → REIMU 的 `scanf`；
 * - `Box` / `Vec` 的堆分配 → `malloc` / `free`；
 * - 用户 `main` 的 mangled name 仍是 `rx$main`，最终程序另有一个
 *   C ABI 的 `main` wrapper：调用 `rx$main` 后返回 0。
 *
 * `Mangler` 负责编译器生成的**内部**符号（用户函数、方法、derive 方法）；
 * `RuntimeNames` 负责**外部运行时**符号与入口 ABI，两者不要混用。
 */
internal object RuntimeNames {

    /** 最终导出入口（C ABI）。 */
    const val MAIN_WRAPPER = "main"

    /** wrapper 的返回值类型；参考实现固定返回 0。 */
    val MAIN_WRAPPER_RETURN_TYPE: Type = I32Type

    /** wrapper 调用用户 main 后返回的整数值。 */
    const val MAIN_WRAPPER_RETURN_VALUE = 0

    /** REIMU / C 运行时提供的 I/O 与分配函数。 */
    const val PRINTF = "printf"
    const val SCANF = "scanf"
    const val MALLOC = "malloc"
    const val REALLOC = "realloc"
    const val MEMMOVE = "memmove"
    const val MEMCPY = "memcpy"
    const val FREE = "free"

    /** 内建 I/O 使用的格式串。 */
    const val PRINT_I32_FORMAT = "%d"
    const val PRINTLN_I32_FORMAT = "%d\n"
    const val GET_I32_FORMAT = "%d"

    /**
     * 内建函数名 → 运行时 C 函数名。
     * 返回 null 表示这个内建函数不由外部 C 函数直接实现
     * （例如 `Box::new` / `Vec::*` 由 IR 生成辅助代码）。
     */
    fun builtinFunction(name: String): String? = when (name) {
        "print_i32", "println_i32" -> PRINTF
        "get_i32" -> SCANF
        else -> null
    }

    /** 内建 I/O 的格式串；非 I/O 内建返回 null。 */
    fun builtinFormat(name: String): String? = when (name) {
        "print_i32" -> PRINT_I32_FORMAT
        "println_i32" -> PRINTLN_I32_FORMAT
        "get_i32" -> GET_I32_FORMAT
        else -> null
    }
}
