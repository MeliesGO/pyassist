package com.pyassist.trigger.event

import android.content.Context
import android.util.Log
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerDebounce
import com.pyassist.trigger.TriggerLogRecorder
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.condition.ConditionChecker
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * 系统事件统一分发（Step 10）：静态 Receiver（电源/耳机，主进程）与 PythonService 内
 * 动态事件源（屏幕/网络，以及国产 ROM 兜底注册的电源/耳机，:py 进程）都汇聚到这里——
 * 查 triggers 表 type=EVENT 且 configJson.event 一致且 enabled 的记录，逐条 fire；
 * 同类事件 3 秒防抖。
 *
 * 依赖经 EntryPointAccessors 获取（不用字段注入，原因见 AppEntryPoint 的说明）。
 *
 * ⚠️ 文档外决策（两处）：
 * 1. :py 进程内的事件源经本进程的 TriggerManager/ExecutionBus 实例回环绑定本进程
 *    PythonService 执行（Room 数据库文件两进程共享），日志建库/输出回收由该实例闭环；
 *    若触发瞬间恰好有主进程发起的脚本在运行，其 RUNNING 日志可能被瞬时置 KILLED
 *    （ExecutionBus 启动兜底逻辑），执行结束时会被真实状态覆盖。
 * 2. 防抖跨进程：静态 Receiver 在 :main、动态事件源在 :py，且电源/耳机两个通道可能
 *    同时投递，进程内 Map 防抖会漏；改用 filesDir 下的 properties 文件 + FileChannel
 *    文件锁做跨进程互斥（文件读写失败时退化为进程内 Map 防抖）。
 */
object EventTriggerDispatcher {

    /** extras 中事件名字段：Python 侧 intent_extra()["event"]。 */
    const val KEY_EVENT = "event"

    /** extras 中网络类型字段（仅 network_change 事件）："wifi"|"cellular"。 */
    const val KEY_TRANSPORT = "transport"

    private const val TAG = "EventTriggerDispatcher"
    private const val DEBOUNCE_MS = 3000L
    private const val DEBOUNCE_LOCK_FILE = "event_debounce.lock"
    private const val DEBOUNCE_TS_FILE = "event_debounce.properties"

    /** 电量阈值跨越沿状态（按触发器持久；#14 电平制风暴修复）。 */
    private const val PREFS_BATTERY_EDGE = "battery_edge_state"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 进程内互斥（FileChannel 文件锁对同进程线程不失效，需叠加）。 */
    private val localLock = Any()

    /** 文件防抖不可用时的退化方案：事件名 → 上次放行时间。 */
    private val lastFiredAtFallback = ConcurrentHashMap<String, Long>()

    /** 收到一个系统事件：3 秒防抖后查库逐条 fire。extra 目前只有网络事件带 transport。 */
    fun dispatch(context: Context, event: String, extra: Map<String, String> = emptyMap()) {
        val appCtx = context.applicationContext
        // 感官篇 S0：关键事件喂情境状态机（internal:situation → pyext/situation.py），
        // 与触发器匹配解耦——体的感知不依赖有没有脚本挂这个事件。best-effort 不阻塞。
        feedSituation(appCtx, event, extra)
        scope.launch {
            if (!shouldFire(appCtx, event)) {
                Log.d(TAG, "事件 $event 命中 3 秒防抖，忽略")
                return@launch
            }
            try {
                val entryPoint = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val matches = entryPoint.triggerDao().getEnabled().filter {
                    if (it.type != TriggerManager.TYPE_EVENT) return@filter false
                    val cfg = EventConfig.parse(it.configJson) ?: return@filter false
                    cfg.event == event && configMatches(cfg, extra)
                }
                if (matches.isEmpty()) {
                    Log.d(TAG, "事件 $event 无匹配的 enabled 触发器")
                    return@launch
                }
                val extras = mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_EVENT,
                    KEY_EVENT to event
                ) + extra
                matches.forEach { trigger ->
                    // D2 触发器级防抖：窗口内被拦直接跳过（预期行为，不落 D1 日志防灌水）
                    val cfg = EventConfig.parse(trigger.configJson)
                    if (cfg != null && cfg.debounceSec > 0 &&
                        !TriggerDebounce.shouldFire(appCtx, "t${trigger.id}", cfg.debounceSec * 1000L)
                    ) {
                        Log.d(TAG, "触发器 ${trigger.id} 命中 ${cfg.debounceSec}s 防抖，跳过")
                        return@forEach
                    }
                    // 多条件门控：conditionsJson 全部满足才 fire，不满足打日志跳过
                    val (pass, unmet) = ConditionChecker.evaluateDetailed(appCtx, trigger.conditionsJson, extras)
                    if (!pass) {
                        Log.i(TAG, "事件 $event 条件不满足，跳过 scriptId=${trigger.scriptId}")
                        TriggerLogRecorder.log(appCtx, trigger.id, fired = false, reason = "条件未满足：$unmet")
                        return@forEach
                    }
                    TriggerLogRecorder.log(
                        appCtx, trigger.id, fired = true,
                        // nfc_tag 附 tag_id：「学习」流程靠这条日志拿到标签 ID 回来填过滤字段
                        reason = "事件触发：${EventConfig.labelOf(event).ifEmpty { event }}" +
                            if (event == EventConfig.NFC_TAG) "（tag_id=${extra["tag_id"].orEmpty()}）" else ""
                    )
                    // 根据目标形态决定触发 agent 任务/脚本/工作流（A4：configJson 带 skill_template 走实时 agent）
                    if (com.pyassist.trigger.agenttask.AgentTaskDispatcher.isAgentTask(trigger)) {
                        com.pyassist.trigger.agenttask.AgentTaskDispatcher.logSkip(appCtx, trigger.id,
                            com.pyassist.trigger.agenttask.AgentTaskDispatcher
                                .fire(appCtx, trigger, TriggerManager.TYPE_EVENT, extras))
                    } else if (trigger.targetType == "WORKFLOW") {
                        Log.i(TAG, "事件 $event 触发工作流 workflowId=${trigger.scriptId}")
                        entryPoint.triggerManager()
                            .fireWorkflow(appCtx, trigger.scriptId, TriggerManager.TYPE_EVENT, extras)
                    } else if (trigger.targetType == "WEBAPP") {
                        Log.i(TAG, "事件 $event 触发 WebApp 脚本 ${trigger.targetPath}")
                        entryPoint.triggerManager()
                            .fireWebapp(appCtx, trigger.targetPath, TriggerManager.TYPE_EVENT, extras)
                    } else if (trigger.targetType == "WEBHOOK") {
                        Log.i(TAG, "事件 $event 触发 Webhook triggerId=${trigger.id}")
                        entryPoint.triggerManager()
                            .fireWebhook(appCtx, trigger.id, trigger.configJson, TriggerManager.TYPE_EVENT, extras)
                    } else {
                        Log.i(TAG, "事件 $event 触发脚本 scriptId=${trigger.scriptId}")
                        entryPoint.triggerManager()
                            .fire(appCtx, trigger.scriptId, TriggerManager.TYPE_EVENT, extras)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "事件 $event 分发失败", t)
            }
        }
    }

    /**
     * 事件配置的过滤字段匹配（Step 27）：全部字段可选，空串=不过滤。
     * - ssid：WiFi SSID 精确等值（extras["ssid"]）
     * - device：蓝牙 MAC 精确等值 或 设备名包含（extras["mac"]/["name"]，大小写不敏感）
     * - keyword：短信正文或发送方包含（extras["text"]/["sender"]）
     * - pkg：前台 App 包名精确等值（extras["package"]）
     * - tagId：NFC 标签 ID 精确等值（extras["tag_id"]，大小写不敏感）
     * - ndefContains：NDEF 文本包含（extras["ndef_text"]）
     */
    /**
     * 感官篇 S0：把关键系统事件喂给情境状态机（best-effort，异常忽略）。
     * 只喂主动智能眼色闸关心的事件（屏幕/电源/耳机/WiFi/铃声/勿扰/电量/地理），避免灌水。
     * S2：到家/电量告急等关键事件 → 直接触发主动开口（事件即时机）。
     */
    private fun feedSituation(ctx: Context, event: String, extra: Map<String, String>) {
        val mapped = when (event) {
            EventConfig.SCREEN_ON -> "screen_on"
            EventConfig.SCREEN_OFF -> "screen_off"
            EventConfig.POWER_CONNECTED -> "power_connected"
            EventConfig.POWER_DISCONNECTED -> "power_disconnected"
            EventConfig.HEADSET_PLUG -> "headset_plug"
            EventConfig.WIFI_CONNECTED -> "wifi_connected"
            EventConfig.NETWORK_CHANGE -> if (extra["ssid"] != null) "wifi_connected" else "wifi_disconnected"
            EventConfig.RINGER_SILENT -> "ringer_silent"
            EventConfig.RINGER_NORMAL -> "ringer_normal"
            EventConfig.DND_ON -> "dnd_on"
            EventConfig.DND_OFF -> "dnd_off"
            EventConfig.BATTERY_LEVEL -> "battery_level"
            EventConfig.GEOFENCE -> if (extra["transition"] == "enter") "geofence_home" else "geofence_away"
            EventConfig.SMS_RECEIVED -> "sms_received"
            else -> null
        } ?: return
        try {
            val ep = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
            val extras = mutableMapOf(
                com.pyassist.trigger.TriggerManager.KEY_TRIGGER to com.pyassist.trigger.TriggerManager.TRIGGER_EVENT,
                "event" to mapped
            )
            (extra["level"] ?: extra["battery"])?.let { extras["value"] = it }
            scope.launch {
                try {
                    ep.executionBus().startExecutionWithPath(
                        0L, "internal:situation", "情境·$mapped", "SITUATION", extras
                    )
                } catch (t: Throwable) {
                    android.util.Log.d(TAG, "情境喂养失败（忽略）$event：$t")
                }
            }
            // S2 感官驱动开口：到家 / 电量告急（事件即时机，眼色闸在 proactive.py）
            // 电量告急走 battery_alert 破窗场景（悬浮通知，不只聊天）
            val scene = when {
                mapped == "geofence_home" -> "report"   // 到家汇报类
                mapped == "battery_level" -> {
                    val lvl = (extra["level"] ?: extra["battery"] ?: "100").toIntOrNull() ?: 100
                    if (lvl < 15) "battery_alert" else null  // <15% 破窗
                }
                else -> null
            }
            if (scene != null) {
                scope.launch {
                    try {
                        val what = when {
                            mapped == "geofence_home" -> "到家啦～今天有啥要我帮忙的吗？"
                            else -> "电量告急！只剩 " + (extra["level"] ?: extra["battery"] ?: "?") + "%，记得充电或开省电。"
                        }
                        val alertTitle = if (scene == "battery_alert") "电量告急" else ""
                        ep.executionBus().startExecutionWithPath(
                            0L, "internal:proactive", "主动·$scene", "PROACTIVE",
                            mapOf(
                                com.pyassist.trigger.TriggerManager.KEY_TRIGGER to com.pyassist.trigger.TriggerManager.TRIGGER_EVENT,
                                "scene" to scene,
                                "what" to what,
                                "alert_title" to alertTitle
                            )
                        )
                        android.util.Log.i(TAG, "感官S2 事件→开口 scene=$scene event=$event")
                    } catch (t: Throwable) {
                        android.util.Log.d(TAG, "事件主动开口失败（忽略）: $t")
                    }
                }
            }
        } catch (t: Throwable) {
            android.util.Log.d(TAG, "情境喂养失败（忽略）$event：$t")
        }
    }

    private fun configMatches(cfg: EventConfig, extra: Map<String, String>): Boolean {
        if (cfg.ssid.isNotBlank() && extra["ssid"] != cfg.ssid) return false
        if (cfg.device.isNotBlank()) {
            val d = cfg.device.trim()
            val mac = extra["mac"].orEmpty()
            val name = extra["name"].orEmpty()
            if (!mac.equals(d, ignoreCase = true) && !name.contains(d, ignoreCase = true)) return false
        }
        if (cfg.keyword.isNotBlank()) {
            val k = cfg.keyword.trim()
            val text = extra["text"].orEmpty()
            val sender = extra["sender"].orEmpty()
            if (!text.contains(k) && !sender.contains(k)) return false
        }
        if (cfg.pkg.isNotBlank() && extra["package"] != cfg.pkg) return false
        if (cfg.tagId.isNotBlank() &&
            !extra["tag_id"].orEmpty().equals(cfg.tagId.trim(), ignoreCase = true)
        ) return false
        if (cfg.ndefContains.isNotBlank() &&
            !extra["ndef_text"].orEmpty().contains(cfg.ndefContains.trim())
        ) return false
        return true
    }

    /** 跨进程 3 秒防抖：通过返回 true 表示放行。文件锁 + properties 时间戳；失败时退化进程内防抖。 */
    private fun shouldFire(context: Context, event: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(localLock) {
            return try {
                RandomAccessFile(File(context.filesDir, DEBOUNCE_LOCK_FILE), "rw").channel.use { ch ->
                    ch.lock().use {
                        val tsFile = File(context.filesDir, DEBOUNCE_TS_FILE)
                        val props = Properties()
                        if (tsFile.exists()) tsFile.inputStream().use { props.load(it) }
                        val last = props.getProperty(event)?.toLongOrNull() ?: 0L
                        if (now - last < DEBOUNCE_MS) return false
                        props.setProperty(event, now.toString())
                        tsFile.outputStream().use { props.store(it, null) }
                        true
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "文件防抖读写失败，退化为进程内防抖", t)
                val last = lastFiredAtFallback[event]
                if (last != null && now - last < DEBOUNCE_MS) return false
                lastFiredAtFallback[event] = now
                true
            }
        }
    }

    /**
     * 电量阈值触发：当电量达到/低于阈值时触发。
     * 由 BatteryLevelReceiver 调用，检查所有 battery_level 类型触发器。
     */
    fun onBatteryLevel(context: Context, percentage: Int) {
        val appCtx = context.applicationContext
        scope.launch {
            try {
                val entryPoint = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val candidates = entryPoint.triggerDao().getEnabled().mapNotNull { t ->
                    if (t.type != TriggerManager.TYPE_EVENT) return@mapNotNull null
                    val cfg = EventConfig.parse(t.configJson) ?: return@mapNotNull null
                    if (cfg.event != EventConfig.BATTERY_LEVEL || cfg.threshold <= 0) return@mapNotNull null
                    t to cfg
                }
                if (candidates.isEmpty()) return@launch

                val prefs = appCtx.getSharedPreferences(PREFS_BATTERY_EDGE, Context.MODE_PRIVATE)
                val extras = mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_EVENT,
                    KEY_EVENT to EventConfig.BATTERY_LEVEL,
                    "level" to percentage.toString()
                )
                candidates.forEach { (trigger, cfg) ->
                    val matched = when (cfg.direction) {
                        "above" -> percentage >= cfg.threshold
                        "below" -> percentage <= cfg.threshold
                        else -> false
                    }
                    // 跨越沿判定（2026-09 普查 #14：电平制默认配置充过阈值后每百分点连发——80→100 连打 21 次）。
                    // 状态按触发器持久：只在「上次未命中 → 本次命中」的跨越沿 fire；离开命中区自动复位（可再触发）。
                    val key = "t${trigger.id}"
                    val was = prefs.getBoolean(key, false)
                    if (matched != was) prefs.edit().putBoolean(key, matched).apply()
                    if (!matched || was) return@forEach
                    // D2 触发器级防抖（电量事件可能连续投递）：窗口内被拦直接跳过
                    if (cfg.debounceSec > 0 &&
                        !TriggerDebounce.shouldFire(appCtx, "t${trigger.id}", cfg.debounceSec * 1000L)
                    ) {
                        Log.d(TAG, "触发器 ${trigger.id} 命中 ${cfg.debounceSec}s 防抖，跳过")
                        return@forEach
                    }
                    Log.i(TAG, "电量 $percentage% 跨越沿命中触发器 ${trigger.id}（${cfg.direction} ${cfg.threshold}）")
                    TriggerLogRecorder.log(appCtx, trigger.id, fired = true, reason = "电量阈值跨越（$percentage%）")
                    // 与 dispatch() 同构的四分支形态（电量触发器同样可配 agent 任务/WebApp/Webhook 目标）
                    if (com.pyassist.trigger.agenttask.AgentTaskDispatcher.isAgentTask(trigger)) {
                        com.pyassist.trigger.agenttask.AgentTaskDispatcher.logSkip(appCtx, trigger.id,
                            com.pyassist.trigger.agenttask.AgentTaskDispatcher
                                .fire(appCtx, trigger, TriggerManager.TYPE_EVENT, extras))
                    } else if (trigger.targetType == "WORKFLOW") {
                        entryPoint.triggerManager()
                            .fireWorkflow(appCtx, trigger.scriptId, TriggerManager.TYPE_EVENT, extras)
                    } else if (trigger.targetType == "WEBAPP") {
                        Log.i(TAG, "电量 $percentage% 触发 WebApp 脚本 ${trigger.targetPath}")
                        entryPoint.triggerManager()
                            .fireWebapp(appCtx, trigger.targetPath, TriggerManager.TYPE_EVENT, extras)
                    } else if (trigger.targetType == "WEBHOOK") {
                        Log.i(TAG, "电量 $percentage% 触发 Webhook triggerId=${trigger.id}")
                        entryPoint.triggerManager()
                            .fireWebhook(appCtx, trigger.id, trigger.configJson, TriggerManager.TYPE_EVENT, extras)
                    } else {
                        entryPoint.triggerManager()
                            .fire(appCtx, trigger.scriptId, TriggerManager.TYPE_EVENT, extras)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "电量阈值触发失败", t)
            }
        }
    }
}
