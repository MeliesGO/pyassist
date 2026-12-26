package com.pyassist.trigger.notify

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.pyassist.data.db.TriggerEntity
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerLogRecorder
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.condition.ConditionChecker
import org.json.JSONObject
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 通知监听服务（Step 11）：系统通知到达/被移除 → 提取包名/标题/正文 → NotifyFilterStore 匹配
 * 过滤规则 → 命中则经 TriggerManager fire 绑定脚本。
 * 到达通路（removed=false）为旧行为；移除通路（C2，NotifyConfig.removed=true 的规则）在
 * onNotificationRemoved 触发，extras 带 KEY_REMOVED=1（下载完成/已读撤下类信号）。
 * 通话类通知（channelId 含 voip/call）经 CallNotifDebounce 60s 窗口防抖：响铃期反复更新只触发首次。
 * 依赖经 EntryPointAccessors 获取（不用字段注入，原因见 AppEntryPoint 的说明）。
 */
class NotifyListenerService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 通话类通知防抖：响铃期反复更新重投，同一通话 60s 窗口内只触发一次脚本。 */
    private val callDebounce = CallNotifDebounce()

    /** 每包重扇出限流：60s 内同包最多 40 次「叫醒 :py」（记忆/开口/Watch/触发器）；超出只镜像留痕。 */
    private val packageRate = PackageRateLimiter(40, 60_000L)

    /** 去重缓存：最近 3 秒内已处理的通知 key → 处理时间。防 ROM 重复投递。 */
    private val recentKeys = LinkedHashMap<String, Long>(64, 0.75f, true)
    private fun isDuplicate(key: String): Boolean {
        val now = System.currentTimeMillis()
        // 清理过期条目
        recentKeys.entries.removeIf { now - it.value > 3000 }
        if (key in recentKeys) return true
        recentKeys[key] = now
        return false
    }

    override fun onListenerConnected() {
        Log.i(TAG, "通知监听服务已被系统绑定")
        // 通知内联回复/动作操作面（NotifyActions）经 NotifyOpsService（主进程 Messenger）取用本实例
        activeInstance = this
    }

    override fun onListenerDisconnected() {
        Log.w(TAG, "通知监听服务已断开，尝试请求重新绑定")
        // HyperOS 等国产 ROM 可能杀掉服务后不自动重连，主动请求重绑
        try {
            requestRebind(ComponentName(this, NotifyListenerService::class.java))
        } catch (t: Throwable) {
            Log.e(TAG, "请求重绑失败", t)
        }
    }

    /**
     * 勿扰模式切换（A 组：DND 无广播，通知监听服务的该回调是唯一系统级通道）。
     * filter ∈ {PRIORITY, NONE, ALARMS} = 开启勿扰；ALL/UNKNOWN = 关闭。
     * 分发走 EventTriggerDispatcher（3 秒防抖天然覆盖快速开关抖动）。
     */
    override fun onInterruptionFilterChanged(filter: Int) {
        super.onInterruptionFilterChanged(filter)
        val event = when (filter) {
            android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            android.app.NotificationManager.INTERRUPTION_FILTER_NONE,
            android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS ->
                com.pyassist.trigger.event.EventConfig.DND_ON
            android.app.NotificationManager.INTERRUPTION_FILTER_ALL,
            android.app.NotificationManager.INTERRUPTION_FILTER_UNKNOWN ->
                com.pyassist.trigger.event.EventConfig.DND_OFF
            else -> return
        }
        com.pyassist.trigger.event.EventTriggerDispatcher
            .dispatch(this, event, mapOf("filter" to filter.toString()))
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val packageName = sbn.packageName ?: return
        // 防死循环（硬编码，不可配置）：脚本 notify() 发的本 App 通知不得再触发脚本
        if (packageName == OWN_PACKAGE) return
        val extras = sbn.notification?.extras
        // getCharSequence 兼容部分 ROM 写入 SpannableString 的情况，避免类型强转崩溃
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        // 去重：同一通知 3 秒内不重复触发（防 ROM 重复投递 / 通知更新）。
        // 键不含 postTime——ROM 更新型重投（同内容刷新 postTime）不再穿透去重造成风暴。
        val dedupKey = "$packageName|$title|$text"
        if (isDuplicate(dedupKey)) return
        // 每包重扇出限流：超频时只镜像留痕，不再叫醒 :py（记忆/开口/Watch/触发器全节流）
        val throttled = !packageRate.allow(packageName, System.currentTimeMillis())
        val appCtx = applicationContext
        scope.launch {
            try {
                // F 静音规则：命中的通知照样镜像 dspace（muted=1 留痕可回溯），
                // 但立即撤下通知栏、不再触发任何脚本（降噪语义）
                val muted = NotifyMuteStore.get(appCtx).matches(packageName, title, text)
                // A+B 观察聚合器：全部外部通知（去重后）进 DataSpace「notify」空间——
                // Phase 3 反思 agent 的信号源（"快递通知出现 3 次"）；尽力而为
                com.pyassist.data.DataSpaceWriter.append(
                    appCtx, "notify",
                    org.json.JSONObject()
                        .put("package", packageName)
                        .put("title", title.take(60))
                        .put("text", text.take(80))
                        .put("muted", muted)
                )
                // 飞轮 P3 感知→记忆：高价值通知择优入 memdb（静默无打扰，muted 照记——
                // 静音是「别烦我」不是「别记住」）；Python 侧 memworthy 才是记忆权威。
                // 限流超频时跳过（dspace 镜像已留痕，反思可回溯）
                if (!throttled && highValueScene((title + " " + text).lowercase()) != null) {
                    feedMemoryOnNotify(appCtx, packageName, title, text)
                }
                if (muted) {
                    runCatching { cancelNotification(sbn.key) }
                    return@launch
                }
                if (throttled) {
                    Log.i(TAG, "通知重扇出限流跳过：$packageName（60s 内超 40 次，仅镜像留痕）")
                    return@launch
                }
                // 感官 S2：重要通知 → 主动开口（取件码/账单/日程类，无需任何脚本触发器挂接）
                feedProactiveOnNotify(appCtx, packageName, title, text)
                // 通话类通知防抖（镜像照常已留痕）：响铃期反复更新只触发一次脚本
                if (!callDebounce.shouldFire(packageName, sbn.notification?.channelId)) {
                    Log.i(TAG, "通话通知防抖跳过：$packageName ch=${sbn.notification?.channelId}")
                    return@launch
                }
                val entryPoint = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                // Watch 事件观察（notify://）：通知到达即评，独立于下方通知触发器匹配（空匹配也评）
                com.pyassist.trigger.watch.WatchEventRuntime.onNotifyEvent(appCtx, packageName, title, text)
                val matches = entryPoint.notifyFilterStore().findMatches(packageName, title, text, removed = false)
                if (matches.isEmpty()) return@launch
                val fireExtras = mapOf(
                    TriggerManager.KEY_TRIGGER to TRIGGER_VALUE,
                    KEY_PACKAGE to packageName,
                    KEY_TITLE to title,
                    KEY_TEXT to text,
                    KEY_POST_TIME to sbn.postTime.toString(),
                    // 通知内联回复链路：脚本拿到本通知身份与回复动作索引即可 notify_ops.reply 直接回
                    KEY_KEY to sbn.key.orEmpty(),
                    KEY_REPLY_INDEX to NotifyActions.firstReplyIndexOf(sbn).toString()
                )
                dispatchMatches(
                    appCtx, entryPoint, matches, fireExtras,
                    hitReason = "通知命中：$packageName「${title.take(30)}」"
                )
            } catch (t: Throwable) {
                Log.e(TAG, "通知分发失败 package=$packageName", t)
            }
        }
    }

    /**
     * 通知被移除（C2 通知消失触发）：用户划掉/应用撤回/被替换消失都会回调；
     * 只分发给 NotifyConfig.removed=true 的规则（removed=false 的到达规则在这条通路不参与）。
     */
    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        val packageName = sbn.packageName ?: return
        if (packageName == OWN_PACKAGE) return
        val extras = sbn.notification?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        // 去重：removed 通道独立命名空间（"removed|" 前缀），避免与到达通道同 key 误杀；不含 postTime
        if (isDuplicate("removed|$packageName|$title|$text")) return
        val appCtx = applicationContext
        scope.launch {
            try {
                val entryPoint = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val matches = entryPoint.notifyFilterStore().findMatches(packageName, title, text, removed = true)
                if (matches.isEmpty()) return@launch
                // 每包重扇出限流（与到达通道共用预算）：超频跳过消失触发
                if (!packageRate.allow(packageName, System.currentTimeMillis())) {
                    Log.i(TAG, "通知消失重扇出限流跳过：$packageName")
                    return@launch
                }
                val fireExtras = mapOf(
                    TriggerManager.KEY_TRIGGER to TRIGGER_VALUE,
                    KEY_PACKAGE to packageName,
                    KEY_TITLE to title,
                    KEY_TEXT to text,
                    KEY_POST_TIME to sbn.postTime.toString(),
                    KEY_REMOVED to "1"
                )
                dispatchMatches(
                    appCtx, entryPoint, matches, fireExtras,
                    hitReason = "通知消失命中：$packageName「${title.take(30)}」"
                )
            } catch (t: Throwable) {
                Log.e(TAG, "通知移除分发失败 package=$packageName", t)
            }
        }
    }

    /**
     * 到达/移除两通路共用的执行段：条件门控 → 限频 → D1 评估日志 → 按 targetType fire 脚本/工作流。
     * hitReason 为 fire 成功时落 trigger_logs 的来源说明（D1 排障可见性）。
     */
    private suspend fun dispatchMatches(
        appCtx: Context,
        entryPoint: AppEntryPoint,
        matches: List<TriggerEntity>,
        fireExtras: Map<String, String>,
        hitReason: String
    ) {
        matches.forEach { trigger ->
            // 多条件门控：conditionsJson 全部满足才 fire，不满足打日志跳过
            val (pass, unmet) = ConditionChecker.evaluateDetailed(appCtx, trigger.conditionsJson, fireExtras)
            if (!pass) {
                Log.i(TAG, "通知触发条件不满足，跳过 scriptId=${trigger.scriptId} package=${fireExtras[KEY_PACKAGE]}")
                TriggerLogRecorder.log(appCtx, trigger.id, fired = false, reason = "条件未满足：$unmet")
                return@forEach
            }
            // 限频门控：minIntervalSec > 0 时，距上次放行不足间隔则跳过
            val minIntervalSec = NotifyConfig.parse(trigger.configJson)?.minIntervalSec ?: 0
            if (minIntervalSec > 0) {
                val now = System.currentTimeMillis()
                val last = rateLimitPrefs(appCtx).getLong(trigger.id.toString(), 0L)
                if (last > 0 && now - last < minIntervalSec * 1000L) {
                    Log.i(
                        TAG,
                        "通知触发限频：间隔不足（${(now - last) / 1000}s < ${minIntervalSec}s），" +
                            "跳过 triggerId=${trigger.id} scriptId=${trigger.scriptId} package=${fireExtras[KEY_PACKAGE]}"
                    )
                    TriggerLogRecorder.log(
                        appCtx, trigger.id, fired = false, reason = "限频跳过：${minIntervalSec}s 内已触发过"
                    )
                    return@forEach
                }
                rateLimitPrefs(appCtx).edit().putLong(trigger.id.toString(), now).apply()
            }
            TriggerLogRecorder.log(appCtx, trigger.id, fired = true, reason = hitReason)
            // 根据目标形态决定触发 agent 任务/脚本/工作流（A4：configJson 带 skill_template 走实时 agent）
            try {
                if (com.pyassist.trigger.agenttask.AgentTaskDispatcher.isAgentTask(trigger)) {
                    com.pyassist.trigger.agenttask.AgentTaskDispatcher.logSkip(appCtx, trigger.id,
                        com.pyassist.trigger.agenttask.AgentTaskDispatcher
                            .fire(appCtx, trigger, TriggerManager.TYPE_NOTIFICATION, fireExtras))
                } else if (trigger.targetType == "WORKFLOW") {
                    Log.i(TAG, "通知触发工作流 workflowId=${trigger.scriptId} title=${fireExtras[KEY_TITLE]}")
                    entryPoint.triggerManager()
                        .fireWorkflow(appCtx, trigger.scriptId, TriggerManager.TYPE_NOTIFICATION, fireExtras)
                } else if (trigger.targetType == "WEBHOOK") {
                    Log.i(TAG, "通知触发 Webhook triggerId=${trigger.id} title=${fireExtras[KEY_TITLE]}")
                    entryPoint.triggerManager()
                        .fireWebhook(appCtx, trigger.id, trigger.configJson, TriggerManager.TYPE_NOTIFICATION, fireExtras)
                } else {
                    Log.i(TAG, "通知触发脚本 scriptId=${trigger.scriptId} title=${fireExtras[KEY_TITLE]}")
                    entryPoint.triggerManager()
                        .fire(appCtx, trigger.scriptId, TriggerManager.TYPE_NOTIFICATION, fireExtras)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "通知触发失败 triggerId=${trigger.id} scriptId=${trigger.scriptId}", t)
                // 不中断，继续处理其他触发器
            }
        }
    }

    override fun onDestroy() {
        activeInstance = null
        scope.cancel()
        super.onDestroy()
    }

    /**
     * 感官 S2：重要通知 → 主动开口（best-effort，异常忽略）。
     * 只挑「取件码/快递/账单/日程/会议」类高价值通知，普通通知不打扰。
     * 出口走 internal:proactive 通道，由 proactive.py 眼色闸决定最终说不说。
     */
    private fun feedProactiveOnNotify(ctx: Context, pkg: String, title: String, text: String) {
        val scene = highValueScene((title + " " + text).lowercase()) ?: return
        val what = when (scene) {
            "got_package" -> {
                // 尝试提取取件码（4-8 位数字）
                val code = Regex("\\d{4,8}").find(text)?.value ?: ""
                if (code.isNotEmpty()) "有个取件码 $code，要我帮你记下吗？"
                else "有个快递/取件通知（${title.take(20)}），要看看吗？"
            }
            else -> "有个通知提醒：${title.take(30)}"
        }
        try {
            val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
            scope.launch {
                try {
                    ep.executionBus().startExecutionWithPath(
                        0L, "internal:proactive", "主动·$scene", "PROACTIVE",
                        mapOf(
                            TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_NOTIFICATION,
                            "scene" to scene,
                            "what" to what,
                            "code" to (Regex("\\d{4,8}").find(text)?.value ?: "")
                        )
                    )
                    Log.i(TAG, "感官S2 通知→开口 scene=$scene title=${title.take(20)}")
                } catch (t: Throwable) {
                    Log.d(TAG, "通知主动开口失败（忽略）: $t")
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "通知主动开口失败（忽略）: $t")
        }
    }

    /**
     * 飞轮 P3 感知→记忆：高价值通知 → internal:memhook 通道择优写 memdb（best-effort）。
     * 与 dspace 原始镜像的分工：dspace 存原始行供反思 query_data；memhook 记事实要素入
     * agent 记忆（assistant D4 召回通道注入，问「取件码多少」能答）。纯规则零 LLM；
     * Kotlin 的 highValueScene 只是省电预筛，Python memworthy 才是记忆权威。
     */
    private fun feedMemoryOnNotify(ctx: Context, pkg: String, title: String, text: String) {
        try {
            val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
            scope.launch {
                try {
                    ep.executionBus().startExecutionWithPath(
                        0L, "internal:memhook", "记忆·通知", "MEMHOOK",
                        mapOf(
                            TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_NOTIFICATION,
                            KEY_PACKAGE to pkg,
                            KEY_TITLE to title.take(60),
                            KEY_TEXT to text.take(120)
                        )
                    )
                    Log.i(TAG, "飞轮P3 通知→记忆 title=${title.take(20)}")
                } catch (t: Throwable) {
                    Log.d(TAG, "通知入记忆失败（忽略）: $t")
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "通知入记忆失败（忽略）: $t")
        }
    }

    companion object {
        private const val TAG = "NotifyListenerService"

        /** 当前已连接的监听实例（主进程；通知内联回复操作面 NotifyActions 的唯一入口）。 */
        @Volatile
        internal var activeInstance: NotifyListenerService? = null

        /** 本应用包名：防死循环硬编码过滤（施工文档明确要求，不可配置）。 */
        const val OWN_PACKAGE = "com.pyassist"

        /**
         * 高价值通知场景判定（纯函数）：取件码/快递 → got_package；账单/日程 → remind；其余 null。
         * 感官 S2 主动开口与飞轮 P3 memhook 记忆共用同一份预筛（词表改这里一处同步）。
         * 注意这只是「要不要叫醒 :py」的省电预筛——Python 侧 memworthy 才是记忆权威。
         */
        internal fun highValueScene(combined: String): String? = when {
            listOf("取件码", "取件", "快递", "驿站", "丰巢", "菜鸟", "派件", "包裹")
                .any { it in combined } -> "got_package"
            listOf("账单", "还款", "扣款", "余额", "银行", "信用卡", "会议", "日程", "提醒你", "日历", "预约", "面试")
                .any { it in combined } -> "remind"
            else -> null
        }

        // extras 字段名：Python 侧 intent_extra() 读取
        const val KEY_PACKAGE = "package"
        const val KEY_TITLE = "title"
        const val KEY_TEXT = "text"
        const val KEY_POST_TIME = "postTime"
        /** C2 通知消失触发标记：extras["removed"]="1"（脚本内 intent_extra()["removed"] 判别到达/移除）。 */
        const val KEY_REMOVED = "removed"
        /** 通知唯一身份（intent_extra()["key"] 读取）：notify_ops.reply/dismiss 的目标。仅到达通道注入。 */
        const val KEY_KEY = "key"
        /** 第一个 reply 型动作索引（intent_extra()["replyIndex"]，无回复动作 = "-1"）。仅到达通道注入。 */
        const val KEY_REPLY_INDEX = "replyIndex"

        /** extras["trigger"] 取值。 */
        const val TRIGGER_VALUE = "notification"

        /** 限频记录：triggerId → 上次放行时间（ms）。通知监听跑主进程，进程内 SharedPreferences 即可。 */
        private const val PREFS_RATE_LIMIT = "notify_rate_limit"

        private fun rateLimitPrefs(ctx: Context) =
            ctx.getSharedPreferences(PREFS_RATE_LIMIT, Context.MODE_PRIVATE)
    }
}
