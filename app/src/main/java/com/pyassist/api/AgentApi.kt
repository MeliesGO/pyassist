package com.pyassist.api

import android.content.Context
import com.pyassist.data.db.TriggerEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Agent 工具的 Room 面（Step 50）：暴露给 pyext.agent 的 App 数据读写能力。
 * 调用方向：Python → Kotlin（:py 进程内，经 Chaquopy 直调）。
 *
 * 线程纪律：跑在 PythonExecutor 池线程（非主线程），Room suspend/Flow 一律 runBlocking/.first()；
 * 方法签名只用 String/Long/Boolean，返回一律 JSON 字符串（{"ok":true,...} / {"ok":false,"error":...}）。
 *
 * 安全边界：只读 + 创建 + 更新 + 启停，**没有删除类工具**（删除只能人去 UI 做）。
 */
class AgentApi(private val ctx: Context) {

    private val ep: AppEntryPoint
        get() = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)

    // ─── 脚本 ───

    /** 脚本清单（元数据 + exposeName（对外暴露别名，空串=未暴露；统一能力表 script 族据此筛选）+ 参数声明 params（ScriptParamExtractor 现扫源码，无参数脚本不出现该字段），不含正文；正文走 getScript）。 */
    fun listScripts(): String = rpc {
        val arr = JSONArray()
        val repo = ep.scriptRepository()
        runBlocking {
            ep.scriptDao().observeAll().first().forEach { s ->
                arr.put(JSONObject()
                    .put("id", s.id).put("name", s.name)
                    .put("description", s.description).put("folder", s.folder)
                    .put("runCount", s.runCount).put("updatedAt", s.updatedAt)
                    .put("exposeName", s.exposeName)
                    .apply {
                        // Agent 传参视野：LLM 依此契约填 run_script 的 params（与 capabilities 同款现扫现算）
                        val params = runCatching {
                            com.pyassist.data.ScriptParamExtractor.extract(repo.readContent(s.id))
                        }.getOrDefault(emptyList())
                        if (params.isNotEmpty()) {
                            put("params", JSONArray().also { pa -> params.forEach { pa.put(it.toJson()) } })
                        }
                    })
            }
        }
        JSONObject().put("scripts", arr)
    }

    /** A+B Phase 3：提交建议到收件箱（反思 agent 专用）。同标题待处理建议已存在则刷新时间不重复插入
     *  （反思每天跑，同一建议不该刷屏）；顺手裁剪已处理历史。 */
    fun submitProposal(title: String, detail: String, task: String): String = rpc {
        val t = title.trim()
        if (t.isEmpty() || task.trim().isEmpty()) return@rpc errorJson("title/task 不能为空")
        val dao = ep.proposalDao()
        val id = runBlocking {
            val existing = dao.findActiveByTitle(t)
            if (existing != null) {
                dao.setStatus(existing.id, 2) // 同建议刷新：旧条目按忽略处理，插新行带最新 detail
            }
            dao.pruneHandled(200)
            dao.insert(
                com.pyassist.data.db.ProposalEntity(
                    title = t, detail = detail.trim(), task = task.trim(),
                    createdAt = System.currentTimeMillis()
                )
            )
        }
        JSONObject().put("ok", true).put("id", id)
    }

    /** 单个脚本正文。 */
    fun getScript(id: Long): String = rpc {
        val s = runBlocking { ep.scriptDao().getById(id) } ?: return@rpc errorJson("脚本不存在 id=$id")
        val content = runCatching { ep.scriptRepository().fileOf(s).readText() }.getOrDefault("")
        JSONObject().put("id", s.id).put("name", s.name).put("description", s.description)
            .put("folder", s.folder).put("code", content)
    }

    /** 创建脚本（正文写文件，元数据入库；返回新 id/uuid）。 */
    fun createScript(name: String, description: String, code: String, folder: String): String = rpc {
        if (name.isBlank() || code.isBlank()) return@rpc errorJson("缺 name/code")
        val id = runBlocking { ep.scriptRepository().create(name.trim(), code) }
        runBlocking {
            ep.scriptDao().getById(id)?.let {
                ep.scriptDao().update(it.copy(description = description.trim(), folder = folder.trim()))
            }
        }
        val uuid = runBlocking { ep.scriptDao().getById(id)?.uuid ?: "" }
        JSONObject().put("id", id).put("uuid", uuid).put("name", name.trim())
    }

    /** 改脚本正文（不动元数据）。旧版自动进版本历史（saveContent 内置快照），可回滚。 */
    fun updateScript(id: Long, code: String): String = rpc {
        if (code.isBlank()) return@rpc errorJson("code 为空")
        val s = runBlocking { ep.scriptDao().getById(id) } ?: return@rpc errorJson("脚本不存在 id=$id")
        runBlocking { ep.scriptRepository().saveContent(id, code) }
        runBlocking { ep.scriptDao().update(s.copy(updatedAt = System.currentTimeMillis())) }
        // 危险操作透明化：回执里带回滚提示，agent 被要求必须转告用户
        JSONObject().put("id", id).put("name", s.name)
            .put("rollback_hint", "旧版已自动存入版本历史，回滚路径：rollback_script 工具 或 编辑器 → ⋮ → 版本历史")
    }

    /** 脚本正文文件绝对路径（agent run_script 定位用；工作区 customPath/旧格式统一解析，附语言标记）。 */
    fun scriptPath(id: Long): String = rpc {
        val s = runBlocking { ep.scriptDao().getById(id) } ?: return@rpc errorJson("脚本不存在 id=$id")
        val f = runCatching { ep.scriptRepository().fileOf(s) }.getOrNull()
            ?: return@rpc errorJson("脚本正文定位失败 id=$id")
        JSONObject().put("path", f.absolutePath).put("language", s.language)
    }

    /** 脚本版本历史清单（最新在前；元数据+开头预览，全文用 getScriptVersion 取）。 */
    fun listScriptVersions(id: Long): String = rpc {
        val s = runBlocking { ep.scriptDao().getById(id) } ?: return@rpc errorJson("脚本不存在 id=$id")
        val versions = runBlocking { ep.scriptRepository().getVersions(id) }
        val arr = JSONArray()
        versions.forEach { v ->
            arr.put(JSONObject()
                .put("timestamp", v.timestamp)
                .put("chars", v.content.length)
                .put("preview", v.content.take(120)))
        }
        JSONObject().put("id", id).put("name", s.name).put("versions", arr)
    }

    /** 取指定历史版本全文（rollback_script 用：内容取出后走 updateScript 落盘，现版自动进历史）。 */
    fun getScriptVersion(id: Long, timestamp: Long): String = rpc {
        val s = runBlocking { ep.scriptDao().getById(id) } ?: return@rpc errorJson("脚本不存在 id=$id")
        val v = runBlocking { ep.scriptRepository().getVersions(id) }
            .firstOrNull { it.timestamp == timestamp }
            ?: return@rpc errorJson("历史版本不存在 timestamp=$timestamp（listScriptVersions 看可用版本）")
        JSONObject().put("id", id).put("name", s.name)
            .put("timestamp", v.timestamp).put("chars", v.content.length)
            .put("content", v.content)
    }

    // ─── 面板（F5：agent 面板读写/点卡） ───

    /**
     * 面板卡脚本引用解析（@uuid/本地文件名/裸名兜底，PanelScripts 单一事实源），
     * 返回可执行文件路径 + 库元数据；agent 据此内联执行。
     */
    fun resolvePanelScript(scriptDir: String, script: String): String = rpc {
        if (script.isBlank()) return@rpc errorJson("缺 script")
        val r = runBlocking {
            com.pyassist.ui.panel.PanelScripts.resolve(ep.scriptRepository(), scriptDir, script)
        }
        JSONObject().put("path", r.file.absolutePath).put("exists", r.file.exists())
            .put("entityId", r.entityId).put("entityName", r.entityName)
    }

    // ─── 技能（F6：agent 沉淀任务流程为技能） ───

    /**
     * 创建技能（E2 质量门）：name/promptTemplate 必填；scheduleCron 非空时经 SkillRepository.save 同步挂定时触发器。
     * 同名（或同触发词）技能已存在 → 转更新（模板/描述/触发词/cron 刷新，工具白名单保留；save 自带版本+1/旧版备份），
     * 不再无限重复插行，返回 updated=true；triggerPhrase 非空时校验 ≥2 字符且不在通用词黑名单。
     */
    fun createSkill(name: String, description: String, triggerPhrase: String, promptTemplate: String, scheduleCron: String): String = rpc {
        if (name.isBlank() || promptTemplate.isBlank()) return@rpc errorJson("缺 name/promptTemplate")
        val trigger = triggerPhrase.trim()
        if (trigger.isNotEmpty()) {
            if (trigger.length < 2) return@rpc errorJson("触发词太短（至少 2 个字符）：$trigger")
            if (TRIGGER_PHRASE_BLACKLIST.contains(trigger)) {
                return@rpc errorJson("触发词「$trigger」是通用词，会拦截大量正常指令；换个具体的（如「上班打卡」）")
            }
        }
        val cron = scheduleCron.trim()
        // lunar: 农历表达式形态为「lunar:月-日 HH:MM」（2 段），段数兜底只适用于标准 5 段 cron；
        // 完整合法性（croniter/农历表）由 Python 侧 cron_helper.validate 把守，这里只做形态检查
        if (cron.isNotEmpty() && !cron.startsWith("lunar:") && cron.split(Regex("\\s+")).size != 5) {
            return@rpc errorJson("scheduleCron 应为 5 段 cron 表达式（分 时 日 月 周），当前: $cron")
        }
        val existing = runBlocking {
            val all = ep.skillDao().observeAll().first()
            all.firstOrNull { it.name == name.trim() }
                ?: if (trigger.isNotEmpty()) all.firstOrNull { it.triggerPhrase == trigger } else null
        }
        if (existing != null) {
            runBlocking {
                ep.skillRepository().save(existing.copy(
                    name = name.trim(), description = description.trim(),
                    triggerPhrase = trigger, promptTemplate = promptTemplate.trim(),
                    scheduleCron = cron
                ))
            }
            return@rpc JSONObject().put("id", existing.id).put("name", name.trim())
                .put("updated", true)
                .put("hint", "已更新已有技能（此前同名/同触发词的技能被覆盖，旧版在技能页可回滚）" +
                    if (cron.isNotEmpty()) "；定时触发已同步 $cron" else "")
        }
        val id = runBlocking {
            ep.skillRepository().save(
                com.pyassist.data.db.SkillEntity(
                    name = name.trim(), description = description.trim(),
                    triggerPhrase = trigger, promptTemplate = promptTemplate.trim(),
                    scheduleCron = cron
                )
            )
        }
        JSONObject().put("id", id).put("name", name.trim())
            .put("updated", false)
            .put("hint", "已创建。说触发词或在 AI 页快捷面板「我的技能」点按即按模板执行" +
                if (cron.isNotEmpty()) "；已挂定时触发 $cron" else "")
    }

    /**
     * 技能命中计数（S4b 自主账本；调用方向：Python → Kotlin——agent.py _match_skill 语义命中时调用）。
     * 只知名称（内置技能按名 UPDATE 0 行天然无害）；force_agent 快捷通道由 Kotlin 侧各分发点埋点，
     * agent.py 那边已按 extras.skill_name 门控，不会与本方法双计。
     */
    fun recordSkillUse(name: String): String = rpc {
        val n = name.trim()
        if (n.isEmpty()) return@rpc errorJson("缺 name")
        runBlocking { ep.skillDao().recordUseByName(n, System.currentTimeMillis()) }
        JSONObject().put("ok", true)
    }

    // ─── 触发器 ───

    /** 触发器清单（含类型/启停/configJson/name/lastFiredAt/createdAt——后三者为管家巡检 never_fired/idle 判定依赖）。 */
    /** UR 层 P2：资源反向引用（agent ur_deps 工具桥；删除尽职调查与依赖链查询共用）。 */
    fun impactOf(scriptId: Long): String = rpc {
        val refs = runBlocking { ep.resourceImpact().scriptRefs(scriptId) }
        val arr = org.json.JSONArray()
        refs.forEach { arr.put(it.toJson()) }
        org.json.JSONObject().put("ok", true).put("scriptId", scriptId).put("refs", arr)
    }

    fun listTriggers(): String = rpc {
        val arr = JSONArray()
        runBlocking {
            // 名字按 targetType 从脚本/工作流表解析（触发器行本身不存名字）
            val scriptNames = ep.scriptDao().observeAll().first().associate { it.id to it.name }
            val workflowNames = ep.workflowDao().observeAll().first().associate { it.id to it.name }
            ep.triggerDao().observeAll().first().forEach { t ->
                val name = when (t.targetType) {
                    "WORKFLOW" -> workflowNames[t.scriptId] ?: ""
                    else -> scriptNames[t.scriptId] ?: ""
                }
                arr.put(JSONObject()
                    .put("id", t.id).put("scriptId", t.scriptId).put("type", t.type)
                    .put("name", name)
                    .put("enabled", t.enabled).put("configJson", t.configJson)
                    .put("lastFiredAt", t.lastFiredAt).put("createdAt", t.createdAt)
                    .put("nextRunAt", t.nextRunAt).put("targetType", t.targetType))
            }
        }
        JSONObject().put("triggers", arr)
    }

    /**
     * 建触发器。type: SCHEDULE(config {"cron":"…"})/EVENT({"event":"power_connected",…})/
     * NOTIFICATION({"packages":[…],"keyword":"…"})/PY_EVENT({"topic":"…"})；config 非法不落库。
     */
    fun createTrigger(scriptId: Long, type: String, configJson: String): String = rpc {
        val cfg = try {
            JSONObject(configJson.ifBlank { "{}" })
        } catch (t: Throwable) {
            return@rpc errorJson("configJson 不是合法 JSON")
        }
        val t = when (type) {
            TriggerManager.TYPE_SCHEDULE -> {
                val cron = cfg.optString("cron").trim()
                if (cron.isEmpty()) return@rpc errorJson("SCHEDULE 缺 cron")
                com.pyassist.trigger.schedule.ScheduleConfig(cron = cron).toJson()
            }
            TriggerManager.TYPE_EVENT -> {
                val event = cfg.optString("event").trim()
                if (com.pyassist.trigger.event.EventConfig.ALL.none { it.first == event }) {
                    return@rpc errorJson("未知事件 $event")
                }
                com.pyassist.trigger.event.EventConfig(
                    event = event,
                    ssid = cfg.optString("ssid").trim()
                ).toJson()
            }
            TriggerManager.TYPE_NOTIFICATION -> {
                val pkgs = cfg.optJSONArray("packages")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }
                } ?: emptyList()
                com.pyassist.trigger.notify.NotifyConfig(
                    packages = pkgs, keyword = cfg.optString("keyword").ifBlank { null }
                ).toJson()
            }
            TriggerManager.TYPE_PY_EVENT -> {
                val topic = cfg.optString("topic").trim()
                if (topic.isEmpty()) return@rpc errorJson("PY_EVENT 缺 topic")
                JSONObject().put("topic", topic).toString()
            }
            else -> return@rpc errorJson("不支持的类型 $type（支持 SCHEDULE/EVENT/NOTIFICATION/PY_EVENT）")
        }
        val id = runBlocking {
            ep.triggerDao().insert(TriggerEntity(scriptId = scriptId, type = type, configJson = t,
                createdAt = System.currentTimeMillis()))
        }
        // SCHEDULE 需要排程 + 回写 nextRunAt
        if (type == TriggerManager.TYPE_SCHEDULE) {
            runBlocking {
                ep.triggerDao().getById(id)?.let {
                    com.pyassist.trigger.schedule.ScheduleCoordinator.apply(ctx, it, ep.nextRunCalculator())
                }
            }
        }
        JSONObject().put("id", id).put("type", type)
    }

    /** 启停触发器。 */
    fun setTriggerEnabled(id: Long, enabled: Boolean): String = rpc {
        val t = runBlocking { ep.triggerDao().getById(id) } ?: return@rpc errorJson("触发器不存在 id=$id")
        runBlocking { ep.triggerDao().update(t.copy(enabled = enabled)) }
        JSONObject().put("id", id).put("enabled", enabled)
    }

    /**
     * 建实时 agent 触发器（A4）：config 按类型复用 createTrigger 的同套归一化，
     * 再把 skill_template（指令+自处理纪律）合并进 configJson——事件到达走实时 agent
     * （AgentTaskDispatcher，终态落闸冷却：成功 5 分钟/失败 1 分钟，运行中跳过不落闸），
     * 不跑脚本。type 支持 EVENT/NOTIFICATION/PY_EVENT。
     */
    fun createAgentTrigger(instruction: String, type: String, configJson: String): String = rpc {
        val instr = instruction.trim()
        if (instr.isEmpty()) return@rpc errorJson("instruction 不能为空")
        if (type == TriggerManager.TYPE_SCHEDULE) {
            return@rpc errorJson("定时 agent 任务请用技能（create_skill 可带定时），本接口面向实时事件")
        }
        // 复用 createTrigger 的类型归一化（SCRIPT 占位 id=0，随后被 skill_template 改写语义）
        val base = JSONObject(createTrigger(0L, type, configJson))
        if (base.optString("ok") == "false" || base.has("error")) {
            return@rpc errorJson("触发配置非法：${base.optString("error", base.toString().take(120))}")
        }
        // createTrigger 已落库一行（scriptId=0 且无 skill 字段，不会被当 agent 任务）——
        // 取回该行，把 skill 字段合并进 configJson 后更新（复用其归一化结果，类型校验不重复造）
        val id = base.getLong("id")
        val entity = runBlocking { ep.triggerDao().getById(id) }
            ?: return@rpc errorJson("触发器落库异常 id=$id")
        val merged = try {
            JSONObject(entity.configJson)
        } catch (t: Throwable) {
            JSONObject()
        }
        merged.put("skill_name", "实时任务")
        merged.put("skill_template",
            instr + "\n\n纪律：先判断这件事值不值得处理；不值得就直接结束（不调用任何工具）。" +
                "值得提醒机主才用 notify（一条说清，禁止重复打扰）；需留痕写 memory_save/vdb_save；" +
                "需机主决定用 submit_proposal。")
        runBlocking { ep.triggerDao().update(entity.copy(configJson = merged.toString())) }
        JSONObject().put("id", id).put("type", type).put("kind", "agent")
    }

    // ─── Watch（运行时原语，docs/Watch运行时原语方案.md；创建面同样没有删除——删除只能人去 UI 做） ───

    /** Watch 清单（元数据 + configJson + 运行态 evidence；config 损坏时以原串回传不炸清单）。 */
    fun watchList(): String = rpc {
        val arr = JSONArray()
        runBlocking {
            ep.watchDao().observeAll().first().forEach { w ->
                arr.put(JSONObject()
                    .put("id", w.id).put("name", w.name)
                    .put("resource", w.resource).put("pollMinutes", w.pollMinutes)
                    .put("enabled", w.enabled)
                    .put("config", runCatching { JSONObject(w.configJson) }.getOrNull() ?: w.configJson)
                    .put("evidence", w.evidence)
                    .put("lastFiredAt", w.lastFiredAt).put("lastCheckAt", w.lastCheckAt))
            }
        }
        JSONObject().put("watches", arr)
    }

    /**
     * 建 Watch：配置经 WatchCore 整条归一化校验（非法不落库，与 createTrigger 同纪律），
     * 落库存规范形（丢未知键补默认值）；resource 只校验 URI 形态，目标词表由观察器决定
     * （不认识的 kind 每轮记「观察失败」证据，不会误触发）。
     */
    fun watchCreate(name: String, resource: String, pollMinutes: Long, configJson: String): String = rpc {
        if (name.isBlank()) return@rpc errorJson("缺 name")
        val parsed = com.pyassist.trigger.watch.WatchCore.parseConfig(configJson.ifBlank { "{}" })
        val cfg = parsed.first
        if (cfg == null) {
            return@rpc errorJson("${parsed.second ?: "配置非法"}（契约见 docs/Watch运行时原语方案.md §3.2）")
        }
        if (com.pyassist.trigger.watch.WatchCore.parseResource(resource) == null) {
            return@rpc errorJson("resource 形态非法（应为 <kind>://<target>）: $resource")
        }
        val id = runBlocking {
            ep.watchDao().insert(
                com.pyassist.data.db.WatchEntity(
                    name = name.trim(), resource = resource.trim(),
                    pollMinutes = pollMinutes.coerceIn(15, 1440).toInt(),
                    configJson = com.pyassist.trigger.watch.WatchCore.encodeConfig(cfg),
                    enabled = true, createdAt = System.currentTimeMillis()
                )
            )
        }
        JSONObject().put("id", id).put("name", name.trim())
            .put("hint", "已创建并启用，约 15 分钟内首轮观察；命中走 ${cfg.action.type} 动作，" +
                "判定与未触发原因都记在 evidence（watch_list 可查）")
            .also {
                // file:// watch 建成即挂事件观察器（:py 侧调用自守卫跳过，由 Worker 收尾对账补挂）
                com.pyassist.trigger.watch.WatchFileObserver.reload(ctx)
            }
    }

    /** 启停 Watch（停用后 Worker 跳过，配置与运行态保留）。 */
    fun watchToggle(id: Long, enabled: Boolean): String = rpc {
        val w = runBlocking { ep.watchDao().getById(id) } ?: return@rpc errorJson("Watch 不存在 id=$id")
        runBlocking { ep.watchDao().update(w.copy(enabled = enabled)) }
        com.pyassist.trigger.watch.WatchFileObserver.reload(ctx)
        JSONObject().put("id", id).put("enabled", enabled)
    }

    // ─── Skill（agent 任务模板；只读面） ───

    /** 启用的 skill 清单（agent 注入用：名称/描述/触发词/指令模板/工具白名单）。 */
    fun listEnabledSkills(): String = rpc {
        val arr = JSONArray()
        runBlocking {
            ep.skillDao().getEnabled().forEach { s ->
                arr.put(JSONObject()
                    .put("id", s.id).put("name", s.name)
                    .put("description", s.description)
                    .put("triggerPhrase", s.triggerPhrase)
                    .put("promptTemplate", s.promptTemplate)
                    .put("allowedTools", if (s.allowedToolsJson.isBlank()) JSONArray() else JSONArray(s.allowedToolsJson))
                    .put("version", s.version))
            }
        }
        JSONObject().put("skills", arr)
    }

    // ─── 会话（C4：跨会话引用；只读面） ───

    /** 会话列表（id/标题/更新时间），供 agent「查看别的会话」用。 */
    fun listSessions(): String = rpc {
        val arr = JSONArray()
        runBlocking {
            ep.chatSessionDao().observeAll().first().forEach { s ->
                arr.put(JSONObject().put("id", s.id).put("title", s.title).put("updatedAt", s.updatedAt))
            }
        }
        JSONObject().put("sessions", arr)
    }

    /** 读指定会话的最近 N 条消息（role/text/ts，供 agent 引用其他会话的结论）。 */
    fun readSessionMessages(sessionId: Long, limit: Int): String = rpc {
        val arr = JSONArray()
        runBlocking {
            ep.chatMessageDao().observeForSession(sessionId).first()
                .takeLast(limit.coerceIn(1, 30)).forEach { m ->
                    arr.put(JSONObject()
                        .put("role", m.role).put("text", m.text.take(500)).put("ts", m.ts))
                }
        }
        JSONObject().put("sessionId", sessionId).put("messages", arr)
    }

    // ─── 工作流 / 节点 / 面板 / 日志（只读面） ───

    fun listWorkflows(): String = rpc {
        val arr = JSONArray()
        runBlocking {
            ep.workflowDao().observeAll().first().forEach { w ->
                arr.put(JSONObject().put("id", w.id).put("name", w.name).put("description", w.description))
            }
        }
        JSONObject().put("workflows", arr)
    }

    /** 工作流图 JSON（agent 跑工作流时取图用；文件为准 + 节点 scriptPath 富化）。 */
    fun getWorkflowGraph(id: Long): String = rpc {
        val repo = ep.workflowRepository()
        val w = runBlocking { ep.workflowDao().getById(id) } ?: return@rpc errorJson("工作流不存在 id=$id")
        val graph = runBlocking { repo.enrichScriptPaths(repo.readGraph(w)) }
        JSONObject().put("id", w.id).put("name", w.name).put("graphJson", graph)
    }

    fun listNodes(): String = rpc {
        val arr = JSONArray()
        runBlocking {
            ep.nodeDao().observeAll().first().forEach { n ->
                arr.put(JSONObject().put("id", n.id).put("name", n.name)
                    .put("category", n.category).put("description", n.description))
            }
        }
        JSONObject().put("nodes", arr)
    }

    /** 面板清单（文件扫描，scriptsDir 下含 panel.json 的目录）。 */
    fun listPanels(): String = rpc {
        val arr = JSONArray()
        com.pyassist.ui.panel.PanelDirs.scan(ctx)
            .forEach { (name, icon, f) ->
                arr.put(JSONObject().put("name", name).put("icon", icon).put("path", f.absolutePath))
            }
        JSONObject().put("panels", arr)
    }

    /**
     * 读运行日志（agent read_logs 工具桥，只读）：
     * logId<=0 = 列表模式——最近 limit 条运行（id/脚本名/状态/触发类型/开始时间，不含输出）；
     * logId>0 = 详情模式——该次运行完整信息与输出（输出截尾 [LOG_OUTPUT_TAIL] 字符防爆上下文）。
     */
    fun readLogs(logId: Long, limit: Int): String = rpc {
        if (logId > 0) {
            val l = runBlocking { ep.runLogDao().getById(logId) }
                ?: return@rpc errorJson("日志不存在 id=$logId")
            val tail = l.output.takeLast(LOG_OUTPUT_TAIL)
            return@rpc JSONObject()
                .put("id", l.id).put("scriptId", l.scriptId)
                .put("name", runBlocking { scriptDisplayName(l.scriptId) })
                .put("status", l.status).put("triggerType", l.triggerType)
                .put("startedAt", l.startedAt).put("finishedAt", l.finishedAt)
                .put("total_chars", l.output.length)
                .put("truncated", tail.length < l.output.length)
                .put("output", tail)
        }
        val arr = JSONArray()
        runBlocking {
            ep.runLogDao().getPage(0, limit.coerceIn(1, 50)).forEach { l ->
                arr.put(JSONObject()
                    .put("id", l.id).put("scriptId", l.scriptId)
                    .put("name", scriptDisplayName(l.scriptId))
                    .put("status", l.status).put("triggerType", l.triggerType)
                    .put("startedAt", l.startedAt))
            }
        }
        JSONObject().put("logs", arr)
    }

    // ─── 工具方法 ───

    /** B 阶段：离屏渲染 webapp 页面截图 + 控制台采集（agent verify_webapp 工具用；
     *  主线程 WebView 软件渲染，~4s 安定时间；返回 {ok,shot,console,problems}）。
     *  route 非空 = hash 路由（如 "/stats"），加载时直接带 #route 打开对应页（多页应用逐页验收）。 */
    fun webappPreview(appId: String, route: String?): String = rpc {
        runBlocking { com.pyassist.webapp.WebAppPreview.capture(ctx, appId, route) }
    }

    /** Python→Kotlin：Termux 三态（not_installed/not_granted/ready；路线 3 外挂互操作，见 TermuxBridge）。
     *  P1 权限沙箱：闸 `termux`。 */
    fun termuxState(): String {
        PermissionGate.check("termux")
        return rpc {
            JSONObject().put("state", TermuxBridge.stateName(TermuxBridge.permissionState(ctx)))
        }
    }

    /** Python→Kotlin：Termux 后台执行 shell（sh -c 包装），同步等结果（默认 120s，上限 10 分钟）。
     *  P1 权限沙箱：闸 `termux`。 */
    fun termuxRun(command: String, workdir: String?, timeoutSec: Int): String {
        PermissionGate.check("termux")
        return rpc {
            runBlocking { TermuxBridge.run(ctx, command, workdir, timeoutSec).toJsonObject() }
        }
    }

    // ─── 运行中执行（B1：agent stop_execution 工具桥） ───

    /** readLogs 详情模式输出截尾长度：单次运行输出可达数十 KB，截尾防爆 LLM 上下文（低于主循环 8000 截断线）。 */
    private val LOG_OUTPUT_TAIL = 4000

    /**
     * Python→Kotlin：轨迹导出（agent 上下文进化 P0）——近 [days] 天的已完结 agent 运行（含 run_steps）
     * 写成工作区 distill/trajectories_<yyyymmdd>.jsonl（SFT/偏好语料原料；同日重复导出覆盖同名文件）。
     * 返回 {"ok","path","count","skipped"}；无数据 count=0 也落空文件（调用方如实看到 0）。
     */
    fun exportTrajectories(days: Long, limit: Long): String = rpc {
        val d = days.coerceIn(1, 365)
        val cap = limit.toInt().coerceIn(1, 2000)
        val sinceMs = System.currentTimeMillis() - d * 86_400_000L
        val runs = runBlocking { ep.runLogDao().recentAgentRunsForExport(sinceMs, cap) }
        // IN(:logIds) 分批（#L6：SQLite<3.32 变量上限 999，旧设备大窗口直接抛 too many SQL variables）
        val stepsByLog = runBlocking {
            runs.map { it.id }.chunked(500)
                .flatMap { ep.runStepDao().getForLogs(it) }
                .groupBy { it.logId }
        }
        val dir = java.io.File(com.pyassist.data.WorkspaceManager.rootOf(ctx), "distill")
        dir.mkdirs()
        val day = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
        val out = java.io.File(dir, "trajectories_$day.jsonl")
        out.bufferedWriter(Charsets.UTF_8).use { w ->
            runs.forEach { l ->
                w.write(com.pyassist.data.TrajExportCore.toJsonLine(l, stepsByLog[l.id] ?: emptyList()))
                w.newLine()
            }
        }
        JSONObject()
            .put("count", runs.size)
            .put("path", out.absolutePath)
            .put("days", d).put("limit", cap)
            .put("steps_runs", stepsByLog.size)
    }

    /** scriptId → 展示名（>0 查库；<0 内置语音助手/agent 通道；0 agent 工作区任务）。listRunning/readLogs 共用。 */
    private suspend fun scriptDisplayName(scriptId: Long): String = when {
        scriptId > 0 -> ep.scriptDao().getById(scriptId)?.name ?: "脚本$scriptId"
        scriptId < 0 -> "语音助手/agent 任务"   // INTERNAL_ASSISTANT_ID=-1 内置通道
        else -> "agent 工作区任务"                // scriptId=0（AGENT_WS 等）
    }

    /** 当前运行中的执行（run_logs RUNNING 行）：agent stop_execution 的目标清单与「有什么在跑」数据源。 */
    fun listRunning(): String = rpc {
        val arr = JSONArray()
        runBlocking {
            ep.logRepository().getRunning().forEach { l ->
                // .js 脚本由主进程 QuickJS 引擎执行（ExecutionBus 按后缀分流），可安全远程停止；
                // Python 任务与调用方 agent 同处 :py 进程，停它=杀整个进程（agent 侧据此分流）
                val isJs = l.scriptId > 0 && runCatching {
                    ep.scriptRepository().fileOf(l.scriptId).extension.equals("js", ignoreCase = true)
                }.getOrDefault(false)
                arr.put(JSONObject()
                    .put("logId", l.id).put("scriptId", l.scriptId).put("name", scriptDisplayName(l.scriptId))
                    .put("triggerType", l.triggerType).put("startedAt", l.startedAt)
                    .put("isJs", isJs))
            }
        }
        JSONObject().put("running", arr)
    }

    /**
     * agent stop_execution 桥：停止指定运行中执行。:py 侧不能构 ExecutionBus（进程级 @Singleton，
     * 新实例 init 兜底会把在跑 RUNNING 误置 KILLED，且其 runningLogs 为空停不到任何任务），
     * 经主进程 ExecutionOpsService 触达主进程总线（同 NotifyOpsService 的跨进程模式）。
     */
    fun stopExecution(logId: Long): String = rpc {
        JSONObject(runBlocking {
            com.pyassist.engine.ExecutionOpsService.call(
                ctx, com.pyassist.engine.ExecutionOpsService.MSG_STOP_EXECUTION,
                com.pyassist.engine.ExecutionOpsService.argsOf(logId)
            )
        })
    }

    // ─── 任务队列（B3：agent job_enqueue/job_list/job_cancel 工具桥） ───

    /**
     * Python→Kotlin：任务入队（延迟执行/运行窗口/退避重试/幂等键/任务链）。
     * :py 不能本地构 JobQueue（调度循环/派发必须在主进程），经主进程 JobOpsService
     * Messenger 桥触达（同 stop_execution 的跨进程模式）；window 已解析成起止分钟数（-1=不限）。
     */
    fun jobEnqueue(
        kind: String, target: String, displayName: String,
        delaySec: Int, windowStartMin: Int, windowEndMin: Int,
        retry: Int, backoffSec: Int, idemKey: String, chain: String, extrasJson: String
    ): String = rpc {
        val data = android.os.Bundle().apply {
            putString(com.pyassist.engine.JobOpsService.KEY_KIND, kind)
            putString(com.pyassist.engine.JobOpsService.KEY_TARGET_KEY, target)
            putString(com.pyassist.engine.JobOpsService.KEY_DISPLAY_NAME, displayName)
            putLong(com.pyassist.engine.JobOpsService.KEY_DELAY_SEC, delaySec.toLong())
            putInt(com.pyassist.engine.JobOpsService.KEY_WINDOW_START, windowStartMin)
            putInt(com.pyassist.engine.JobOpsService.KEY_WINDOW_END, windowEndMin)
            putInt(com.pyassist.engine.JobOpsService.KEY_RETRY_MAX, retry)
            putLong(com.pyassist.engine.JobOpsService.KEY_BACKOFF_SEC, backoffSec.toLong())
            putString(com.pyassist.engine.JobOpsService.KEY_IDEM_KEY, idemKey)
            putString(com.pyassist.engine.JobOpsService.KEY_CHAIN_JSON, chain)
            putString(com.pyassist.engine.JobOpsService.KEY_EXTRAS_JSON, extrasJson)
        }
        JSONObject(runBlocking {
            com.pyassist.engine.JobOpsService.call(
                ctx, com.pyassist.engine.JobOpsService.MSG_ENQUEUE, data
            )
        })
    }

    /** Python→Kotlin：任务清单（status 空=全部），JobOpsService 查询桥。 */
    fun jobList(status: String): String = rpc {
        val data = android.os.Bundle().apply {
            putString(com.pyassist.engine.JobOpsService.KEY_STATUS, status)
        }
        JSONObject(runBlocking {
            com.pyassist.engine.JobOpsService.call(
                ctx, com.pyassist.engine.JobOpsService.MSG_LIST, data
            )
        })
    }

    /** Python→Kotlin：取消排队中/运行中的任务（RUNNING 先停主进程总线执行）。 */
    fun jobCancel(jobId: Long): String = rpc {
        val data = android.os.Bundle().apply {
            putLong(com.pyassist.engine.JobOpsService.KEY_JOB_ID, jobId)
        }
        JSONObject(runBlocking {
            com.pyassist.engine.JobOpsService.call(
                ctx, com.pyassist.engine.JobOpsService.MSG_CANCEL, data
            )
        })
    }

    // ─── 通知内联回复/动作（路线：跨进程经主进程 NotifyOpsService 触达监听实例） ───

    /** Python→Kotlin：列当前活动通知（含动作标注 reply/button；本应用自身通知已排除）。 */
    fun notifyListActive(): String = rpc {
        JSONObject(runBlocking {
            com.pyassist.trigger.notify.NotifyOpsService.call(
                ctx, com.pyassist.trigger.notify.NotifyOpsService.MSG_LIST
            )
        })
    }

    /** Python→Kotlin：内联回复一条通知（key + reply 型动作 index + 文本；发出收不回）。 */
    fun notifyReply(key: String, actionIndex: Int, text: String): String = rpc {
        JSONObject(runBlocking {
            com.pyassist.trigger.notify.NotifyOpsService.call(
                ctx, com.pyassist.trigger.notify.NotifyOpsService.MSG_REPLY,
                com.pyassist.trigger.notify.NotifyOpsService.argsOf(key, actionIndex, text)
            )
        })
    }

    /** Python→Kotlin：触发通知的按钮型动作（归档/标已读等；reply 型被拒走 notifyReply）。 */
    fun notifyAction(key: String, actionIndex: Int): String = rpc {
        JSONObject(runBlocking {
            com.pyassist.trigger.notify.NotifyOpsService.call(
                ctx, com.pyassist.trigger.notify.NotifyOpsService.MSG_ACTION,
                com.pyassist.trigger.notify.NotifyOpsService.argsOf(key, actionIndex)
            )
        })
    }

    /** Python→Kotlin：清除一条通知（ongoing 常驻不可清如实报错）。 */
    fun notifyDismiss(key: String): String = rpc {
        JSONObject(runBlocking {
            com.pyassist.trigger.notify.NotifyOpsService.call(
                ctx, com.pyassist.trigger.notify.NotifyOpsService.MSG_DISMISS,
                com.pyassist.trigger.notify.NotifyOpsService.argsOf(key)
            )
        })
    }

    /**
     * agent 编码工作区（pyext/workspace.py）试跑记账：开一条 RUNNING run_logs
     * （scriptId=0 / triggerType=AGENT_WS，分类落 agent），返回 {logId}。工作区试跑在日志页可见。
     */
    fun startRunLog(name: String): String = rpc {
        val logId = runBlocking { ep.logRepository().startLog(0L, "AGENT_WS") }
        JSONObject().put("logId", logId)
    }

    /** agent 工作区试跑记账收尾：写输出（截断由 LogRepository 内部 100KB 兜）+ 置终态。 */
    fun finishRunLog(logId: Long, status: String, output: String): String = rpc {
        runBlocking {
            if (output.isNotEmpty()) ep.logRepository().appendOutput(logId, output)
            ep.logRepository().finishLog(logId, status)
        }
        JSONObject()
    }

    /**
     * agent 工作区 ws_run 的 JS 通道：JsRunner 无头引擎执行（:py 主线程 WebView，py_preview 数据目录
     * 经 [com.pyassist.webapp.PyWebViewEnv] 一次性隔离），run_logs 记账（scriptId=0 / AGENT_WS），
     * 上限 120s（超时走协程取消 → JsRunner 收尾销毁宿主 WebView）。限 workspace 根内 .js 文件
     * （Python 侧已拦，这里再拦一次 realpath 前缀）。.py 不走本通道（agent 同进程 runner 内联执行）。
     */
    fun runJsFile(path: String, paramsJson: String): String = rpc {
        val root = java.io.File(ctx.filesDir, "workspace").canonicalFile
        val f = java.io.File(path).canonicalFile
        if (!f.path.startsWith(root.path + java.io.File.separator) || !f.isFile || !f.name.endsWith(".js")) {
            return@rpc errorJson("非法路径（限工作区内 .js 文件）")
        }
        val extras = mutableMapOf("trigger" to "agent_ws")
        runCatching { JSONObject(paramsJson) }.getOrNull()?.let { o ->
            o.keys().forEach { k -> extras[k] = o.optString(k) }
        }
        runBlocking {
            val logId = ep.logRepository().startLog(0L, "AGENT_WS")
            val out = StringBuilder()
            var status = com.pyassist.data.LogRepository.STATUS_FAILED
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    com.pyassist.webapp.PyWebViewEnv.ensure()
                }
                // 无 ExecutionBus 句柄登记（:py 侧不构 ExecutionBus——init 兜底会把在跑 RUNNING 误杀）；
                // 停止语义靠 120s 超时 + 协程取消（JsRunner 内部 invokeOnCancellation 销毁宿主）
                val runner = com.pyassist.engine.JsRunner(ctx)
                val st = kotlinx.coroutines.withTimeoutOrNull(120_000) {
                    runner.execute(
                        logId = logId, scriptPath = f.absolutePath, extras = extras,
                        emit = { text -> out.append(text) },
                        register = {}, unregister = {}
                    )
                } ?: com.pyassist.data.LogRepository.STATUS_TIMEOUT
                status = when (st) {
                    com.pyassist.engine.JsRunner.STATUS_INTERRUPTED -> com.pyassist.data.LogRepository.STATUS_KILLED
                    else -> st
                }
            } catch (t: Throwable) {
                out.append("[ERR] ${t.message ?: t.javaClass.simpleName}\n")
            }
            if (out.isNotEmpty()) ep.logRepository().appendOutput(logId, out.toString())
            ep.logRepository().finishLog(logId, status)
            JSONObject().put("status", status).put("logId", logId)
                .put("output", out.toString().takeLast(1500))
        }
    }

    private fun errorJson(msg: String): JSONObject = JSONObject().put("ok", false).put("error", msg)

    /** 统一出口：block 返回的 JSONObject 缺 ok 字段时补 ok=true；异常归一为 ok=false。 */
    private inline fun rpc(block: () -> JSONObject): String = try {
        val o = block()
        if (!o.has("ok")) o.put("ok", true)
        o.toString()
    } catch (t: Throwable) {
        errorJson(t.message ?: t.javaClass.simpleName).toString()
    }

    private companion object {
        /**
         * 触发词黑名单（E2 质量门）：纯通用词会把大量正常指令拦进技能（触发词是子串匹配），禁止注册。
         * 「停止/取消/确认」另两层原因：技能拦截先于本地意图（B4），「停止」触发词会劫持本地快速停止
         * 安全出口；「取消/确认」在否定过滤词表里（SkillTriggerMatch.BLOCK_MARKERS），注册也永远命中不了。
         */
        val TRIGGER_PHRASE_BLACKLIST = listOf(
            "脚本", "任务", "提醒", "定时", "执行", "运行", "技能", "助手",
            "停止", "取消", "确认"
        )
    }
}
