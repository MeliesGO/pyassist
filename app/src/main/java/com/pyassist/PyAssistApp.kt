package com.pyassist

import android.app.ActivityManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.PythonService
import com.pyassist.node.NodeBuiltinLoader
import com.pyassist.trigger.http.HttpTriggerServer
import com.pyassist.webide.WebIdeServer
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Application 入口：Hilt 根组件宿主，创建通知渠道，主进程启动时做一次日志自动清理。（Python 不在此初始化，引擎在 :py 进程服务内启动。）
 *  实现 androidx.work.Configuration.Provider：WorkManager 单例是按进程分开的，默认 initializer 只在
 *  主进程初始化；:py 进程（agent 建定时触发器走 ScheduleCoordinator→WorkScheduler）getInstance 会抛
 *  "WorkManager is not initialized properly"（真机复现，logId 2277）。实现本接口后 getInstance 在
 *  任意进程按需懒初始化，:py 进程的 WorkManager 调用恢复可用。 */
@HiltAndroidApp
class PyAssistApp : Application(), androidx.work.Configuration.Provider {

    /** WorkManager 默认配置（与默认 initializer 等价）；:py 进程首次 getInstance 时经此懒初始化。 */
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().build()

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        // 前后台跟踪（替代 lifecycle-process 依赖：AI 任务完成的后台悬浮通知判定等用）
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) { startedActivities++ }
            override fun onActivityStopped(activity: android.app.Activity) {
                if (startedActivities > 0) startedActivities--
            }
            override fun onActivityCreated(a: android.app.Activity, s: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, s: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
        createNotificationChannels()
        // Shizuku（完全可选，改进方向 8）：官方要求 enableMultiProcessSupport 尽早调——
        // 主进程开广播转发，:py 进程拉取/订阅 binder；缺席时静默跳过
        try {
            com.pyassist.api.ShizukuBridge.initProcess(this, isMainProcess())
        } catch (t: Throwable) {
            android.util.Log.w("PyAssistApp", "Shizuku 初始化失败: $t")
        }
        // 网口分权多 token：首启把旧共用 token 复制到三个网口键位（幂等，已初始化的键不覆盖）；
        // 须在服务启动前完成，保证首轮请求即按新键位校验
        if (isMainProcess()) {
            try {
                com.pyassist.data.NetTokenStore.migrateIfNeeded(this)
            } catch (t: Throwable) {
                android.util.Log.w("PyAssistApp", "网口 token 迁移失败: $t")
            }
        }
        startEngineService()
        startHttpTriggerServer()
        startWebIdeServer()
        cleanupRunLogs()
        // 产物归工作区 P0：主进程启动对账（外部放入/改名/失踪的脚本文件 ↔ DB 索引），IO 协程，幂等
        startWorkspaceReconcile()
        // 人格卡：首启播种预置卡（伊迪丝/效率工具人/学业搭子），IO 协程，幂等
        seedPersonas()
        // E1：存量技能定时触发器哨兵迁移（宿主脚本 → scriptId=0 直挂），IO 协程，幂等
        migrateSkillScheduleTriggers()
        // 内置 Ubuntu P3：MCP 托管服务冷启动自拉起（已安装端点常驻 + 自启标记的直接拉起，IO 协程，幂等）
        warmupUbuntuMcp()
        // Docker 镜像直跑 Phase1：docker 服务冷启动按 autostart 重拉（主进程 proot 托管，IO 协程，幂等）
        warmupDockerServices()
        // 内置节点注册只跑主进程：:py 进程也会创建 Application，双进程并发 load()
        // 会对 nodes 表 check-then-insert 竞态出重复行（真机出现过节点选择器重复条目）
        if (isMainProcess()) NodeBuiltinLoader.load(this)
        // P0 spike：zvec 引擎自检（仅 debug 包、仅主进程；结果打 logcat TAG=ZvecSelfTest，稳定后移除）
        if (BuildConfig.DEBUG && isMainProcess()) {
            appScope.launch {
                val report = try {
                    "PASS\n" + com.pyassist.engine.zvec.ZvecEngine.selfTest(filesDir)
                } catch (t: Throwable) {
                    "FAIL: ${t.message ?: t.javaClass.simpleName}"
                }
                android.util.Log.i("ZvecSelfTest", report)
            }
        }
        // Step 20：内部事件触发监听（pybus emit → 拉起挂了对应 topic 触发器的脚本/工作流）
        startPyEventDispatcher()
        // A+B Phase 3：每日反思排程（WorkManager 周期任务，开关/时刻在 prefs，默认开 21:00）
        if (isMainProcess()) {
            try {
                com.pyassist.trigger.reflect.ReflectionScheduler.init(this)
                // 一次性清理：每日观察蒸馏子系统已删除（S1a），取消存量设备上遗留的周期任务
                // （不取消则 WorkManager 每次点火都因 ObserverWorker 类不存在而失败，徒留噪音）
                androidx.work.WorkManager.getInstance(this).cancelUniqueWork("observer_daily")
                // 目标引擎：每日目标推进排程（早 8:00，开关在 goal_prefs）
                com.pyassist.trigger.reflect.GoalScheduler.init(this)
                // P3 记忆蒸馏：每 3 天凌晨 3:30（避开反思时段）结构清理 agent 私有记忆 + dspace 留存裁剪
                com.pyassist.trigger.reflect.MemDistillScheduler.init(this)
                // 夜循环总线：22:00 主批（实验分析→技能编译→心智日批）+ 02:30 训练批（充电时）
                com.pyassist.trigger.reflect.NightOpsScheduler.init(this)
                // 常驻心跳（第二刀）：原四条 15min 周期任务（时间线采集/Watch 巡查/常驻问答/时光机索引）
                // 合并成一条对齐心跳 residency_heartbeat（4 醒→1 醒），零对象族自动冻结；init 内先 cancel 旧四条迁移
                com.pyassist.trigger.schedule.ResidencyHeartbeat.init(this)
                // Watch 事件观察：file:// 目录观察器按表挂载（notify:// 走 NotifyListenerService 直调）
                com.pyassist.trigger.watch.WatchFileObserver.reload(this)
                // 主动闭环：每晚 22:30 行为模式挖掘（时光机/时间线规律 → 建议收件箱，完成 chat_post 进聊天页）
                com.pyassist.trigger.reflect.PatternMiningScheduler.init(this)
                // 主动智能 P0：早安/晚安/深夜三档定时开口（眼色闸+人格语气，docs/主动智能施工方案.md）
                com.pyassist.trigger.reflect.ProactiveScheduler.init(this)
                // 地理围栏触发器：被动定位监听 + 15 分钟兜底取位排程（无围栏时评估空转，幂等）
                com.pyassist.trigger.geofence.GeoFenceMonitor.init(this)
                // B3 任务队列：主进程调度引擎（@Singleton 实例化即启动残留清扫 + 30s 调度循环）
                EntryPointAccessors.fromApplication(this, AppEntryPoint::class.java).jobQueue()
                // P1 自动备份：每日凌晨 3:00 全量备份（模式在 autobackup_prefs，轮转保留 5 份）
                com.pyassist.data.AutoBackupScheduler.init(this)
                // P1：zvec 句柄进程级缓存预热（后台线程，不阻塞启动；首个真实请求不付 open 成本）
                Thread({ com.pyassist.api.VectorDbApi(this).prewarm() }, "vdb-prewarm")
                    .apply { isDaemon = true }.start()
                // 一次性修复（cron_tz_fix_v1）：:py 进程时区恒 UTC 导致的 cron 墙钟偏差修复后，
                // 存量 SCHEDULE 触发器的闹钟/nextRunAt 全是旧值，按设备时区整体重排一遍；
                // 此后单次闹钟链自愈。失败不写 flag，下次冷启动重试
                val prefs = getSharedPreferences("pyassist_prefs", MODE_PRIVATE)
                if (!prefs.getBoolean("cron_tz_fix_v1", false)) {
                    appScope.launch {
                        try {
                            val ep = EntryPointAccessors.fromApplication(
                                applicationContext, AppEntryPoint::class.java
                            )
                            val calc = ep.nextRunCalculator()
                            ep.triggerDao().getEnabled()
                                .filter { it.type == com.pyassist.trigger.TriggerManager.TYPE_SCHEDULE }
                                .forEach {
                                    com.pyassist.trigger.schedule.ScheduleCoordinator
                                        .apply(applicationContext, it, calc)
                                }
                            prefs.edit().putBoolean("cron_tz_fix_v1", true).apply()
                        } catch (t: Throwable) {
                            android.util.Log.w("PyAssistApp", "cron 时区重排失败: $t")
                        }
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.w("PyAssistApp", "反思排程失败: $t")
            }
        }
        // Step 45：快捷入口（磁贴/小组件）迁移与终态联动
        startShortcutCenterInfra()
        // Step 15：语音唤醒服务不在此拉起——microphone 类型前台服务在进程启动态拉起会
        // SecurityException（真机验证），恢复入口在 MainActivity.onResume 与设置页开关
    }

    /**
     * 主进程启动时拉起 Web IDE 服务（Ktor CIO，端口 8766，开关存 SharedPreferences，默认开）。
     * 与 HTTP 触发服务同生命周期：跑在主进程，进程被杀服务即下线；:py 进程不启动。
     */
    private fun startWebIdeServer() {
        if (!isMainProcess()) return
        try {
            if (WebIdeServer.isEnabled(this)) WebIdeServer.start(this)
        } catch (t: Throwable) {
            android.util.Log.w("PyAssistApp", "Web IDE 服务启动失败: $t")
        }
    }

    /**
     * 主进程启动时拉起 HTTP 局域网触发服务（开关存 SharedPreferences，默认开）。
     * 服务跑在主进程：进程被杀服务即下线；:py 进程不启动（UI 开关也只操作主进程实例）。
     */
    private fun startHttpTriggerServer() {
        if (!isMainProcess()) return
        try {
            if (HttpTriggerServer.isEnabled(this)) HttpTriggerServer.start(this)
        } catch (t: Throwable) {
            android.util.Log.w("PyAssistApp", "HTTP 触发服务启动失败: $t")
        }
    }

    /**
     * 日志自动清理（保留最近 7 天 + 最新 500 条），主进程启动时 IO 协程执行一次。
     * :py 进程（PythonService 所在）也会创建 Application 实例，用进程名判断只在主进程跑。
     */
    private fun cleanupRunLogs() {
        if (!isMainProcess()) return
        appScope.launch {
            try {
                EntryPointAccessors.fromApplication(this@PyAssistApp, AppEntryPoint::class.java)
                    .logRepository().cleanup()
            } catch (t: Throwable) {
                android.util.Log.w("PyAssistApp", "日志自动清理失败: $t")
            }
        }
    }

    /** 工作区对账（仅主进程，IO 协程）：扫 `<ws>/scripts|workflows|nodes` 登记外部变更，
     *  再跑 WebApp 容器族对账（manifest.uuid 补写/改名跟随）与面板定义迁入（旧 filesDir/scripts
     *  下面板目录 → `<ws>/panels`）；随后挂 FileObserver 实时感知外部变更。
     *  SAF 自选目录权限被收回/不可达时临时回落默认根 + toast（配置保留，重新授权即恢复）。
     *  失败吞掉，下次冷启动重试（幂等）。 */
    private fun startWorkspaceReconcile() {
        if (!isMainProcess()) return
        appScope.launch {
            try {
                val ep = EntryPointAccessors.fromApplication(this@PyAssistApp, AppEntryPoint::class.java)
                val ws = ep.workspaceManager()
                val health = ws.rootHealth()
                if (health is com.pyassist.data.WorkspaceManager.RootHealth.SafLost) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(
                            this@PyAssistApp,
                            "自选工作区目录不可达（权限可能被收回），已临时回落默认位置；重新选择即可恢复",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
                ws.reconcile()
                ep.webAppScriptSync().reconcileContainers()
                val panelsMoved = ws.adoptLegacyPanels()
                if (panelsMoved > 0) android.util.Log.i("PyAssistApp", "面板定义迁入工作区：$panelsMoved 个")
                // 插件化运行时 P0：扫 plugins/<id>/manifest.json 注册/反登记六面（幂等）
                val pluginsChanged = ep.pluginStore().reconcile()
                if (pluginsChanged > 0) android.util.Log.i("PyAssistApp", "插件对账变更：$pluginsChanged 个")
                ep.workspaceWatcher().start()
            } catch (t: Throwable) {
                android.util.Log.w("PyAssistApp", "工作区对账失败: $t")
            }
        }
    }

    /** 人格卡播种（仅主进程，IO 协程）：ensureSeeded 幂等（缺的预置卡才插，已存在不动），
     *  失败吞掉，下次冷启动重试。 :py 进程也会创建 Application，双进程并发播种会竞态出重复行。 */
    private fun seedPersonas() {
        if (!isMainProcess()) return
        appScope.launch {
            runCatching { com.pyassist.data.PersonaStore.ensureSeeded(this@PyAssistApp) }
                .onFailure { android.util.Log.w("PyAssistApp", "人格卡播种失败: $it") }
        }
    }

    /**
     * E1 一次性迁移（仅主进程，IO 协程，幂等）：仍挂在「语音助手（内置）」宿主脚本上的存量技能
     * 定时触发器改挂 scriptId=0 哨兵（internal:assistant 直挂）。VoiceCommandDispatcher 的旧实体
     * 清理等迁移摘完引用才放行；执行链按 configJson.skill_template 识别，迁移只改库行不重排闹钟。
     * 失败吞掉，下次冷启动重试（迁移幂等）。
     */
    private fun migrateSkillScheduleTriggers() {
        if (!isMainProcess()) return
        appScope.launch {
            try {
                val n = EntryPointAccessors.fromApplication(this@PyAssistApp, AppEntryPoint::class.java)
                    .skillRepository().migrateLegacyHostTriggers()
                if (n > 0) android.util.Log.i("PyAssistApp", "技能定时触发器哨兵迁移完成：$n 条")
            } catch (t: Throwable) {
                android.util.Log.w("PyAssistApp", "技能定时触发器迁移失败: $t")
            }
        }
    }

    /** 内置 Ubuntu P3：MCP 托管服务冷启动自拉起（仅主进程；内部延迟 5s 等环境，未就绪跳过——
     *  深链/小组件会频繁拉起 App，下次冷启动再试；全部调用幂等）。 */
    private fun warmupUbuntuMcp() {
        if (!isMainProcess()) return
        appScope.launch {
            try {
                EntryPointAccessors.fromApplication(this@PyAssistApp, AppEntryPoint::class.java)
                    .ubuntuMcpProxy().warmupOnAppStart()
            } catch (t: Throwable) {
                android.util.Log.w("PyAssistApp", "MCP 托管自拉起失败: $t")
            }
        }
    }

    /** Docker 镜像直跑 Phase1：docker 服务冷启动按 autostart 重拉（仅主进程；不依赖 Ubuntu 环境——
     *  proot 二进制在 APK nativeLibraryDir，镜像 rootfs 是 umoci 解出的独立目录树；逐服务容错、幂等）。 */
    private fun warmupDockerServices() {
        if (!isMainProcess()) return
        appScope.launch {
            try {
                EntryPointAccessors.fromApplication(this@PyAssistApp, AppEntryPoint::class.java)
                    .dockerRuntime().warmupOnAppStart()
            } catch (t: Throwable) {
                android.util.Log.w("PyAssistApp", "Docker 服务自拉起失败: $t")
            }
        }
    }

    /** Step 20：内部事件触发分发，只在主进程启动（:py 进程不监听自己的输出行）。 */
    private fun startPyEventDispatcher() {
        if (!isMainProcess()) return
        try {
            EntryPointAccessors.fromApplication(this, AppEntryPoint::class.java)
                .pyEventDispatcher().start()
        } catch (t: Throwable) {
            android.util.Log.w("PyAssistApp", "内部事件分发器启动失败: $t")
        }
    }

    /**
     * Step 45：快捷入口基础设施（仅主进程）：
     * ① 旧磁贴/小组件绑定存储迁移（迁移发生时顺手清掉 Room 里旧的磁贴触发器行——绑定已挪到「快捷入口」页）；
     * ② RunFinishNotifier 终态联动（小组件「上次 ✓/✗」与磁贴刷新）。
     */
    private fun startShortcutCenterInfra() {
        if (!isMainProcess()) return
        try {
            val migrated = com.pyassist.trigger.manual.ShortcutBindingStore.migrate(this)
            val entryPoint = EntryPointAccessors.fromApplication(this, AppEntryPoint::class.java)
            if (migrated) {
                appScope.launch {
                    runCatching { entryPoint.triggerDao().deleteByType(com.pyassist.trigger.TriggerManager.TYPE_MANUAL_TILE) }
                }
            }
            entryPoint.runFinishNotifier().start()
        } catch (t: Throwable) {
            android.util.Log.w("PyAssistApp", "快捷入口初始化失败: $t")
        }
    }

    /** 进程名 == 包名即主进程；取不到进程名时按主进程处理（清理幂等，重复执行无害）。 */
    private fun isMainProcess(): Boolean {
        val pid = android.os.Process.myPid()
        val am = getSystemService(ActivityManager::class.java)
        val name = am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
        return name == null || name == packageName
    }

    /**
     * App 进程启动时拉起 :py 引擎前台服务（待命状态）。
     * 动态事件监听（屏幕/蓝牙/电源兜底）都挂在该服务上，它活着事件触发才可靠；
     * 前台服务下系统一般不杀。进程被广播等后台拉起时 startForegroundService 可能
     * 抛 BackgroundServiceStartNotAllowedException，吞掉即可（下次前台启动会再拉）。
     */
    private fun startEngineService() {
        try {
            startForegroundService(Intent(this, PythonService::class.java))
        } catch (t: Throwable) {
            android.util.Log.w("PyAssistApp", "引擎服务拉起失败（后台启动限制，下次前台启动重试）: $t")
        }
    }

    /** 引擎常驻通知渠道（LOW 无铃声）+ 脚本结果通知渠道（DEFAULT）。 */
    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_ENGINE, "引擎运行状态", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Python 引擎前台服务的常驻通知"
                    setSound(null, null)
                },
                NotificationChannel(CHANNEL_RESULT, "脚本运行结果", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "脚本执行结果与脚本内 notify() 发出的通知"
                },
                // F2 后台任务：Agent 长任务完成提醒，HIGH 重要性 → 悬浮（heads-up）通知
                NotificationChannel(CHANNEL_AGENT, "Agent 任务提醒", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "语音 Agent 后台任务完成/失败时的悬浮通知"
                },
                // 主动消息静默档（日报/免打扰/前台）：入栏可见但不响铃，保证「发了主动消息」永远有痕迹
                NotificationChannel(CHANNEL_CHAT_QUIET, "AI 主动消息（静默）", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "AI 主动消息静默入栏通知，不响铃不悬浮"
                    setSound(null, null)
                    enableVibration(false)
                }
            )
        )
    }

    companion object {
        const val CHANNEL_ENGINE = "channel_engine"
        const val CHANNEL_RESULT = "channel_result"
        const val CHANNEL_AGENT = "channel_agent"
        const val CHANNEL_CHAT_QUIET = "channel_chat_quiet"

        /** 前台 Activity 计数（>0 = App 在前台；AI 任务完成悬浮提醒等前后台判定用）。 */
        @Volatile
        private var startedActivities = 0

        /** App 是否有前台 Activity（AI 页定稿的后台完成提醒判定；进程内可靠）。 */
        fun isForeground(): Boolean = startedActivities > 0
    }
}
