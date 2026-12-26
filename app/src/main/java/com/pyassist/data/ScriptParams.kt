package com.pyassist.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 脚本参数声明（docs/参数表单化方案.md，Step 44）：UI 按此渲染表单，替代手写 JSON。
 *
 * 类型只服务 UI 渲染与提交前校验——extras 到脚本侧仍是全字符串（协议不动），脚本内自行 int()/float()。
 */
data class ParamSpec(
    val key: String,
    val type: String,               // str / int / float / bool / enum
    val label: String = key,
    val default: String? = null,    // 统一字符串形态（bool 为 "true"/"false"），null = 无默认
    val required: Boolean = false,
    val options: List<String> = emptyList(), // enum 专用
    val min: Double? = null,        // int/float 专用
    val max: Double? = null,
    val multiline: Boolean = false, // str 专用
    val placeholder: String = ""
) {
    /** 序列化为 capabilities 下发的 JSON（只写有意义的字段，紧凑）。 */
    fun toJson(): JSONObject {
        val o = JSONObject()
            .put("key", key)
            .put("type", type)
            .put("label", label)
        if (default != null) o.put("default", default)
        if (required) o.put("required", true)
        if (options.isNotEmpty()) o.put("options", JSONArray(options))
        if (min != null) o.put("min", min)
        if (max != null) o.put("max", max)
        if (multiline) o.put("multiline", true)
        if (placeholder.isNotEmpty()) o.put("placeholder", placeholder)
        return o
    }

    companion object {
        /** 从 capabilities 响应单项还原（容忍缺字段/未知字段）。 */
        fun fromJson(o: JSONObject): ParamSpec {
            val opts = o.optJSONArray("options")
            return ParamSpec(
                key = o.optString("key"),
                type = o.optString("type", "str"),
                label = o.optString("label").ifEmpty { o.optString("key") },
                default = if (o.has("default")) o.optString("default") else null,
                required = o.optBoolean("required"),
                options = if (opts == null) emptyList() else (0 until opts.length()).map { opts.optString(it) },
                min = if (o.has("min")) o.optDouble("min") else null,
                max = if (o.has("max")) o.optDouble("max") else null,
                multiline = o.optBoolean("multiline"),
                placeholder = o.optString("placeholder")
            )
        }
    }
}

/**
 * 参数 schema 三轨提取器（正则实现，不解析 AST——覆盖方案规定的窄模式即可）：
 *
 * 轨道 A（零成本推断，Python）：扫现有取参写法 `intent_extra().get("key", 字面量)` 与
 * `extras = intent_extra()` 后的 `extras.get("key", 字面量)`；默认值字面量定类型，无默认/表达式默认按 str。
 *
 * 轨道 B（显式标注）：头部注释 `# @param key type label=... default=... required options=a,b min= max= multiline`。
 *
 * 轨道 C（零成本推断，JS）：扫 `pyassist.param("key")` / `pyassist.param("key", 字面量)` 调用
 * （JsRunner 注入的取参 API）；数字→int/float、true/false→bool、引号串→str，表达式默认降级 str 无默认。
 *
 * 合并规则：同 key 标注优先，推断只补标注缺的 default；顺序按源码中首次出现。
 */
object ScriptParamExtractor {

    private val PARAM_LINE = Regex("""^\s*#\s*@param\s+(\S+)\s+(str|int|float|bool|enum)\b(.*)$""")
    private val VAR_ASSIGN = Regex("""(\w+)\s*=\s*intent_extra\(\)""")
    private val DIRECT_GET = Regex("""intent_extra\(\)\s*\.get\(\s*["']([^"']+)["']\s*(?:,\s*([^()]*))?[\),]""")
    private val JS_PARAM = Regex("""pyassist\.param\(\s*["']([^"']+)["']\s*(?:,\s*([^()]*))?\)""")
    private val INT_LITERAL = Regex("""^-?\d+$""")
    private val FLOAT_LITERAL = Regex("""^-?\d*\.\d+$""")
    private val QUOTED = Regex("""^"([^"]*)"$|^'([^']*)'$""")

    /** 从脚本源码提取参数 schema（无参数返回空表）。 */
    fun extract(source: String): List<ParamSpec> {
        val merged = LinkedHashMap<String, ParamSpec>()
        val explicitKeys = HashSet<String>()
        val extrasVars = HashSet<String>()

        source.lineSequence().forEach { line ->
            // 记录 extras 别名变量（供 .get 模式识别）
            VAR_ASSIGN.find(line)?.let { extrasVars += it.groupValues[1] }

            // 轨道 B：显式标注
            PARAM_LINE.find(line)?.let { m ->
                val spec = parseExplicit(m.groupValues[1], m.groupValues[2], m.groupValues[3])
                if (spec != null) {
                    explicitKeys += spec.key
                    val prev = merged[spec.key]
                    // 标注优先；default 缺省时沿用此前推断出的默认值
                    merged[spec.key] = if (prev != null && spec.default == null) spec.copy(default = prev.default) else spec
                }
                return@forEach
            }

            // 轨道 A：intent_extra().get(...) 直调
            DIRECT_GET.findAll(line).forEach { m ->
                addInferred(merged, explicitKeys, m.groupValues[1], m.groupValues.getOrNull(2))
            }
            // 轨道 A：<extras变量>.get(...)
            extrasVars.forEach { v ->
                Regex("""\b$v\.get\(\s*["']([^"']+)["']\s*(?:,\s*([^()]*))?[\),]""")
                    .findAll(line).forEach { m ->
                        addInferred(merged, explicitKeys, m.groupValues[1], m.groupValues.getOrNull(2))
                    }
            }
            // 轨道 C：JS pyassist.param("key", 字面量)
            JS_PARAM.findAll(line).forEach { m ->
                addInferred(merged, explicitKeys, m.groupValues[1], m.groupValues.getOrNull(2))
            }
        }
        return merged.values.toList()
    }

    /** 解析 `# @param` 行的属性段：`label=xxx required options=a,b min=1 max=9 multiline placeholder=xxx`。 */
    private fun parseExplicit(key: String, type: String, attrs: String): ParamSpec? {
        if (key.isBlank()) return null
        var label = key
        var default: String? = null
        var required = false
        var multiline = false
        var options = emptyList<String>()
        var min: Double? = null
        var max: Double? = null
        var placeholder = ""
        attrs.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }.forEach { tok ->
            val eq = tok.indexOf('=')
            if (eq < 0) {
                when (tok) {
                    "required" -> required = true
                    "multiline" -> multiline = true
                }
                return@forEach
            }
            val k = tok.substring(0, eq)
            val v = tok.substring(eq + 1)
            when (k) {
                "label" -> label = v
                "default" -> default = v
                "options" -> options = v.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }
                "min" -> min = v.toDoubleOrNull()
                "max" -> max = v.toDoubleOrNull()
                "placeholder" -> placeholder = v
            }
        }
        if (type == "enum" && options.isEmpty()) return null // enum 无选项无意义，按非法标注丢弃
        return ParamSpec(
            key = key, type = type, label = label, default = default,
            required = required, options = options, min = min, max = max,
            multiline = multiline, placeholder = placeholder
        )
    }

    /** 轨道 A 合并入口：已被标注占用的 key 只补 default，不覆盖其余。 */
    private fun addInferred(
        merged: LinkedHashMap<String, ParamSpec>,
        explicitKeys: Set<String>,
        key: String,
        rawDefault: String?
    ) {
        val (type, default) = classify(rawDefault)
        val prev = merged[key]
        when {
            prev == null -> merged[key] = ParamSpec(key = key, type = type, default = default)
            key in explicitKeys && prev.default == null && default != null ->
                merged[key] = prev.copy(default = default)
            else -> Unit // 推断不覆盖已有（标注优先；先出现的推断也保留）
        }
    }

    /** 默认值字面量 → (类型, 字符串形态默认值)；表达式/无默认 → (str, null)。兼容 JS 小写布尔字面量。 */
    private fun classify(raw: String?): Pair<String, String?> {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return "str" to null
        return when {
            INT_LITERAL.matches(s) -> "int" to s
            FLOAT_LITERAL.matches(s) -> "float" to s
            s == "True" || s == "False" -> "bool" to s.lowercase()
            s == "true" || s == "false" -> "bool" to s   // JS 字面量（轨道 C）
            else -> {
                val q = QUOTED.find(s)
                if (q != null) "str" to (q.groupValues[1].ifEmpty { q.groupValues[2] })
                else "str" to null // 变量/表达式默认，无法静态求值
            }
        }
    }
}
