package com.pyassist.engine

import org.json.JSONObject

/**
 * Agent 行协议事件解析器（分类日志 P1）：__PA__ JSON 行 + "[agent] 工具调用" 文本行 → 结构化步骤。
 * 纯函数（JVM 单测直测）；此前 McpTools.extractTaskReport/VoiceCommandDispatcher 各写各的解析，
 * 本对象是收敛点（say 提取口径与 McpTools.extractTaskReport 一致：最后一条 say）。
 */
object AgentEventParser {

    /** 解析出的步骤（kind/name/argsBrief/ok 与 RunStepEntity 列一一对应）。 */
    data class Parsed(val kind: String, val name: String, val argsBrief: String, val ok: Int)

    private const val PREFIX = "__PA__"
    private const val CALL_PREFIX = "[agent] 工具调用 "

    /** 单行解析；非事件行返回 null。
     *  P5 修正：plan 事件此前读 text 字段而发射端发的是 steps 数组（agent.py:3152），
     *  持久化条目恒为空串；delegate 子代理标记此前不消费，主/子代理步骤混流无法区分。 */
    fun parse(line: String): Parsed? {
        val t = line.trim()
        if (t.startsWith(CALL_PREFIX)) {
            // "[agent] 工具调用 think {"thought": "..."}" → 工具名 + 参数摘要
            val rest = t.removePrefix(CALL_PREFIX)
            val sp = rest.indexOf(' ')
            val name = if (sp > 0) rest.substring(0, sp) else rest
            val args = if (sp > 0) rest.substring(sp + 1) else ""
            return Parsed("tool_call", name, args.take(200), -1)
        }
        if (!t.startsWith(PREFIX)) return null
        val o = runCatching { JSONObject(t.removePrefix(PREFIX)) }.getOrNull() ?: return null
        return when (o.optString("type")) {
            "step" -> {
                val pfx = if (o.optBoolean("delegate")) "[子代理] " else ""
                when (o.optString("kind")) {
                    "tool" -> Parsed("tool_call", o.optString("name"), (pfx + o.optString("label")).take(200), -1)
                    "tool_done" -> Parsed(
                        "tool_done", o.optString("name"), (pfx + o.optString("brief")).take(200),
                        if (o.optBoolean("ok")) 1 else 0
                    )
                    "thought" -> Parsed("thought", "", (pfx + o.optString("text")).take(500), -1)
                    "plan" -> Parsed("plan", "", (pfx + formatPlanSteps(o)).take(1000), -1)
                    else -> null
                }
            }
            "stage" -> Parsed("stage", o.optString("name"), "", -1)
            "say" -> Parsed("say", "", o.optString("content").take(4000), -1)
            else -> null  // stream 帧不入库（噪音，最终 say 兜底）
        }
    }

    /** plan 事件 steps 数组 → 多行可读文本（✓/→/○，状态枚举与发射端 pending/in_progress/done 对齐；
     *  无 steps 时回落旧 text 字段）。 */
    private fun formatPlanSteps(o: JSONObject): String {
        val arr = o.optJSONArray("steps") ?: return o.optString("text")
        return (0 until arr.length()).joinToString("\n") { i ->
            val s = arr.optJSONObject(i) ?: return@joinToString ""
            val mark = when (s.optString("status")) {
                "done" -> "✓"; "in_progress" -> "→"; else -> "○"
            }
            "$mark ${s.optString("text")}"
        }
    }

    /** 从一段输出文本提取最终 say（与 McpTools.extractTaskReport 同口径）。 */
    fun extractSay(output: String): String? {
        var say: String? = null
        output.lineSequence().forEach { line ->
            val p = parse(line)
            if (p?.kind == "say" && p.argsBrief.isNotBlank()) say = p.argsBrief
        }
        return say
    }
}
