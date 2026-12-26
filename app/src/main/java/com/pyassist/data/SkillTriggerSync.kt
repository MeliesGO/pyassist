package com.pyassist.data

import com.pyassist.data.db.SkillEntity
import com.pyassist.data.db.TriggerEntity
import com.pyassist.trigger.TriggerManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 技能定时触发器同步的纯函数核心（JVM 单测直调；kotlinx 解析/构造）。
 *
 * 哨兵直挂契约（E1 评审修复）：技能定时触发器 `scriptId = 0`（无库脚本，与 AgentTaskDispatcher /
 * createAgentTrigger 的实时 agent 触发器同族），到点由 AlarmReceiver 按 configJson.skill_template
 * 识别，经 `startExecutionWithPath(0L, "internal:assistant", …)` 直挂内置助手通道执行——
 * 不再借「语音助手（内置）」宿主脚本（脚本删除会级联删触发器，宿主在不在触发器都静默丢）。
 */
object SkillTriggerSync {

    /** 该技能的定时触发器（SCHEDULE 类型 + configJson.skill_id 反链；新旧哨兵/宿主形态都认）。 */
    fun forSkill(triggers: List<TriggerEntity>, skillId: Long): List<TriggerEntity> =
        triggers.filter { it.type == TriggerManager.TYPE_SCHEDULE && skillIdOf(it.configJson) == skillId }

    /** configJson 里的 skill_id（无/坏 JSON → null）。 */
    fun skillIdOf(configJson: String): Long? =
        (objOf(configJson)?.get("skill_id") as? JsonPrimitive)?.content?.toLongOrNull()

    /** configJson 里的 skill_name（展示用；无/空 → null）。 */
    fun skillNameOf(configJson: String): String? =
        (objOf(configJson)?.get("skill_name") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }

    /** configJson 里的 skill_template（dispatch 标记；无/空白 → ""）。 */
    fun templateOf(configJson: String): String =
        (objOf(configJson)?.get("skill_template") as? JsonPrimitive)?.content?.trim().orEmpty()

    /** 是否技能/agent 任务触发器（configJson 带非空 skill_template；与 AgentTaskDispatcher 同一约定）。 */
    fun hasSkillTemplate(configJson: String): Boolean = templateOf(configJson).isNotEmpty()

    /** 触发器 configJson 构造：cron + 技能快照（名称/模板/工具白名单随保存/回滚刷新）。 */
    fun configJsonOf(skill: SkillEntity): String = buildJsonObject {
        put("cron", skill.scheduleCron.trim())
        put("skill_id", skill.id)
        put("skill_name", skill.name)
        put("skill_template", skill.promptTemplate)
        put("skill_tools", skill.allowedToolsJson)
    }.toString()

    /** 一次同步的落库计划（仓库只负责执行：inserts 插行、updates 改行、deletes 删行+取消排程）。 */
    data class SyncPlan(
        val inserts: List<TriggerEntity>,
        val updates: List<TriggerEntity>,
        val deletes: List<TriggerEntity>
    )

    /**
     * 同步计划（保存/启停/回滚共用语义）：
     * - cron 空白 → 删除该技能全部定时触发器；
     * - 无已有 → 新建哨兵触发器（scriptId=0，enabled 跟随技能）；
     * - 有已有 → 首行刷新 configJson 快照 + enabled（历史重复行收敛删除，幂等保证一技能一触发器）。
     */
    fun planSync(skill: SkillEntity, triggers: List<TriggerEntity>): SyncPlan {
        val existing = forSkill(triggers, skill.id)
        if (skill.scheduleCron.isBlank()) return SyncPlan(emptyList(), emptyList(), existing)
        val cfg = configJsonOf(skill)
        if (existing.isEmpty()) {
            return SyncPlan(
                inserts = listOf(
                    TriggerEntity(
                        scriptId = 0L,   // 哨兵直挂：internal:assistant，无宿主脚本
                        type = TriggerManager.TYPE_SCHEDULE,
                        configJson = cfg,
                        enabled = skill.enabled,
                        createdAt = System.currentTimeMillis()
                    )
                ),
                updates = emptyList(), deletes = emptyList()
            )
        }
        return SyncPlan(
            inserts = emptyList(),
            updates = listOf(existing.first().copy(configJson = cfg, enabled = skill.enabled)),
            deletes = existing.drop(1)
        )
    }

    /**
     * 存量迁移（E1）：仍挂在宿主脚本（scriptId>0）上的技能定时触发器改挂哨兵 scriptId=0。
     * 识别 configJson.skill_template（与 dispatch 标记同源）；已迁/非技能/非 SCHEDULE 行不动 →
     * 重复执行返回空，天然幂等。执行链按 configJson 识别技能任务，迁移无需重排闹钟。
     */
    fun legacyMigrations(triggers: List<TriggerEntity>): List<TriggerEntity> =
        triggers.filter {
            it.type == TriggerManager.TYPE_SCHEDULE && it.targetType == "SCRIPT" &&
                it.scriptId > 0 && hasSkillTemplate(it.configJson)
        }.map { it.copy(scriptId = 0L) }

    private fun objOf(configJson: String): JsonObject? = try {
        Json.parseToJsonElement(configJson) as? JsonObject
    } catch (_: Exception) {
        null
    }
}
