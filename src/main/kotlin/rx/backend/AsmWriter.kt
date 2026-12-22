package rx.backend

/** 拼接 RV32IM 汇编文本的小工具：只管标签/缩进/指示符，不关心指令含义。 */
class AsmWriter {
    private val sb = StringBuilder()

    /** 指示符顶格写，如 `.text`、`.globl main`。 */
    fun directive(text: String) {
        sb.appendLine(text)
    }

    fun label(name: String) {
        sb.appendLine("$name:")
    }

    fun ins(text: String) {
        sb.appendLine("    $text")
    }

    fun comment(text: String) {
        sb.appendLine("    # $text")
    }

    fun blank() {
        sb.appendLine()
    }

    override fun toString(): String = sb.toString()
}
