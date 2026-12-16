package com.zmf.agent.core.model

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 编译后的白名单表达式，只接受一个自变量 `x`。
 *
 * 求值不使用脚本引擎与反射；定义域外、除零、溢出等非有限结果统一返回 null，
 * 由采样器断开曲线而不是画出越界坐标。
 */
class CompiledFigureExpression internal constructor(
    private val root: FigureExprNode
) {
    /**
     * 计算 x 处的函数值。
     *
     * @return 有限数值；结果不是有限数（NaN、正负无穷）时返回 null。
     */
    fun eval(x: Double): Double? {
        val value = root.eval(x)
        return if (value.isFinite()) value else null
    }
}

/**
 * 白名单表达式编译器。
 *
 * 语法：数字（含小数与科学计数法）、变量 `x`、常量 `pi` / `e`、一元正负号、
 * 二元 `+ - * / ^`（`^` 右结合且优先级高于一元正负号）、括号，以及白名单单参函数：
 * `sin`、`cos`、`tan`、`asin`、`acos`、`atan`、`sqrt`、`abs`、`log`（自然对数）、`ln`、
 * `log10`、`exp`、`floor`、`ceil`。任何其他标识符、函数或字符都以
 * [FigureException]（`E_INVALID_ARGUMENT`）拒绝。
 */
object FigureExpression {

    /** 支持的函数名；用于错误提示与求值分派。 */
    val FUNCTION_NAMES: List<String> = listOf(
        "sin", "cos", "tan", "asin", "acos", "atan",
        "sqrt", "abs", "log", "ln", "log10", "exp", "floor", "ceil"
    )

    /**
     * 编译一条表达式。
     *
     * @throws FigureException 语法错误、未知标识符或函数、表达式嵌套过深或过长。
     */
    fun compile(source: String): CompiledFigureExpression {
        val text = source.trim()
        if (text.isEmpty()) {
            throw FigureException(
                "E_INVALID_ARGUMENT",
                "表达式不能为空；请填写关于 x 的表达式，例如 x^2 或 sin(x)。"
            )
        }
        val tokens = tokenizeExpression(text)
        if (tokens.size > MAX_EXPRESSION_TOKENS) {
            throw FigureException(
                "E_TOO_LARGE",
                "表达式超过 " + MAX_EXPRESSION_TOKENS + " 个词元的长度上限；请简化表达式后重试。"
            )
        }
        val parser = FigureExpressionParser(tokens, text)
        val node = parser.parse()
        parser.expectEnd()
        return CompiledFigureExpression(node)
    }
}

private const val MAX_EXPRESSION_TOKENS = 512

private fun isExprDigit(c: Char): Boolean = c in '0'..'9'

private fun isExprLetter(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'

private fun tokenizeExpression(text: String): List<FigureToken> {
    val tokens = ArrayList<FigureToken>()
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            c.isWhitespace() -> i++
            isExprDigit(c) || (c == '.' && i + 1 < text.length && isExprDigit(text[i + 1])) -> {
                val start = i
                while (i < text.length && isExprDigit(text[i])) i++
                if (i < text.length && text[i] == '.') {
                    i++
                    while (i < text.length && isExprDigit(text[i])) i++
                }
                if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
                    val expStart = i
                    i++
                    if (i < text.length && (text[i] == '+' || text[i] == '-')) i++
                    val digitsStart = i
                    while (i < text.length && isExprDigit(text[i])) i++
                    if (i == digitsStart) i = expStart
                }
                val raw = text.substring(start, i)
                val value = raw.toDoubleOrNull()
                    ?: throw FigureException(
                        "E_INVALID_ARGUMENT",
                        "表达式第 " + (start + 1) + " 个字符处的数字「" + raw + "」无法识别；请检查数字格式。"
                    )
                if (!value.isFinite()) {
                    throw FigureException(
                        "E_TOO_LARGE",
                        "表达式第 " + (start + 1) + " 个字符处的数字超出可表示范围；请缩小数值后重试。"
                    )
                }
                tokens.add(FigureToken(FigureTokenKind.NUMBER, raw, start, value))
            }
            isExprLetter(c) || c == '_' -> {
                val start = i
                while (i < text.length && (isExprLetter(text[i]) || isExprDigit(text[i]) || text[i] == '_')) i++
                tokens.add(FigureToken(FigureTokenKind.IDENT, text.substring(start, i), start))
            }
            else -> {
                val kind = when (c) {
                    '+' -> FigureTokenKind.PLUS
                    '-' -> FigureTokenKind.MINUS
                    '*' -> FigureTokenKind.STAR
                    '/' -> FigureTokenKind.SLASH
                    '^' -> FigureTokenKind.CARET
                    '(' -> FigureTokenKind.LPAREN
                    ')' -> FigureTokenKind.RPAREN
                    else -> throw FigureException(
                        "E_INVALID_ARGUMENT",
                        "表达式第 " + (i + 1) + " 个字符处含不支持的字符「" + c + "」；" +
                            "只允许数字、x、pi、e、+ - * / ^、括号与白名单函数。"
                    )
                }
                tokens.add(FigureToken(kind, c.toString(), i))
                i++
            }
        }
    }
    tokens.add(FigureToken(FigureTokenKind.END, "", text.length))
    return tokens
}

private enum class FigureTokenKind {
    NUMBER, IDENT, PLUS, MINUS, STAR, SLASH, CARET, LPAREN, RPAREN, END
}

private class FigureToken(
    val kind: FigureTokenKind,
    val text: String,
    val pos: Int,
    val number: Double = 0.0
)

/** 递归下降解析器；节点深度、括号与函数嵌套共用同一层数计数。 */
private class FigureExpressionParser(
    private val tokens: List<FigureToken>,
    private val source: String
) {
    private var index = 0
    private var depth = 0

    fun parse(): FigureExprNode = parseAdd()

    fun expectEnd() {
        if (peek().kind != FigureTokenKind.END) {
            fail(peek(), "多余的内容「" + peek().text + "」")
        }
    }

    private fun peek(): FigureToken = tokens[index]

    private fun next(): FigureToken = tokens[index++]

    private fun match(kind: FigureTokenKind): Boolean {
        if (peek().kind != kind) return false
        index++
        return true
    }

    private fun fail(token: FigureToken, detail: String): Nothing {
        throw FigureException(
            "E_INVALID_ARGUMENT",
            "表达式第 " + (token.pos + 1) + " 个字符处" + detail +
                "；请检查括号、运算符与函数名后重试（原表达式：" + source + "）。"
        )
    }

    private fun enter() {
        depth++
        if (depth > FigureLimits.MAX_EXPRESSION_DEPTH) {
            throw FigureException(
                "E_TOO_LARGE",
                "表达式嵌套超过 " + FigureLimits.MAX_EXPRESSION_DEPTH + " 层；请简化括号或函数嵌套后重试。"
            )
        }
    }

    private fun leave() {
        depth--
    }

    private fun parseAdd(): FigureExprNode {
        enter()
        try {
            var node = parseMul()
            while (true) {
                val token = peek()
                val op = when (token.kind) {
                    FigureTokenKind.PLUS -> '+'
                    FigureTokenKind.MINUS -> '-'
                    else -> return node
                }
                next()
                val right = parseMul()
                node = FigureBinaryNode(op, node, right)
            }
        } finally {
            leave()
        }
    }

    private fun parseMul(): FigureExprNode {
        var node = parseUnary()
        while (true) {
            val token = peek()
            val op = when (token.kind) {
                FigureTokenKind.STAR -> '*'
                FigureTokenKind.SLASH -> '/'
                else -> return node
            }
            next()
            val right = parseUnary()
            node = FigureBinaryNode(op, node, right)
        }
    }

    private fun parseUnary(): FigureExprNode {
        enter()
        try {
            return when (peek().kind) {
                FigureTokenKind.MINUS -> {
                    next()
                    FigureNegateNode(parseUnary())
                }
                FigureTokenKind.PLUS -> {
                    next()
                    parseUnary()
                }
                else -> parsePower()
            }
        } finally {
            leave()
        }
    }

    private fun parsePower(): FigureExprNode {
        val base = parsePrimary()
        if (match(FigureTokenKind.CARET)) {
            // 右结合，且指数可带一元符号：2^-1、2^3^2 都按数学口径解析
            val exponent = parseUnary()
            return FigureBinaryNode('^', base, exponent)
        }
        return base
    }

    private fun parsePrimary(): FigureExprNode {
        val token = peek()
        return when (token.kind) {
            FigureTokenKind.NUMBER -> {
                next()
                FigureNumberNode(token.number)
            }
            FigureTokenKind.IDENT -> {
                next()
                parseIdentifier(token)
            }
            FigureTokenKind.LPAREN -> {
                next()
                enter()
                val inner = try {
                    parseAdd()
                } finally {
                    leave()
                }
                if (!match(FigureTokenKind.RPAREN)) {
                    fail(peek(), "缺少右括号「)」")
                }
                inner
            }
            else -> fail(token, "缺少数字、变量、函数或左括号")
        }
    }

    private fun parseIdentifier(token: FigureToken): FigureExprNode {
        val name = token.text.lowercase()
        if (match(FigureTokenKind.LPAREN)) {
            if (name !in FigureExpression.FUNCTION_NAMES) {
                fail(
                    token,
                    "的函数「" + token.text + "」不在白名单中，可用函数：" +
                        FigureExpression.FUNCTION_NAMES.joinToString("、")
                )
            }
            enter()
            val arg = try {
                parseAdd()
            } finally {
                leave()
            }
            if (!match(FigureTokenKind.RPAREN)) {
                fail(peek(), "缺少函数 " + name + " 的右括号「)」")
            }
            return FigureFunctionNode(name, arg)
        }
        return when (name) {
            "x" -> FigureVariableNode
            "pi" -> FigureNumberNode(Math.PI)
            "e" -> FigureNumberNode(Math.E)
            else -> fail(
                token,
                "的标识符「" + token.text + "」不在白名单中；只允许变量 x、常量 pi、e 与白名单函数"
            )
        }
    }
}

/** 表达式语法树节点；只在本文件内使用。 */
internal sealed interface FigureExprNode {
    fun eval(x: Double): Double
}

private class FigureNumberNode(private val value: Double) : FigureExprNode {
    override fun eval(x: Double): Double = value
}

private object FigureVariableNode : FigureExprNode {
    override fun eval(x: Double): Double = x
}

private class FigureNegateNode(private val child: FigureExprNode) : FigureExprNode {
    override fun eval(x: Double): Double = -child.eval(x)
}

private class FigureBinaryNode(
    private val op: Char,
    private val left: FigureExprNode,
    private val right: FigureExprNode
) : FigureExprNode {
    override fun eval(x: Double): Double {
        val a = left.eval(x)
        val b = right.eval(x)
        return when (op) {
            '+' -> a + b
            '-' -> a - b
            '*' -> a * b
            '/' -> a / b
            '^' -> a.pow(b)
            else -> throw IllegalStateException("未知运算符：" + op)
        }
    }
}

private class FigureFunctionNode(
    private val name: String,
    private val arg: FigureExprNode
) : FigureExprNode {
    override fun eval(x: Double): Double {
        val v = arg.eval(x)
        return when (name) {
            "sin" -> sin(v)
            "cos" -> cos(v)
            "tan" -> tan(v)
            "asin" -> asin(v)
            "acos" -> acos(v)
            "atan" -> atan(v)
            "sqrt" -> sqrt(v)
            "abs" -> abs(v)
            "log", "ln" -> ln(v)
            "log10" -> log10(v)
            "exp" -> exp(v)
            "floor" -> floor(v)
            "ceil" -> ceil(v)
            else -> throw IllegalStateException("未知函数：" + name)
        }
    }
}
