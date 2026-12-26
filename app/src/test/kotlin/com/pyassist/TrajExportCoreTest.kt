package com.pyassist

import com.pyassist.data.TrajExportCore
import com.pyassist.data.db.RunLogEntity
import com.pyassist.data.db.RunStepEntity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** TrajExportCore（轨迹导出 P0）用例：任务提取（多通道形态/识别不了留空）+ JSONL 行形态。 */
class TrajExportCoreTest {

    @Test
    fun `任务提取 语音通道与指令通道`() {
        assertEquals(
            "帮我写个天气脚本",
            TrajExportCore.extractTask("[voice_assistant] Agent 任务（openai）：帮我写个天气脚本\n[agent] 加载技能")
        )
        assertEquals("你好", TrajExportCore.extractTask("[voice_assistant] 指令：你好（候选脚本 94）"))
        // 任务行只在头部 2000 字符内找
        assertEquals("", TrajExportCore.extractTask("x".repeat(3000) + "Agent 任务（openai）：太晚出现"))
        // 识别不了如实留空
        assertEquals("", TrajExportCore.extractTask("普通脚本输出，没有任务行"))
    }

    @Test
    fun `JSONL 行形态 字段与截断`() {
        val log = RunLogEntity(
            id = 42, scriptId = -1, triggerType = "VOICE", startedAt = 1000, finishedAt = 2500,
            status = "SUCCESS", output = "[voice_assistant] Agent 任务（openai）：查政策\n…", category = "agent",
            errorKind = ""
        )
        val steps = listOf(
            RunStepEntity(logId = 42, seq = 1, kind = "tool_call", name = "vdb_search", argsBrief = "查政策", ok = -1, ts = 1100),
            RunStepEntity(logId = 42, seq = 2, kind = "tool_done", name = "vdb_search", argsBrief = "x".repeat(400), ok = 1, ts = 1200),
            RunStepEntity(logId = 42, seq = 3, kind = "say", name = "", argsBrief = "找到了 3 条", ok = -1, ts = 1300),
        )
        val line = TrajExportCore.toJsonLine(log, steps)
        val o = JSONObject(line)
        assertEquals(42, o.getLong("logId"))
        assertEquals("查政策", o.getString("task"))
        assertEquals("VOICE", o.getString("trigger"))
        assertEquals("SUCCESS", o.getString("status"))
        assertEquals(1500, o.getLong("durationMs"))
        val arr = o.getJSONArray("steps")
        assertEquals(3, arr.length())
        assertEquals("vdb_search", arr.getJSONObject(0).getString("name"))
        assertEquals(1, arr.getJSONObject(1).getInt("ok"))
        assertEquals(TrajExportCore.BRIEF_MAX, arr.getJSONObject(1).getString("brief").length)
        // 空步骤也导（任务文本仍有语料价值）
        val bare = JSONObject(TrajExportCore.toJsonLine(log, emptyList()))
        assertEquals(0, bare.getJSONArray("steps").length())
        assertFalse(bare.isNull("task"))
    }
}
