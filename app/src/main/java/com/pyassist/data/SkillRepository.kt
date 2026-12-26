package com.pyassist.data

import com.pyassist.data.db.SkillDao
import com.pyassist.data.db.SkillEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/** Skill（agent 任务模板）仓库：管理页的增删改查 + 启停 + 定时触发器同步。 */
@Singleton
class SkillRepository @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val ctx: android.content.Context,
    private val skillDao: SkillDao,
    private val triggerDao: com.pyassist.data.db.TriggerDao,
    private val scriptDao: com.pyassist.data.db.ScriptDao
) {
    fun observeAll(): Flow<List<SkillEntity>> = skillDao.observeAll()

    suspend fun getById(id: Long): SkillEntity? = skillDao.getById(id)

    /** 保存（新建/编辑共用）：编辑时版本号 +1，且把当前库里的旧版存进 backupJson（可回滚一步）；同步定时触发器。 */
    suspend fun save(entity: SkillEntity): Long {
        val id = if (entity.id > 0) {
            val old = skillDao.getById(entity.id)
            val backup = old?.let { o ->
                org.json.JSONObject()
                    .put("name", o.name).put("description", o.description)
                    .put("triggerPhrase", o.triggerPhrase).put("promptTemplate", o.promptTemplate)
                    .put("allowedToolsJson", o.allowedToolsJson).put("version", o.version)
                    .toString()
            } ?: ""
            skillDao.update(entity.copy(
                version = entity.version + 1,
                backupJson = backup,
                updatedAt = System.currentTimeMillis()
            ))
            entity.id
        } else {
            skillDao.insert(entity.copy(createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis()))
        }
        syncTrigger(entity.copy(id = id))
        return id
    }

    /** 同步 skill 的定时触发器：cron 非空建/更新 SCHEDULE 触发器（configJson 带 skill 快照），空则删除已有。
     *  触发器 scriptId=0 哨兵直挂 internal:assistant（执行链按 configJson.skill_template 识别），
     *  不借「语音助手（内置）」宿主脚本——删除脚本级联删触发器的静默丢失就此消除（E1）。 */
    private suspend fun syncTrigger(skill: SkillEntity) {
        val plan = SkillTriggerSync.planSync(skill, triggerDao.observeAll().first())
        plan.deletes.forEach {
            runCatching { com.pyassist.trigger.schedule.ScheduleCoordinator.cancel(ctx, it.id) }
            triggerDao.delete(it)
        }
        plan.updates.forEach {
            triggerDao.update(it)
            applySchedule(it)
        }
        plan.inserts.forEach {
            val id = triggerDao.insert(it)
            triggerDao.getById(id)?.let { saved -> applySchedule(saved) }  // 排程（让触发器真正到点触发）
        }
    }

    /** 对单个触发器应用当前排程状态（ScheduleCoordinator 内部先取消再按 enabled 重排/清零）。 */
    private suspend fun applySchedule(t: com.pyassist.data.db.TriggerEntity) {
        try {
            val ep = dagger.hilt.android.EntryPointAccessors.fromApplication(
                ctx.applicationContext, com.pyassist.di.AppEntryPoint::class.java)
            com.pyassist.trigger.schedule.ScheduleCoordinator.apply(ctx, t, ep.nextRunCalculator())
        } catch (_: Exception) {
        }
    }

    // ─── C2 组合包：导出/导入 ───

    /** 导出 skill 为 JSON 字符串（模板 + 附带脚本完整代码，可分享）。 */
    suspend fun exportSkill(id: Long): String? {
        val s = skillDao.getById(id) ?: return null
        // 附带脚本：把引用的脚本完整代码一并打包（导入方零依赖）
        val scriptsArr = org.json.JSONArray()
        if (s.bundledScriptsJson.isNotBlank()) {
            try {
                val arr = org.json.JSONArray(s.bundledScriptsJson)
                for (i in 0 until arr.length()) {
                    val ref = arr.getJSONObject(i)
                    val sid = ref.optLong("scriptId", 0L)
                    val script = if (sid > 0) scriptDao.getById(sid) else null
                    if (script != null) {
                        val code = try {
                            java.io.File(com.pyassist.di.AppEntryPoint::class.java.let {
                                dagger.hilt.android.EntryPointAccessors.fromApplication(
                                    ctx.applicationContext, it
                                ).scriptRepository().fileOf(script).absolutePath
                            }).readText()
                        } catch (_: Exception) { "" }
                        scriptsArr.put(org.json.JSONObject()
                            .put("name", script.name).put("description", script.description)
                            .put("code", code))
                    }
                }
            } catch (_: Exception) {
            }
        }
        return org.json.JSONObject()
            .put("name", s.name).put("description", s.description)
            .put("triggerPhrase", s.triggerPhrase).put("promptTemplate", s.promptTemplate)
            .put("allowedToolsJson", s.allowedToolsJson).put("scheduleCron", s.scheduleCron)
            .put("bundledScripts", scriptsArr)
            .toString(2)
    }

    /** 导入 skill JSON：先建附带脚本（重名跳过），再建 skill。返回新 skill id。 */
    suspend fun importSkill(json: String): Long? = try {
        val o = org.json.JSONObject(json)
        // 附带脚本入库（重名跳过）
        val scriptsArr = o.optJSONArray("bundledScripts")
        if (scriptsArr != null) {
            val existing = scriptDao.observeAll().first().map { it.name }.toSet()
            for (i in 0 until scriptsArr.length()) {
                val s = scriptsArr.optJSONObject(i) ?: continue
                val name = s.optString("name").trim()
                val code = s.optString("code")
                if (name.isNotEmpty() && code.isNotBlank() && name !in existing) {
                    val newId = scriptDao.insert(com.pyassist.data.db.ScriptEntity(
                        name = name, createdAt = System.currentTimeMillis(),
                        updatedAt = System.currentTimeMillis()
                    ))
                    // 写正文文件
                    try {
                        val ep = dagger.hilt.android.EntryPointAccessors.fromApplication(
                            ctx.applicationContext, com.pyassist.di.AppEntryPoint::class.java)
                        ep.scriptRepository().saveContent(newId, code)
                        val desc = s.optString("description").trim()
                        if (desc.isNotEmpty()) {
                            scriptDao.getById(newId)?.let { scriptDao.update(it.copy(description = desc)) }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        skillDao.insert(SkillEntity(
            name = o.optString("name", "导入的技能"),
            description = o.optString("description"),
            triggerPhrase = o.optString("triggerPhrase"),
            promptTemplate = o.optString("promptTemplate"),
            allowedToolsJson = o.optString("allowedToolsJson"),
            scheduleCron = o.optString("scheduleCron"),
            createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis()
        ))
    } catch (_: Exception) {
        null
    }

    // ─── 内置技能模板（assets/skills/*.json 或 *.md，exportSkill JSON / SKILL.md 同构） ───

    /** 内置模板清单（assets/skills 扫描）：asset 文件名 → 技能名。 */
    fun listBuiltinSkills(): List<Pair<String, String>> = try {
        ctx.assets.list("skills").orEmpty()
            .filter { it.endsWith(".json") || it.endsWith(".md") }
            .mapNotNull { fname ->
                try {
                    val text = ctx.assets.open("skills/$fname").bufferedReader().readText()
                    val name = if (fname.endsWith(".md")) {
                        parseSkillMd(text)?.name
                    } else {
                        org.json.JSONObject(text).optString("name")
                    }
                    if (name.isNullOrBlank()) null else fname to name
                } catch (_: Exception) {
                    null
                }
            }
    } catch (_: Exception) {
        emptyList()
    }

    /** 导入内置模板（同名已存在则跳过返回 null）。返回新 skill id。 */
    suspend fun importBuiltinSkill(assetName: String): Long? {
        if (assetName.contains("..") || (!assetName.endsWith(".json") && !assetName.endsWith(".md"))) return null
        return try {
            val content = ctx.assets.open("skills/$assetName").bufferedReader().readText()
            importSkillText(content)
        } catch (_: Exception) {
            null
        }
    }

    /** 按内容形态导入（--- 开头 = SKILL.md，否则按 JSON 组合包）；同名跳过。返回新 skill id。 */
    suspend fun importSkillText(content: String): Long? {
        val entity = if (content.trimStart().startsWith("---")) parseSkillMd(content) else null
        val name = entity?.name ?: try {
            org.json.JSONObject(content).optString("name")
        } catch (_: Exception) {
            ""
        }
        if (name.isNullOrBlank()) return null
        val exists = skillDao.observeAll().first().any { it.name == name }
        if (exists) return null
        return if (entity != null) {
            skillDao.insert(entity.copy(createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis()))
        } else {
            importSkill(content)
        }
    }

    // ─── 通用技能包 SKILL.md 格式（frontmatter + 正文指令；与 Claude/Kimi skills 生态同构） ───

    /**
     * SKILL.md 解析（纯函数，单测直调）：
     * frontmatter（--- 包裹）支持 name/description/trigger/tools（逗号分隔）；正文 = 指令模板。
     * 缺 name 或正文返回 null。
     */
    fun parseSkillMd(text: String): SkillEntity? = Companion.parseSkillMd(text)

    /** 导出为 SKILL.md 文本（frontmatter + 正文）。 */
    fun skillToMd(s: SkillEntity): String {
        val tools = if (s.allowedToolsJson.isBlank()) "" else try {
            val arr = org.json.JSONArray(s.allowedToolsJson)
            (0 until arr.length()).joinToString(",") { arr.getString(it) }
        } catch (_: Exception) {
            ""
        }
        return buildString {
            append("---\n")
            append("name: ").append(s.name).append('\n')
            if (s.description.isNotBlank()) append("description: ").append(s.description).append('\n')
            if (s.triggerPhrase.isNotBlank()) append("trigger: ").append(s.triggerPhrase).append('\n')
            if (tools.isNotBlank()) append("tools: ").append(tools).append('\n')
            append("---\n\n").append(s.promptTemplate).append('\n')
        }
    }

    companion object {
        /**
         * SKILL.md 解析（纯函数，单测直调）：
         * frontmatter（--- 包裹）支持 name/description/trigger/tools（逗号分隔）；正文 = 指令模板。
         * 缺 name 或正文返回 null。
         */
        fun parseSkillMd(text: String): SkillEntity? {
            val t = text.trimStart()
            if (!t.startsWith("---")) return null
            val end = t.indexOf("\n---", 3)
            if (end < 0) return null
            val fm = t.substring(3, end).trim()
            val body = t.substring(end + 4).trim()
            var name = ""; var desc = ""; var trigger = ""; var tools = ""
            fm.lines().forEach { line ->
                val i = line.indexOf(':')
                if (i > 0) {
                    val k = line.substring(0, i).trim()
                    val v = line.substring(i + 1).trim().removeSurrounding("\"").removeSurrounding("'")
                    when (k) {
                        "name" -> name = v
                        "description" -> desc = v
                        "trigger" -> trigger = v
                        "tools" -> tools = v
                    }
                }
            }
            if (name.isBlank() || body.isBlank()) return null
            // 工具白名单 → JSON 数组（kotlinx 构造，org.json 在 JVM 单测是桩）
            val toolsJson = if (tools.isBlank()) "" else kotlinx.serialization.json.JsonArray(
                tools.split(',', '，').map { it.trim() }.filter { it.isNotBlank() }
                    .map { kotlinx.serialization.json.JsonPrimitive(it) }
            ).toString()
            return SkillEntity(
                name = name, description = desc, triggerPhrase = trigger,
                promptTemplate = body, allowedToolsJson = toolsJson
            )
        }
    }

    /** 回滚到上一版（backupJson 快照恢复；当前版成为新的备份，可再切回）。 */
    suspend fun rollback(id: Long): Boolean {
        val cur = skillDao.getById(id) ?: return false
        if (cur.backupJson.isBlank()) return false
        return try {
            val o = org.json.JSONObject(cur.backupJson)
            val restored = cur.copy(
                name = o.optString("name"), description = o.optString("description"),
                triggerPhrase = o.optString("triggerPhrase"), promptTemplate = o.optString("promptTemplate"),
                allowedToolsJson = o.optString("allowedToolsJson"),
                version = cur.version + 1,
                backupJson = org.json.JSONObject()  // 当前版成为新备份
                    .put("name", cur.name).put("description", cur.description)
                    .put("triggerPhrase", cur.triggerPhrase).put("promptTemplate", cur.promptTemplate)
                    .put("allowedToolsJson", cur.allowedToolsJson).put("version", cur.version)
                    .toString(),
                updatedAt = System.currentTimeMillis()
            )
            skillDao.update(restored)
            syncTrigger(restored)  // E4：触发器里的 skill_template 快照同步回滚版（跑的和显示的一致）
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 启停：写技能 enabled 并同步触发器（关掉技能=触发器一并停用并撤排程，到点不再跑）。 */
    suspend fun setEnabled(id: Long, enabled: Boolean) {
        val skill = skillDao.getById(id) ?: return
        val updated = skill.copy(enabled = enabled, updatedAt = System.currentTimeMillis())
        skillDao.update(updated)
        syncTrigger(updated)  // E3：触发器启停联动（对照 SmartTaskViewModel 走 save 的正确联动）
    }

    /** 删除：级联清掉该技能的定时触发器（先取消排程防残留闹钟），再删技能行（E3：不留孤儿触发器）。 */
    suspend fun delete(id: Long) {
        SkillTriggerSync.forSkill(triggerDao.observeAll().first(), id).forEach {
            runCatching { com.pyassist.trigger.schedule.ScheduleCoordinator.cancel(ctx, it.id) }
            triggerDao.delete(it)
        }
        skillDao.deleteById(id)
    }

    /**
     * E1 存量迁移（仅主进程冷启动调用，幂等）：仍挂在「语音助手（内置）」宿主脚本上的技能定时
     * 触发器改挂 scriptId=0 哨兵；执行链按 configJson.skill_template 识别技能任务，迁移只改行
     * 不重排闹钟（PendingIntent 按 triggerId 匹配，与 scriptId extras 无关）。返回迁移条数。
     */
    suspend fun migrateLegacyHostTriggers(): Int {
        val migrated = SkillTriggerSync.legacyMigrations(triggerDao.observeAll().first())
        migrated.forEach { triggerDao.update(it) }
        return migrated.size
    }
}
