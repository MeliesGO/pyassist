package com.pyassist.engine

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.util.Log
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.os.bundleOf
import com.pyassist.MainActivity
import com.pyassist.PyAssistApp
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.event.BluetoothReceiver
import com.pyassist.trigger.event.BatteryLevelReceiver
import com.pyassist.trigger.event.EventConfig
import com.pyassist.trigger.event.HeadsetReceiver
import com.pyassist.trigger.event.NetworkObserver
import com.pyassist.trigger.event.PowerReceiver
import com.pyassist.trigger.event.ScreenReceiver
import com.pyassist.trigger.event.ShakeDetector
import com.pyassist.trigger.event.UsbReceiver
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Python 执行服务：运行在独立进程 :py 的前台服务，唯一持有 Python 实例；经 Messenger 与主进程收发执行指令与输出。 */
class PythonService : Service() {

    private lateinit var executor: PythonExecutor

    /** 输出路由表：logId → 该执行的发起方 Messenger。
     *  2026-09-29 事故修复：旧设计是全局单槽 clientMessenger——任何一条带 replyTo 的消息
     *  （PIP/CRON/LLM_JUDGE 乃至 :py 进程内驻留组件创建的 ExecutionBus 实例，如随无障碍
     *  服务运行在 :py 的 RecordGeneralizer）都会把全部脚本的输出流抢到自己名下，主进程
     *  总线饿死（AI 页 busy 卡死 6 分钟→「链路中断」墓碑）。现按 logId 归属路由，
     *  一次性请求的应答直接用各自消息的 replyTo，永不触碰执行输出通道。 */
    private val clientLock = Any()
    private val logClients = HashMap<Long, Messenger>()
    /** 兜底：最近一个执行发起方（兼容无 logId 的旧消息路由） */
    private var fallbackClient: Messenger? = null

    /** 主进程回调 Messenger（最近一次 EXECUTE 的 replyTo，诊断用途）。 */
    private var clientMessenger: Messenger? = null
        @Synchronized get
        @Synchronized set

    /** 全部停止后宽限期到期仍活跃任务时触发强制兜底（防重复 Post）。 */
    private var stopAllFallback: Runnable? = null

    /** Step 10：屏幕亮灭与网络变化只能动态注册，跟随引擎服务生命周期（服务死则这两类事件不触发）。 */
    private var screenReceiver: ScreenReceiver? = null
    private var networkObserver: NetworkObserver? = null

    /**
     * Step 10：电源/耳机事件主通道是 Manifest 静态注册；这里是国产 ROM 动态兜底
     * （HyperOS 3 实测静态投递被策略拦截），与静态通道并存时靠跨进程防抖去重。
     */
    private var powerReceiver: PowerReceiver? = null
    private var headsetReceiver: HeadsetReceiver? = null
    private var bluetoothReceiver: BluetoothReceiver? = null

    /** 摇一摇（加速度计）：只能运行时注册，跟随引擎服务生命周期——服务死则摇一摇不触发。
     *  省电：仅在存在启用的 shake EVENT 触发器时才注册传感器（无触发器=加速度计常开白耗电）。 */
    private var shakeDetector: ShakeDetector? = null

    /** 摇一摇触发器复查协程域（进程内轻量轮询，不唤醒设备；跟随触发器增删按需注册/注销传感器）。 */
    private val shakeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 电量阈值监听。 */
    private var batteryLevelReceiver: BatteryLevelReceiver? = null

    /** USB 连接/断开监听。 */
    private var usbReceiver: UsbReceiver? = null

    private val handler = Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            ExecutionBus.MSG_EXECUTE -> {
                if (DEBUG_CLIENT) Log.w(TAG, "clientMessenger 覆写: ${clientMessenger?.hashCode()} → ${msg.replyTo?.hashCode()} (pid=${android.os.Process.myPid()})")
                clientMessenger = msg.replyTo
                // 按 logId 归属输出：该执行的输出/终态只回给发起方，他人覆写不影响
                synchronized(clientLock) {
                    logClients[msg.data.getLong(ExecutionBus.KEY_LOG_ID, -1L)] = msg.replyTo
                    fallbackClient = msg.replyTo
                }
                val d = msg.data
                val scriptName = d.getString(ExecutionBus.KEY_SCRIPT_NAME).orEmpty()
                if (scriptName.isNotEmpty()) updateNotification("正在运行：$scriptName")
                executor.execute(
                    scriptId = d.getLong(ExecutionBus.KEY_SCRIPT_ID),
                    scriptPath = d.getString(ExecutionBus.KEY_SCRIPT_PATH).orEmpty(),
                    extrasJson = d.getString(ExecutionBus.KEY_EXTRAS_JSON).orEmpty(),
                    logId = d.getLong(ExecutionBus.KEY_LOG_ID)
                )
            }
            // 任务级取消（Phase 1）：按 logId 置位取消令牌并注入 ScriptCancelled，不杀进程、不连坐
            ExecutionBus.MSG_CANCEL_EXECUTION -> {
                val logId = msg.data.getLong(ExecutionBus.KEY_LOG_ID, -1L)
                val reason = msg.data.getString(ExecutionBus.KEY_CANCEL_REASON).orEmpty()
                executor.cancelTask(logId, reason)
            }
            // 强制兜底（仅取消宽限期到期仍卡死时由主进程发）：直接杀 :py 进程，所有 Python 任务连坐
            ExecutionBus.MSG_STOP -> forceStopProcess("MSG_STOP 强制兜底")
            // pip 安装：排进 PythonExecutor 的 3 线程池，与脚本执行共池（GIL 串行化实际 Python 工作）
            ExecutionBus.MSG_PIP_INSTALL -> {
                // 一次性应答：不回写输出路由槽，直接答回发起方（2026-09-29 输出劫持修复）
                val replyTo = msg.replyTo
                executor.installPackage(
                    msg.data.getString(ExecutionBus.KEY_PACKAGE).orEmpty()
                ) { ok, message, listJson ->
                    sendTo(replyTo, Message.obtain(null, ExecutionBus.MSG_PIP_RESULT).apply {
                        data = bundleOf(
                            ExecutionBus.KEY_PIP_OK to ok,
                            ExecutionBus.KEY_PIP_MESSAGE to message,
                            ExecutionBus.KEY_PIP_LIST_JSON to listJson
                        )
                    })
                }
            }
            ExecutionBus.MSG_PIP_LIST -> {
                val replyTo = msg.replyTo
                executor.listRuntimePackages { listJson ->
                    sendTo(replyTo, Message.obtain(null, ExecutionBus.MSG_PIP_LIST_RESULT).apply {
                        data = bundleOf(ExecutionBus.KEY_PIP_LIST_JSON to listJson)
                    })
                }
            }
            // Step 9：cron 校验/下次触发计算，排进 PythonExecutor 线程池（Chaquopy 线程纪律：py.* 只在池线程）
            ExecutionBus.MSG_CRON_EVAL -> {
                val replyTo = msg.replyTo
                executor.cronEval(
                    msg.data.getString(ExecutionBus.KEY_CRON_EXPR).orEmpty(),
                    msg.data.getDouble(ExecutionBus.KEY_CRON_FROM_TS),
                    // 缺省回退 Int.MIN_VALUE = 旧版客户端未带时区，Python 侧按 UTC 旧逻辑兜底
                    msg.data.getInt(ExecutionBus.KEY_CRON_TZ_OFFSET, Int.MIN_VALUE)
                ) { valid, nextAt ->
                    sendTo(replyTo, Message.obtain(null, ExecutionBus.MSG_CRON_EVAL_RESULT).apply {
                        data = bundleOf(
                            ExecutionBus.KEY_CRON_VALID to valid,
                            ExecutionBus.KEY_CRON_NEXT_AT to nextAt
                        )
                    })
                }
            }
            // P2：AI 触发条件判定，排进 PythonExecutor 线程池（Chaquopy 线程纪律），走 llm_judge
            ExecutionBus.MSG_LLM_JUDGE -> {
                val replyTo = msg.replyTo
                executor.llmJudge(
                    msg.data.getString(ExecutionBus.KEY_LLM_QUESTION).orEmpty(),
                    msg.data.getString(ExecutionBus.KEY_LLM_CONTEXT).orEmpty(),
                    msg.data.getString(ExecutionBus.KEY_LLM_CONFIG).orEmpty()
                ) { pass ->
                    sendTo(replyTo, Message.obtain(null, ExecutionBus.MSG_LLM_JUDGE_RESULT).apply {
                        data = bundleOf(ExecutionBus.KEY_LLM_PASS to pass)
                    })
                }
            }
            // 工作流执行：排进 PythonExecutor 线程池，由 workflow_runner.execute_workflow 执行
            ExecutionBus.MSG_WORKFLOW_EXECUTE -> {
                val replyTo = msg.replyTo
                val d = msg.data
                executor.executeWorkflow(
                    graphJson = d.getString(ExecutionBus.KEY_WORKFLOW_GRAPH_JSON).orEmpty(),
                    nodesDir = d.getString(ExecutionBus.KEY_WORKFLOW_NODES_DIR).orEmpty(),
                    variablesJson = d.getString(ExecutionBus.KEY_WORKFLOW_VARIABLES_JSON).orEmpty()
                ) { ok, resultJson, error ->
                    sendTo(replyTo, Message.obtain(null, ExecutionBus.MSG_WORKFLOW_RESULT).apply {
                        data = bundleOf(
                            ExecutionBus.KEY_WORKFLOW_OK to ok,
                            ExecutionBus.KEY_WORKFLOW_RESULT_JSON to resultJson,
                            "error" to error
                        )
                    })
                }
            }
        }
        true
    }

    private val messenger = Messenger(handler)

    override fun onCreate() {
        super.onCreate()
        // 启动即转前台服务：无脚本运行时显示"待命"
        startForegroundNow(TEXT_IDLE)
        executor = PythonExecutor(this, ::sendOutput, ::sendStatus)
        // 延迟初始化：不在此处调用 executor.init()，首次执行时自动初始化
        // Step 10：动态事件源（屏幕亮灭 + 网络变化 + 电源/耳机国产 ROM 兜底），触发走 EventTriggerDispatcher
        screenReceiver = ScreenReceiver.register(this)
        networkObserver = NetworkObserver(this).also { it.register() }
        powerReceiver = PowerReceiver.register(this)
        headsetReceiver = HeadsetReceiver.register(this)
        // 蓝牙连接监听需要 BLUETOOTH_CONNECT（API 31+ 权限保护广播）；
        // 权限被系统回收时注册会抛 SecurityException，单独兜底避免拖垮服务启动
        bluetoothReceiver = try {
            BluetoothReceiver.register(this)
        } catch (t: Throwable) {
            Log.w(TAG, "蓝牙连接监听注册失败（检查蓝牙权限）: $t")
            null
        }
        // 摇一摇：加速度计监听按需注册——仅当存在启用的 shake 触发器才开传感器（省电止血）。
        // 触发器写入口分散多进程，无单一变更信号，故进程内 60s 轻量复查跟随增删（不唤醒设备）。
        shakeDetector = ShakeDetector(this)
        shakeScope.launch {
            while (isActive) {
                runCatching { refreshShakeRegistration() }
                    .onFailure { Log.w(TAG, "摇一摇触发器复查失败", it) }
                delay(SHAKE_RECHECK_MS)
            }
        }
        // 电量阈值监听
        batteryLevelReceiver = BatteryLevelReceiver.register(this)
        // USB 连接/断开
        usbReceiver = UsbReceiver.register(this)
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    /**
     * R4 长任务：前台通知「全部停止」按钮入口——先向所有活动脚本发任务级取消，
     * 宽限期到期仍有任务未退出才强制停 :py 进程兜底。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_ALL) {
            handleStopAll()
        }
        return START_STICKY
    }

    private fun handleStopAll() {
        val active = executor.activeLogIdsSnapshot()
        if (active.isEmpty()) {
            updateNotification(TEXT_IDLE)
            return
        }
        updateNotification("正在停止")
        executor.cancelAllActive(ExecutionCancelPolicy.REASON_STOP_ALL)
        stopAllFallback?.let { handler.removeCallbacks(it) }
        val fallback = Runnable {
            stopAllFallback = null
            if (executor.activeLogIdsSnapshot().isNotEmpty()) {
                forceStopProcess("全部停止宽限期(${ExecutionCancelPolicy.GRACE_MS}ms)到期仍有任务未退出")
            }
        }
        stopAllFallback = fallback
        handler.postDelayed(fallback, ExecutionCancelPolicy.GRACE_MS)
    }

    /** 唯一强制停止出口：杀 :py 进程（并发 Python 任务连坐，主进程断开兜底收尾）。 */
    private fun forceStopProcess(reason: String) {
        Log.w(TAG, "强制停止 :py 进程：$reason")
        Process.killProcess(Process.myPid())
    }

    /** 复查启用的 shake EVENT 触发器：有则注册加速度计、无则注销（幂等）。Room 两进程共享，IO 协程查。 */
    private suspend fun refreshShakeRegistration() {
        val ep = EntryPointAccessors.fromApplication(this, AppEntryPoint::class.java)
        val hasShake = ep.triggerDao().getEnabled().any {
            it.type == TriggerManager.TYPE_EVENT &&
                EventConfig.parse(it.configJson)?.event == EventConfig.SHAKE
        }
        val det = shakeDetector ?: return
        if (hasShake) det.register() else det.unregister()
    }

    override fun onDestroy() {
        // Step 10：注销动态事件源
        screenReceiver?.let { ScreenReceiver.unregister(this, it) }
        screenReceiver = null
        networkObserver?.unregister()
        networkObserver = null
        powerReceiver?.let { PowerReceiver.unregister(this, it) }
        powerReceiver = null
        headsetReceiver?.let { HeadsetReceiver.unregister(this, it) }
        headsetReceiver = null
        bluetoothReceiver?.let { BluetoothReceiver.unregister(this, it) }
        bluetoothReceiver = null
        shakeDetector?.unregister()
        shakeDetector = null
        shakeScope.cancel()
        batteryLevelReceiver?.let { BatteryLevelReceiver.unregister(this, it) }
        batteryLevelReceiver = null
        usbReceiver?.let { UsbReceiver.unregister(this, it) }
        usbReceiver = null
        stopAllFallback?.let { handler.removeCallbacks(it) }
        stopAllFallback = null
        if (::executor.isInitialized) executor.shutdown()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    /** Kotlin→主进程：转发脚本输出。 */
    private fun sendOutput(logId: Long, tag: String, text: String) {
        send(Message.obtain(null, ExecutionBus.MSG_OUTPUT).apply {
            data = bundleOf(
                ExecutionBus.KEY_LOG_ID to logId,
                ExecutionBus.KEY_TAG to tag,
                ExecutionBus.KEY_TEXT to text
            )
        })
    }

    /** Kotlin→主进程：回报执行结束状态（SUCCESS/FAILED），常驻通知恢复"待命"。 */
    private fun sendStatus(logId: Long, status: String) {
        updateNotification(TEXT_IDLE)
        send(Message.obtain(null, ExecutionBus.MSG_STATUS).apply {
            data = bundleOf(
                ExecutionBus.KEY_LOG_ID to logId,
                ExecutionBus.KEY_STATUS to status
            )
        })
    }

    private fun send(msg: Message) {
        // 按 logId 归属路由输出/终态：该执行只回给它的发起方；终态后清理归属
        val logId = msg.data.getLong(ExecutionBus.KEY_LOG_ID, -1L)
        val target = synchronized(clientLock) {
            val t = (if (logId > 0) logClients[logId] else null) ?: fallbackClient
            if (msg.what == ExecutionBus.MSG_STATUS && logId > 0) logClients.remove(logId) // 终态后清理归属
            t
        }
        try {
            target?.send(msg)
        } catch (_: RemoteException) {
            // 主进程已消亡，输出无处可去，忽略
        }
    }

    /** 一次性应答的安全发送（发起方可能已消亡） */
    private fun sendTo(target: Messenger?, msg: Message) {
        try {
            target?.send(msg)
        } catch (_: RemoteException) {
        }
    }

    /** 首次转前台：targetSdk 34 要求带类型调用。 */
    private fun startForegroundNow(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** 更新常驻通知文案（待命 / 正在运行：脚本名）。无通知权限时静默失败，不影响服务存活。 */
    private fun updateNotification(text: String) {
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: SecurityException) {
        }
    }

    private fun buildNotification(text: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PythonService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // 常驻通知双态（锁屏 Public 脱敏 + 解锁 Private 自定义）
        return com.pyassist.ui.NotificationStyle.build(
            ctx = this,
            channelId = PyAssistApp.CHANNEL_ENGINE,
            title = "PyAssist",
            status = if (text == TEXT_IDLE) "待命" else "运行中",
            detailLines = listOf(text, "长按可展开更多"),
            lockText = if (text == TEXT_IDLE) "待命" else "运行中",
            actions = listOf(
                "全部停止" to stopIntent,
                "打开" to pendingIntent
            ),
            accent = com.pyassist.ui.NotificationStyle.BRAND_COLOR
        )
    }

    companion object {
        private const val TAG = "PythonService"
        private const val NOTIFICATION_ID = 1
        private const val TEXT_IDLE = "待命"

        /** clientMessenger 覆写诊断：定位「双进程双 ExecutionBus 实例抢输出槽」事件 */
        private const val DEBUG_CLIENT = false

        /** 长任务前台通知「全部停止」按钮的 service action。 */
        const val ACTION_STOP_ALL = "com.pyassist.action.STOP_PY"

        /** 摇一摇触发器复查间隔（ms）：进程内轻量轮询跟随触发器增删，不唤醒设备（传感器只在有触发器时开）。 */
        private const val SHAKE_RECHECK_MS = 60_000L
    }
}
