package com.pyassist.webide

import android.content.Context
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * MCP 调用审计（AI 拿了 token 后干过什么必须可追溯）：tools/call 逐条落 JSONL 环形日志
 * （filesDir/mcp_audit.jsonl，保留最近 [MAX_ENTRIES] 条，超出即重写截断——调用频率低，全量重写可接受）。
 * 查看入口：互联设置页「MCP 调用记录」。仅记录工具调用（真正的动作），不记 list/handshake 噪声。
 */
object McpAudit {

    private const val FILE_NAME = "mcp_audit.jsonl"
    private const val MAX_ENTRIES = 300

    /** args 摘要上限（防超长参数占满日志；脚本源码等大字段只留头部）。 */
    private const val MAX_ARGS_CHARS = 200

    /** 一条审计记录。 */
    data class Entry(
        val ts: Long,           // epoch 毫秒
        val tool: String,       // 工具名
        val args: String,       // 参数摘要（截断）
        val ok: Boolean,        // 工具级成败（isError 取反）
        val durationMs: Long    // 执行耗时
    )

    /** 追加一条记录（同步写文件，调用方在 IO 协程；环形截断：超上限重写保留尾部）。 */
    @Synchronized
    fun log(ctx: Context, tool: String, argsSummary: String, ok: Boolean, durationMs: Long) {
        runCatching {
            val f = File(ctx.filesDir, FILE_NAME)
            val line = buildJsonObject {
                put("ts", System.currentTimeMillis())
                put("tool", tool)
                put("args", argsSummary.take(MAX_ARGS_CHARS))
                put("ok", ok)
                put("ms", durationMs)
            }.toString()
            if (f.exists() && f.useLines { it.count() } >= MAX_ENTRIES) {
                // 到上限：重写保留尾部（环形）
                val keep = f.readLines().takeLast(MAX_ENTRIES - 1)
                f.writeText((keep + line).joinToString("\n") + "\n")
            } else {
                f.appendText(line + "\n")
            }
        }
    }

    /** 读最近 limit 条（新的在前）；损坏行跳过。 */
    fun read(ctx: Context, limit: Int = 100): List<Entry> {
        val f = File(ctx.filesDir, FILE_NAME)
        if (!f.exists()) return emptyList()
        return runCatching {
            f.readLines().asReversed().take(limit).mapNotNull { parse(it) }
        }.getOrDefault(emptyList())
    }

    /** 清空（设置页「清空记录」用）。 */
    fun clear(ctx: Context) {
        runCatching { File(ctx.filesDir, FILE_NAME).delete() }
    }

    private fun parse(line: String): Entry? = runCatching {
        val o = Json.parseToJsonElement(line).jsonObject
        Entry(
            ts = o["ts"]?.jsonPrimitive?.longOrNull ?: 0,
            tool = o["tool"]?.jsonPrimitive?.contentOrNull ?: "?",
            args = o["args"]?.jsonPrimitive?.contentOrNull ?: "",
            ok = o["ok"]?.jsonPrimitive?.booleanOrNull ?: false,
            durationMs = o["ms"]?.jsonPrimitive?.longOrNull ?: 0
        )
    }.getOrNull()
}
