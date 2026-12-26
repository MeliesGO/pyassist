package com.pyassist.engine

import android.content.Context
import android.util.Log
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.pyassist.api.PyAssistBridge
import com.pyassist.data.LogRepository
import com.pyassist.engine.pybus.PyBusBridge
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 服务进程（:py）内的脚本执行器：3 线程有界线程池并发执行 Python 脚本（共享同一解释器，
 * CPython GIL 保证任意时刻只有一个线程跑 Python 字节码，阻塞型调用经"短等待+sleep 让出 GIL"
 * 的轮询实现，见 pybus 模块），输出/状态经回调送回主进程。
 *
 * 取消语义（Phase 1）：任务级取消走独立单线程控制通道 py-cancel（不与脚本池争线程/不被排队
 * 阻塞），调 pyext.taskctx.cancel(logId) 置位令牌并注入 ScriptCancelled；脚本回报 CANCELED，
 * 主进程按发起原因归一并决定是否续跑。强制停 :py 进程仅作宽限期到期后的兜底（见 ExecutionBus）。
 */
class PythonExecutor(
    private val context: Context,
    private val sendOutput: (logId: Long, tag: String, text: String) -> Unit,
    private val sendStatus: (logId: Long, status: String) -> Unit
) {
    /**
     * 3 线程有界池：脚本执行 / pip 安装 / cron 计算共池（实际 Python 工作由 GIL 串行化，
     * 池只决定提交与排队；队列满时新任务按失败快速回报，不静默堆积）。
     */
    private val executor = ThreadPoolExecutor(
        POOL_SIZE, POOL_SIZE, 0L, TimeUnit.MILLISECONDS,
        LinkedBlockingQueue(QUEUE_CAPACITY)
    ) { r -> Thread(r, "py-exec").apply { isDaemon = true } }

    /** 独立取消控制通道（单线程）：保证取消请求不被脚本池排队饿死，且 Chaquopy 调用仍在非主线程。 */
    private val controlExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "py-cancel").apply { isDaemon = true }
    }

    /** 已提交（排队或运行中）的脚本执行 logId；供“全部停止”逐个发取消与宽限期兜底判断。 */
    private val activeLogIds: MutableSet<Long> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /**
     * 当前线程正在执行的日志 id（ThreadLocal：并发脚本各自归属，print 与回调在同一 OS 线程，
     * 靠它把输出路由回正确的 run_logs 行；execute 开始时 set、结束 remove）。
     * PyBus 的订阅/RPC 回调跨线程触发时也临时切换它来做归属，见 engine/pybus/PyBusRuntime。
     */
    val currentLogId = ThreadLocal<Long>()

    /**
     * internal: 任务守护线程归属表（评审 A1：取代全局单槽归属）。
     * 语音助手/agent 把工作放进 Python 守护线程（agent-task/agent-delegate），那些线程没有
     * ThreadLocal 归属；现由 Python 侧 pyext.taskctx 在守护线程入口 bindThread 注册
     * 「线程 → 本任务 logId」，outputCallback 按 TaskAttribution.resolveLogId 路由——
     * 并发 internal: 任务（聊天/反思/目标/MCP 等）各自归属，不再互相击穿。
     */
    private val taskAttribution = TaskAttribution()

    /**
     * Python→Kotlin：bootstrap 注入的 stdout/stderr 回调。
     * 运行在 Python 执行线程（print 与脚本同线程），只做 Messenger 转发，禁止直接操作 UI。
     * 归属优先级：执行线程 ThreadLocal > 任务守护线程注册表（pyext.taskctx 透传）> 丢弃
     * （非执行线程且无任务上下文的输出按既有语义丢弃，不破行协议）。
     */
    private val outputCallback = object : OutputCallback {
        override fun onOutput(tag: String, text: String) {
            val logId = TaskAttribution.resolveLogId(
                currentLogId.get(), taskAttribution.currentThreadLogId()
            )
            if (logId != NO_LOG) sendOutput(logId, tag, text)
        }
    }

    /** init 完成门闩：线程池并发后 execute/pip/cron 可能与 init 排到不同线程，一切 py.* 访问必须先等 init 就绪。 */
    private val initLatch = java.util.concurrent.CountDownLatch(1)

    /** Python 是否已初始化（延迟初始化：首次执行时才启动，不阻塞服务 onCreate）。 */
    @Volatile
    private var initialized = false

    /** Kotlin→Python：延迟初始化 Python（首次执行时调用，不阻塞服务 onCreate）。 */
    fun init() {
        if (initialized) return
        synchronized(initLatch) {
            if (initialized) return
            executor.execute {
                try {
                    if (!Python.isStarted()) Python.start(AndroidPlatform(context))
                    preloadNativeLibs()
                    val py = Python.getInstance()
                    val scriptsDir = File(context.filesDir, "scripts").apply { mkdirs() }
                    val pylibsDir = File(context.filesDir, "pylibs").apply { mkdirs() }
                    // 工作区根跟随 WorkspaceManager 标记（产物归工作区：可自定义到 /sdcard 等位置；
                    // 标记缺失=未迁移过，回落 files/workspace）
                    val workspaceDir = com.pyassist.data.WorkspaceManager.markedRoot(
                        context.filesDir, File(context.filesDir, "workspace")
                    ).apply { mkdirs() }
                    // 长任务 checkpoint 目录（filesDir/checkpoints，主进程续跑判定同路径直读）
                    val checkpointDir = CheckpointStore.dir(context.filesDir).apply { mkdirs() }
                    py.getModule("bootstrap").callAttr(
                        "setup",
                        scriptsDir.absolutePath, pylibsDir.absolutePath, workspaceDir.absolutePath,
                        outputCallback, outputCallback, checkpointDir.absolutePath
                    )
                    // Step 7：bootstrap.setup 之后创建桥接并注入 pyassist._bridge（Kotlin→Python），脚本即可 import pyassist
                    val bridge = PyAssistBridge(context, emptyMap())
                    py.getModule("pyassist._bridge").callAttr("set_bridge", bridge)
                    // PyBus：注入 pybus 模块桥（Kotlin→Python），脚本即可 from pybus import Bus/State/Pipe/RPC
                    val pyBusBridge = PyBusBridge(context, currentLogId)
                    py.getModule("pybus").callAttr("set_bridge", pyBusBridge)
                    // A1：注入 internal: 输出归属桥（Kotlin→Python），pyext.taskctx 在
                    // agent-task/agent-delegate 守护线程入口注册「线程 → logId」
                    py.getModule("pyext.taskctx").callAttr("set_bridge", taskAttribution)
                    initialized = true
                    // P1：zvec 句柄进程级缓存预热（独立后台线程，不占初始化线程、不推迟 initLatch）
                    Thread({ com.pyassist.api.VectorDbApi(context).prewarm() }, "vdb-prewarm")
                        .apply { isDaemon = true }.start()
                } catch (t: Throwable) {
                    Log.e(TAG, "Python 初始化失败", t)
                } finally {
                    initLatch.countDown()
                }
            }
        }
    }

    /** 等待引擎 init 完成（至多 60s）；超时/中断返回 false，调用方按失败回报。运行在池线程，禁止主线程调用。 */
    private fun awaitInit(): Boolean {
        return try {
            initLatch.await(60, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /**
     * 预加载运行时 pip 安装的原生依赖库（files/pylibs/chaquopy/lib/ 下的 .so）。
     * Chaquopy 官方原生 wheel（numpy/openblas 等）的扩展模块用 DT_NEEDED 引用这些库，
     * Android 链接器解析 DT_NEEDED 只认命名空间内已加载的 soname，故按文件名序
     * （libc++_shared → libgfortran → libopenblas，字典序恰好是依赖序）逐个 System.load。
     * 幂等且线程安全：同名库重复 load 直接返回。单个失败只告警不中断。
     */
    private fun preloadNativeLibs() {
        val libDir = File(context.filesDir, "pylibs/chaquopy/lib")
        val libs = libDir.listFiles { f -> f.isFile && f.name.contains(".so") } ?: return
        libs.sortedBy { it.name }.forEach { so ->
            try {
                System.load(so.absolutePath)
            } catch (t: Throwable) {
                Log.w(TAG, "预载原生库失败 ${so.name}: $t")
            }
        }
    }

    /** Kotlin→Python：排队执行脚本（线程池并发，多脚本共享解释器），结果（含完整 traceback）经 sendOutput/sendStatus 回报主进程。 */
    fun execute(scriptId: Long, scriptPath: String, extrasJson: String, logId: Long) {
        // 延迟初始化：首次执行时触发
        init()
        activeLogIds.add(logId)
        try {
            executor.execute {
                currentLogId.set(logId)
                // "internal:{name}" 哨兵路径 = 内置能力通道（App 本体功能如语音助手），无脚本文件直跑 pyext 模块
                val isInternal = scriptPath.startsWith("internal:")
                try {
                    if (!awaitInit()) {
                        sendOutput(logId, "ERR", "引擎初始化超时，脚本未运行\n")
                        sendStatus(logId, LogRepository.STATUS_FAILED)
                        return@execute
                    }
                    // 进程存活期间可能新装了原生包，执行前再扫一遍（幂等）
                    preloadNativeLibs()
                    // logId 透传 runner，脚本产物目录按 logId 隔离（P2 起 <工作区>/artifacts/outbox/{logId}/）；
                    // runner 同时把 logId/outbox/extras/取消令牌登记为 pyext.taskctx 任务上下文，
                    // agent 守护线程输出据此透传归属（A1：取代全局单槽，并发 internal: 各自分流）
                    // 注入脚本身份（pyassist.vdb 默认空间解析用：普通脚本 → script:<id>；internal: 通道不带）
                    val enrichedExtras = runCatching {
                        org.json.JSONObject(extrasJson.ifBlank { "{}" })
                            .put("__script_id", if (isInternal) 0 else scriptId).toString()
                    }.getOrDefault(extrasJson)
                    // P1 权限沙箱：按 extras 绑定线程本地上下文（插件脚本声明集 / 普通脚本系统面）；
                    // strict 读 prefs「收紧存量脚本」。finally 里 unbind，防线程复用串味。
                    val extrasMap = runCatching {
                        val o = org.json.JSONObject(enrichedExtras)
                        o.keys().asSequence().associateWith { o.optString(it) }
                    }.getOrDefault(emptyMap())
                    val pluginId = extrasMap[com.pyassist.data.PluginCore.EXTRA_PLUGIN_ID]
                    val permCtx = if (pluginId.isNullOrBlank()) null else com.pyassist.api.PermissionGate.Ctx(
                        pluginId = pluginId,
                        perms = com.pyassist.data.PluginCore.parsePermExtras(extrasMap)
                    )
                    com.pyassist.api.PermissionGate.bind(permCtx, com.pyassist.api.PermissionGate.strictEnabled(context))
                    try {
                        val result = if (isInternal) {
                            Python.getInstance().getModule("runner")
                                .callAttr("run_internal", scriptPath.removePrefix("internal:"), enrichedExtras, logId)
                        } else {
                            Python.getInstance().getModule("runner")
                                .callAttr("run_script", scriptPath, enrichedExtras, logId)
                        }
                        // run_script 返回 (ok: bool, error: str)；traceback 在 error 里，需作为输出回吐
                        val pair = result.asList()
                        val ok = pair[0].toBoolean()
                        val error = pair[1].toString()
                        if (error.isNotEmpty()) {
                            sendOutput(logId, "ERR", if (error.endsWith("\n")) error else "$error\n")
                        }
                        val status = when {
                            ok -> LogRepository.STATUS_SUCCESS
                            error == ExecutionCancelPolicy.CANCELLED_ERROR -> LogRepository.STATUS_CANCELED
                            else -> LogRepository.STATUS_FAILED
                        }
                        sendStatus(logId, status)
                    } finally {
                        com.pyassist.api.PermissionGate.unbind()
                    }
                } catch (t: Throwable) {
                    sendOutput(logId, "ERR", "引擎执行异常: $t\n")
                    sendStatus(logId, LogRepository.STATUS_FAILED)
                } finally {
                    activeLogIds.remove(logId)
                    currentLogId.remove()
                    com.pyassist.api.PermissionGate.unbind()
                }
            }
        } catch (e: RejectedExecutionException) {
            activeLogIds.remove(logId)
            sendOutput(logId, "ERR", "执行队列已满，脚本未运行\n")
            sendStatus(logId, LogRepository.STATUS_FAILED)
        }
    }

    /** Kotlin→Python：任务级取消（独立控制线程，非主线程）。logId≤0 忽略；任务不存在时
     *  taskctx.cancel 记 pending（排队中任务启动即取消）或返回 false（已结束），均安全幂等。 */
    fun cancelTask(logId: Long, reason: String = "") {
        if (logId <= 0) return
        controlExecutor.execute {
            try {
                if (!awaitInit()) {
                    Log.w(TAG, "取消请求到达时引擎未就绪 logId=$logId reason=$reason")
                    return@execute
                }
                val handled = Python.getInstance().getModule("pyext.taskctx")
                    .callAttr("cancel", logId).toBoolean()
                Log.i(TAG, "任务取消请求 logId=$logId reason=$reason handled=$handled")
            } catch (t: Throwable) {
                Log.e(TAG, "任务取消异常 logId=$logId", t)
            }
        }
    }

    /** 当前排队/运行中的脚本 logId 快照。 */
    fun activeLogIdsSnapshot(): Set<Long> = activeLogIds.toSet()

    /** Kotlin→Python：向全部活动脚本逐个发任务级取消（不杀进程）。 */
    fun cancelAllActive(reason: String = "") {
        activeLogIds.toList().forEach { cancelTask(it, reason) }
    }

    /** Kotlin→Python：线程池内执行 pip 安装（与脚本共池，GIL 串行化实际 Python 工作），完成后回传结果与最新运行时包列表 JSON。 */
    fun installPackage(spec: String, onResult: (ok: Boolean, message: String, listJson: String) -> Unit) {
        init()
        try {
            executor.execute {
                try {
                    if (!awaitInit()) {
                        onResult(false, "引擎初始化超时，安装未运行", "[]")
                        return@execute
                    }
                    val py = Python.getInstance()
                    val targetDir = File(context.filesDir, "pylibs").apply { mkdirs() }.absolutePath
                    val mod = py.getModule("pip_manager")
                    val result = mod.callAttr("install", spec, targetDir).asList()
                    val ok = result[0].toBoolean()
                    val message = result[1].toString()
                    val listJson = mod.callAttr("list_runtime", targetDir).toString()
                    onResult(ok, message, listJson)
                } catch (t: Throwable) {
                    Log.e(TAG, "pip 安装异常", t)
                    onResult(false, "pip 执行异常: $t", "[]")
                }
            }
        } catch (e: RejectedExecutionException) {
            onResult(false, "执行队列已满，安装未运行", "[]")
        }
    }

    /** Kotlin→Python：扫描 pylibs 的 dist-info，回传 pip_manager.list_runtime 的 JSON。 */
    fun listRuntimePackages(onResult: (listJson: String) -> Unit) {
        init()
        try {
            executor.execute {
                try {
                    if (!awaitInit()) {
                        onResult("[]")
                        return@execute
                    }
                    val targetDir = File(context.filesDir, "pylibs").apply { mkdirs() }.absolutePath
                    onResult(
                        Python.getInstance().getModule("pip_manager")
                            .callAttr("list_runtime", targetDir).toString()
                    )
                } catch (t: Throwable) {
                    Log.e(TAG, "读取运行时包列表失败", t)
                    onResult("[]")
                }
            }
        } catch (e: RejectedExecutionException) {
            onResult("[]")
        }
    }

    /** Kotlin→Python：线程池内调 cron_helper 校验并算下次触发；非法/异常回 (false, -1)。
     *  tzOffsetSec=Int.MIN_VALUE 表示调用方未带时区（旧版客户端），走 cron_helper 两参旧逻辑。 */
    fun cronEval(cronExpr: String, fromTsSec: Double, tzOffsetSec: Int = Int.MIN_VALUE, onResult: (valid: Boolean, nextAt: Long) -> Unit) {
        init()
        try {
            executor.execute {
                try {
                    if (!awaitInit()) {
                        onResult(false, -1L)
                        return@execute
                    }
                    val mod = Python.getInstance().getModule("cron_helper")
                    val valid = mod.callAttr("validate", cronExpr).toBoolean()
                    val nextAt = if (valid) {
                        if (tzOffsetSec != Int.MIN_VALUE) {
                            mod.callAttr("next_run", cronExpr, fromTsSec, tzOffsetSec).toLong()
                        } else {
                            mod.callAttr("next_run", cronExpr, fromTsSec).toLong()
                        }
                    } else -1L
                    onResult(valid, nextAt)
                } catch (t: Throwable) {
                    Log.e(TAG, "cron 计算异常", t)
                    onResult(false, -1L)
                }
            }
        } catch (e: RejectedExecutionException) {
            onResult(false, -1L)
        }
    }

    /** Kotlin→Python：线程池内调 llm_judge.judge 做 AI 条件判定；异常/未就绪回 false（fail-closed）。 */
    fun llmJudge(question: String, contextText: String, configJson: String, onResult: (pass: Boolean) -> Unit) {
        init()
        try {
            executor.execute {
                try {
                    if (!awaitInit()) {
                        onResult(false)
                        return@execute
                    }
                    val mod = Python.getInstance().getModule("llm_judge")
                    onResult(mod.callAttr("judge", question, contextText, configJson).toBoolean())
                } catch (t: Throwable) {
                    Log.e(TAG, "LLM 条件判定异常", t)
                    onResult(false)
                }
            }
        } catch (e: RejectedExecutionException) {
            onResult(false)
        }
    }

    /** Kotlin→Python：执行工作流。经 workflow_runner.execute_workflow 在 :py 进程执行。 */
    fun executeWorkflow(graphJson: String, nodesDir: String, variablesJson: String, onResult: (ok: Boolean, resultJson: String, error: String) -> Unit) {
        init()
        try {
            executor.execute {
                try {
                    if (!awaitInit()) {
                        onResult(false, "{}", "Python 未初始化")
                        return@execute
                    }
                    val mod = Python.getInstance().getModule("workflow_runner")
                    // 将 variablesJson 字符串解析为 Python dict
                    val jsonMod = Python.getInstance().getModule("json")
                    val variables = jsonMod.callAttr("loads", variablesJson)
                    val resultJson = mod.callAttr("execute_workflow", graphJson, nodesDir, variables).toString()
                    val result = org.json.JSONObject(resultJson)
                    val ok = result.optBoolean("ok", false)
                    val error = result.optString("error", "")
                    onResult(ok, resultJson, error)
                } catch (t: Throwable) {
                    Log.e(TAG, "工作流执行异常", t)
                    onResult(false, "{}", t.message ?: "未知错误")
                }
            }
        } catch (e: RejectedExecutionException) {
            onResult(false, "{}", "线程池已满")
        }
    }

    fun shutdown() {
        executor.shutdownNow()
        controlExecutor.shutdownNow()
    }

    companion object {
        private const val TAG = "PythonExecutor"
        const val NO_LOG = -1L

        /** 并发执行线程数（规格锁定 3）。 */
        private const val POOL_SIZE = 3

        /** 排队上限：超出即拒绝并快速回报失败，避免主进程 Messenger 无限堆积。 */
        private const val QUEUE_CAPACITY = 32
    }
}
