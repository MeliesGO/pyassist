package com.pyassist.data

import com.pyassist.data.db.RunLogEntity
import com.pyassist.data.db.RunStepEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * 轨迹导出纯逻辑（agent 上下文进化 P0）：run_logs+run_steps → SFT/偏好语料 JSONL 行。
 * 无 Android 依赖，JVM 单测直测；文件 IO 在 AgentApi 侧。
 *
 * 行格式（一行一次运行，紧凑、脱敏由步骤摘要天然保证——argsBrief 入库时已被 _brief_result 塑形）：
 * {"logId":1,"task":"…","trigger":"MANUAL","status":"SUCCESS","startedAt":…,"durationMs":…,
 *  "steps":[{"seq":1,"kind":"tool_call","name":"x","brief":"…","ok":1,"ts":…}]}
 */
object TrajExportCore {

    /** 任务文本提取模式（best-effort）：语音/agent 通道的输出头行（「Agent 任务（openai）：X」「指令：X」）。 */
    private val TASK_RES = listOf(
        Regex("""Agent 任务（[^）]*）：(.+)"""),
        Regex("""指令：(.+)"""),
    )

    /** 任务文本上限（SFT 语料一行不宜过长）。 */
    const val TASK_MAX = 500

    /** 单步摘要上限（argsBrief 入库已有塑形，导出再收一档防爆行）。 */
    const val BRIEF_MAX = 300

    /** 机生后缀（语音通道「指令：X（候选脚本 94 / 工作流 0）」）剥离——X 才是任务。 */
    private val MACHINE_SUFFIX = Regex("""（候选脚本[^）]*）\s*$""")

    /** 从运行输出提取任务文本（识别不了 → ""，调用方如实留空不硬编）。 */
    fun extractTask(output: String): String {
        val head = output.take(2000)   // 任务行必在输出头部（触发派发先于一切执行日志）
        for (re in TASK_RES) {
            val m = re.find(head) ?: continue
            val t = m.groupValues[1].lineSequence().firstOrNull()?.trim().orEmpty()
                .replace(MACHINE_SUFFIX, "").trim()
            if (t.isNotEmpty()) return t.take(TASK_MAX)
        }
        return ""
    }

    /** 一次运行 → JSONL 行字符串。steps 须已按 seq 升序；空步骤也导（任务文本仍有语料价值）。 */
    fun toJsonLine(log: RunLogEntity, steps: List<RunStepEntity>): String {
        val arr = JSONArray()
        steps.forEach { s ->
            arr.put(JSONObject()
                .put("seq", s.seq)
                .put("kind", s.kind)
                .put("name", s.name)
                .put("brief", s.argsBrief.take(BRIEF_MAX))
                .put("ok", s.ok)
                .put("ts", s.ts))
        }
        return JSONObject()
            .put("logId", log.id)
            .put("task", extractTask(log.output))
            .put("trigger", log.triggerType)
            .put("status", log.status)
            .put("errorKind", log.errorKind)
            .put("startedAt", log.startedAt)
            .put("durationMs", (log.finishedAt - log.startedAt).coerceAtLeast(0))
            .put("steps", arr)
            .toString()
    }
}
