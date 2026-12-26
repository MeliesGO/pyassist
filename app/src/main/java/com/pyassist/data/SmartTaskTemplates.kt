package com.pyassist.data

import com.pyassist.data.db.SkillEntity
import com.pyassist.data.db.TriggerEntity
import com.pyassist.trigger.TriggerManager

/**
 * 「智能任务」数据面（纯函数，JVM 单测直调）：
 * 定时型智能任务 = scheduleCron 非空的技能（保存时 SkillRepository.syncTrigger 自动建/删 SCHEDULE 触发器，
 * 触发器 configJson 带 skill_id 反链）。本对象提供：内置模板清单 / 模板→技能实体 / 技能+触发器→行投影 /
 * cron 人类可读。kotlinx 解析（org.json 在本地单测是桩）。
 */
object SmartTaskTemplates {

    /** 内置模板（一键创建=SkillRepository.save(toSkillEntity())，cron 触发器自动同步）。 */
    val ALL: List<SkillEntity> = listOf(
        SkillEntity(
            name = "每日晨报",
            description = "每天 08:00：汇总今日天气/待办/日程要点，通知播报",
            triggerPhrase = "每日晨报",
            scheduleCron = "0 8 * * *",
            promptTemplate = "现在是每日晨报时间。请：1) get_time 拿当前时间与星期；2) 拉今日天气" +
                "（有天气脚本/应用就调，没有就跳过）；3) 查今日待办与日程相关记忆（memory_search / vdb_search）； " +
                "4) 汇总成 3-5 条要点的晨报，notify 发给用户（标题「早安晨报」）。内容务实简短，别编造没有的数据。"
        ),
        SkillEntity(
            name = "睡前复盘",
            description = "每天 22:30：统计今日手机使用与任务完成情况，给一条明日建议",
            triggerPhrase = "睡前复盘",
            scheduleCron = "30 22 * * *",
            promptTemplate = "现在是睡前复盘时间。请：1) 查今日时间线/使用数据（有的工具就用）； " +
                "2) 回顾今天 agent 完成过的任务与失败项（list_runlogs / memory_search）； " +
                "3) 给出 3 行复盘（做了什么/卡在哪/明天一件最重要的事），notify 发给用户（标题「睡前复盘」）。"
        ),
        SkillEntity(
            name = "每周总结",
            description = "每周日 20:00：回顾一周通知/使用趋势/目标进展，输出周报",
            triggerPhrase = "每周总结",
            scheduleCron = "0 20 * * 0",
            promptTemplate = "现在是每周总结时间。请：1) 汇总本周通知高频来源与值得回看的通知（notify 相关工具）； " +
                "2) 回顾本周运行记录的成败趋势（list_runlogs）；3) 有进行中的目标就对照进展（goal_list）； " +
                "4) 输出一页周报（本周亮点/数据趋势/下周建议），notify 发给用户（标题「每周总结」）。"
        ),
        SkillEntity(
            name = "午间资讯",
            description = "每天 12:30：拉取当日新闻要点摘要（⚠️ 需要联网：脚本走网络取数）",
            triggerPhrase = "午间资讯",
            scheduleCron = "30 12 * * *",
            promptTemplate = "现在是午间资讯时间。请拉取当日新闻要点（可用 download_file/脚本联网取数，" +
                "或调用已有资讯类脚本/应用；取不到就如实说明网络或来源不可用，别编造），" +
                "整理 5 条以内的一句话摘要，notify 发给用户（标题「午间资讯」）。"
        )
    )

    /** 技能+触发器列表 → 智能任务行投影（scheduleCron 非空的技能才算；触发器按 configJson.skill_id 反链）。 */
    fun selectRows(skills: List<SkillEntity>, triggers: List<TriggerEntity>): List<Row> =
        skills.filter { it.scheduleCron.isNotBlank() }.map { s ->
            val trig = triggers.firstOrNull { t ->
                t.type == TriggerManager.TYPE_SCHEDULE && skillIdOf(t.configJson) == s.id
            }
            Row(
                skillId = s.id, name = s.name, description = s.description,
                cron = s.scheduleCron.trim(), enabled = s.enabled,
                triggerId = trig?.id, lastFiredAt = trig?.lastFiredAt ?: 0L,
                assistantScriptId = trig?.scriptId ?: 0L
            )
        }.sortedBy { it.name }

    /** 触发器 configJson 里的 skill_id（无/坏 JSON → null）。委托 SkillTriggerSync（全仓同一解析器）。 */
    internal fun skillIdOf(configJson: String): Long? = SkillTriggerSync.skillIdOf(configJson)

    /** cron 5 段 → 人类可读（每天/周X/周X~周Y + HH:MM；lunar: 与复杂表达式原样返回）。 */
    fun cronHuman(cron: String): String {
        val c = cron.trim()
        if (c.startsWith("lunar:")) return c
        val f = c.split(Regex("\\s+"))
        if (f.size != 5) return c
        val mi = f[0].toIntOrNull() ?: return c
        val hh = f[1].toIntOrNull() ?: return c
        if (f[2] != "*" || f[3] != "*") return c
        val time = "%02d:%02d".format(hh, mi)
        val week = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
        return when {
            f[4] == "*" -> "每天 $time"
            f[4].matches(Regex("\\d")) -> "${week[f[4].toInt().coerceIn(0, 6)]} $time"
            f[4].matches(Regex("\\d-\\d")) -> {
                val (a, b) = f[4].split('-').map { it.toInt().coerceIn(0, 6) }
                "${week[a]}~${week[b]} $time"
            }
            else -> c
        }
    }

    /** 智能任务行（页面展示投影）。 */
    data class Row(
        val skillId: Long,
        val name: String,
        val description: String,
        val cron: String,
        val enabled: Boolean,
        /** 关联 SCHEDULE 触发器 id（null=触发器未建/被清——保存技能会重建）。 */
        val triggerId: Long?,
        val lastFiredAt: Long,
        /** 运行日志软关联 id（=触发器 scriptId）：0=internal:assistant 哨兵直挂（现行形态），>0=旧「语音助手（内置）」宿主脚本 id（未迁数据）。 */
        val assistantScriptId: Long
    )
}
