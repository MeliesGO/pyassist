package com.pyassist.trigger.voice

import android.content.Context
import android.util.Log
import com.pyassist.data.LogRepository
import com.pyassist.data.ScriptRepository
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.event.EventConfig
import com.pyassist.trigger.notify.NotifyConfig
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 语音指令分发器（Step 15）：把识别出的指令文本交给内置「语音助手」Python 脚本
 * （MiMo LLM 意图解析 + MiMo TTS 播报都在 :py 进程脚本内完成），并从脚本输出里
 * 解析 [VOICE_ACTION]{json} 动作行执行主进程侧动作（启动目标脚本 / 停止全部运行）。
 *
 * 复用 ExecutionBus.outputEvents/statusEvents 做回传通道，不新增跨进程协议。
 */
@Singleton
class VoiceCommandDispatcher @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val executionBus: ExecutionBus,
    private val scriptRepository: ScriptRepository,
    private val workflowRepository: com.pyassist.workflow.WorkflowRepository,
    private val workflowRunner: com.pyassist.workflow.WorkflowRunner,
    private val skillDao: com.pyassist.data.db.SkillDao,
    private val triggerDao: com.pyassist.data.db.TriggerDao,
    private val runLogDao: com.pyassist.data.db.RunLogDao
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 是否有指令正在解析/执行链路中（VoiceWakeService 据此暂停识别，避免 TTS 被麦克风回采）。 */
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** 当前指令是否静默模式（Step 23 AI 聊天页）：静默时不弹悬浮卡片——聊天气泡已是完整反馈。 */
    private val _silentMode = MutableStateFlow(false)
    val silentMode: StateFlow<Boolean> = _silentMode.asStateFlow()

    /** 最近一次链路结果摘要（设置页测试区展示用）。 */
    private val _lastResult = MutableStateFlow<String?>(null)
    val lastResult: StateFlow<String?> = _lastResult.asStateFlow()

    /** 进行中的语音安装包任务（install_package 动作异步于助手脚本结束；链路收尾前要先 join 它）。 */
    private var pendingInstallJob: kotlinx.coroutines.Job? = null

    /** P0 确认门：LLM 匹配名与指令原文不重合时助手发 confirm_run，存这里等用户说「确认/取消」。 */
    private data class PendingConfirm(val actionJson: JSONObject, val at: Long)
    private var pendingConfirm: PendingConfirm? = null

    /** 待确认动作的目标名（AI 聊天页内联确认卡片的数据源；null=无待确认）。 */
    private val _pendingConfirmName = MutableStateFlow<String?>(null)
    val pendingConfirmName: StateFlow<String?> = _pendingConfirmName.asStateFlow()

    /** P2：最近一次语音/聊天编程落地的脚本 id（AI 聊天页「试运行」按钮的数据源）。 */
    private val _lastCreatedScriptId = MutableStateFlow<Long?>(null)
    val lastCreatedScriptId: StateFlow<Long?> = _lastCreatedScriptId.asStateFlow()

    /** 助手最近一次播报的回复文本（Python 侧 [VOICE_SAY] 行；VoiceWakeService 悬浮条展示用）。 */
    private val _lastReply = MutableStateFlow<String?>(null)
    val lastReply: StateFlow<String?> = _lastReply.asStateFlow()

    /** 流式回复文本（Step 22，[VOICE_STREAM] 行累积前缀；悬浮卡片实时上屏，生成中不断变长）。 */
    private val _streamText = MutableStateFlow<String?>(null)
    val streamText: StateFlow<String?> = _streamText.asStateFlow()

    /** 当前链路阶段（Step 22，[VOICE_STAGE] 行：think/codegen/speak；悬浮卡片阶段进度用）。 */
    private val _stage = MutableStateFlow<String?>(null)
    val stage: StateFlow<String?> = _stage.asStateFlow()

    /** P4 思维链事件流（__PA__ {"type":"step"}：tool/tool_done/thought/plan）。SharedFlow 不丢帧（StateFlow 合并会丢连续事件）。 */
    private val _stepEvents = kotlinx.coroutines.flow.MutableSharedFlow<org.json.JSONObject>(extraBufferCapacity = 256)
    val stepEvents: kotlinx.coroutines.flow.SharedFlow<org.json.JSONObject> = _stepEvents

    /** 多轮对话上下文（user 指令 → assistant 回复），只留最近 HISTORY_LIMIT 轮喂给 LLM；落 prefs 持久化（重启不丢）。 */
    private val history = ArrayDeque<Pair<String, String>>()

    /** history 是否已从 prefs 加载（懒加载，首次分发时）。 */
    private var historyLoaded = false

    // 旧版内置助手脚本实体的一次性清理标记（新方案已不落仓库实体）
    private var legacyAssistantCleaned = false

    /** 脚本/工作流列表缓存（避免每次 dispatch 都查数据库）。 */
    private var cachedScripts: String? = null
    private var cachedWorkflows: String? = null
    private var cacheTimestamp: Long = 0L
    private val CACHE_TTL_MS = 10_000L  // 10 秒缓存

    /** 主进程入口（VoiceWakeService 命中唤醒词 / 设置页测试按钮 / AI 聊天页调用）。
     * 并发指令直接丢弃（但写 lastResult 给反馈，悬浮条/聊天页可见，不再静默吞掉）。
     * silent=true 时助手脚本跳过 TTS 播报（AI 聊天页用文字气泡代替发声）。
     * P0 确认门收口：有待确认动作时，确认/取消词直接裁决，不走 LLM。 */
    fun dispatch(command: String, silent: Boolean = false) {
        val cmd = command.trim()
        if (cmd.isEmpty()) return
        pendingConfirm?.let { p ->
            pendingConfirm = null
            _pendingConfirmName.value = null  // 裁决/过期/被新指令覆盖，确认卡片统一消失
            Log.i(TAG, "确认门拦截检查：cmd=$cmd（剩余 ${CONFIRM_TTL_MS - (System.currentTimeMillis() - p.at)}ms）")
            if (System.currentTimeMillis() - p.at < CONFIRM_TTL_MS) {
                when (cmd) {
                    in CONFIRM_WORDS -> {
                        // 同步更新 lastReply：聊天页任务气泡靠它收尾（该路径不走 busy 状态机）
                        _lastReply.value = "已确认，开始执行"
                        _lastResult.value = "已确认，开始执行"
                        // 存根是 confirm_run 动作：原样重放会再入待确认（死循环），须改写为真实执行动作
                        val real = JSONObject(p.actionJson.toString()).apply {
                            put("action", if (optString("kind") == "workflow") "run_workflow" else "run_script")
                        }
                        scope.launch { handleActionLine(ACTION_PREFIX + real.toString()) }
                        return
                    }
                    in CANCEL_WORDS -> {
                        _lastReply.value = "已取消"
                        _lastResult.value = "已取消"
                        return
                    }
                    // 新指令覆盖旧待确认（掉继续往下走正常分发）
                    else -> Unit
                }
            }
        }
        if (_busy.value) {
            _lastResult.value = "正在处理上一条指令，请稍后再试"
            return
        }
        scope.launch { dispatchInternal(cmd, silent) }
    }

    /** 清空多轮对话上下文（AI 聊天页「新对话」）：内存队列 + prefs 持久化一并清。 */
    fun clearHistory() {
        history.clear()
        historyLoaded = true
        VoiceWakeService.prefs(ctx).edit().remove(KEY_HISTORY).apply()
    }

    /** 导出当前多轮上下文（AI 聊天页多会话切换时保存用）。 */
    fun exportHistory(): List<Pair<String, String>> {
        loadHistory()
        return history.toList()
    }

    /** 导入多轮上下文（AI 聊天页多会话切换时恢复目标会话的上下文）。 */
    fun importHistory(turns: List<Pair<String, String>>) {
        history.clear()
        turns.takeLast(HISTORY_LIMIT).forEach { (u, a) -> history.addLast(u to a) }
        historyLoaded = true
        persistHistory()
    }

    /**
     * 回滚最近 n 轮多轮上下文（AI 聊天页 retry 截断消息时同步对齐，
     * 防止被撤掉的轮次残留在 LLM 上下文里污染重新生成）。
     * 注意：history 与语音唤醒共享，retry 跨语音轮次时可能一并弹掉语音轮（可接受的近似）。
     */
    fun popHistory(n: Int) {
        if (n <= 0) return
        loadHistory()  // 先确保从 prefs 加载，否则空队列 persist 会误清持久化
        repeat(minOf(n, history.size)) { history.removeLast() }
        persistHistory()
    }

    /** 从 prefs 恢复多轮上下文（懒加载一次）。 */
    private fun loadHistory() {
        if (historyLoaded) return
        historyLoaded = true
        try {
            val raw = VoiceWakeService.prefs(ctx).getString(KEY_HISTORY, "") ?: return
            if (raw.isBlank()) return  // 空串不是合法 JSON（「新对话」清空后的状态），直接按无历史处理
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("user"); val a = o.optString("assistant")
                if (u.isNotBlank() && a.isNotBlank()) history.addLast(u to a)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "多轮上下文恢复失败", t)
        }
    }

    /** 多轮上下文写回 prefs（每次新增一轮后调用）。 */
    private fun persistHistory() {
        try {
            val arr = JSONArray()
            history.forEach { (u, a) -> arr.put(JSONObject().put("user", u).put("assistant", a)) }
            VoiceWakeService.prefs(ctx).edit().putString(KEY_HISTORY, arr.toString()).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "多轮上下文保存失败", t)
        }
    }

    // ─── Skill 优先拦截（触发词命中 → 强制 agent + 模板，跳过意图解析） ───

    /** 触发词匹配（B3/B4 加固）：否定/疑问过滤 + 子串最长优先，纯逻辑在 SkillTriggerMatch（JVM 单测直调）。 */
    private suspend fun matchSkillTrigger(command: String): com.pyassist.data.db.SkillEntity? = try {
        SkillTriggerMatch.pick(skillDao.getEnabled(), command)
    } catch (t: Throwable) {
        Log.w(TAG, "技能匹配失败", t)
        null
    }

    /** 命中 skill 后强制走 agent 路径：把模板+指令+工具白名单经 extras 传给内置助手的 force_agent 快捷通道。 */
    private suspend fun dispatchSkillAgent(skill: com.pyassist.data.db.SkillEntity, command: String, silent: Boolean) {
        try {
            val configJson = assistantConfig(silent)
            val memoryJson = JSONArray().apply { loadMemory().forEach { put(it) } }.toString()
            // 历史同样带（多轮上下文）
            val historyJson = JSONArray().apply {
                history.forEach { (u, a) -> put(JSONObject().put("user", u).put("assistant", a)) }
            }.toString()
            val logId = startAssistant(
                mapOf(
                    "trigger" to "voice",
                    "voice_command" to command,
                    "voice_history" to historyJson,
                    "voice_memory" to memoryJson,
                    "voice_config" to configJson,
                    // Skill 快捷通道：强制 agent + 模板 + 工具白名单
                    "force_agent" to "1",
                    "skill_name" to skill.name,
                    "skill_template" to skill.promptTemplate,
                    "skill_tools" to skill.allowedToolsJson
                )
            )
            collectActions(logId, ASSISTANT_TIMEOUT_MS)
            _lastReply.value?.takeIf { it.isNotBlank() }?.let { reply ->
                history.addLast(command to reply)
                while (history.size > HISTORY_LIMIT) history.removeFirst()
                persistHistory()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "技能任务分发失败", t)
            _lastResult.value = "技能任务分发失败：${t.message ?: t.javaClass.simpleName}"
        } finally {
            _busy.value = false
        }
    }

    /** 内置助手共享配置（llm 后端/TTS/静默等，从 voice_wake prefs 实时读）；dispatch（交互主通道）/dispatchSkillAgent/dispatchScriptFix 共用。 */
    private fun assistantConfig(silent: Boolean): String =
        VoiceWakeService.assistantConfigJson(ctx, silent, executionBus.runningScriptName.value ?: "")

    /** E5b：脚本试跑失败后的自动修复（一轮为限，prefs agent_autofix 开关，默认开）。
     *  走内置助手 force_agent 通道，工具白名单限 读/改/跑 三个；静默执行，结果由调用方（聊天页）复检呈现。 */
    suspend fun dispatchScriptFix(scriptId: Long, tracebackTail: String) {
        _busy.value = true
        try {
            val name = scriptRepository.getById(scriptId)?.name ?: "脚本$scriptId"
            val template = (
                "用户刚创建的脚本《%s》（id=%d）试运行失败了。请先 get_script 读代码，分析下面报错的根因，" +
                "update_script 修复；修完必须 run_script 验证通过才算完成。修不好就如实说明原因，不要瞎改乱试。\n报错尾部：\n%s"
                ).format(name, scriptId, tracebackTail)
            val logId = startAssistant(
                mapOf(
                    "trigger" to "voice",
                    "voice_command" to "自动修复脚本《%s》".format(name),
                    "voice_config" to assistantConfig(silent = true),
                    "force_agent" to "1",
                    "skill_name" to "脚本自动修复",
                    "skill_template" to template,
                    "skill_tools" to JSONArray().put("get_script").put("update_script").put("run_script").toString()
                )
            )
            collectActions(logId, ASSISTANT_TIMEOUT_MS)
            Log.i(TAG, "脚本自动修复完成：$name")
        } catch (t: Throwable) {
            Log.e(TAG, "脚本自动修复任务失败", t)
            _lastResult.value = "自动修复失败：${t.message ?: t.javaClass.simpleName}"
        } finally {
            _busy.value = false
        }
    }

    // ─── P1 长期记忆（prefs 持久化，注入 LLM prompt；remember/forget 动作落这里） ───

    /** 读全部记忆条目。 */
    fun loadMemory(): List<String> = try {
        val raw = VoiceWakeService.prefs(ctx).getString(KEY_MEMORY, "") ?: ""
        if (raw.isEmpty()) emptyList()
        else JSONArray(raw).let { arr -> (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() } }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun saveMemory(list: List<String>) {
        VoiceWakeService.prefs(ctx).edit().putString(KEY_MEMORY, JSONArray(list).toString()).apply()
    }

    /** 加一条记忆（去重 + 上限 50 条，满则丢最旧）。 */
    private fun addMemory(fact: String) {
        val list = loadMemory().toMutableList()
        if (fact in list) return
        list.add(fact)
        while (list.size > MEMORY_LIMIT) list.removeAt(0)
        saveMemory(list)
    }

    /** 按关键词删记忆（包含即删）；返回删除条数。 */
    private fun removeMemory(keyword: String): Int {
        val list = loadMemory()
        val kept = list.filter { !it.contains(keyword) }
        if (kept.size != list.size) saveMemory(kept)
        return list.size - kept.size
    }

    /** 清空全部记忆（设置页「清空记忆」共用）。 */
    fun clearMemory() = saveMemory(emptyList())

    private suspend fun dispatchInternal(command: String, silent: Boolean = false) {
        _busy.value = true
        // StateFlow conflation 防护：本地匹配等瞬时路径里 busy 的 true→false 脉冲在同一调用栈完成，
        // 主线程 collector 只能看到最终值 false（与初始值相同不发射），busy 回落事件整体丢失，
        // 聊天页任务气泡永远卡在 running。yield 让 collector 先观察到 true，后续 false 才构成变化。
        kotlinx.coroutines.yield()
        _silentMode.value = silent
        _lastResult.value = "解析中：$command"
        _lastReply.value = null
        _streamText.value = null
        _stage.value = null
        pendingInstallJob = null
        _lastCreatedScriptId.value = null
        loadHistory()

        // Skill 优先拦截（B4：前移到本地快速意图之前——用户显式建的技能优先级高于内置快速意图；
        // 触发词恰好等于本地词（电量/几点/停止…）的技能因此改变既有行为，有意为之、测试钉死）。
        // 触发词命中 → 强制 agent 路径 + 该 skill 的指令模板与工具白名单，
        // 跳过意图解析的自由路由（否则 LLM 可能把触发词路由到跑脚本/闲聊，skill 永远不生效）；
        // 否定/疑问句在 SkillTriggerMatch 内整单过滤（B3：「我不要打卡了」不命中「打卡」技能）
        val skillHit = matchSkillTrigger(command)
        if (skillHit != null) {
            Log.i(TAG, "技能命中：${skillHit.name}（触发词「${skillHit.triggerPhrase}」）")
            // S4b 自主账本：触发词命中计数（定时 fire 与 agent 语义命中各有埋点，互不重复）
            skillDao.recordUse(skillHit.id, System.currentTimeMillis())
            _stage.value = "使用技能：${skillHit.name}"
            dispatchSkillAgent(skillHit, command, silent)
            return
        }

        // 本地快速匹配简单指令（跳过 LLM，零延迟）
        val localResult = matchLocalIntent(command)
        if (localResult != null) {
            _lastReply.value = localResult
            _lastResult.value = "执行完成"
            _busy.value = false
            return
        }

        try {
            // 使用缓存的脚本/工作流列表
            val (scriptsJson, workflowsJson) = getCachedScriptsWorkflows()
            // 多轮上下文（最近几轮 user/assistant 对）
            val historyJson = JSONArray().apply {
                history.forEach { (u, a) ->
                    put(JSONObject().put("user", u).put("assistant", a))
                }
            }.toString()
            // 统一构建器（assistantConfig → VoiceWakeService.assistantConfigJson）：历史内联版漏了
            // openai_vision_model，视觉工具会回落 openai_model——配置单点收敛，交互通道与无头通道不再漂移
            val configJson = assistantConfig(silent)
            // P1：长期记忆注入（prompt 参考）
            val memoryJson = JSONArray().apply { loadMemory().forEach { put(it) } }.toString()
            // 人格卡注入：当前人格随 extras 进内置助手（assistant.py 透传 agent.run 的 system prompt 人格块；
            // greeting 供新会话首条 assistant 消息用）。dispatcher 只服务聊天/语音交互入口，
            // 无头任务（定时/反思/MCP 等）不走这里，天然不携带人格。
            val persona = com.pyassist.data.PersonaStore.current(ctx)
            val logId = startAssistant(
                mapOf(
                    "trigger" to "voice",
                    "voice_command" to command,
                    "voice_scripts" to scriptsJson,
                    "voice_workflows" to workflowsJson,
                    "voice_history" to historyJson,
                    "voice_memory" to memoryJson,
                    "voice_config" to configJson,
                    "persona_name" to persona.name,
                    "persona_prompt" to persona.personality,
                    "persona_greeting" to persona.greeting
                )
            )
            collectActions(logId, ASSISTANT_TIMEOUT_MS)
            // 有回复的指令记入多轮上下文（供「再来一遍」「停掉它」类指代），并落盘持久化
            _lastReply.value?.takeIf { it.isNotBlank() }?.let { reply ->
                history.addLast(command to reply)
                while (history.size > HISTORY_LIMIT) history.removeFirst()
                persistHistory()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "指令分发失败", t)
            _lastResult.value = "分发失败：${t.message ?: t.javaClass.simpleName}"
        } finally {
            _busy.value = false
        }
    }

    /** 收集该次执行的输出，逐行扫描动作行，直到执行终态（或本地超时兜底）。 */
    private suspend fun collectActions(logId: Long, timeoutMs: Long = ACTION_COLLECT_TIMEOUT_MS) {
        val buffer = StringBuilder()
        val collector = scope.launch {
            executionBus.outputEvents.collect { ev ->
                if (ev.logId != logId) return@collect
                buffer.append(ev.text)
                while (true) {
                    val idx = buffer.indexOf('\n')
                    if (idx < 0) break
                    val line = buffer.substring(0, idx)
                    buffer.delete(0, idx + 1)
                    handleActionLine(line, logId)
                }
            }
        }
        // R5 终态竞态兜底：statusEvents 是无 replay 热 SharedFlow——终态事件若先于本订阅发出，
        // first{logId} 会挂到本地超时兜底（聊天链路实测可干等 30 分钟）。先查 runLogDao 当前状态：
        // 该 logId 已是终态则跳过事件等待，直接走终态路径。残余窄竞态（查库与订阅之间到达的终态）
        // 仍由 30min 超时兜底，概率极低；给热流加 replay 属协议层改动，不在本批范围。
        val knownStatus = runLogDao.getById(logId)?.status
        val terminalStatus = if (knownStatus != null && knownStatus != LogRepository.STATUS_RUNNING) {
            knownStatus
        } else withTimeoutOrNull(timeoutMs) {
            executionBus.statusEvents.first { it.logId == logId }.status
        }
        // install_package 动作异步于助手脚本结束：先等安装收尾，busy 才回落——
        // 否则「已安装 X / 安装失败」到达时聊天页已定稿（结果条丢失）、悬浮条也已收起
        pendingInstallJob?.join()
        collector.cancel()
        // 动作行已把 lastResult 写成具体结果；仍停在「解析中」说明无动作（纯问答/闲聊），按终态如实标记
        // （此前一律「执行完成」，助手内部异常被误报成功，聊天页还会把这条过滤掉 → 静默消失）
        if (_lastResult.value?.startsWith("解析中") == true) {
            _lastResult.value = if (terminalStatus == LogRepository.STATUS_FAILED)
                "执行失败（可查看日志）" else "执行完成"
        }
    }

    /** 解析一行输出：回复行（[VOICE_SAY]）更新 lastReply；流式行/阶段行更新对应状态；动作行（[VOICE_ACTION]）执行主进程动作。
     * 全部用行首匹配（startsWith）防注入：助手日志会原样打印用户指令文本，indexOf 会把指令里的
     * 「[VOICE_ACTION]…」子串误判为动作。
     * expectedLogId：本次收集任务的 logId（A1 归属二道防线，__PA__ 事件带 log 字段时按它过滤）；
     * 0 = 不做归属检查（本地生成的动作行，如确认门裁决重放）。 */
    /** P3 结构化事件处理：JSON 替代文本行前缀，无转义/反转义链。 */
    private fun handleStructuredEvent(json: String, expectedLogId: Long = 0L) {
        val obj = try { org.json.JSONObject(json) } catch (_: Exception) { return }
        // A1：并发 internal: 任务事件分流——发射端在任务上下文中给事件附 log 字段，
        // 只消费本任务的事件（归属路由的二道防线；无 log 字段的旧发射端放行）
        if (!com.pyassist.engine.TaskAttribution.eventMatchesLog(obj, expectedLogId)) return
        when (obj.optString("type")) {
            "say" -> { _lastReply.value = obj.optString("content"); _streamText.value = null }
            "stream" -> _streamText.value = obj.optString("content")
            "stage" -> _stage.value = obj.optString("name")
            "step" -> _stepEvents.tryEmit(obj)  // P4 思维链事件（tool/thought/plan/tool_done），聊天页专属
            "action" -> handleActionObj(obj)
        }
    }

    private fun handleActionLine(line: String, expectedLogId: Long = 0L) {
        // P3 结构化事件：__PA__ + JSON（替代旧文本行前缀；旧前缀兼容保留）
        if (line.startsWith("__PA__")) {
            handleStructuredEvent(line.substring("__PA__".length), expectedLogId)
            return
        }
        if (line.startsWith(SAY_PREFIX)) {
            _lastReply.value = decodeEscapes(line.substring(SAY_PREFIX.length).trim())
            return
        }
        if (line.startsWith(STREAM_PREFIX)) {
            _streamText.value = decodeEscapes(line.substring(STREAM_PREFIX.length).trim())
            return
        }
        if (line.startsWith(STAGE_PREFIX)) {
            _stage.value = line.substring(STAGE_PREFIX.length).trim()
            return
        }
        if (!line.startsWith(ACTION_PREFIX)) return
        val obj = try {
            JSONObject(line.substring(ACTION_PREFIX.length))
        } catch (t: Throwable) {
            Log.w(TAG, "动作行 JSON 解析失败: $line", t)
            return
        }
        handleActionObj(obj)
    }

    /** 动作行分发（旧 ACTION_PREFIX 与新 __PA__ 结构化事件共用）。 */
    private fun handleActionObj(obj: org.json.JSONObject) {
        when (obj.optString("action")) {
            "run_script" -> {
                val scriptId = obj.optLong("script_id", -1L)
                if (scriptId <= 0) return
                val params = flattenParams(obj.optJSONObject("parameters"))
                scope.launch {
                    val script = scriptRepository.getById(scriptId)
                    if (script != null) {
                        // LLM 提取的指令参数并入 extras（脚本用 intent_extra() 读取，如 duration=25）
                        executionBus.startExecution(scriptId, TRIGGER_TYPE, mapOf("trigger" to "voice") + params)
                        _lastResult.value = "已启动脚本：${script.name}"
                    } else {
                        _lastResult.value = "脚本不存在（id=$scriptId）"
                    }
                }
            }
            "run_workflow" -> {
                val workflowId = obj.optLong("workflow_id", -1L)
                if (workflowId <= 0) return
                val params = flattenParams(obj.optJSONObject("parameters"))
                scope.launch {
                    val wf = workflowRepository.getById(workflowId)
                    if (wf != null) {
                        workflowRunner.run(workflowId, TRIGGER_TYPE, params)
                        _lastResult.value = "已启动工作流：${wf.name}"
                    } else {
                        _lastResult.value = "工作流不存在（id=$workflowId）"
                    }
                }
            }
            // 停止 = 逐个任务级取消（含助手自身的播报任务），符合「别说了/别做了」语义
            "stop" -> {
                executionBus.stopAllRunning()
                _lastResult.value = "已停止全部运行"
            }
            // P0 确认门：存起来等用户下一句「确认/取消」，不直接执行
            "confirm_run" -> {
                pendingConfirm = PendingConfirm(obj, System.currentTimeMillis())
                val targetName = obj.optString("script_name").ifEmpty { obj.optString("workflow_name") }
                _pendingConfirmName.value = targetName  // 聊天页内联确认卡片
                Log.i(TAG, "进入待确认：$targetName")
                _lastResult.value = "待确认：$targetName"
            }
            // P1 长期记忆：记住/忘掉
            "remember" -> {
                val fact = obj.optString("fact").trim()
                if (fact.isNotEmpty()) {
                    addMemory(fact)
                    _lastResult.value = "已记住"
                }
            }
            "forget" -> {
                val fact = obj.optString("fact").trim()
                when {
                    fact == "all" -> {
                        clearMemory()
                        _lastResult.value = "记忆已清空"
                    }
                    fact.isNotEmpty() -> {
                        val n = removeMemory(fact)
                        _lastResult.value = if (n > 0) "已忘掉 $n 条相关记忆" else "没有相关记忆"
                    }
                }
            }
            // Step 19 语音编程：LLM 生成的脚本落库，可选挂 SCHEDULE/EVENT/NOTIFICATION 触发器
            "create_script" -> {
                val name = obj.optString("name").trim()
                val code = obj.optString("code")
                val description = obj.optString("description").trim()
                if (name.isEmpty() || code.isBlank()) {
                    _lastResult.value = "语音编程失败：模型输出缺 name/code"
                    return
                }
                val trigger = obj.optJSONObject("trigger")
                val triggerType = trigger?.optString("type")?.trim().orEmpty()
                val cron = trigger?.optString("cron")?.trim().orEmpty()
                scope.launch {
                    // 重名自动加序号后缀，避免覆盖已有脚本
                    val existing = scriptRepository.observeAll().first().map { it.name }.toSet()
                    var finalName = name
                    var seq = 2
                    while (finalName in existing) finalName = "$name(${seq++})"
                    val newId = scriptRepository.create(finalName, code)
                    _lastCreatedScriptId.value = newId  // P2：聊天页「试运行」按钮数据源
                    if (description.isNotEmpty()) {
                        val ep = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
                        ep.scriptDao().getById(newId)?.let { ep.scriptDao().update(it.copy(description = description)) }
                    }
                    val ep = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
                    var msg = "已创建脚本：$finalName"
                    when (triggerType) {
                        "cron" -> if (cron.isNotEmpty()) {
                            val entity = com.pyassist.data.db.TriggerEntity(
                                scriptId = newId,
                                type = com.pyassist.trigger.TriggerManager.TYPE_SCHEDULE,
                                configJson = com.pyassist.trigger.schedule.ScheduleConfig(cron = cron).toJson(),
                                createdAt = System.currentTimeMillis()
                            )
                            val triggerId = ep.triggerDao().insert(entity)
                            // 排程 + 回写 nextRunAt（cron 非法时 apply 内部清 0，不炸）
                            com.pyassist.trigger.schedule.ScheduleCoordinator.apply(
                                ctx, entity.copy(id = triggerId), ep.nextRunCalculator()
                            )
                            msg += "，定时 $cron"
                        }
                        // 事件触发（语音自动化）：事件名校验过白名单才落库，防模型幻觉事件
                        "event" -> {
                            val event = trigger?.optString("event")?.trim().orEmpty()
                            if (event.isNotEmpty() && EventConfig.ALL.any { it.first == event }) {
                                val cfg = EventConfig(
                                    event = event,
                                    ssid = trigger.optString("ssid").trim()
                                )
                                ep.triggerDao().insert(
                                    com.pyassist.data.db.TriggerEntity(
                                        scriptId = newId,
                                        type = com.pyassist.trigger.TriggerManager.TYPE_EVENT,
                                        configJson = cfg.toJson(),
                                        createdAt = System.currentTimeMillis()
                                    )
                                )
                                msg += "，事件「${EventConfig.labelOf(event)}」"
                            } else if (event.isNotEmpty()) {
                                msg += "（事件 $event 不在支持列表，未挂触发器）"
                            }
                        }
                        // 通知监听触发（语音自动化）：packages/keyword 契约见 NotifyConfig
                        "notification" -> {
                            val pkgs = trigger?.optJSONArray("packages")?.let { arr ->
                                (0 until arr.length()).mapNotNull { arr.optString(it).trim().ifEmpty { null } }
                            } ?: emptyList()
                            val keyword = trigger?.optString("keyword")?.trim().orEmpty()
                            ep.triggerDao().insert(
                                com.pyassist.data.db.TriggerEntity(
                                    scriptId = newId,
                                    type = com.pyassist.trigger.TriggerManager.TYPE_NOTIFICATION,
                                    configJson = NotifyConfig(
                                        packages = pkgs,
                                        keyword = keyword.ifEmpty { null }
                                    ).toJson(),
                                    createdAt = System.currentTimeMillis()
                                )
                            )
                            msg += "，通知监听"
                        }
                    }
                    // 脚本清单变了，作废 10s 缓存，避免「刚建完就说运行它」找不到
                    cacheTimestamp = 0L
                    Log.i(TAG, "语音编程落地：$msg（id=$newId）")
                    _lastResult.value = msg
                }
            }
            // 语音安装包：经 ExecutionBus 发送到 :py 进程执行 pip install
            "install_package" -> {
                val packageName = obj.optString("package").trim()
                if (packageName.isEmpty()) {
                    _lastResult.value = "安装失败：未指定包名"
                    return
                }
                pendingInstallJob = scope.launch {
                    _lastResult.value = "正在安装 $packageName..."
                    try {
                        // 带超时兜底：PIP_RESULT 丢失时协程不挂死（进程断开兜底仍生效）
                        val result = withTimeoutOrNull(PIP_TIMEOUT_MS) {
                            executionBus.installPackage(packageName)
                        }
                        val msg = when {
                            result == null -> "安装超时：$packageName"
                            result.ok -> "已安装 $packageName"
                            else -> "安装失败：${result.message}"
                        }
                        // 更新 lastReply 让 UI 显示结果（不仅仅是 STATUS 气泡）
                        _lastReply.value = msg
                        _lastResult.value = msg
                    } catch (e: Exception) {
                        val msg = "安装异常：${e.message}"
                        _lastReply.value = msg
                        _lastResult.value = msg
                    }
                }
            }
            // 语音创建节点：LLM 生成的节点脚本注册到 NodeRepository
            "create_node" -> {
                val name = obj.optString("name").trim()
                val code = obj.optString("code")
                val description = obj.optString("description").trim()
                val category = obj.optString("category").trim().ifEmpty { "通用" }
                val nodeType = obj.optString("node_type").trim().ifEmpty { "action" }
                val manifest = obj.optJSONObject("manifest")
                if (name.isEmpty() || code.isBlank()) {
                    _lastResult.value = "创建节点失败：模型输出缺 name/code"
                    return
                }
                scope.launch {
                    try {
                        val ep = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
                        val nodeRepo = ep.nodeRepository()
                        // 重名自动加序号后缀
                        val existing = nodeRepo.observeAll().first().map { it.name }.toSet()
                        var finalName = name
                        var seq = 2
                        while (finalName in existing) finalName = "$name(${seq++})"
                        val manifestJson = manifest?.toString() ?: "{}"
                        val nodeId = nodeRepo.register(
                            name = finalName,
                            category = category,
                            description = description,
                            nodeType = nodeType,
                            scriptContent = code,
                            manifestJson = manifestJson,
                            isBuiltIn = false
                        )
                        val msg = "已创建节点：$finalName（id=$nodeId）"
                        Log.i(TAG, "语音创建节点落地：$msg")
                        _lastResult.value = msg
                    } catch (e: Exception) {
                        Log.e(TAG, "创建节点异常", e)
                        _lastResult.value = "创建节点失败：${e.message}"
                    }
                }
            }
            // AI 写面板：panel.json 落 <工作区>/panels/<面板名>/（P2 起），引用脚本入库（文件夹=面板名）并重写为 @uuid 引用
            "create_panel" -> {
                val panelName = obj.optString("name").trim()
                val sectionsArr = obj.optJSONArray("sections")
                val scriptsArr = obj.optJSONArray("scripts")
                if (panelName.isEmpty() || sectionsArr == null || sectionsArr.length() == 0) {
                    _lastResult.value = "创建面板失败：模型输出缺 name/sections"
                    return
                }
                scope.launch {
                    val createdIds = mutableListOf<Long>()
                    try {
                        val ep = EntryPointAccessors.fromApplication(ctx.applicationContext, AppEntryPoint::class.java)
                        // 面板目录先定（去重+消毒），脚本 folder 与最终目录名一致（此前 folder 写原名、目录写 (2)，错位）
                        val safePanelName = panelName.replace(Regex("""[/\\]"""), "_").replace("..", "_")
                        val panelsRoot = com.pyassist.ui.panel.PanelDirs.root(ctx)
                        var dir = java.io.File(panelsRoot, safePanelName)
                        var dirSeq = 2
                        while (dir.exists()) {
                            dir = java.io.File(panelsRoot, "$safePanelName(${dirSeq++})")
                        }
                        // 1) 新脚本入库；名字 → @uuid 映射。名字撞库时新代码加序号另存（静默复用会绑到逻辑不同的旧脚本）
                        val existing = scriptRepository.observeAll().first().associate { it.name to it.uuid }
                        val nameToRef = HashMap<String, String>()
                        var created = 0
                        if (scriptsArr != null) {
                            for (i in 0 until scriptsArr.length()) {
                                val s = scriptsArr.optJSONObject(i) ?: continue
                                val sName = s.optString("name").trim()
                                val sCode = s.optString("code")
                                if (sName.isEmpty() || sCode.isBlank() || nameToRef.containsKey(sName)) continue
                                var finalName = sName
                                if (existing.containsKey(sName)) {
                                    var seq = 2
                                    finalName = "$sName(${seq++})"
                                    while (existing.containsKey(finalName)) finalName = "$sName(${seq++})"
                                }
                                val newId = scriptRepository.create(finalName, sCode)
                                createdIds.add(newId)
                                val desc = s.optString("description").trim()
                                ep.scriptDao().getById(newId)?.let {
                                    if (desc.isNotEmpty()) ep.scriptDao().update(it.copy(description = desc))
                                    ep.scriptDao().setFolder(newId, dir.name)
                                    nameToRef[sName] = "@${it.uuid}"
                                }
                                created++
                            }
                        }
                        // 2) 重写卡片引用：脚本名 → @uuid（新脚本优先，其次库内同名，未解析保留原文待渲染层标红）
                        fun resolveRef(ref: String): String = when {
                            ref.startsWith("@") -> ref
                            nameToRef[ref] != null -> nameToRef[ref]!!
                            existing[ref] != null -> "@${existing[ref]}"
                            else -> ref
                        }
                        // 组合卡原语树递归重写（此前不walk tree：AI 生成的 composite 卡脚本名不重写为 @uuid，
                        // 运行时按本地文件名解析必炸「脚本不存在」）
                        fun rewriteTreeNode(n: JSONObject) {
                            if (n.has("script")) n.put("script", resolveRef(n.optString("script")))
                            n.optJSONArray("children")?.let { arr ->
                                for (j in 0 until arr.length()) arr.optJSONObject(j)?.let(::rewriteTreeNode)
                            }
                            n.optJSONArray("actions")?.let { arr ->
                                for (j in 0 until arr.length()) arr.optJSONObject(j)?.let { a ->
                                    if (a.has("script")) a.put("script", resolveRef(a.optString("script")))
                                }
                            }
                        }
                        fun rewriteCard(c: JSONObject) {
                            if (c.has("script")) c.put("script", resolveRef(c.optString("script")))
                            if (c.has("stateScript")) c.put("stateScript", resolveRef(c.optString("stateScript")))
                            c.optJSONArray("tree")?.let { arr ->
                                for (j in 0 until arr.length()) arr.optJSONObject(j)?.let(::rewriteTreeNode)
                            }
                            c.optJSONArray("steps")?.let { arr ->
                                for (j in 0 until arr.length()) arr.optJSONObject(j)?.let { st ->
                                    if (st.has("script")) st.put("script", resolveRef(st.optString("script")))
                                }
                            }
                            c.optJSONArray("actions")?.let { arr ->
                                for (j in 0 until arr.length()) arr.optJSONObject(j)?.let { a ->
                                    if (a.has("script")) a.put("script", resolveRef(a.optString("script")))
                                }
                            }
                            c.optJSONObject("tap")?.let { t ->
                                if (t.has("script")) t.put("script", resolveRef(t.optString("script")))
                            }
                        }
                        for (i in 0 until sectionsArr.length()) {
                            val cards = sectionsArr.optJSONObject(i)?.optJSONArray("cards") ?: continue
                            for (j in 0 until cards.length()) cards.optJSONObject(j)?.let(::rewriteCard)
                        }
                        // 3) 写 panel.json（tmp+rename 原子写，坏卡留给渲染层标红；dir 已在脚本入库前去重定名）
                        dir.mkdirs()
                        val rootObj = JSONObject()
                            .put("name", dir.name)
                            .put("icon", obj.optString("icon").trim().ifEmpty { "home" })
                            .put("columns", obj.optInt("columns", 2).coerceIn(0, 3))
                            .put("sections", sectionsArr)
                        val panelFile = java.io.File(dir, "panel.json")
                        val tmpFile = java.io.File(dir, "panel.json.tmp")
                        tmpFile.writeText(rootObj.toString())
                        if (!tmpFile.renameTo(panelFile)) panelFile.writeText(rootObj.toString())
                        // 4) 过一遍渲染层同款解析，统计坏卡数（不阻塞，坏卡在面板里标红）
                        val loaded = com.pyassist.ui.panel.PanelStore.load(panelFile)
                        val cardCount = loaded.sections.sumOf { it.cards.size }
                        val badCards = loaded.sections.sumOf { sec -> sec.cards.count { it.card == null } }
                        com.pyassist.trigger.manual.PanelListWidgetProvider.notifyDataChanged(ctx)
                        cacheTimestamp = 0L  // 脚本库变了，作废清单缓存
                        var msg = "已创建面板：${dir.name}（$cardCount 张卡片"
                        if (created > 0) msg += "，新建 $created 个脚本"
                        msg += "）"
                        if (badCards > 0) msg += "；$badCards 张卡未通过校验，面板里标红"
                        Log.i(TAG, "AI 面板落地：$msg → ${panelFile.absolutePath}")
                        _lastResult.value = msg
                    } catch (e: Exception) {
                        // 事务性：半路失败回滚本次新建的库脚本，不留孤儿（folder=面板名 的壳）
                        createdIds.forEach { runCatching { scriptRepository.delete(it) } }
                        Log.e(TAG, "创建面板异常", e)
                        _lastResult.value = "创建面板失败：${e.message}"
                    }
                }
            }
        }
    }

    /** 行协议内容解码（Python 侧 _enc 的对称操作）：\\n → 换行、\\\\ → 反斜杠；保留 Markdown 多行结构。 */
    private fun decodeEscapes(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2; continue }
                    '\\' -> { sb.append('\\'); i += 2; continue }
                }
            }
            sb.append(s[i]); i++
        }
        return sb.toString()
    }

    /** LLM parameters 对象摊平为 String Map（extras 契约是全字符串；嵌套对象 JSON 化；null 跳过不透传）。 */
    private fun flattenParams(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        obj.keys().forEach { k ->
            val v = obj.opt(k)
            if (v == null || v === JSONObject.NULL) return@forEach
            out[k] = when (v) {
                is String -> v
                is JSONObject, is JSONArray -> v.toString()
                else -> v.toString()
            }
        }
        return out
    }

    /**
     * 本地快速匹配简单指令（跳过 LLM，零延迟）。
     * 匹配成功返回回复文本，null 表示需要走 LLM。
     */
    private fun matchLocalIntent(command: String): String? {
        val cmd = command.trim().lowercase()

        // 停止指令（B1 扩充常见说法：「停掉它/别跑了」本地快速停止，不绕道 agent）
        if (cmd in LOCAL_STOP_WORDS) {
            executionBus.stopAllRunning()
            return "好的，已停止"
        }

        // 状态查询
        if (cmd in listOf("电量", "电量多少", "现在电量", "battery")) {
            val battery = ctx.getSystemService(android.content.Context.BATTERY_SERVICE)
                as android.os.BatteryManager
            val level = battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            // 异常设备/模拟器上可能返回 Int.MIN_VALUE（未报告），不能直接播报
            return if (level in 0..100) "当前电量 $level%" else "电量读不到，系统未报告"
        }

        if (cmd in listOf("几点", "几点了", "现在几点", "什么时间", "time")) {
            val sdf = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            return "现在 ${sdf.format(java.util.Date())}"
        }

        if (cmd in listOf("今天", "今天几号", "日期", "date")) {
            val sdf = java.text.SimpleDateFormat("yyyy年MM月dd日", java.util.Locale.getDefault())
            return "今天是 ${sdf.format(java.util.Date())}"
        }

        return null  // 需要走 LLM
    }

    /** 启动内置语音助手（App 本体能力，非用户脚本）：经 runner.run_internal 直接执行 pyext.assistant 模块。
     *  scriptId 用保留值 INTERNAL_ASSISTANT_ID（-1）建运行日志，脚本路径用 "internal:assistant" 哨兵，
     *  PythonExecutor 据此走内置通道（无文件、无仓库实体、不出现在脚本列表）。 */
    private suspend fun startAssistant(extras: Map<String, String>): Long {
        cleanupLegacyAssistantScript()
        // 不限思考轮次（用户决策）：执行超时从默认 5 分钟放宽到 30 分钟——仍是失控保护，非功能上限
        return executionBus.startExecutionWithPath(
            INTERNAL_ASSISTANT_ID, "internal:assistant", "语音助手", TRIGGER_TYPE, extras,
            timeoutMs = ASSISTANT_TIMEOUT_MS
        )
    }

    /** 一次性清理旧版「语音助手（内置）」脚本实体（历史版本从 assets 复制成用户脚本的方案已废弃；
     *  幂等，失败下次再试）。E1 豁免：仍被任何触发器引用的脚本不删——删脚本会级联删触发器
     *  （存量技能定时触发器曾挂它当宿主，被静默连带删除）；技能触发器迁移 scriptId=0 哨兵
     *  （PyAssistApp 冷启动，幂等）摘完引用后这里才放行，引用未清则留待下次重试。 */
    private suspend fun cleanupLegacyAssistantScript() {
        if (legacyAssistantCleaned) return
        try {
            val legacy = scriptRepository.observeAll().first()
                .firstOrNull { it.name == ASSISTANT_SCRIPT_NAME }
            if (legacy == null) {
                legacyAssistantCleaned = true
                return
            }
            if (triggerDao.observeAll().first().any { it.targetType == "SCRIPT" && it.scriptId == legacy.id }) {
                Log.i(TAG, "旧版内置助手脚本仍被触发器引用，暂缓清理（id=${legacy.id}，待技能触发器哨兵迁移）")
                return
            }
            scriptRepository.delete(legacy.id)
            Log.i(TAG, "已清理旧版内置助手脚本实体（id=${legacy.id}）")
            legacyAssistantCleaned = true
        } catch (t: Throwable) {
            Log.w(TAG, "清理旧版内置助手脚本失败（下次再试）", t)
        }
    }

    /** 获取脚本/工作流列表 JSON（带 10 秒缓存，避免每次 dispatch 都查数据库）。 */
    private suspend fun getCachedScriptsWorkflows(): Pair<String, String> {
        val now = System.currentTimeMillis()
        if (cachedScripts != null && cachedWorkflows != null && now - cacheTimestamp < CACHE_TTL_MS) {
            return cachedScripts!! to cachedWorkflows!!
        }
        cleanupLegacyAssistantScript()  // 过渡期兜底：旧实体清理后才会从候选列表消失
        val scripts = scriptRepository.observeAll().first()
        val scriptsJson = JSONArray().apply {
            scripts.forEach { s ->
                put(JSONObject().put("id", s.id).put("name", s.name).apply {
                    // 参数声明（ScriptParamExtractor 现扫源码）：LLM 意图提取参数的依据；无参脚本不带
                    val params = runCatching {
                        com.pyassist.data.ScriptParamExtractor.extract(scriptRepository.readContent(s.id))
                    }.getOrDefault(emptyList())
                    if (params.isNotEmpty()) {
                        put("params", JSONArray().also { pa -> params.forEach { pa.put(it.toJson()) } })
                    }
                })
            }
        }.toString()
        val workflowsJson = JSONArray().apply {
            workflowRepository.observeAll().first().forEach { w ->
                put(JSONObject().put("id", w.id).put("name", w.name))
            }
        }.toString()
        cachedScripts = scriptsJson
        cachedWorkflows = workflowsJson
        cacheTimestamp = now
        return scriptsJson to workflowsJson
    }

    companion object {
        private const val TAG = "VoiceCmdDispatcher"

        /** 内置语音助手的保留日志 id（非脚本仓库主键；LogViewModel 据此显示「语音助手」）。 */
        const val INTERNAL_ASSISTANT_ID = -1L

        /** E5b：脚本试跑失败自动修复开关（prefs 键，默认开）。 */
        const val KEY_AUTO_FIX = "agent_autofix"

        /** 内置助手脚本显示名（重名判断按名字；想升级脚本内容，删掉它下次自动重建）。 */
        const val ASSISTANT_SCRIPT_NAME = "语音助手（内置）"

        /** 助手脚本输出里的动作行前缀（Python 侧契约，改动需同步 assets/voice/voice_assistant.py）。 */
        const val ACTION_PREFIX = "[VOICE_ACTION]"

        /** 助手脚本输出里的回复文本行前缀（悬浮条展示用，同行契约）。 */
        const val SAY_PREFIX = "[VOICE_SAY]"

        /** 流式回复行前缀（Step 22，Python 侧契约，改动需同步 assets/voice/voice_assistant.py）。 */
        const val STREAM_PREFIX = "[VOICE_STREAM]"

        /** 阶段行前缀（Step 22，同上契约）。 */
        const val STAGE_PREFIX = "[VOICE_STAGE]"

        /** run_logs.trigger_type 取值。 */
        const val TRIGGER_TYPE = "VOICE"

        /** 多轮上下文最大轮数。 */
        private const val HISTORY_LIMIT = 5

        /** 多轮上下文持久化 prefs 键（voice_wake）。 */
        private const val KEY_HISTORY = "history_json"

        private const val ACTION_COLLECT_TIMEOUT_MS = 6 * 60 * 1000L
        // 内置助手不限思考轮次：执行/收集窗口放宽到 30 分钟（失控保护，非功能上限）
        private const val ASSISTANT_TIMEOUT_MS = 30 * 60 * 1000L

        /** pip 安装等待上限（与动作收集同量级；超时后进程断开兜底仍负责清理）。 */
        private const val PIP_TIMEOUT_MS = 6 * 60 * 1000L

        /** 确认门有效期（毫秒）——用户可能被别的事岔开，120s 内说「确认/取消」都有效（聊天页卡片 TTL 文案也读它）。 */
        const val CONFIRM_TTL_MS = 120_000L

        /** 确认/取消词表（确认门裁决用；本地匹配不走 LLM）。 */
        private val CONFIRM_WORDS = listOf("确认", "是", "好", "好的", "嗯", "对", "执行", "没错", "可以")
        private val CANCEL_WORDS = listOf("取消", "算了", "不", "不用", "别", "否")

        /** 本地快速停止词表（整词匹配，cmd 已 lowercase；B1 扩充常见说法——「停掉它/别跑了」不绕道 agent）。 */
        val LOCAL_STOP_WORDS = listOf(
            "停止", "停", "停掉", "停下", "停一下",
            "别说了", "别做了", "别跑了", "别干了", "闭嘴",
            "停止任务", "取消任务", "stop"
        )

        /** 长期记忆 prefs 键（voice_wake），JSON 字符串数组。 */
        const val KEY_MEMORY = "memory_json"

        /** 记忆条数上限。 */
        private const val MEMORY_LIMIT = 50
    }
}
