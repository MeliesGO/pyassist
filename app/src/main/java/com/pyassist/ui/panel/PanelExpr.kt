package com.pyassist.ui.panel

/**
 * 面板 4.0 R1 轻量表达式求值器（组合卡 visible/样式用）。
 * 白名单递归下降 AST——只有运算符与字面量，无函数调用/属性访问，注入面为零。
 *
 * 语法：`||` `&&` `==` `!=` `>` `>=` `<` `<=` `+` `-`（含一元负号）`!` 括号；
 * 操作数：`$状态键`、数字、'字符串'/"字符串"、true/false。
 * 语义：比较双方均可解析为数字则按数值比较，否则按字符串比较（缺键按空串）。
 *
 * eval 任何解析/求值错误返回 null（调用方按隐藏处理，不崩渲染）；isValid 只校验能否解析，与求值结果无关。
 */
object PanelExpr {

    /** 求值；表达式为空视为恒真（无条件的卡）。 */
    fun eval(expr: String, state: Map<String, String>): Any? {
        if (expr.isBlank()) return true
        return try {
            val p = Parser(tokenize(expr), state)
            val v = p.parseOr()
            p.expectEnd()
            v
        } catch (_: Exception) {
            null
        }
    }

    /** 语法校验（编辑器用）：只验词法+语法能否解析成功（裸引用缺键求值为 null 仍合法）；空表达式合法（恒显）。 */
    fun isValid(expr: String): Boolean {
        if (expr.isBlank()) return true
        return try {
            val p = Parser(tokenize(expr), emptyMap())
            p.parseOr() // 只求解析走完；求值结果（含缺键得出的 null）不参与合法性判定
            p.expectEnd()
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 假值词表（大小写不敏感），与 PanelState.isOn 的"开"词表（true/on/1/yes）对称。 */
    private val FALSE_WORDS = setOf("", "false", "off", "0", "no")

    /** 真值语义：null→假；数字 0→假；字符串空串/false/off/0/no（大小写不敏感）或数值为 0 的数字串（如 "0.0"）→假，其余真。 */
    fun truthy(v: Any?): Boolean = when (v) {
        null -> false
        is Boolean -> v
        is Number -> v.toDouble() != 0.0
        is String -> {
            val s = v.trim().lowercase()
            if (s in FALSE_WORDS) false else s.toDoubleOrNull()?.let { it != 0.0 } ?: true
        }
        else -> true
    }

    /** 显隐便捷入口：空表达式恒显；求值失败（null）按隐藏。 */
    fun visible(expr: String, state: Map<String, String>): Boolean {
        if (expr.isBlank()) return true
        val v = eval(expr, state) ?: return false
        return truthy(v)
    }

    // ─── 词法 ───

    private sealed class Tok
    private data class NumTok(val v: Double) : Tok()
    private data class StrTok(val v: String) : Tok()
    private data class RefTok(val name: String) : Tok()
    private data class BoolTok(val v: Boolean) : Tok()
    private data class OpTok(val op: String) : Tok()

    private fun tokenize(s: String): List<Tok> {
        val toks = mutableListOf<Tok>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c.isWhitespace() -> i++
                c == '$' -> {
                    i++
                    val st = i
                    while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '.' || s[i] in '\u4e00'..'\u9fff')) i++
                    if (i == st) throw IllegalStateException("$ 后缺状态键名")
                    toks.add(RefTok(s.substring(st, i)))
                }
                c == '\'' || c == '"' -> {
                    i++
                    val st = i
                    while (i < s.length && s[i] != c) i++
                    if (i >= s.length) throw IllegalStateException("字符串未闭合")
                    toks.add(StrTok(s.substring(st, i)))
                    i++
                }
                c.isDigit() -> {
                    val st = i
                    while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                    toks.add(NumTok(s.substring(st, i).toDouble()))
                }
                s.startsWith("&&", i) -> { toks.add(OpTok("&&")); i += 2 }
                s.startsWith("||", i) -> { toks.add(OpTok("||")); i += 2 }
                s.startsWith("==", i) -> { toks.add(OpTok("==")); i += 2 }
                s.startsWith("!=", i) -> { toks.add(OpTok("!=")); i += 2 }
                s.startsWith(">=", i) -> { toks.add(OpTok(">=")); i += 2 }
                s.startsWith("<=", i) -> { toks.add(OpTok("<=")); i += 2 }
                c in ">!<+-()" -> { toks.add(OpTok(c.toString())); i++ }
                s.startsWith("true", i) && (i + 4 >= s.length || !s[i + 4].isLetterOrDigit()) -> { toks.add(BoolTok(true)); i += 4 }
                s.startsWith("false", i) && (i + 5 >= s.length || !s[i + 5].isLetterOrDigit()) -> { toks.add(BoolTok(false)); i += 5 }
                else -> throw IllegalStateException("无法识别的字符: $c")
            }
        }
        return toks
    }

    // ─── 语法（优先级：|| < && < 比较 < +- < 一元 !/- < 括号/字面量） ───

    private class Parser(val toks: List<Tok>, val state: Map<String, String>) {
        var pos = 0
        fun peek(): Tok? = toks.getOrNull(pos)
        fun eat(op: String): Boolean {
            if ((peek() as? OpTok)?.op == op) { pos++; return true }
            return false
        }
        fun expectEnd() {
            if (pos != toks.size) throw IllegalStateException("表达式末尾有多余内容")
        }

        fun parseOr(): Any? {
            var l = parseAnd()
            while (eat("||")) {
                val r = parseAnd()
                l = truthy(l) || truthy(r)
            }
            return l
        }

        fun parseAnd(): Any? {
            var l = parseCmp()
            while (eat("&&")) {
                val r = parseCmp()
                l = truthy(l) && truthy(r)
            }
            return l
        }

        fun parseCmp(): Any? {
            val l = parseAdd()
            val op = (peek() as? OpTok)?.op
            if (op == "==" || op == "!=" || op == ">" || op == "<" || op == ">=" || op == "<=") {
                pos++
                val r = parseAdd()
                val ln = (l as? Number)?.toDouble() ?: (l as? String)?.toDoubleOrNull()
                val rn = (r as? Number)?.toDouble() ?: (r as? String)?.toDoubleOrNull()
                if (ln != null && rn != null) {
                    return when (op) {
                        "==" -> ln == rn; "!=" -> ln != rn
                        ">" -> ln > rn; "<" -> ln < rn
                        ">=" -> ln >= rn; else -> ln <= rn
                    }
                }
                val ls = l?.toString() ?: ""
                val rs = r?.toString() ?: ""
                return when (op) {
                    "==" -> ls == rs; "!=" -> ls != rs
                    ">" -> ls > rs; "<" -> ls < rs
                    ">=" -> ls >= rs; else -> ls <= rs
                }
            }
            return l
        }

        fun parseAdd(): Any? {
            var l = parseUnary()
            while (true) {
                when {
                    eat("+") -> l = numOf(l) + numOf(parseUnary())
                    eat("-") -> l = numOf(l) - numOf(parseUnary())
                    else -> return l
                }
            }
        }

        fun parseUnary(): Any? {
            if (eat("!")) return !truthy(parseUnary())
            // 一元负号：支持负数字面量（如 $temp < -5）；二元减号由 parseAdd 层先消费，互不冲突
            if (eat("-")) return -numOf(parseUnary())
            return parsePrimary()
        }

        fun parsePrimary(): Any? {
            val t = peek()
            when (t) {
                is NumTok -> { pos++; return t.v }
                is StrTok -> { pos++; return t.v }
                is BoolTok -> { pos++; return t.v }
                is RefTok -> { pos++; return state[t.name] }
                is OpTok -> if (t.op == "(") {
                    pos++
                    val v = parseOr()
                    if (!eat(")")) throw IllegalStateException("缺右括号")
                    return v
                }
                else -> {}
            }
            throw IllegalStateException("意外的符号: $t")
        }

        fun numOf(v: Any?): Double = when (v) {
            is Number -> v.toDouble()
            is Boolean -> if (v) 1.0 else 0.0
            is String -> v.toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
    }
}
