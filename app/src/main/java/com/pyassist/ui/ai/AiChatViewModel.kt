package com.pyassist.ui.ai

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.LogRepository
import com.pyassist.data.OpenAiProfileStore
import com.pyassist.data.Persona
import com.pyassist.data.PersonaStore
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.voice.VoiceCommandDispatcher
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject

/** 消息角色。 */
enum class ChatRole { USER, ASSISTANT }

/** 消息种类：NORMAL=指令问答（可重新生成）；TRY_RUN=试运行结果（无源指令可重放，不出 retry 按钮）。 */
enum class ChatMsgKind { NORMAL, TRY_RUN }

/** 任务步骤状态（失败独立于消息级 error：思维链工具条目可单独标红）。 */
enum class ChatStepStatus { RUNNING, DONE, FAILED }

/** 思维链条目种类：STATUS=旧版阶段行（兼容历史数据）；THINK=思考；PLAN=计划；TOOL=工具调用。 */
enum class ChatStepKind { STATUS, THINK, PLAN, TOOL }

/**
 * 思维链中的一步。P4 起由 __PA__ {"type":"step"} 结构化事件驱动（tool/thought/plan/tool_done），
 * 旧数据只有 label+done（kind=STATUS 渲染为普通行）。
 */
data class ChatStep(
    val label: String,
    val status: ChatStepStatus = ChatStepStatus.RUNNING,
    val kind: ChatStepKind = ChatStepKind.STATUS,
    /** 补充内容：TOOL=结果摘要（一行）；PLAN=渲染好的计划行（\n 分隔）。 */
    val detail: String = "",
    /** tool/tool_done 事件配对 id（0=无配对）。 */
    val toolId: Int = 0,
    /** TOOL 步的工具名（agent.py tool 事件 name 字段；旧数据缺字段=空串，卡片按族归类/挂操作用）。 */
    val toolName: String = ""
)

/** 一条聊天消息（不可变模型，ViewModel 以 copy 整体替换更新，UI 无内部状态）。 */
data class ChatMessage(
    val id: Long,
    val role: ChatRole,
    val text: String = "",
    val steps: List<ChatStep> = emptyList(),
    /** 动作结果摘要（如「已启动脚本：X」），null = 纯问答无动作。 */
    val result: String? = null,
    /** true = 链路仍在进行（步骤未完成 / 文本在流式增长）。 */
    val running: Boolean = false,
    /** true = 链路出现失败类结果（结果条/标红用）。 */
    val error: Boolean = false,
    /** P2：本消息创建的脚本 id（非空 → 展示「试运行」按钮）。 */
    val scriptId: Long? = null,
    /** P2：反馈标记（0 无 / 1 有用 / -1 没用），持久化供质量回顾。 */
    val feedback: Int = 0,
    /** 消息种类（试运行结果等派生消息不出 retry 按钮，retry 语义只对指令问答成立）。 */
    val kind: ChatMsgKind = ChatMsgKind.NORMAL,
    /** 创建时间戳（epoch 毫秒；0 = 旧历史无记录，UI 不显示）。 */
    val ts: Long = 0L,
    /** 当前活动状态行（「思考中」「正在执行：创建脚本」；瞬态不持久化，定稿即清）。 */
    val statusText: String? = null,
    /** 多模态：随消息发送的附件（图片/文件；路径已落工作区 shared/inbox）。 */
    val attachments: List<ChatAttachment> = emptyList()
)

/**
 * 消息附件（多模态输入，2026-10-04）：用户随消息发送的图片/文件。
 * path = 已复制进工作区 shared/inbox 的绝对路径（agent 用 view_image 看图 / ws_read 读文件）；
 * 文件随消息持久化进 Room（attachmentsJson），历史气泡可回显。
 */
data class ChatAttachment(
    val path: String,
    val isImage: Boolean,
    val name: String
)

/**
 * AI 聊天页 ViewModel：把 VoiceCommandDispatcher 的五个状态流（stage/streamText/lastReply/lastResult/busy）
 * 归拢成一份不可变消息列表，UI 只做渲染。指令执行仍走 dispatcher（静默模式，不播报不弹悬浮卡片）。
 *
 * 持久化：消息列表 JSON 序列化到 SharedPreferences（ai_chat_history），退出 App 不丢。
 */
@HiltViewModel
class AiChatViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val dispatcher: VoiceCommandDispatcher,
    private val executionBus: ExecutionBus,
    private val scriptRepository: com.pyassist.data.ScriptRepository,
    private val chatRepository: com.pyassist.data.ChatRepository,
    private val proposalDao: com.pyassist.data.db.ProposalDao,
    private val runLogDao: com.pyassist.data.db.RunLogDao,
    private val chatSessionDao: com.pyassist.data.db.ChatSessionDao,
    savedStateHandle: androidx.lifecycle.SavedStateHandle
) : ViewModel() {

    /** 路由种子会话（AI 中枢列表点入带 ?s=；0=无种子，恢复最近会话）。 */
    private val seedSessionId: Long = savedStateHandle.get<Long>("s") ?: 0L

    private val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ─── 多会话状态 ───

    /** 会话列表（按最近活跃排序）。 */
    val sessions: StateFlow<List<com.pyassist.data.db.ChatSessionEntity>> =
        chatRepository.observeSessions()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 当前会话 id（-1=尚未初始化/无会话）。 */
    val currentSessionId = MutableStateFlow(-1L)

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())

    /** 当前会话的消息列表（Room 驱动，切换会话自动换）。 */
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    /** 待处理建议（A+B Phase 3：每日反思 agent 经收件箱提交；新的在前）。 */
    val proposals: StateFlow<List<com.pyassist.data.db.ProposalEntity>> =
        proposalDao.observeActive()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 消息流订阅任务（切换会话时取消重订）。 */
    private var messagesJob: kotlinx.coroutines.Job? = null

    /** 是否有指令在处理中（dispatcher 权威态，UI 据此切换「发送/停止」按钮）。 */
    val busy: StateFlow<Boolean> = dispatcher.busy

    private val _toast = MutableSharedFlow<String>(extraBufferCapacity = 1)

    /** busy 期发送被拦截的轻提示（Screen 收集弹 Toast；此前静默丢弃，直发入口点了像没反应）。 */
    val toast: SharedFlow<String> = _toast.asSharedFlow()

    /** 最近一次活跃事件（stage/step/stream/reply/result）到达时间（epoch 毫秒）；僵尸看门狗以此判定，活任务持续刷新不会误判。 */
    @Volatile private var lastEventAt: Long = 0L

    /** 当前正在运行的脚本名（顿号连接，null=无运行）。停止键确认用：停止会逐个取消所有运行中任务。 */
    val runningNames: StateFlow<String?> = executionBus.runningScriptName

    /** 待确认动作的目标名（确认门；非空时聊天页尾部出内联确认卡片）。 */
    val pendingConfirmName: StateFlow<String?> = dispatcher.pendingConfirmName

    // ─── 人格卡 ───

    /** 当前会话人格（顶栏/空态/选择弹层高亮用）。初值 = 内置伊迪丝兜底常量，IO 刷新后即真实值。 */
    private val _persona = MutableStateFlow(PersonaStore.PRESETS.first { it.id == PersonaStore.PRESET_EDITH_ID })

    /** 当前会话人格（sessionPersona：会话绑定 personaId>0 优先，否则跟随全局当前卡）。 */
    val persona: StateFlow<Persona> = _persona.asStateFlow()

    private val _personas = MutableStateFlow<List<Persona>>(emptyList())

    /** 全量人格卡（选择弹层列表，与 refreshPersona 同源刷新）。 */
    val personas: StateFlow<List<Persona>> = _personas.asStateFlow()

    /** 重读人格数据（IO 线程查 PersonaStore——Room 未开主线程查询；切会话/切卡/编辑保存/删除后调用，页面 ON_RESUME 也兜底一次）。
     *  按调用时刻的会话 id 取数，读库期间已切会话则丢弃陈旧结果（防启动期竞态盖回旧人格）。 */
    fun refreshPersona() {
        val sid = currentSessionId.value
        viewModelScope.launch(Dispatchers.IO) {
            PersonaStore.ensureSeeded(ctx)
            val all = PersonaStore.all(ctx)
            val cur = PersonaStore.sessionPersona(ctx, sid)
            if (sid == currentSessionId.value) {
                _personas.value = all
                _persona.value = cur
            }
        }
    }

    /** 切换人格：设为全局当前 + 绑定当前会话，随后刷新（顶栏/空态即时生效）。 */
    fun selectPersona(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            PersonaStore.setCurrent(ctx, id)
            val sid = currentSessionId.value
            if (sid > 0) chatSessionDao.setPersonaId(sid, id)
            refreshPersona()
        }
    }

    /** 保存人格卡（新建/编辑的 upsert 归 PersonaStore），随后刷新顶栏与卡表。 */
    fun savePersona(p: Persona) {
        viewModelScope.launch(Dispatchers.IO) {
            PersonaStore.save(ctx, p)
            refreshPersona()
        }
    }

    /** 删除人格卡（内置卡 PersonaStore 拒删返回 false，UI 侧已禁用入口），随后刷新。 */
    fun deletePersona(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            PersonaStore.delete(ctx, id)
            refreshPersona()
        }
    }

    /** 顶栏副标题：当前 LLM 引擎（意图解析/代码生成/Agent 共用）。每次调用实时读 prefs（设置页改了回来即更新）。 */
    fun engineLine(): String {
        val p = VoiceWakeService.prefs(ctx)
        val llm = if (VoiceWakeService.llmProvider(p) == VoiceWakeService.LLM_PROVIDER_OLLAMA) "Ollama 本地"
        else OpenAiProfileStore.activeProfile(p)?.let { "OpenAI 兼容·${it.name}" } ?: "OpenAI 兼容·内置 MiMo"
        return "引擎 $llm"
    }

    /** 消息 id 基数：时间戳起步（历史里的小整数 id 永不冲突——异步加载合并期间新消息可能先产生 id）。 */
    private var seq = System.currentTimeMillis()

    /** 内存 seq id → Room 行 id 的映射（乐观追加后落库时记录；回放时反向命中则换回 seq id，列表 key 全程稳定）。
     *  IO 协程写、回放解析（Default 线程）读，跨线程共享用 ConcurrentHashMap。 */
    private val roomIds = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /** id 双轨解析：乐观追加的时间戳 seq id 走映射拿行 id；回放后已是行 id 的直接用。 */
    private fun resolveRowId(id: Long): Long = roomIds[id] ?: id

    /**
     * 当前活跃任务消息（running 中的那条；null = 无活跃任务，到达的事件直接忽略）。
     * 独立于 [_messages]（只存定稿历史）：流式分片只更新这一条，LazyColumn 每次只重组一个 item，
     * 不再每个 SSE 分片整表拷贝 diff（P1-5 性能）。
     */
    private val _activeMessage = MutableStateFlow<ChatMessage?>(null)

    /** 活跃任务消息（UI 渲染在历史列表之后）。 */
    val activeMessage: StateFlow<ChatMessage?> = _activeMessage.asStateFlow()

    /** R2：当前活跃气泡是否为「恢复出来的 running 壳」（Activity 被回收重建、任务仍在 :py 跑的场景）。
     *  壳不参与 busy 防抖自动定稿（恢复场景 dispatcher busy 恒 false，400ms 即被 finalize 成
     *  「链路中断」墓碑，堵死自愈——2026-09-25 生产实证的旧坑）；只由 recoverPendingAnswer 的
     *  终态补票收口（写 Room 行 + 清壳，finalize 空引用 no-op，不重复补写答案）。 */
    @Volatile private var recoveredShell = false

    /** busy 空闲时结果行驱动的防抖定稿（确认门裁决等不走 busy 状态机的路径靠它收尾）。 */
    private var idleFinalizeJob: kotlinx.coroutines.Job? = null

    init {
        // 多会话初始化：恢复最近会话（或把旧 prefs 历史迁移为首个会话）
        initSessions()

        // 人格卡：首载读一次（此后切会话/切卡/编辑经 refreshPersona 重读）
        refreshPersona()

        // 阶段行 → 活跃消息状态行（瞬态）
        dispatcher.stage.filterNotNull().onEach { lastEventAt = System.currentTimeMillis(); onStage(it) }.launchIn(viewModelScope)
        // P4 思维链事件 → 步骤列表
        dispatcher.stepEvents.onEach { lastEventAt = System.currentTimeMillis(); onStepEvent(it) }.launchIn(viewModelScope)
        // 流式回复 → 实时上屏
        dispatcher.streamText.filterNotNull()
            .onEach { s -> lastEventAt = System.currentTimeMillis(); updateActive { it.copy(text = s) } }
            .launchIn(viewModelScope)
        // 最终回复行（流式结束后全文，与流式前缀同源，直接覆盖）
        dispatcher.lastReply.filterNotNull()
            .onEach { r -> lastEventAt = System.currentTimeMillis(); updateActive { it.copy(text = r) } }
            .launchIn(viewModelScope)
        // 动作结果行（过滤「解析中」「执行完成」占位文本）
        dispatcher.lastResult.filterNotNull()
            .onEach { r ->
                lastEventAt = System.currentTimeMillis()
                if (r.startsWith("解析中") || r == "执行完成") return@onEach
                updateActive { it.copy(result = r, error = it.error || looksError(r)) }
                // 确认门裁决等 busy 始终为 false 的路径没有 busy 回落事件来触发定稿，
                // 结果行到达即意味着链路结束；防抖 400ms 合并连续结果行（已确认 → 已启动脚本：X）
                if (!dispatcher.busy.value) {
                    idleFinalizeJob?.cancel()
                    idleFinalizeJob = viewModelScope.launch {
                        kotlinx.coroutines.delay(400)
                        if (!dispatcher.busy.value) finalizeActive(auto = true)
                    }
                }
            }
            .launchIn(viewModelScope)
        // P2：语音编程落地了新脚本 → 挂到当前任务消息上（UI 出「试运行」按钮）
        dispatcher.lastCreatedScriptId.filterNotNull()
            .onEach { sid ->
                updateActive { it.copy(scriptId = sid) }
                // E5b：生成后自验证——等本轮 busy 回落（任务消息定稿）后自动试跑一次
                viewModelScope.launch {
                    dispatcher.busy.first { !it }
                    kotlinx.coroutines.delay(800)
                    if (!busy.value) tryRun(sid)
                }
            }
            .launchIn(viewModelScope)
        // 链路结束 → 定稿活跃任务。宽限 400ms：动作行处理（如 run_script 查库启动）是异步的，
        // 结果行可能略晚于 busy 回落，立即定稿会把结果条丢掉
        dispatcher.busy.onEach { b ->
            if (!b) {
                kotlinx.coroutines.delay(400)
                if (!dispatcher.busy.value) finalizeActive(auto = true)
            }
        }.launchIn(viewModelScope)
        // 僵尸任务兜底（原「到 5 分钟就收尾」是 bug：agent 任务合法窗口 30 分钟，活任务每轮工具调用
        // 都有 stage/step 事件流入，lastEventAt 持续刷新不会误判；只有终态事件丢失/链路卡死的僵尸
        // 才会停流）。僵尸以「（链路中断」墓碑定稿——repairTombstones 认这个前缀，任务真活着的话
        // 答案稍后能补回（半截流式文本定稿反而把答案永久丢了）。
        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(60_000)
                val act = _activeMessage.value
                if (act != null && act.running &&
                    System.currentTimeMillis() - lastEventAt > 300_000
                ) {
                    _activeMessage.value = act.copy(
                        text = "（链路中断：长时间无响应，任务可能仍在后台运行，可查看日志或重新生成）",
                        error = true
                    )
                    finalizeActive(auto = true)
                }
            }
        }
    }

    /** 任务副驾驶：busy 时发送=中途纠偏（不新开任务、不打断当前任务）——消息照常上屏入 Room，
     *  纠偏文本追加写 steer 文件（[STEER_FILE]，agent 主循环每轮读取即删，注入为最高优先级用户消息）。 */
    fun steer(text: String) {
        val cmd = text.trim()
        if (cmd.isEmpty() || !busy.value) return
        val userMsg = ChatMessage(++seq, ChatRole.USER, text = cmd, ts = System.currentTimeMillis())
        _messages.value = _messages.value + userMsg
        val sid = currentSessionId.value
        if (sid > 0) {
            viewModelScope.launch(Dispatchers.IO) {
                val rowId = insertToRoom(sid, userMsg)
                roomIds[userMsg.id] = rowId
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { java.io.File(ctx.filesDir, STEER_FILE).appendText(cmd + "\n") }
                .onFailure { _toast.tryEmit("纠偏写入失败：${it.message}") }
        }
        _toast.tryEmit("已插话，agent 下一轮会看到")
    }

    /** 发送一条指令：定稿上一任务，追加用户消息 + 新活跃任务，交给 dispatcher 静默执行。 */
    /** 忽略建议（保留历史，容量裁剪在提交侧做）。 */
    fun dismissProposal(p: com.pyassist.data.db.ProposalEntity) {
        viewModelScope.launch {
            proposalDao.setStatus(p.id, 2)
            // 飞轮 P0：忽略→今日不再提同类
            try {
                executionBus.startExecutionWithPath(
                    0L, "internal:feedback", "反馈写回", "FEEDBACK",
                    mapOf("kind" to "proposal", "task" to p.task, "adopted" to "0")
                )
            } catch (_: Throwable) {
            }
        }
    }

    /** 采纳建议：标记已采纳，task 作为聊天指令发送——与手输指令同一条执行链（确认体系全继承）。 */
    fun acceptProposal(p: com.pyassist.data.db.ProposalEntity) {
        viewModelScope.launch {
            proposalDao.setStatus(p.id, 1)
            proposalDao.pruneHandled(200)
            // 飞轮 P0：采纳→写 user_pref 进手册/记忆
            try {
                executionBus.startExecutionWithPath(
                    0L, "internal:feedback", "反馈写回", "FEEDBACK",
                    mapOf("kind" to "proposal", "task" to p.task, "adopted" to "1")
                )
            } catch (_: Throwable) {
            }
            send(p.task)
        }
    }

    /** 立即反思：在当前会话里以聊天指令形式跑一次反思（与每日静默排程共用同一份指令）。 */
    fun runReflectionNow() = send(com.pyassist.trigger.reflect.ReflectionScheduler.prompt())

    // ─── 多模态输入（2026-10-04）：附件选择 → 落盘工作区 shared/inbox → 随消息注入 agent 指令 ───

    /** 待发送附件（选择即复制进工作区；发送时注入指令并清空，气泡持久化进 Room）。 */
    val pendingAttachments = kotlinx.coroutines.flow.MutableStateFlow<List<ChatAttachment>>(emptyList())

    /** 从内容 Uri 收附件：复制到工作区 shared/inbox/<时间戳>_<名>（agent ws 通道可读、历史可回显）。 */
    fun addFromUri(uri: android.net.Uri, isImage: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val app = ctx.applicationContext
                val resolver = app.contentResolver
                val name = (resolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
                } ?: uri.lastPathSegment ?: if (isImage) "image.jpg" else "file").take(80)
                val dir = java.io.File(
                    com.pyassist.data.WorkspaceManager.rootOf(app), "shared/inbox"
                ).apply { mkdirs() }
                val dest = java.io.File(dir, System.currentTimeMillis().toString() + "_" +
                    name.replace(Regex("[/\\\r\n]"), "_"))
                resolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                } ?: throw IllegalStateException("无法读取所选内容")
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    pendingAttachments.value =
                        pendingAttachments.value + ChatAttachment(dest.absolutePath, isImage, name)
                }
            } catch (t: Throwable) {
                _toast.tryEmit("附件添加失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /** 移除一个待发送附件（chip 上的 ×）。 */
    fun removeAttachment(path: String) {
        pendingAttachments.value = pendingAttachments.value.filterNot { it.path == path }
    }

    fun send(text: String) {
        val cmd = text.trim()
        if (cmd.isEmpty()) return
        // busy 期直发（技能面板/抽屉长按/采纳建议等入口）原来静默丢弃——点了没反应也没提示；轻提示一下
        if (busy.value) {
            _toast.tryEmit("正在生成中，请稍候")
            return
        }
        idleFinalizeJob?.cancel()  // 防止上一轮的防抖定稿落到新任务头上
        discardRecoveredShell()   // R2：恢复壳不墓碑化，直接丢弃（旧任务答案由恢复轮询的归属检查放弃）
        finalizeActive()
        val atts = pendingAttachments.value
        val userMsg = ChatMessage(++seq, ChatRole.USER, text = cmd, ts = System.currentTimeMillis(),
            attachments = atts)
        _messages.value = _messages.value + userMsg
        // 用户消息落 Room
        val sid = currentSessionId.value
        if (sid > 0) {
            viewModelScope.launch(Dispatchers.IO) {
                val rowId = insertToRoom(sid, userMsg)
                roomIds[userMsg.id] = rowId
            }
            touchSession(cmd)
        }
        lastEventAt = System.currentTimeMillis()
        _activeMessage.value = ChatMessage(++seq, ChatRole.ASSISTANT, running = true, ts = System.currentTimeMillis())
        // 主动消息可续聊：列表末尾是主动消息（来自·XXX）时压成背景摘要随指令下发——
        // 主动消息直写 Room 不进 dispatcher 历史，「接着那条聊」不带背景必失忆（P0-1）
        val base = proactiveContextPrefix()?.let { "$it\n\n用户的回复：$cmd" } ?: cmd
        // 附件注入指令末尾：路径落了工作区（agent 的 view_image/ws_read 可直达），文字描述仍由用户输入承载
        val attBlock = if (atts.isEmpty()) "" else
            "\n\n[随附文件·已存工作区]\n" + atts.joinToString("\n") { a ->
                if (a.isImage) "- 图片: ${a.path}（看图调 view_image）"
                else "- 文件: ${a.path}（读取调 ws_read）"
            }
        dispatcher.dispatch(base + attBlock, silent = true)
        pendingAttachments.value = emptyList()
    }

    /** 主动消息背景摘要：列表末尾是一条主动消息（result 前缀「来自 · 」）时非空；放宽——末尾是
     *  user 消息、其上一条是主动 assistant 时也注入该背景（用户直接回主动消息的场景，其后无新消息）。
     *  用户消息正文不受污染（聊天气泡只显示用户原话），仅下发给 dispatcher 的指令带背景。 */
    private fun proactiveContextPrefix(): String? {
        val msgs = _messages.value
        fun isProactive(m: ChatMessage) =
            m.role == ChatRole.ASSISTANT && m.result?.startsWith("来自 · ") == true
        val bg = msgs.lastOrNull()?.let { last ->
            when {
                isProactive(last) -> last
                last.role == ChatRole.USER -> msgs.dropLast(1).lastOrNull()?.takeIf(::isProactive)
                else -> null
            }
        } ?: return null
        val src = bg.result ?: return null
        return "[系统动态背景 $src：\n${bg.text.take(300)}]"
    }

    /** 停止当前生成（等价语音指令「停止」：逐个任务级取消，busy 回落后自动定稿任务）。 */
    fun stop() {
        if (busy.value) executionBus.stopAllRunning()
    }

    /** P2：试运行刚创建的脚本（只跑一次，输出以新消息呈现；30s 超时收口）。 */
    fun tryRun(scriptId: Long) {
        if (busy.value) return
        viewModelScope.launch {
            val name = try {
                scriptRepository.getById(scriptId)?.name ?: "脚本$scriptId"
            } catch (_: Throwable) {
                "脚本$scriptId"
            }
            val task = ChatMessage(++seq, ChatRole.ASSISTANT, running = true, kind = ChatMsgKind.TRY_RUN, ts = System.currentTimeMillis())
            lastEventAt = System.currentTimeMillis()
            discardRecoveredShell()  // R2：试跑消息顶替恢复壳前先摘标记，防壳标记残留阻塞后续自动定稿
            _activeMessage.value = task
            val logId = executionBus.startExecution(scriptId, "TRY_RUN", mapOf("trigger" to "ai_try_run"))
            val sb = StringBuilder()
            val job = viewModelScope.launch {
                executionBus.outputEvents.collect { ev -> if (ev.logId == logId) sb.append(ev.text) }
            }
            // R5 终态竞态兜底：statusEvents 无 replay，终态若先于本订阅发出，first{logId} 会挂到
            // 30s 超时、把已完成的任务误显「超时」。先查 runLogDao：已终态直接采用库里状态。
            val knownStatus = runLogDao.getById(logId)?.status
            val st = if (knownStatus != null && knownStatus != LogRepository.STATUS_RUNNING) {
                knownStatus
            } else kotlinx.coroutines.withTimeoutOrNull(30_000) {
                executionBus.statusEvents.first { it.logId == logId }.status
            }
            job.cancel()
            val out = sb.toString().trim()
            val body = buildString {
                append("试运行《").append(name).append("》")
                append(if (st == "SUCCESS") "（成功）" else "（${st ?: "超时"}）")
                if (out.isNotEmpty()) append("\n").append(out.takeLast(800))
            }
            val ok = st == "SUCCESS"
            updateActive { it.copy(text = body, error = !ok) }
            finalizeActive()  // 定稿入列表 + 持久化
            // E5b：试跑失败 → 按 prefs 开关触发一轮自动修复（修复后自动复检一次）
            if (!ok) maybeAutoFix(scriptId, out)
        }
    }

    /** E5b 自动修复进行中标记：修复后的复检若再失败即止，防循环。 */
    private var autoFixRunning = false

    /** E5b：试跑失败后的自动修复决策（prefs agent_autofix 开关，默认开；一轮为限）。 */
    private fun maybeAutoFix(scriptId: Long, traceback: String) {
        if (autoFixRunning) return
        val tail = traceback.takeLast(1200)
        if (tail.isBlank()) return
        if (!VoiceWakeService.prefs(ctx).getBoolean(VoiceCommandDispatcher.KEY_AUTO_FIX, true)) return
        autoFixRunning = true
        viewModelScope.launch {
            try {
                kotlinx.coroutines.delay(600)  // 让试运行消息先落定
                dispatcher.dispatchScriptFix(scriptId, tail)
                kotlinx.coroutines.delay(1500)  // busy 回落余量
                tryRun(scriptId)
            } catch (_: Throwable) {
            } finally {
                autoFixRunning = false
            }
        }
    }

    /** P2：反馈标记（有用/没用），更新内存 + Room 行 + 追加反馈日志文件。 */
    fun setFeedback(messageId: Long, value: Int) {
        val msg = _messages.value.firstOrNull { it.id == messageId } ?: return
        _messages.value = _messages.value.map { if (it.id == messageId) it.copy(feedback = value) else it }
        // B14：赞/踩即时反馈（取消投票不提示）
        when (value) {
            1 -> _toast.tryEmit("已记住你的偏好")
            -1 -> _toast.tryEmit("已记住，会少推荐这类")
        }
        // Room 同步更新该行（id 双轨解析：seq id 走映射，已是行 id 直接用）
        val rowId = resolveRowId(messageId)
        viewModelScope.launch(Dispatchers.IO) {
            val e = msgToEntity(currentSessionId.value, msg.copy(feedback = value))
            chatRepository.updateMessage(e.copy(id = rowId))
        }
        try {
            java.io.File(ctx.filesDir, "ai_feedback.jsonl").appendText(
                org.json.JSONObject()
                    .put("ts", System.currentTimeMillis())
                    .put("vote", value)
                    .put("assistant", msg.text.take(200))
                    .toString() + "\n"
            )
        } catch (_: Throwable) {
        }
        // 飞轮 P0：赞踩→记忆写回（调权相关记忆/沉淀偏好；best-effort 不阻塞 UI）
        viewModelScope.launch(Dispatchers.IO) {
            try {
                executionBus.startExecutionWithPath(
                    0L, "internal:feedback", "反馈写回", "FEEDBACK",
                    mapOf(
                        "kind" to "thumbs",
                        "content" to msg.text.take(300),
                        "score" to value.toString(),
                        "task" to ""
                    )
                )
            } catch (_: Throwable) {
            }
        }
    }

    /** 删除单条消息（B7：用户气泡长按菜单「删除本条」，单条可承受无确认）。
     *  内存列表即时移除 + Room 删行 + id 映射清理（与 retry 的截断同规则）。 */
    fun deleteMessage(messageId: Long) {
        val msgs = _messages.value
        val target = msgs.firstOrNull { it.id == messageId } ?: return
        _messages.value = msgs - target
        val rowId = resolveRowId(messageId)
        roomIds.entries.removeAll { it.key == messageId || it.value == rowId }
        viewModelScope.launch(Dispatchers.IO) { chatRepository.deleteMessage(rowId) }
    }

    /**
     * 重试某条助手消息对应的指令（等效「重新生成」）：
     * 以该消息之前最近的用户消息为指令，撤掉这条用户消息及其后全部内容，再重新发送。
     * 只对 NORMAL 指令问答消息开放（试运行结果等派生消息无源指令可重放，UI 层也不出按钮）。
     */
    fun retry(messageId: Long) {
        if (busy.value) return
        val msgs = _messages.value
        val idx = msgs.indexOfFirst { it.id == messageId }
        if (idx <= 0) return
        if (msgs[idx].kind != ChatMsgKind.NORMAL) return
        val userIdx = (idx - 1 downTo 0).firstOrNull { msgs[it].role == ChatRole.USER } ?: return
        val cmd = msgs[userIdx].text
        // 被截掉的完整对话轮数（用户消息条数）：同步回滚 LLM 多轮上下文，防旧轮残留污染重生成
        val droppedTurns = (userIdx until msgs.size).count { msgs[it].role == ChatRole.USER }
        // Room 删除被截掉的行（userIdx 起的全部；id 双轨解析：seq id 走映射，已是行 id 直接用）
        val removed = msgs.drop(userIdx)
        val rowIds = removed.map { resolveRowId(it.id) }
        viewModelScope.launch(Dispatchers.IO) {
            rowIds.forEach { chatRepository.deleteMessage(it) }
        }
        // 清理映射：两种 id 形态的残留项一并摘掉（回放后 seq 键已不在内存列表里，按行 id 值清）
        val removedIds = removed.map { it.id }.toSet()
        roomIds.entries.removeAll { it.key in removedIds || it.value in rowIds }
        _messages.value = msgs.take(userIdx)
        discardRecoveredShell()   // R2：重试重发前摘恢复壳标记（send 会再兜底一次）
        _activeMessage.value = null
        dispatcher.popHistory(droppedTurns)
        send(cmd)
    }

    /** retry 将净丢弃的消息条数（源用户消息会被重发，不计入；=1 表示仅替换本条回答，>1 时 UI 弹确认）。 */
    fun retryDiscardCount(messageId: Long): Int {
        val msgs = _messages.value
        val idx = msgs.indexOfFirst { it.id == messageId }
        if (idx <= 0) return 0
        val userIdx = (idx - 1 downTo 0).firstOrNull { msgs[it].role == ChatRole.USER } ?: return 0
        return msgs.size - userIdx - 1  // 去掉会随重放再出现的那条用户消息本身
    }

    /** 开始新对话（多会话语义）：新建空会话并切入（旧会话完整保留在列表里）。 */
    fun clear() = createNewSession()

    // ─── 多会话管理 ───

    /** 初始化：路由种子会话（AI 中枢点入）优先；否则恢复最近会话；旧 prefs 历史迁移为「默认会话」；都没有则新建空会话。 */
    private fun initSessions() {
        viewModelScope.launch(Dispatchers.IO) {
            val legacy = readLegacyHistory()
            val latest = chatRepository.latestSession()
            // 种子会话已删（异常恢复等）则回落常规恢复链
            val seeded = if (seedSessionId > 0 && chatSessionDao.getById(seedSessionId) != null) seedSessionId else 0L
            val sid = when {
                seeded > 0 -> seeded
                latest != null -> latest.id
                legacy.isNotEmpty() -> {
                    val id = chatRepository.createSession("默认会话")
                    legacy.forEach { insertToRoom(id, it) }
                    prefs.edit().remove(KEY_HISTORY).apply()  // 迁移完清旧存储
                    id
                }
                else -> chatRepository.createSession("新对话")
            }
            withContext(Dispatchers.Main) { switchTo(sid) }
        }
    }

    /** 切换到指定会话：定稿当前任务 → 重新订阅消息流 → 恢复该会话的 LLM 上下文。 */
    fun switchTo(sessionId: Long) {
        if (currentSessionId.value == sessionId) return
        discardRecoveredShell()   // R2：恢复壳不墓碑化，直接丢弃
        finalizeActive()
        _activeMessage.value = null
        saveDispatcherHistory()  // 先保存当前会话的上下文
        currentSessionId.value = sessionId
        restoreDispatcherHistory(sessionId)
        messagesJob?.cancel()
        // 实体解析（parseSteps JSON）与 key 稳定化/实例复用放 Default 线程，主线程只做一次整体赋值
        messagesJob = chatRepository.observeMessages(sessionId)
            .map(::applyRoomSnapshot)
            .flowOn(Dispatchers.Default)
            .onEach {
                _messages.value = it
                // 用户正读这个会话：未读角标即时清零（ChatApi 主动消息 bump 先于插入——
                // 读态下插入触发的清零落在计数之后，净效果 0 不留假角标）
                chatSessionDao.clearUnread(sessionId)
            }
            .launchIn(viewModelScope)
        // 答案自愈（切走/进程死亡修复）：若会话最后一条是用户消息，说明那次任务的定稿
        // 随旧 ViewModel/进程死了——按时间窗找对应运行，把答案补回来（运行中则复活活跃消息续流）
        viewModelScope.launch(Dispatchers.IO) {
            repairTombstones(sessionId)  // 先修历史墓碑（幂等），再处理「最后一条是用户消息」的自愈
            val last = chatRepository.observeMessages(sessionId).first().lastOrNull() ?: return@launch
            if (last.role != "user") return@launch
            recoverPendingAnswer(sessionId, last)
        }
        // 人格卡：会话切换 → 重读该会话人格（绑定卡优先于全局当前卡）
        refreshPersona()
    }

    /**
     * 答案自愈：用户问题 lastUser 发出后的最近一次聊天通道（VOICE）运行。
     * 运行中 → 复活 running 气泡壳（R2：Activity 重建后 UI 不再盲等，见 reviveRecoveredShell）+
     *  延迟补票：轮询终态（5s 一次，上限 35 分钟≈30min 强杀线+余量），终态后补写答案。
     *  旧实现复活壳被 busy 400ms 防抖秒定稿成「链路中断」墓碑（壳未带标记、收口权不清）——
     *  现壳带 recoveredShell 标记、自动定稿一律跳过，收口只认 insertRecovered（幂等）。
     * 终态 → 提取 say 补写；say 提取不到时 SUCCESS 写中性提示不标错（不再写「未正常结束：SUCCESS」。
     */
    private suspend fun recoverPendingAnswer(
        sessionId: Long, lastUser: com.pyassist.data.db.ChatMessageEntity
    ) {
        val run = runLogDao.getLatestAssistantAfter(lastUser.ts - 60_000) ?: return
        if (run.status != LogRepository.STATUS_RUNNING) {
            insertRecovered(sessionId, run)
            return
        }
        reviveRecoveredShell()  // R2：任务仍在跑 → UI 恢复 running 气泡壳，collector 自然往里填
        val deadline = run.startedAt + 35 * 60_000L
        while (true) {
            kotlinx.coroutines.delay(5000)
            lastEventAt = System.currentTimeMillis()  // R2：壳存活期间持续喂僵尸看门狗（5min 无事件线）
            // 归属失效就放弃补票：已切会话，或该问题后面又来了新消息（新任务自有归宿）
            if (currentSessionId.value != sessionId) return
            val latest = chatRepository.observeMessages(sessionId).first().lastOrNull() ?: return
            if (latest.id != lastUser.id || latest.role != "user") return
            val cur = runLogDao.getById(run.id) ?: return
            if (cur.status != LogRepository.STATUS_RUNNING || System.currentTimeMillis() > deadline) {
                insertRecovered(sessionId, cur)
                return
            }
        }
    }

    /** 补写一条自愈答案：say 优先；SUCCESS 提不到 say = 中性提示不标错；异常终态才标错。
     *  R2：若复活过 running 壳，写 Room 后清壳——答案经消息流回放上屏，与壳互斥，不重复补写。 */
    private suspend fun insertRecovered(sessionId: Long, run: com.pyassist.data.db.RunLogEntity) {
        val say = com.pyassist.engine.AgentEventParser.extractSay(run.output)
        val success = run.status == LogRepository.STATUS_SUCCESS
        val text: String
        val error: Boolean
        when {
            say != null -> { text = say; error = !success }
            success -> { text = "（任务已完成，回复未能恢复，完整输出见日志页）"; error = false }
            else -> { text = "（任务未正常结束：${run.status}，完整输出见日志页）"; error = true }
        }
        val msg = ChatMessage(++seq, ChatRole.ASSISTANT, text = text, error = error,
            ts = if (run.finishedAt > 0) run.finishedAt else System.currentTimeMillis())
        val rowId = insertToRoom(sessionId, msg)
        roomIds[msg.id] = rowId
        if (recoveredShell) {
            recoveredShell = false
            _activeMessage.value = null
        }
    }

    /** 历史墓碑一次性修复（幂等，仅处理仍带墓碑前缀的行）：旧版本误写的「链路中断/未正常结束」
     *  占位消息，按其后 user 消息与下一条 user 消息定位窗口内的 VOICE 运行，提取真 say 回填。
     *  找不到 say（运行真失败/输出无 say）保持原样。 */
    private suspend fun repairTombstones(sessionId: Long) {
        val msgs = chatRepository.observeMessages(sessionId).first()
        for (i in msgs.indices) {
            val m = msgs[i]
            if (m.role != "assistant") continue
            if (!m.text.startsWith("（链路中断") && !m.text.startsWith("（任务未正常结束")) continue
            val userIdx = (i - 1 downTo 0).firstOrNull { msgs[it].role == "user" } ?: continue
            val nextUser = (i + 1 until msgs.size).firstOrNull { msgs[it].role == "user" }?.let { msgs[it] }
            val run = runLogDao.getAssistantBetween(
                msgs[userIdx].ts - 60_000, nextUser?.ts ?: Long.MAX_VALUE
            ) ?: continue
            if (run.status == LogRepository.STATUS_RUNNING) continue
            val say = com.pyassist.engine.AgentEventParser.extractSay(run.output) ?: continue
            val repaired = msgToEntity(sessionId, ChatMessage(
                m.id, ChatRole.ASSISTANT, text = say,
                error = run.status != LogRepository.STATUS_SUCCESS,
                ts = if (run.finishedAt > 0) run.finishedAt else m.ts))
            chatRepository.updateMessage(repaired.copy(id = m.id))
        }
    }

    /** 新建会话并切入：绑定当前人格（setPersonaId）；greeting 非空时直写一条 assistant 开场白进 Room——
     *  回放自动上屏，不动 _messages、不进 dispatcher 历史（与主动消息同规则）。 */
    fun createNewSession() {
        viewModelScope.launch {
            discardRecoveredShell()   // R2：恢复壳不墓碑化，直接丢弃
            finalizeActive()
            val id = chatRepository.createSession("新对话")
            switchTo(id)
            viewModelScope.launch(Dispatchers.IO) {
                val p = PersonaStore.current(ctx)
                chatSessionDao.setPersonaId(id, p.id)
                if (p.greeting.isNotBlank()) {
                    val msg = ChatMessage(++seq, ChatRole.ASSISTANT, text = p.greeting, ts = System.currentTimeMillis())
                    val rowId = insertToRoom(id, msg)
                    roomIds[msg.id] = rowId
                }
            }
        }
    }

    /** 重命名会话。 */
    fun renameSession(id: Long, title: String) {
        if (title.isBlank()) return
        viewModelScope.launch { chatRepository.renameSession(id, title) }
    }

    /** 删除会话（消息一并清；删的是当前会话时切到最近的其他会话或新建）。 */
    fun deleteSession(id: Long) {
        viewModelScope.launch {
            chatRepository.deleteSession(id)
            if (currentSessionId.value == id) {
                val next = chatRepository.latestSession()?.id ?: chatRepository.createSession("新对话")
                switchTo(next)
            }
        }
    }

    /** 当前会话有消息时刷新会话标题（首条用户消息生成）+ updatedAt。 */
    private fun touchSession(firstUserText: String? = null) {
        val sid = currentSessionId.value
        if (sid <= 0) return
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.touchSession(sid)
            // 首条用户消息生成会话标题（会话还叫默认名时）
            if (firstUserText != null) {
                val session = chatRepository.latestSession()
                if (session != null && (session.title == "新对话" || session.title == "默认会话")) {
                    chatRepository.renameSession(sid, chatRepository.titleFromFirstMessage(firstUserText))
                }
            }
        }
    }

    // ─── Room 消息读写 ───

    private fun msgToEntity(sessionId: Long, msg: ChatMessage) = com.pyassist.data.db.ChatMessageEntity(
        sessionId = sessionId,
        role = if (msg.role == ChatRole.USER) "user" else "assistant",
        text = msg.text,
        stepsJson = JSONArray().apply {
            msg.steps.forEach { s ->
                put(JSONObject()
                    .put("label", s.label)
                    .put("status", s.status.name)
                    .put("kind", s.kind.name)
                    .put("detail", s.detail)
                    .put("toolId", s.toolId)
                    .put("toolName", s.toolName))
            }
        }.toString(),
        result = msg.result,
        error = msg.error,
        scriptId = msg.scriptId ?: 0L,
        feedback = msg.feedback,
        kind = if (msg.kind == ChatMsgKind.TRY_RUN) "try_run" else "normal",
        ts = msg.ts,
        attachmentsJson = JSONArray().apply {
            msg.attachments.forEach { a ->
                put(JSONObject().put("path", a.path).put("isImage", a.isImage).put("name", a.name))
            }
        }.toString()
    )

    /** attachmentsJson 反解析（坏 JSON/旧消息空串 → 空表）。 */
    private fun parseAttachments(json: String): List<ChatAttachment> = try {
        val arr = JSONArray(json.ifBlank { "[]" })
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val p = o.optString("path")
            if (p.isBlank()) null else ChatAttachment(p, o.optBoolean("isImage"), o.optString("name"))
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun entityToMsg(e: com.pyassist.data.db.ChatMessageEntity) = ChatMessage(
        id = e.id,
        role = if (e.role == "user") ChatRole.USER else ChatRole.ASSISTANT,
        text = e.text,
        steps = parseSteps(e.stepsJson),
        result = e.result,
        error = e.error,
        scriptId = e.scriptId.takeIf { it > 0 },
        feedback = e.feedback,
        kind = if (e.kind == "try_run") ChatMsgKind.TRY_RUN else ChatMsgKind.NORMAL,
        ts = e.ts,
        attachments = parseAttachments(e.attachmentsJson)
    )

    /**
     * Room 回放快照 → 内存消息列表（Default 线程执行，parseSteps JSON 解析不占主线程）：
     * ① 正在显示的 seq-id 乐观消息，其行回放时换回 seq id（LazyColumn item key 全程稳定不翻转；
     *   无命中的历史行保持行 id）——反查表以旧列表为准构建，陈旧映射项不会误伤他行；
     * ② 与旧列表同 id 且内容相等的条目复用旧实例（保留 identity，Compose 可跳过重组）。
     */
    private fun applyRoomSnapshot(list: List<com.pyassist.data.db.ChatMessageEntity>): List<ChatMessage> {
        val old = _messages.value
        val oldById = old.associateBy { it.id }
        val seqByRow = old.mapNotNull { m -> roomIds[m.id]?.let { it to m.id } }.toMap()
        return list.map { e ->
            val msg = entityToMsg(e)
            val stable = seqByRow[msg.id]?.let { msg.copy(id = it) } ?: msg
            oldById[stable.id]?.takeIf { it == stable } ?: stable
        }
    }

    /** stepsJson 反解析（新旧格式兼容：旧版只有 label+done 布尔，新版带 status/kind/detail/toolId）。 */
    private fun parseSteps(json: String): List<ChatStep> = try {
        val arr = JSONArray(json.ifBlank { "[]" })
        (0 until arr.length()).map { i ->
            val s = arr.getJSONObject(i)
            val status = when (s.optString("status")) {
                "FAILED" -> ChatStepStatus.FAILED
                "DONE" -> ChatStepStatus.DONE
                "RUNNING" -> ChatStepStatus.RUNNING
                else -> if (s.optBoolean("done")) ChatStepStatus.DONE else ChatStepStatus.RUNNING
            }
            val kind = try { ChatStepKind.valueOf(s.optString("kind")) } catch (_: Exception) { ChatStepKind.STATUS }
            ChatStep(s.getString("label"), status, kind, s.optString("detail"), s.optInt("toolId"),
                s.optString("toolName"))
        }
    } catch (_: Exception) { emptyList() }

    /** 消息落 Room（定稿消息才落；返回行 id 供后续更新引用）。 */
    private suspend fun insertToRoom(sessionId: Long, msg: ChatMessage): Long =
        chatRepository.insertMessage(msgToEntity(sessionId, msg))

    /** 旧 prefs 历史读取（一次性迁移用）。 */
    private fun readLegacyHistory(): List<ChatMessage> {
        val json = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(json)
            val msgs = mutableListOf<ChatMessage>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                msgs.add(ChatMessage(
                    id = obj.getLong("id"),
                    role = if (obj.getString("role") == "user") ChatRole.USER else ChatRole.ASSISTANT,
                    text = obj.optString("text", ""),
                    steps = parseSteps(obj.optString("steps", "[]")),
                    result = obj.optString("result", "").ifEmpty { null },
                    error = obj.optBoolean("error", false),
                    scriptId = obj.optLong("scriptId", 0L).takeIf { it > 0 },
                    feedback = obj.optInt("feedback", 0),
                    kind = if (obj.optString("kind") == "try_run") ChatMsgKind.TRY_RUN else ChatMsgKind.NORMAL,
                    ts = obj.optLong("ts", 0L)
                ))
            }
            msgs
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ─── LLM 上下文按会话隔离 ───

    /** 保存当前会话的 LLM 上下文（切换前调用）。 */
    private fun saveDispatcherHistory() {
        val sid = currentSessionId.value
        if (sid <= 0) return
        val history = dispatcher.exportHistory()
        prefs.edit().putString("${KEY_CTX}_$sid", JSONArray().apply {
            history.forEach { (u, a) -> put(JSONObject().put("user", u).put("assistant", a)) }
        }.toString()).apply()
    }

    /** 恢复目标会话的 LLM 上下文（切换后调用）。 */
    private fun restoreDispatcherHistory(sessionId: Long) {
        val json = prefs.getString("${KEY_CTX}_$sessionId", null)
        val list = mutableListOf<Pair<String, String>>()
        if (!json.isNullOrBlank()) {
            try {
                val arr = JSONArray(json)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val u = o.optString("user"); val a = o.optString("assistant")
                    if (u.isNotBlank() && a.isNotBlank()) list.add(u to a)
                }
            } catch (_: Exception) {
            }
        }
        dispatcher.importHistory(list)
    }

    // ─── 内部逻辑 ───

    /** 阶段行处理：英文阶段键映射为中文标签，更新活跃消息的瞬态状态行（不再追加步骤——
     *  P4 起思维链走 stepEvents 结构化事件，stage 只喂状态行与悬浮卡片）。 */
    private fun onStage(raw: String) {
        val label = STAGE_LABELS[raw] ?: raw
        updateActive { msg ->
            if (!msg.running) return@updateActive msg
            msg.copy(statusText = label)
        }
    }

    /** P4 思维链事件聚合：tool 开始/结束、think 思考、update_plan 计划 → 活跃消息的步骤列表。 */
    private fun onStepEvent(obj: JSONObject) {
        updateActive { msg ->
            if (!msg.running) return@updateActive msg
            // P5：delegate 子代理事件区分来源（此前 Python 打标 Kotlin 不消费，主/子代理思维链混流）
            val dmark = if (obj.optBoolean("delegate")) "子代理·" else ""
            when (obj.optString("kind")) {
                "thought" -> {
                    val text = obj.optString("text").trim()
                    if (text.isEmpty()) msg
                    else msg.copy(steps = msg.steps + ChatStep(dmark + text, ChatStepStatus.DONE, ChatStepKind.THINK))
                }
                "plan" -> {
                    val arr = obj.optJSONArray("steps") ?: return@updateActive msg
                    val lines = (0 until arr.length()).joinToString("\n") { i ->
                        val s = arr.getJSONObject(i)
                        val mark = when (s.optString("status")) {
                            // 与发射端 agent.py 归一化枚举（pending/in_progress/done）对齐
                            "done" -> "✓"; "in_progress" -> "→"; else -> "○"
                        }
                        "$mark ${s.optString("text")}"
                    }
                    if (lines.isBlank()) return@updateActive msg
                    val planStep = ChatStep(dmark + "计划", ChatStepStatus.DONE, ChatStepKind.PLAN, detail = lines)
                    val idx = msg.steps.indexOfLast { it.kind == ChatStepKind.PLAN }
                    // 计划刷新原位更新（不追加），全链只留最新一份计划
                    val steps = if (idx >= 0) msg.steps.toMutableList().also { it[idx] = planStep }
                                else msg.steps + planStep
                    msg.copy(steps = steps)
                }
                "tool" -> msg.copy(steps = msg.steps + ChatStep(
                    dmark + obj.optString("label").ifEmpty { obj.optString("name") },
                    ChatStepStatus.RUNNING, ChatStepKind.TOOL, toolId = obj.optInt("id"),
                    toolName = obj.optString("name")))
                "tool_done" -> {
                    val id = obj.optInt("id")
                    val ok = obj.optBoolean("ok", true)
                    val brief = obj.optString("brief")
                    val newStatus = if (ok) ChatStepStatus.DONE else ChatStepStatus.FAILED
                    val idx = msg.steps.indexOfLast {
                        it.kind == ChatStepKind.TOOL && it.toolId == id && it.status == ChatStepStatus.RUNNING
                    }
                    val steps = msg.steps.toMutableList()
                    if (idx >= 0) {
                        steps[idx] = steps[idx].copy(status = newStatus, detail = brief)
                    } else {
                        // 配对丢失（进程重启等异常路径）：补一条已完成条目，不丢信息
                        steps.add(ChatStep(dmark + brief, newStatus, ChatStepKind.TOOL,
                            detail = brief, toolId = id, toolName = obj.optString("name")))
                    }
                    msg.copy(steps = steps)
                }
                else -> msg
            }
        }
    }

    /** 定稿活跃任务：所有进行中步骤打勾、停流式光标；空文本兜底为中断提示并标错；正文命中高置信错误词一并标错。定稿后挪入历史列表并持久化。
     *  R2：auto=true 的调用方（busy 空闲防抖/僵尸看门狗）跳过恢复壳——壳的收口权在 recoverPendingAnswer。 */
    private fun finalizeActive(auto: Boolean = false) {
        val msg = _activeMessage.value ?: return
        if (auto && recoveredShell) return
        if (!msg.running) return
        var text = msg.text.ifEmpty { dispatcher.lastReply.value.orEmpty() }
        var error = msg.error
        if (text.isEmpty()) {
            // 链路中断（助手脚本崩溃/进程被杀）：原来是「（无回复）」普通样式，用户无法分辨坏没坏
            text = "（链路中断：未收到回复，可查看日志或重新生成）"
            error = true
        } else if (text.length <= 300 && TEXT_ERROR_HINTS.any { text.contains(it) }) {
            // LLM/链路失败文本走普通回复通道上屏（lastResult 落「执行完成」不标错），这里按正文补标——
            // 但只收短回复：长篇回答里讨论「创建失败/安装失败」是正常内容，按词猜错会整篇误标红
            error = true
        }
        val finalized = msg.copy(
            running = false,
            statusText = null,
            steps = msg.steps.map {
                if (it.status == ChatStepStatus.RUNNING) it.copy(status = ChatStepStatus.DONE) else it
            },
            text = text,
            error = error
        )
        _messages.value = _messages.value + finalized
        _activeMessage.value = null
        // 后台完成提醒：App 不在前台（用户切走等结果）→ 高优悬浮通知「AI 回答完成」（深链回 AI 页）；
        // 前台盯着看不打扰。error 消息不打扰（异常结束的文案在消息里已经标红可见，通知反而是噪音）
        if (appInBackground() && !finalized.error) {
            com.pyassist.api.ChatApi(ctx).notifyCompletion(finalized.text)
        }
        // 定稿消息落 Room
        val sid = currentSessionId.value
        if (sid > 0) {
            viewModelScope.launch(Dispatchers.IO) {
                val rowId = insertToRoom(sid, finalized)
                roomIds[finalized.id] = rowId
            }
        }
    }

    /** 对活跃任务消息做整体替换更新；无活跃任务（如语音唤醒链路在跑）时忽略。 */
    private inline fun updateActive(crossinline transform: (ChatMessage) -> ChatMessage) {
        val msg = _activeMessage.value ?: return
        _activeMessage.value = transform(msg)
    }

    /** R2：复活 running 气泡壳——ViewModel 全新（Activity 重建）但 :py 里 VOICE 任务仍在 RUNNING 时，
     *  恢复一条 running 消息，让 streamText/stage/stepEvents 等既有 collector 自然往里填内容。
     *  已有活跃任务（正常链路未断）时不覆盖。幂等说明：本函数只在「会话最后一条是 user 消息」的
     *  恢复路径触发，同一时刻至多一个壳；终态时 insertRecovered 写 Room 行并清壳，二者互斥。 */
    private fun reviveRecoveredShell() {
        if (_activeMessage.value != null) return
        recoveredShell = true
        lastEventAt = System.currentTimeMillis()
        _activeMessage.value = ChatMessage(++seq, ChatRole.ASSISTANT, running = true,
            ts = System.currentTimeMillis())
    }

    /** R2：丢弃恢复壳（不墓碑化）——用户已发新指令/切会话/新开会话时调用。后台任务的答案由
     *  recoverPendingAnswer 的归属检查自动放弃补票；若走 finalizeActive 会把空壳定稿成
     *  「链路中断」墓碑并落 Room，堵死后续自愈。 */
    private fun discardRecoveredShell() {
        if (!recoveredShell) return
        recoveredShell = false
        _activeMessage.value = null
    }

    /** App 是否在后台（Activity 计数法，免 lifecycle-process 依赖；判定失败保守按前台，不打扰）。 */
    private fun appInBackground(): Boolean = runCatching {
        !com.pyassist.PyAssistApp.isForeground()
    }.getOrDefault(false)

    private fun looksError(result: String): Boolean =
        result.length <= 160 && ERROR_HINTS.any { result.contains(it) }

    companion object {
        private const val PREFS_NAME = "ai_chat_history"
        /** 副驾驶纠偏文件（filesDir 下）：Kotlin 追加写、agent 主循环每轮读取即删（pyext/agent.py 同源契约）。 */
        const val STEER_FILE = "steer_voice.txt"
        private const val KEY_HISTORY = "messages"  // 旧单会话存储键（迁移后即弃用）
        private const val KEY_CTX = "session_ctx"    // 每会话 LLM 上下文（session_ctx_<id>）

        /** Python 侧英文阶段键 → 中文标签（voice_assistant.py 的 _stage 调用契约）。 */
        private val STAGE_LABELS = mapOf(
            "think" to "理解指令",
            "speak" to "整理回复",
            "codegen" to "生成代码"
        )

        /** 结果文本里的失败特征词（命中则消息标红）。 */
        private val ERROR_HINTS = listOf("失败", "不存在", "异常")

        /** 正文里的高置信失败特征词（正文误判代价高，只收 LLM/链路失败的固定句式）。 */
        private val TEXT_ERROR_HINTS = listOf(
            "大模型接口错误", "大模型请求失败", "创建失败", "创建节点失败", "创建面板失败", "安装失败", "安装超时", "链路中断"
        )
    }
}
