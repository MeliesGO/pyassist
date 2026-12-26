package com.pyassist.trigger.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerLogRecorder
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.condition.ConditionChecker
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 定时闹钟接收器：精确闹钟到点 → fire 脚本 → 立即算下一次并重新排程（单次闹钟链）。
 * 依赖经 EntryPointAccessors 获取（不用字段注入，原因见 AppEntryPoint 的说明）。
 */
class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val triggerId = intent.getLongExtra(EXTRA_TRIGGER_ID, -1L)
        val scriptId = intent.getLongExtra(EXTRA_SCRIPT_ID, -1L)
        if (triggerId <= 0) return
        // scriptId 可能为 0（WEBAPP 目标无库脚本 id），是否可执行由触发器行判定
        val appCtx = context.applicationContext
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val entryPoint = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val trigger = entryPoint.triggerDao().getById(triggerId) ?: return@launch
                // 触发器已被关闭/删除/改成省电模式时，残留的闹钟到点直接丢弃且不续排
                if (!trigger.enabled || trigger.type != TriggerManager.TYPE_SCHEDULE) return@launch
                val config = ScheduleConfig.parse(trigger.configJson) ?: return@launch
                if (config.lowPower) return@launch
                // skill 定时任务：configJson 带 skill_template 时，extras 带 force_agent 通道字段
                val extras = mutableMapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_SCHEDULE)
                var skillTemplate = ""
                var skillName = ""
                var skillId = 0L
                try {
                    val cfgObj = org.json.JSONObject(trigger.configJson)
                    skillTemplate = cfgObj.optString("skill_template").trim()
                    skillName = cfgObj.optString("skill_name")
                    skillId = cfgObj.optLong("skill_id")
                    if (skillTemplate.isNotEmpty()) {
                        extras["force_agent"] = "1"
                        extras["skill_name"] = skillName
                        extras["skill_template"] = skillTemplate
                        extras["skill_tools"] = cfgObj.optString("skill_tools")
                        extras["voice_command"] = "定时执行技能「$skillName」"
                        // 后台任务静默执行（不 TTS 播报），结果进运行日志；
                        // 无头 agent 调用必须走 assistantConfigJson（机内引擎配置），裸传 silent 会回落已失效内置端点
                        extras["voice_config"] = VoiceWakeService.assistantConfigJson(appCtx, silent = true)
                        Log.i(TAG, "定时触发 skill 任务：$skillName triggerId=$triggerId")
                    }
                } catch (_: Exception) {
                }
                // 多条件门控：不满足跳过本次 fire，但单次闹钟链必须照常续排，否则触发器永久停摆
                val (pass, unmet) = ConditionChecker.evaluateDetailed(appCtx, trigger.conditionsJson, extras)
                if (pass) {
                    TriggerLogRecorder.log(appCtx, triggerId, fired = true, reason = "定时触发")
                    // 按 targetType 分流脚本/工作流/WebApp；configJson 带 skill_template 的技能定时走哨兵内部通道
                    when (trigger.targetType) {
                        "WORKFLOW" -> {
                            Log.i(TAG, "定时触发工作流 workflowId=$scriptId triggerId=$triggerId")
                            entryPoint.triggerManager().fireWorkflow(
                                appCtx, scriptId, TriggerManager.TYPE_SCHEDULE, extras
                            )
                        }
                        "WEBAPP" -> {
                            Log.i(TAG, "定时触发 WebApp 脚本 ${trigger.targetPath} triggerId=$triggerId")
                            entryPoint.triggerManager().fireWebapp(
                                appCtx, trigger.targetPath, TriggerManager.TYPE_SCHEDULE, extras
                            )
                        }
                        "WEBHOOK" -> {
                            Log.i(TAG, "定时触发 Webhook triggerId=$triggerId")
                            entryPoint.triggerManager().fireWebhook(
                                appCtx, triggerId, trigger.configJson, TriggerManager.TYPE_SCHEDULE, extras
                            )
                        }
                        else -> {
                            if (skillTemplate.isNotEmpty()) {
                                // skill 定时：scriptId≤0 哨兵直挂 internal:assistant（E1 修复：不再借
                                // 「语音助手（内置）」宿主脚本——宿主被清会级联删触发器；与 AgentTaskDispatcher 同通道）
                                entryPoint.executionBus().startExecutionWithPath(
                                    0L, "internal:assistant", "定时任务·$skillName",
                                    TriggerManager.TYPE_SCHEDULE, extras, timeoutMs = SKILL_TASK_TIMEOUT_MS
                                )
                                // S4b 自主账本：定时 fire 计数（触发词命中/agent 语义命中各有埋点，互不重复）
                                if (skillId > 0) {
                                    entryPoint.skillDao().recordUse(skillId, System.currentTimeMillis())
                                }
                                // 哨兵 scriptId=0 被多技能共享，lastFiredAt 按触发器行 id 戳（按 scriptId 批量会串行）
                                entryPoint.triggerDao().updateLastFiredAtById(triggerId, System.currentTimeMillis())
                            } else {
                                entryPoint.triggerManager().fire(
                                    appCtx, scriptId, TriggerManager.TYPE_SCHEDULE, extras
                                )
                            }
                        }
                    }
                } else {
                    Log.i(TAG, "定时触发条件不满足，跳过 triggerId=$triggerId scriptId=$scriptId")
                    TriggerLogRecorder.log(appCtx, triggerId, fired = false, reason = "条件未满足：$unmet", detail = unmet)
                }
                // 单次闹钟链：fire 后立刻算下一次并重新排程（同步回写 nextRunAt 供列表展示）
                val eval = entryPoint.nextRunCalculator().eval(config.cron)
                if (eval.valid && eval.nextAt > 0) {
                    AlarmScheduler.schedule(appCtx, triggerId, scriptId, eval.nextAt)
                    entryPoint.triggerDao().updateNextRunAt(triggerId, eval.nextAt)
                } else {
                    entryPoint.triggerDao().updateNextRunAt(triggerId, 0L)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AlarmReceiver"
        const val EXTRA_TRIGGER_ID = "triggerId"
        const val EXTRA_SCRIPT_ID = "scriptId"

        /** skill 定时任务执行超时（与 AgentTaskDispatcher 实时任务同量级；旧宿主脚本通道为默认 5 分钟）。 */
        private const val SKILL_TASK_TIMEOUT_MS = 10 * 60 * 1000L
    }
}
