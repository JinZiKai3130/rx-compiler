package rx

import org.antlr.v4.runtime.Token
import rx.ast.AstBuilder
import rx.ast.AstPrinter
import rx.ast.CrateNode
import rx.backend.Rv32Codegen
import rx.frontend.ENTRY_RULES
import rx.frontend.ParserDriver
import rx.frontend.SyntaxDiagnostic
import rx.gen.RxLexer
import rx.gen.RxParser
import rx.ir.IrPrinter
import rx.ir.IrUnsupported
import rx.lower.IrLowering
import rx.semantic.SemanticAnalyzer
import rx.semantic.SemanticDumper
import rx.semantic.SemanticError
import rx.semantic.SemanticModelVerifier
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess

private const val USAGE =
    "usage: rxc [--stage lex|parse|semantic|ir|codegen] [--entry crate|item|expression|letStatement|typeRef]\n" +
        "           [--dump-cst] [--dump-ast] [--tokens] [--verify-model]\n" +
        "           [--dump-semantic] [--dump-bindings] [-o <output>] <file.rx>"

/**
 * Rx compiler CLI.
 *
 * Exit codes:
 *   0 = accepted (with --dump-ast / --dump-semantic / --dump-bindings:
 *       the AST / semantic model was also built successfully)
 *   1 = lexing / parsing / semantic errors
 *   2 = usage / I/O error
 *   3 = parsed cleanly, but the AST builder / IR lowering does not support the
 *       construct yet, or --verify-model found an incomplete semantic model
 */
fun main(args: Array<String>) {
    var stage = "parse"
    var entry = "crate"
    var dumpCst = false
    var dumpAst = false
    var dumpTokens = false
    var verifyModel = false
    var dumpSemantic = false
    var dumpBindings = false
    var output: String? = null
    val files = mutableListOf<String>()

    var index = 0
    while (index < args.size) {
        when (args[index]) {
            "--stage" -> {
                index++
                if (index >= args.size) usageError()
                stage = args[index]
            }
            "--entry" -> {
                index++
                if (index >= args.size) usageError()
                entry = args[index]
            }
            "--dump-cst" -> dumpCst = true
            "--dump-ast" -> dumpAst = true
            "--tokens" -> dumpTokens = true
            "--verify-model" -> verifyModel = true
            "--dump-semantic" -> dumpSemantic = true
            "--dump-bindings" -> dumpBindings = true
            "-o", "--output" -> {
                index++
                if (index >= args.size) usageError()
                output = args[index]
            }
            "-h", "--help" -> {
                println(USAGE)
                return
            }
            else -> {
                if (args[index].startsWith("--")) usageError()
                files += args[index]
            }
        }
        index++
    }

    // --stage ir / codegen 和 --dump-semantic / --dump-bindings 一样，都需要完整 model。
    val needsModel = stage == "semantic" || stage == "ir" || stage == "codegen" || dumpSemantic || dumpBindings

    if (stage != "lex" && stage != "parse" && stage != "semantic" && stage != "ir" && stage != "codegen") usageError()
    if (entry !in ENTRY_RULES) usageError()
    if (stage == "lex" && (dumpAst || dumpCst || needsModel)) usageError()
    if (needsModel && entry != "crate") usageError()
    if (verifyModel && stage != "semantic" && stage != "ir" && stage != "codegen") usageError()
    if ((stage == "ir" || stage == "codegen") && output == null) usageError()
    if (files.size != 1) usageError()

    val file = files[0]

    if (stage == "lex") {
        val result = try {
            ParserDriver().lexOnly(file)
        } catch (e: IOException) {
            ioError(file, e)
        }

        if (dumpTokens) dumpTokenList(result.tokens.tokens)
        if (result.diagnostics.isNotEmpty()) report(file, result.diagnostics)
        return
    }

    val result = try {
        ParserDriver().parseEntry(file, entry)
    } catch (e: IOException) {
        ioError(file, e)
    }

    if (dumpTokens) dumpTokenList(result.tokens.tokens)
    if (dumpCst) println(result.tree.toStringTree(result.parser))
    if (result.diagnostics.isNotEmpty()) report(file, result.diagnostics)

    if (dumpAst || needsModel) {
        val root = try {
            AstBuilder().visit(result.tree)
        } catch (e: RuntimeException) {
            System.err.println("$file: error: [ast] ${e.message}")
            exitProcess(3)
        }

        if (dumpAst) {
            if (root == null) {
                // use 声明按规范整条丢弃、不建树：这是预期行为，不算失败。
                val item = result.tree as? RxParser.ItemContext
                if (item != null && item.useDeclaration() != null) {
                    println("(use declaration discarded: no AST node)")
                } else {
                    System.err.println("$file: error: [ast] builder produced no node for entry '$entry'")
                    exitProcess(3)
                }
            } else {
                print(AstPrinter().print(root))
            }
        }

        if (needsModel) {
            if (root !is CrateNode) {
                System.err.println("$file: error: [ast] semantic/ir stage expects a crate node")
                exitProcess(3)
            }
            try {
                val model = SemanticAnalyzer().analyze(root)

                // 开发期自检：确认类型侧表完整。默认关闭，不影响验收行为。
                if (verifyModel) {
                    val issues = SemanticModelVerifier.verify(root, model)
                    if (issues.isNotEmpty()) {
                        for (issue in issues) {
                            System.err.println("$file: error: [model] $issue")
                        }
                        exitProcess(3)
                    }
                }

                // 开发期交接工具：打印 model 摘要 / 名字绑定；不影响验收行为。
                if (dumpSemantic || dumpBindings) {
                    val dumper = SemanticDumper(model)
                    if (dumpSemantic) print(dumper.dumpModel())
                    if (dumpBindings) print(dumper.dumpBindings())
                }

                if (stage == "ir" || stage == "codegen") {
                    val module = IrLowering(model).lower()
                    val text = if (stage == "ir") IrPrinter().print(module) else Rv32Codegen(model, module).emit()
                    try {
                        File(output!!).writeText(text)
                    } catch (e: IOException) {
                        System.err.println("error: cannot write '$output': ${e.message}")
                        exitProcess(2)
                    }
                }
            } catch (e: IrUnsupported) {
                val label = if (stage == "codegen") "codegen" else "ir"
                System.err.println("$file: error: [$label] ${e.message}")
                exitProcess(3)
            } catch (e: SemanticError) {
                System.err.println(e.render(file))
                exitProcess(1)
            }
        }
    }
}

private fun usageError(): Nothing {
    System.err.println(USAGE)
    exitProcess(2)
}

private fun ioError(file: String, e: IOException): Nothing {
    System.err.println("error: cannot read '$file': ${e.message}")
    exitProcess(2)
}

private fun report(file: String, diagnostics: List<SyntaxDiagnostic>): Nothing {
    for (d in diagnostics) System.err.println(d.render(file))
    exitProcess(1)
}

private fun dumpTokenList(tokens: List<Token>) {
    for (t in tokens) {
        val name = RxLexer.VOCABULARY.getSymbolicName(t.type) ?: t.type.toString()
        val text = t.text?.replace("\n", "\\n") ?: ""
        println("${t.tokenIndex}\t$name\t'$text'\t@${t.line}:${t.charPositionInLine}")
    }
}
