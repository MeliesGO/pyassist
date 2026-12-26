package com.pyassist.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import androidx.core.os.bundleOf
import com.pyassist.data.LogRepository
import com.pyassist.data.ScriptRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/** pip 安装结果：ok/message 来自 pip_manager.install，listJson 为安装后最新的运行时包列表。 */
data class PipResult(val ok: Boolean, val message: String, val listJson: String)

/** cron 计算结果：valid 为表达式合法性，nextAt 为下次触发 epoch 毫秒（非法/服务不可用时 -1）。 */
data class CronEval(val valid: Boolean, val nextAt: Long)

/** 实时输出事件（Web IDE 等进程内订阅用）：tag 为 OUT/ERR，text 为原始输出片段（未按行对齐）。 */
data class OutputEvent(val logId: Long, val tag: String, val text: String)

/** 实时状态事件：status 取值同 LogRepository（SUCCESS/FAILED/KILLED/TIMEOUT 等终态）。 */
data class StatusEvent(val logId: Long, val status: String)

/**
 * 主进程侧执行总线：封装与 :py 进程 PythonService 的 Messenger 双向通信。
 * 主进程发 EXECUTE/CANCEL_EXECUTION（STOP 仅取消宽限期到期后的强制兜底）；服务回 OUTPUT/STATUS。
 * 输出先内存缓冲，每 500ms 批量落 Room；超时/手动停止发任务级取消（按 logId，不连坐并发
 * 兄弟任务），宽限期 [ExecutionCancelPolicy.GRACE_MS] 内未回报终态才强制停 :py（KILLED/TIMEOUT 由断开兜底）；
 * 主进程是终态唯一解释者（CANCELED 按 manualStopLogs/timedOutLogs 归一并去重）。
 *
 * 长任务 checkpoint/续跑协议（docs/核心链路加固方案.md，向量 tools/tests/vectors/resume_chain.json）：
 * 脚本经 pyassist.checkpoint(state) 落盘 filesDir/checkpoints/<scriptId>.json；TIMEOUT 终态时
 * onTerminal 查 ResumePolicy 判定——该续则以同脚本+同触发源重跑（extras 注入 resume=1/resume_seg=N/
 * resume_chain=链id），链上限 MAX_SEGMENTS 段，超限置 FAILED；手动 STOP=KILLED 不续跑；
 * SUCCESS 终态自动清除 checkpoint（脚本忘调 checkpoint_done 的兜底）。
 * agent 任务（internal:assistant 哨兵，scriptId≤0）同协议换皮：续跑包 agent_<链id>.json 由
 * :py 侧 pyext/agentckpt.py 在段运行期维护（仅无头任务建档），链 id 首段=本段 logId，
 * 换段经 startExecutionWithPath 原通道重发（原 extras+续跑三键，同显示名/超时时限）。
 */
@Singleton
class ExecutionBus @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val logRepository: LogRepository,
    private val scriptRepository: ScriptRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateLock = Any()

    /** 串行化 run_logs 的读-改-写，避免批量落库与收尾落库并发丢输出。 */
    private val dbMutex = Mutex()

    private var serviceMessenger: Messenger? = null
    private var bindRequested = false
    private val pendingMessages = ArrayDeque<Message>()

    private val runningLogs = mutableSetOf<Long>()
    private val timedOutLogs = mutableSetOf<Long>()
    private val timeoutJobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    /** logId → 取消宽限期兜底协程（终态/断开时取消；到期仍运行才强制停 :py）。 */
    private val cancelJobs = java.util.concurrent.ConcurrentHashMap<Long, Job>()
    private val buffers = HashMap<Long, StringBuilder>()

    /** 续跑协议元数据：logId → 本次执行的（脚本/触发源/extras/链/段 + agent 换段重发三件套）。终态 onTerminal 消费后移除。 */
    private data class RunMeta(
        val scriptId: Long,
        val triggerType: String,
        val extras: Map<String, String>,
        val chainId: String,   // 空 = 首段（脚本首次续跑时生成 UUID 回填；agent 任务首段链 id=本段 logId）
        val seg: Int,          // 段序号，0=首段
        val isJs: Boolean,     // JS 任务无 checkpoint 机制，永不续跑
        val scriptPath: String,   // "internal:assistant" 哨兵 = agent 任务续跑通道（换段走 startExecutionWithPath 重发）
        val scriptName: String,   // 换段重发的显示名（通知栏/日志页一致）
        val timeoutMs: Long       // 换段重发沿用原超时时限（语音助手/MCP 任务 30 分钟、实时任务 10 分钟等）
    )
    private val runMetas = HashMap<Long, RunMeta>()

    /** 手动停止的 logId（超时任务被用户抢先停止的竞态窗口判定：手动停一律不续跑）。 */
    private val manualStopLogs = mutableSetOf<Long>()

    /** logId → (下一个 seq, 待入库步骤)：agent 结构化步骤缓冲（分类日志 P1，随 flush 一拍入库）。 */
    private val stepBuffers = HashMap<Long, Pair<Int, MutableList<com.pyassist.data.db.RunStepEntity>>>()
    private var flusherStarted = false

    /** 在跑的 JS 任务：logId → 引擎句柄（停止/超时经 interrupt 硬杀宿主 WebView，不碰 :py 进程）。 */
    private val jsEngines = HashMap<Long, JsEngineHandle>()
    private val jsRunner by lazy { JsRunner(ctx) }

    /**
     * .js 本地执行（WebApp 容器 P2）：主进程 QuickJS 沙箱，输出/终态复用 handleOutput/handleStatus
     * 同一套记账（run_logs、超时、运行中状态展示全一致）。INTERRUPTED 终态按触发源映射：
     * 超时任务置过 timedOutLogs → TIMEOUT；手动停止 → KILLED。
     */
    private fun executeJsLocally(scriptPath: String, extras: Map<String, String>, logId: Long) {
        scope.launch {
            val status = jsRunner.execute(
                logId = logId, scriptPath = scriptPath, extras = extras,
                emit = { text -> handleOutput(logId, "OUT", text) },
                register = { engine -> synchronized(stateLock) { jsEngines[logId] = engine } },
                unregister = { synchronized(stateLock) { jsEngines -= logId } }
            )
            val finalStatus = if (status == JsRunner.STATUS_INTERRUPTED) {
                val manual: Boolean
                val timedOut: Boolean
                synchronized(stateLock) {
                    manual = logId in manualStopLogs
                    timedOut = logId in timedOutLogs
                }
                ExecutionCancelPolicy.normalizeTerminalStatus(
                    LogRepository.STATUS_CANCELED, manual, timedOut
                )
            } else status
            handleStatus(logId, finalStatus)
        }
    }

    /** logId → 脚本名，与 runningLogs 同步增删，供"正在运行"状态展示。 */
    private val runningScriptNames = HashMap<Long, String>()

    private val _runningScriptName = MutableStateFlow<String?>(null)

    /** 当前正在运行的脚本名（并发多个以「、」连接），无运行中为 null。 */
    val runningScriptName: StateFlow<String?> = _runningScriptName.asStateFlow()

    // Web IDE 实时分流：Messenger 收到 OUTPUT/STATUS 时同步 tryEmit（不影响缓冲写 Room 逻辑）。
    // extraBufferCapacity 256 + DROP_OLDEST：订阅方（WS 推送）慢时丢最老事件，绝不阻塞主线程 Handler。
    private val _outputEvents = MutableSharedFlow<OutputEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** 脚本实时输出流（进程内共享；无 replay，只收到订阅之后的事件）。 */
    val outputEvents: SharedFlow<OutputEvent> = _outputEvents.asSharedFlow()

    private val _statusEvents = MutableSharedFlow<StatusEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** 脚本终态事件流（SUCCESS/FAILED 来自服务回报；KILLED/TIMEOUT 来自断开兜底）。 */
    val statusEvents: SharedFlow<StatusEvent> = _statusEvents.asSharedFlow()

    /** 进行中的 pip 请求（服务侧单线程队列串行执行，主进程侧也一次只允许一个）。 */
    private var pendingPipInstall: CompletableDeferred<PipResult>? = null
    private var pendingPipList: CompletableDeferred<String>? = null

    /** 进行中的 cron 计算请求；cronMutex 把多次请求串行化（UI 实时校验会高频调用）。 */
    private var pendingCronEval: CompletableDeferred<CronEval>? = null
    private val cronMutex = Mutex()

    init {
        // 主进程重启后，上次残留的 RUNNING 日志（:py 进程已随之消亡）兜底置 KILLED。
        // ⚠️ 只在主进程清扫：:py 侧也可能实例化本类（api.accessibility 组件随无障碍服务驻留 :py），
        // 其 init 若执行清扫会把主进程正在运行的日志误置 KILLED（2026-09-29 输出劫持事故连带发现）。
        if (isMainProcess()) scope.launch {
            logRepository.getRunning().forEach {
                logRepository.finishLog(it.id, LogRepository.STATUS_KILLED)
            }
        }
    }

    /** 服务进程→主进程：接收 OUTPUT/STATUS/PIP_RESULT/PIP_LIST_RESULT。 */
    private val clientMessenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (DEBUG_EVENT_CHAIN && (msg.what == MSG_OUTPUT || msg.what == MSG_STATUS))
            Log.w(TAG, "RECV what=${msg.what} proc=${currentProc()} bus=${System.identityHashCode(this@ExecutionBus)}")
        when (msg.what) {
            MSG_OUTPUT -> handleOutput(
                msg.data.getLong(KEY_LOG_ID),
                msg.data.getString(KEY_TAG).orEmpty().ifEmpty { "OUT" },
                msg.data.getString(KEY_TEXT).orEmpty()
            )
            MSG_STATUS -> handleStatus(
                msg.data.getLong(KEY_LOG_ID),
                msg.data.getString(KEY_STATUS).orEmpty()
            )
            MSG_PIP_RESULT -> {
                val result = PipResult(
                    ok = msg.data.getBoolean(KEY_PIP_OK),
                    message = msg.data.getString(KEY_PIP_MESSAGE).orEmpty(),
                    listJson = msg.data.getString(KEY_PIP_LIST_JSON).orEmpty()
                )
                Log.i(TAG, "PIP_RESULT ok=${result.ok} message=${result.message}")
                synchronized(stateLock) {
                    pendingPipInstall?.complete(result)
                    pendingPipInstall = null
                }
            }
            MSG_PIP_LIST_RESULT -> {
                val json = msg.data.getString(KEY_PIP_LIST_JSON).orEmpty().ifEmpty { "[]" }
                synchronized(stateLock) {
                    pendingPipList?.complete(json)
                    pendingPipList = null
                }
            }
            MSG_CRON_EVAL_RESULT -> {
                val result = CronEval(
                    valid = msg.data.getBoolean(KEY_CRON_VALID),
                    nextAt = msg.data.getLong(KEY_CRON_NEXT_AT, -1L)
                )
                synchronized(stateLock) {
                    pendingCronEval?.complete(result)
                    pendingCronEval = null
                }
            }
            MSG_LLM_JUDGE_RESULT -> {
                val pass = msg.data.getBoolean(KEY_LLM_PASS)
                synchronized(stateLock) {
                    pendingLlmJudge?.complete(pass)
                    pendingLlmJudge = null
                }
            }
            MSG_WORKFLOW_RESULT -> {
                val ok = msg.data.getBoolean(KEY_WORKFLOW_OK)
                val resultJson = msg.data.getString(KEY_WORKFLOW_RESULT_JSON).orEmpty()
                val error = msg.data.getString("error").orEmpty()
                synchronized(stateLock) {
                    pendingWorkflowResult?.complete(Triple(ok, resultJson, error))
                    pendingWorkflowResult = null
                }
            }
        }
        true
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (DEBUG_EVENT_CHAIN) Log.w(TAG, "onServiceConnected proc=${currentProc()} bus=${System.identityHashCode(this@ExecutionBus)}")
            val m = Messenger(binder)
            val pending: List<Message>
            synchronized(stateLock) {
                serviceMessenger = m
                bindRequested = false
                pending = pendingMessages.toList()
                pendingMessages.clear()
            }
            pending.forEach {
                try {
                    m.send(it)
                } catch (e: RemoteException) {
                    Log.e(TAG, "补发积压执行消息失败", e)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(stateLock) {
                serviceMessenger = null
                bindRequested = false
            }
            // 连接已死，必须解绑后才能再次 bind
            try {
                ctx.unbindService(this)
            } catch (_: Exception) {
            }
            handleDisconnected()
        }
    }

    /**
     * 长任务检测：脚本头 512 字节内含 long-run / long_run 注释即视为长任务声明。
     * 约定：`# long-run 轨迹记录`（首个注释行，大小写不敏感、连字符/下划线皆可）。
     */
    private suspend fun detectLongRun(file: java.io.File): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            file.inputStream().use { ins ->
                val head = ByteArray(512)
                val n = ins.read(head)
                n > 0 && Regex("(?im)long[-_]run").containsMatchIn(String(head, 0, n))
            }
        } catch (_: Exception) {
            false
        }
    }

    /** 主进程→服务进程：发起一次脚本执行。建 RUNNING 日志 → 启动超时计时 → 绑定服务并发 EXECUTE。返回 logId。 */
    suspend fun startExecution(scriptId: Long, triggerType: String, extras: Map<String, String> = emptyMap()): Long {
        // 续跑段身份：首段 seg=0/chainId 空（首次续跑时才生成链 id 回填），续跑段由 extras 三键带入
        val seg = ResumePolicy.segOf(extras)
        val chainId = extras[ResumePolicy.EXTRA_RESUME_CHAIN].orEmpty()
        val logId = logRepository.startLog(scriptId, triggerType, chainId, seg)
        val entity = scriptRepository.getById(scriptId)
        val scriptFile = if (entity != null) scriptRepository.fileOf(entity) else scriptRepository.fileOf(scriptId)
        val scriptPath = scriptFile.absolutePath
        // 附带脚本名，供 :py 进程前台服务通知展示（⚠️ 文档外决策：协议新增 KEY_SCRIPT_NAME）
        val scriptName = entity?.name ?: "脚本$scriptId"
        // webapp 登记脚本：补容器上下文三件套（脚本页运行/触发器/小组件/HTTP/MCP 入口全自动获得，
        // panel.set 状态回流容器页面）；调用方已给的键优先（面板卡等自定义面板上下文不被覆盖）
        val baseExtras = if (entity != null && entity.webappId.isNotBlank())
            com.pyassist.webapp.WebAppStore.contextExtras(ctx, entity.webappId) + extras
        else extras
        // P1 权限沙箱：插件脚本注入 __plugin_id/__plugin_perms（PermissionGate 消费）
        val fullExtras = pluginExtras(entity?.customPath.orEmpty(), entity?.folder.orEmpty(), scriptPath) + baseExtras
        // 长任务模式：脚本头含 long-run/long_run 注释 → 不设超时（通知栏「全部停止」/日志页可停）
        val timeoutMs = if (detectLongRun(scriptFile)) LONG_RUN_NO_TIMEOUT else TIMEOUT_MS
        return startExecutionInternal(scriptId, scriptPath, scriptName, triggerType, fullExtras, logId, timeoutMs)
    }

    /**
     * 支持自定义脚本路径的执行入口（工作流/内置助手使用）。
     * @param customScriptPath 包装脚本的绝对路径（"internal:xxx" 哨兵 = 内置能力通道）
     * @param displayName 通知栏显示的名称
     * @param timeoutMs 超时强杀时限（内置助手不限思考轮次，调用方传更长时限）
     * @return logId（run_logs 主键）
     */
    suspend fun startExecutionWithPath(
        scriptId: Long,
        customScriptPath: String,
        displayName: String,
        triggerType: String,
        extras: Map<String, String> = emptyMap(),
        timeoutMs: Long = TIMEOUT_MS
    ): Long {
        val seg = ResumePolicy.segOf(extras)
        val chainId = extras[ResumePolicy.EXTRA_RESUME_CHAIN].orEmpty()
        val logId = logRepository.startLog(scriptId, triggerType, chainId, seg)
        // 长任务检测对自定义路径同样生效（internal: 哨兵天然跳过——assistant 已有自己的 30 分钟上限）
        val effective = if (timeoutMs != TIMEOUT_MS || customScriptPath.startsWith("internal:")) timeoutMs
        else if (detectLongRun(java.io.File(customScriptPath))) LONG_RUN_NO_TIMEOUT else timeoutMs
        val fullExtras = pluginExtras(customScriptPath, "", customScriptPath) + extras
        return startExecutionInternal(scriptId, customScriptPath, displayName, triggerType, fullExtras, logId, effective)
    }

    /**
     * P1 权限沙箱 extras（纯函数委托 [com.pyassist.data.PluginCore]）：
     * 识别插件脚本 → 注入 `__plugin_id`/`__plugin_perms`（权限集读插件 manifest）。
     * 非插件返回空 map（不改 extras）。folder 为空时按 scriptPath 的 plugins/<id>/ 前缀推导。
     */
    private fun pluginExtras(customPath: String, folder: String, scriptPath: String): Map<String, String> {
        val pluginsRoot = java.io.File(com.pyassist.data.WorkspaceManager.rootOf(ctx), "plugins").absolutePath
        val pid = com.pyassist.data.PluginCore.pluginIdOf(
            customPath.ifBlank { scriptPath }, folder, pluginsRoot
        ) ?: return emptyMap()
        val mf = java.io.File(pluginsRoot, "$pid/manifest.json")
        val perms = runCatching {
            com.pyassist.data.PluginCore.parseManifest(mf.readText()).permWires()
        }.getOrDefault(emptySet())
        return com.pyassist.data.PluginCore.pluginExtras(pid, perms)
    }

    private suspend fun startExecutionInternal(
        scriptId: Long,
        scriptPath: String,
        scriptName: String,
        triggerType: String,
        extras: Map<String, String>,
        logId: Long,
        timeoutMs: Long = TIMEOUT_MS
    ): Long {
        val extrasJson = JSONObject(extras).toString()

        synchronized(stateLock) {
            runningLogs += logId
            runningScriptNames[logId] = scriptName
            runMetas[logId] = RunMeta(
                scriptId = scriptId, triggerType = triggerType, extras = extras,
                chainId = extras[ResumePolicy.EXTRA_RESUME_CHAIN].orEmpty(),
                seg = ResumePolicy.segOf(extras),
                isJs = scriptPath.endsWith(".js"),
                scriptPath = scriptPath, scriptName = scriptName, timeoutMs = timeoutMs
            )
            publishRunningNameLocked()
        }
        if (timeoutMs > 0) timeoutJobs[logId] = scope.launch {
            delay(timeoutMs)
            var jsEngine: JsEngineHandle? = null
            val stillRunning = synchronized(stateLock) {
                if (logId in runningLogs) {
                    timedOutLogs += logId
                    jsEngine = jsEngines[logId]
                    true
                } else false
            }
            if (stillRunning) {
                if (jsEngine != null) jsEngine.interrupt()
                else requestTaskCancel(logId, ExecutionCancelPolicy.REASON_TIMEOUT)
            }
        }

        // .js 分流（WebApp 容器 P2）：不送 :py 进程，主进程无头 WebView 引擎执行，日志/状态/超时记账同一套
        if (scriptPath.endsWith(".js")) {
            executeJsLocally(scriptPath, extras, logId)
            return logId
        }

        val msg = Message.obtain(null, MSG_EXECUTE).apply {
            data = bundleOf(
                KEY_SCRIPT_ID to scriptId,
                KEY_SCRIPT_PATH to scriptPath,
                KEY_SCRIPT_NAME to scriptName,
                KEY_EXTRAS_JSON to extrasJson,
                KEY_LOG_ID to logId
            )
            replyTo = clientMessenger
        }
        ensureBound()
        synchronized(stateLock) { sendOrQueueLocked(msg) }
        return logId
    }

    /** 主进程→服务进程：运行时 pip 安装（挂起到 PIP_RESULT 返回）。服务侧在同一单线程队列执行。 */
    suspend fun installPackage(spec: String): PipResult {
        val deferred = CompletableDeferred<PipResult>()
        val busy = synchronized(stateLock) {
            if (pendingPipInstall != null) true
            else {
                pendingPipInstall = deferred
                false
            }
        }
        if (busy) return PipResult(false, "已有安装任务进行中", "")
        val msg = Message.obtain(null, MSG_PIP_INSTALL).apply {
            data = bundleOf(KEY_PACKAGE to spec)
            replyTo = clientMessenger
        }
        ensureBound()
        synchronized(stateLock) { sendOrQueueLocked(msg) }
        // 内置超时兜底：pip 卡死时回收 pendingPipInstall，否则后续安装永远被「已有安装任务」拒绝
        return withTimeoutOrNull(PIP_TIMEOUT_MS) { deferred.await() }
            ?: PipResult(false, "安装超时（${PIP_TIMEOUT_MS / 1000}s），请检查网络或配置镜像源", "").also {
                synchronized(stateLock) { if (pendingPipInstall === deferred) pendingPipInstall = null }
            }
    }

    /** 主进程→服务进程：扫描 pylibs 的 dist-info，返回 pip_manager.list_runtime 的 JSON。 */
    suspend fun listRuntimePackages(): String {
        val deferred = CompletableDeferred<String>()
        val busy = synchronized(stateLock) {
            if (pendingPipList != null) true
            else {
                pendingPipList = deferred
                false
            }
        }
        if (busy) return "[]"
        val msg = Message.obtain(null, MSG_PIP_LIST).apply {
            replyTo = clientMessenger
        }
        ensureBound()
        synchronized(stateLock) { sendOrQueueLocked(msg) }
        return deferred.await()
    }

    /** 主进程→服务进程：校验 cron 并算下次触发时间（Step 9）。服务未启动时 ensureBound 拉起后补发；带超时兜底防 UI 卡死。 */
    suspend fun cronEval(cronExpr: String, fromTsSec: Double = 0.0): CronEval = cronMutex.withLock {
        val deferred = CompletableDeferred<CronEval>()
        synchronized(stateLock) { pendingCronEval = deferred }
        val msg = Message.obtain(null, MSG_CRON_EVAL).apply {
            data = bundleOf(
                KEY_CRON_EXPR to cronExpr,
                KEY_CRON_FROM_TS to fromTsSec,
                // 设备墙钟时区偏移（秒）：:py 进程时区恒 UTC，没有它 cron 会按 UTC 算（真机曾整体偏 8h）
                KEY_CRON_TZ_OFFSET to
                    (java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000)
            )
            replyTo = clientMessenger
        }
        ensureBound()
        synchronized(stateLock) { sendOrQueueLocked(msg) }
        withTimeoutOrNull(CRON_EVAL_TIMEOUT_MS) { deferred.await() }
            ?: CronEval(false, -1L).also {
                synchronized(stateLock) { if (pendingCronEval === deferred) pendingCronEval = null }
            }
    }

    /** 主进程→服务进程：AI 条件判定（P2 条件 TYPE_LLM 同步通道）。单飞（llmJudgeMutex），超时/异常回落 false（fail-closed）。 */
    private var pendingLlmJudge: CompletableDeferred<Boolean>? = null
    private val llmJudgeMutex = kotlinx.coroutines.sync.Mutex()

    /** 主进程→服务进程：LLM 判定触发条件（question + 触发上下文 + LLM 配置 JSON）。true=放行。 */
    suspend fun llmJudge(question: String, contextText: String, configJson: String): Boolean = llmJudgeMutex.withLock {
        val deferred = CompletableDeferred<Boolean>()
        synchronized(stateLock) { pendingLlmJudge = deferred }
        val msg = Message.obtain(null, MSG_LLM_JUDGE).apply {
            data = bundleOf(
                KEY_LLM_QUESTION to question,
                KEY_LLM_CONTEXT to contextText,
                KEY_LLM_CONFIG to configJson
            )
            replyTo = clientMessenger
        }
        ensureBound()
        synchronized(stateLock) { sendOrQueueLocked(msg) }
        withTimeoutOrNull(LLM_JUDGE_TIMEOUT_MS) { deferred.await() }
            ?: false.also { synchronized(stateLock) { if (pendingLlmJudge === deferred) pendingLlmJudge = null } }
    }

    /** 工作流执行结果。 */
    private var pendingWorkflowResult: CompletableDeferred<Triple<Boolean, String, String>>? = null
    private val workflowMutex = kotlinx.coroutines.sync.Mutex()

    /**
     * 主进程→服务进程：执行工作流。经 Messenger 送 :py 进程，由 workflow_runner.execute_workflow 执行。
     * @return Triple(ok, nodeOutputsJson, error)
     */
    suspend fun executeWorkflow(graphJson: String, nodesDir: String, variables: Map<String, String> = emptyMap()): Triple<Boolean, String, String> = workflowMutex.withLock {
        val deferred = CompletableDeferred<Triple<Boolean, String, String>>()
        synchronized(stateLock) { pendingWorkflowResult = deferred }

        val variablesJson = JSONObject(variables as Map<*, *>).toString()
        val msg = Message.obtain(null, MSG_WORKFLOW_EXECUTE).apply {
            data = bundleOf(
                KEY_WORKFLOW_GRAPH_JSON to graphJson,
                KEY_WORKFLOW_NODES_DIR to nodesDir,
                KEY_WORKFLOW_VARIABLES_JSON to variablesJson
            )
            replyTo = clientMessenger
        }
        ensureBound()
        synchronized(stateLock) { sendOrQueueLocked(msg) }

        // 带超时兜底（5 分钟）
        withTimeoutOrNull(TIMEOUT_MS) { deferred.await() }
            ?: Triple(false, "{}", "工作流执行超时").also {
                synchronized(stateLock) { if (pendingWorkflowResult === deferred) pendingWorkflowResult = null }
            }
    }

    /** 主进程→服务进程：任务级取消（按 logId）。JS 任务=中断引擎；Python 任务=发 CANCEL 等协作退出，
     *  宽限期到期仍未回报才强制停 :py（不连坐并发兄弟任务）；非运行中 logId 幂等无操作。 */
    fun stopExecution(logId: Long) {
        var jsEngine: JsEngineHandle? = null
        synchronized(stateLock) {
            if (logId !in runningLogs) return
            manualStopLogs += logId
            jsEngine = jsEngines[logId]
        }
        val engine = jsEngine
        if (engine != null) {
            engine.interrupt()
            return
        }
        requestTaskCancel(logId, ExecutionCancelPolicy.REASON_USER)
    }

    /** 语音助手「停止」/全部停止：逐个任务级取消（JS 中断引擎；Python 按 logId 发 CANCEL）。 */
    fun stopAllRunning() {
        val engines: List<JsEngineHandle>
        val pyTargets: List<Long>
        synchronized(stateLock) {
            manualStopLogs += runningLogs
            engines = jsEngines.values.toList()
            pyTargets = runningLogs.filter { it !in jsEngines.keys }
        }
        engines.forEach { it.interrupt() }
        pyTargets.forEach { requestTaskCancel(it, ExecutionCancelPolicy.REASON_STOP_ALL) }
    }

    /** stateLock 内调用：已绑定直接发，否则入队待绑定后补发。 */
    private fun sendOrQueueLocked(msg: Message) {
        val m = serviceMessenger
        var sent = false
        if (m != null) {
            try {
                m.send(msg)
                sent = true
            } catch (e: RemoteException) {
                Log.e(TAG, "发送消息失败 what=${msg.what}", e)
            }
        }
        if (!sent) pendingMessages.addLast(msg)
    }

    private fun ensureBound() {
        synchronized(stateLock) {
            if (serviceMessenger != null || bindRequested) return
            bindRequested = true
        }
        if (DEBUG_EVENT_CHAIN) Log.w(TAG, "ensureBound proc=${currentProc()} bus=${System.identityHashCode(this@ExecutionBus)}")
        try {
            ctx.bindService(Intent(ctx, PythonService::class.java), connection, Context.BIND_AUTO_CREATE)
        } catch (t: Throwable) {
            Log.e(TAG, "绑定 PythonService 失败", t)
            synchronized(stateLock) { bindRequested = false }
        }
    }

    /** 任务级取消：向 :py 发 CANCEL_EXECUTION，并起宽限期兜底协程（任务先终态则 handleStatus 取消它）。 */
    private fun requestTaskCancel(logId: Long, reason: String) {
        val target = synchronized(stateLock) {
            logId in runningLogs && logId !in jsEngines
        }
        if (!target) return
        cancelJobs.remove(logId)?.cancel()
        val job = scope.launch {
            try {
                delay(ExecutionCancelPolicy.GRACE_MS)
                val stillRunning = synchronized(stateLock) { logId in runningLogs }
                if (stillRunning) {
                    Log.w(TAG, "任务取消宽限期(${ExecutionCancelPolicy.GRACE_MS}ms)到期仍未退出，强制停止 :py 进程 logId=$logId reason=$reason")
                    sendStop()
                }
            } finally {
                cancelJobs.remove(logId)
            }
        }
        cancelJobs[logId] = job
        sendCancel(logId, reason)
    }

    /** 主进程→服务进程：发任务级取消请求（服务未绑定但绑定中则随队列补发）。 */
    private fun sendCancel(logId: Long, reason: String) {
        val msg = Message.obtain(null, MSG_CANCEL_EXECUTION).apply {
            data = bundleOf(KEY_LOG_ID to logId, KEY_CANCEL_REASON to reason)
        }
        var queued = false
        val m = synchronized(stateLock) {
            val cur = serviceMessenger
            if (cur == null && bindRequested) {
                pendingMessages.addLast(msg)
                queued = true
            }
            cur
        }
        if (queued) return
        if (m == null) {
            handleDisconnected()
            return
        }
        try {
            m.send(msg)
        } catch (e: RemoteException) {
            handleDisconnected()
        }
    }

    /** 唯一强制停止出口（取消宽限期到期仍卡死时）：直接杀 :py 进程，并发 Python 任务连坐，由断开兜底收尾。 */
    private fun sendStop() {
        val m = synchronized(stateLock) { serviceMessenger }
        if (m == null) {
            handleDisconnected()
            return
        }
        try {
            m.send(Message.obtain(null, MSG_STOP))
        } catch (e: RemoteException) {
            handleDisconnected()
        }
    }

    private fun handleOutput(logId: Long, tag: String, text: String) {
        _outputEvents.tryEmit(OutputEvent(logId, tag, text))
        if (DEBUG_EVENT_CHAIN) Log.w(TAG, "OUT logId=$logId subs=${_outputEvents.subscriptionCount.value} len=${text.length}")
        synchronized(stateLock) {
            buffers.getOrPut(logId) { StringBuilder() }.append(text)
            // 分类日志 P1：__PA__/工具调用行在产生处解析成结构化步骤（AgentEventParser 一次解析，
            // 详情页零正则）；stream 帧被解析器丢弃（噪音，say 兜底完整性）
            text.lineSequence().forEach { line ->
                val p = AgentEventParser.parse(line) ?: return@forEach
                val (seq, list) = stepBuffers.getOrPut(logId) { 0 to mutableListOf() }
                list += com.pyassist.data.db.RunStepEntity(
                    logId = logId, seq = seq, kind = p.kind, name = p.name,
                    argsBrief = p.argsBrief, ok = p.ok, ts = System.currentTimeMillis()
                )
                stepBuffers[logId] = (seq + 1) to list
            }
        }
        startFlusherIfNeeded()
    }

    private fun handleStatus(logId: Long, rawStatus: String) {
        val manual: Boolean
        val timedOut: Boolean
        synchronized(stateLock) {
            // 终态去重：同一 logId 只认首个终态（断开兜底先到则迟到的 MSG_STATUS 忽略）
            if (logId !in runningLogs) {
                if (DEBUG_EVENT_CHAIN) Log.w(TAG, "忽略重复/未知终态 logId=$logId status=$rawStatus")
                return
            }
            runningLogs -= logId
            manual = logId in manualStopLogs
            timedOut = logId in timedOutLogs
            timedOutLogs -= logId
            runningScriptNames -= logId
            publishRunningNameLocked()
        }
        timeoutJobs.remove(logId)?.cancel()
        cancelJobs.remove(logId)?.cancel()
        val status = ExecutionCancelPolicy.normalizeTerminalStatus(rawStatus, manual, timedOut)
        _statusEvents.tryEmit(StatusEvent(logId, status))
        if (DEBUG_EVENT_CHAIN) Log.w(TAG, "STATUS logId=$logId raw=$rawStatus final=$status subs=${_statusEvents.subscriptionCount.value}")
        scope.launch {
            flushBuffers()   // 先把残余输出落库再收尾，保证输出不丢
            val finalStatus = onTerminal(logId, status)
            dbMutex.withLock { logRepository.finishLog(logId, finalStatus) }
            synchronized(stateLock) {
                buffers -= logId
                stepBuffers -= logId
            }
        }
    }

    /**
     * 终态收尾（续跑协议核心）：返回最终落库状态。
     * - SUCCESS：自动清除 checkpoint（脚本 <scriptId>.json / agent 任务 agent_<链id>.json；
     *   忘调 checkpoint_done 的兜底），不续跑。
     * - TIMEOUT 且有未完成 checkpoint：ResumePolicy 判定该续 → 同脚本+同触发源重跑一段
     *   （extras 注入 resume=1/resume_seg=N/resume_chain），本段保持 TIMEOUT；
     *   段数达上限 → 置 FAILED 并日志说明（checkpoint 保留，修复后可手动重跑自检续做）。
     * - agent 任务（internal:assistant 哨兵，scriptId≤0）：续跑包钉链 id（首段=本段 logId，
     *   与 :py 侧 pyext/agentckpt.py 建档一致），换段经 startExecutionWithPath 原样重发
     *   原 extras/显示名/超时时限；仅无头任务建档（:py 侧 gate），交互通道无包不续。
     * - 其余终态（KILLED 手动停止/FAILED/JS 任务/其他内置通道 scriptId<=0）：不续跑。
     */
    private suspend fun onTerminal(logId: Long, status: String): String {
        val manualStop = synchronized(stateLock) { logId in manualStopLogs }
        val meta = synchronized(stateLock) {
            manualStopLogs -= logId
            runMetas.remove(logId)
        } ?: return status
        if (meta.isJs) return status
        val isAgentTask = meta.scriptPath == INTERNAL_ASSISTANT_PATH
        if (meta.scriptId <= 0 && !isAgentTask) return status
        // agent 任务的链 id：首段=本段 logId（:py 侧续跑包文件名即按它建档），续跑段从 extras 继承
        val agentChain = meta.chainId.ifEmpty { logId.toString() }
        if (status == LogRepository.STATUS_SUCCESS) {
            if (isAgentTask) CheckpointStore.clearAgent(ctx.filesDir, agentChain)
            else CheckpointStore.clear(ctx.filesDir, meta.scriptId)
            return status
        }
        if (status != LogRepository.STATUS_TIMEOUT) return status
        val hasCheckpoint = if (isAgentTask) CheckpointStore.hasAgentCheckpoint(ctx.filesDir, agentChain)
        else CheckpointStore.hasCheckpoint(ctx.filesDir, meta.scriptId)
        if (!hasCheckpoint || !ResumePolicy.shouldResume(status, hasCheckpoint, manualStop, meta.seg)) {
            if (hasCheckpoint && !manualStop) dbMutex.withLock {
                logRepository.appendOutput(logId,
                    "\n[续跑] 续跑链已达上限 ${ResumePolicy.MAX_SEGMENTS} 段仍未完成，置 FAILED" +
                        "（checkpoint 保留，修复后可手动重跑从断点续做）\n")
            }
            return if (hasCheckpoint && !manualStop) LogRepository.STATUS_FAILED else status
        }
        // 该续：首段此刻才定链 id 并回填本段日志（脚本=新 UUID；agent=本段 logId；
        // 无 checkpoint 的任务链列恒空，不噪音）
        val chainId = if (isAgentTask) agentChain
        else meta.chainId.ifEmpty { java.util.UUID.randomUUID().toString() }
        if (meta.chainId.isEmpty()) dbMutex.withLock { logRepository.setChainId(logId, chainId) }
        val resumeExtras = ResumePolicy.resumeExtras(meta.extras, chainId, meta.seg)
        // agent 换段：internal:assistant 原通道重发（原 extras + 续跑三键，同显示名/超时时限）
        val newLogId = if (isAgentTask)
            startExecutionWithPath(meta.scriptId, meta.scriptPath, meta.scriptName,
                meta.triggerType, resumeExtras, meta.timeoutMs)
        else startExecution(meta.scriptId, meta.triggerType, resumeExtras)
        dbMutex.withLock {
            logRepository.appendOutput(logId,
                "\n[续跑] 超时但有未完成 checkpoint，自动续跑第 ${meta.seg + 2} 段（logId=$newLogId）\n")
            logRepository.appendOutput(newLogId, "[续跑] 第 ${meta.seg + 2} 段，接续 logId=$logId 的断点\n")
        }
        return status
    }

    /** stateLock 内调用：把 runningScriptNames 聚合成一行展示文本发布（空 → null）。 */
    private fun publishRunningNameLocked() {
        _runningScriptName.value = runningScriptNames.values
            .takeIf { it.isNotEmpty() }
            ?.sorted()
            ?.joinToString("、")
    }

    /** 服务断开（被 kill/崩溃）兜底：RUNNING 日志置 KILLED，超时的置 TIMEOUT；挂起的 pip 请求按失败收尾。
     *  JS 任务在 QuickJS 主进程沙箱、不受 :py 断开影响，排除在兜底之外（它们会自行回报终态）。 */
    private fun handleDisconnected() {
        val orphaned: List<Long>
        val pendingCancelJobs: List<Job>
        synchronized(stateLock) {
            orphaned = runningLogs.toList() - jsEngines.keys
            runningLogs.removeAll(orphaned.toSet())
            orphaned.forEach { runningScriptNames -= it }
            publishRunningNameLocked()
            pendingMessages.clear()
            pendingCancelJobs = cancelJobs.values.toList()
            cancelJobs.clear()
            pendingPipInstall?.complete(PipResult(false, ":py 进程已终止，安装中断", ""))
            pendingPipInstall = null
            pendingPipList?.complete("[]")
            pendingPipList = null
            pendingCronEval?.complete(CronEval(false, -1L))
            pendingCronEval = null
            // #L2：断开兜底清单补齐——LLM judge/工作流结果也立即失败收尾（原干等 90s/5min 超时）
            pendingLlmJudge?.complete(false)
            pendingLlmJudge = null
            pendingWorkflowResult?.complete(Triple(false, "", ":py 进程已终止"))
            pendingWorkflowResult = null
        }
        pendingCancelJobs.forEach { it.cancel() }
        // 只取消 Python 孤儿任务的超时计时；JS 任务的超时保护不受 :py 断开影响
        orphaned.forEach { timeoutJobs.remove(it)?.cancel() }
        orphaned.forEach { logId ->
            val status = synchronized(stateLock) {
                if (timedOutLogs.remove(logId)) LogRepository.STATUS_TIMEOUT else LogRepository.STATUS_KILLED
            }
            // Web IDE 等订阅方也需要收到兜底终态（服务被 kill 时不会有 MSG_STATUS 回报）
            _statusEvents.tryEmit(StatusEvent(logId, status))
            scope.launch {
                flushBuffers()
                val finalStatus = onTerminal(logId, status)
                dbMutex.withLock { logRepository.finishLog(logId, finalStatus) }
            }
        }
    }

    private fun startFlusherIfNeeded() {
        synchronized(stateLock) {
            if (flusherStarted) return
            flusherStarted = true
        }
        scope.launch {
            while (true) {
                delay(FLUSH_INTERVAL_MS)
                flushBuffers()
            }
        }
    }

    /** 把内存缓冲批量追加到 Room（500ms 一拍；LogRepository 内部截断 100KB）。 */
    private suspend fun flushBuffers() {
        val drained: List<Pair<Long, String>>
        val steps: List<com.pyassist.data.db.RunStepEntity>
        synchronized(stateLock) {
            drained = buffers.mapNotNull { (id, sb) ->
                if (sb.isEmpty()) null else {
                    val text = sb.toString()
                    sb.setLength(0)
                    id to text
                }
            }
            steps = stepBuffers.values.flatMap { it.second }.also {
                stepBuffers.values.forEach { it.second.clear() }
            }
        }
        if (drained.isEmpty() && steps.isEmpty()) return
        dbMutex.withLock {
            drained.forEach { (logId, text) -> logRepository.appendOutput(logId, text) }
            logRepository.appendSteps(steps)
        }
    }

    companion object {
        private const val TAG = "ExecutionBus"

        /** 事件链诊断开关：AI 页「后端完成 UI 无响应」排障用——打印每条 OUT/STATUS 的订阅数 */
        private const val DEBUG_EVENT_CHAIN = false

        /** 诊断辅助：当前进程名（区分主进程/:py 双进程各自持有的 ExecutionBus 实例） */
        private fun currentProc(): String = runCatching {
            android.app.Application.getProcessName()
        }.getOrDefault("?")

        /** 是否主进程（:py 侧实例不执行 RUNNING 清扫等进程权威操作） */
        private fun isMainProcess(): Boolean {
            val proc = currentProc()
            return proc == "?" || !proc.endsWith(":py")
        }

        // Messenger 协议（两个进程加载同一份类，常量共享）
        const val MSG_EXECUTE = 1
        const val MSG_STOP = 2
        const val MSG_OUTPUT = 3
        const val MSG_STATUS = 4
        // Step 6：pip 包管理（⚠️ 文档外扩展：文档只定义 PIP_INSTALL/PIP_RESULT，
        // 为在界面展示 list_runtime 结果补 PIP_LIST/PIP_LIST_RESULT 一对消息）
        const val MSG_PIP_INSTALL = 5
        const val MSG_PIP_RESULT = 6
        const val MSG_PIP_LIST = 7
        const val MSG_PIP_LIST_RESULT = 8
        // Step 9：cron 校验与下次触发时间计算（Kotlin→Python 走 cron_helper）
        const val MSG_CRON_EVAL = 9
        const val MSG_CRON_EVAL_RESULT = 10
        // 工作流执行（Kotlin→Python 走 workflow_runner）
        const val MSG_WORKFLOW_EXECUTE = 11
        const val MSG_WORKFLOW_RESULT = 12
        // AI 触发条件判定（Kotlin→Python 走 llm_judge；条件 TYPE_LLM 的同步通道）
        const val MSG_LLM_JUDGE = 13
        const val MSG_LLM_JUDGE_RESULT = 14
        /** 任务级取消（按 logId，Phase 1）；MSG_STOP 仅作取消宽限期到期后的强制兜底。 */
        const val MSG_CANCEL_EXECUTION = 15
        const val KEY_CANCEL_REASON = "cancelReason"
        const val KEY_SCRIPT_ID = "scriptId"
        const val KEY_SCRIPT_PATH = "scriptPath"
        const val KEY_SCRIPT_NAME = "scriptName"
        const val KEY_EXTRAS_JSON = "extrasJson"
        const val KEY_LOG_ID = "logId"
        const val KEY_TAG = "tag"
        const val KEY_TEXT = "text"
        const val KEY_STATUS = "status"
        const val KEY_PACKAGE = "package"
        const val KEY_PIP_OK = "pipOk"
        const val KEY_PIP_MESSAGE = "pipMessage"
        const val KEY_PIP_LIST_JSON = "pipListJson"
        const val KEY_CRON_EXPR = "cronExpr"
        const val KEY_CRON_FROM_TS = "cronFromTs"
        // 设备本地时区偏移秒（东八区=28800）：:py 进程时区恒 UTC，cron 墙钟必须靠它换算
        const val KEY_CRON_TZ_OFFSET = "cronTzOffset"
        const val KEY_CRON_VALID = "cronValid"
        const val KEY_CRON_NEXT_AT = "cronNextAt"
        // AI 条件判定
        const val KEY_LLM_QUESTION = "llmQuestion"
        const val KEY_LLM_CONTEXT = "llmContext"
        const val KEY_LLM_CONFIG = "llmConfig"
        const val KEY_LLM_PASS = "llmPass"
        // 工作流执行
        const val KEY_WORKFLOW_GRAPH_JSON = "workflowGraphJson"
        const val KEY_WORKFLOW_NODES_DIR = "workflowNodesDir"
        const val KEY_WORKFLOW_VARIABLES_JSON = "workflowVariablesJson"
        const val KEY_WORKFLOW_OK = "workflowOk"
        const val KEY_WORKFLOW_RESULT_JSON = "workflowResultJson"

        private const val FLUSH_INTERVAL_MS = 500L
        private const val TIMEOUT_MS = 5 * 60 * 1000L

        /** 长任务模式：无超时上限（脚本头 `# long-run` 注释声明；通知栏「全部停止」/日志页可停）。 */
        const val LONG_RUN_NO_TIMEOUT = 0L
        private const val CRON_EVAL_TIMEOUT_MS = 10_000L

        /** LLM 条件判定兜底超时（llm_judge 内部还有一层配置超时；这层防进程级卡死）。 */
        private const val LLM_JUDGE_TIMEOUT_MS = 90_000L

        /** pip 安装内置超时（防卡死永久占用 pendingPipInstall）。 */
        private const val PIP_TIMEOUT_MS = 180_000L

        /** agent 任务内置通道哨兵路径（续跑判定按它识别：scriptId≤0 里只有它参与换段续跑）。 */
        private const val INTERNAL_ASSISTANT_PATH = "internal:assistant"
    }
}
