package com.pyassist.api.accessibility

import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.pyassist.PyAssistApp
import com.pyassist.data.WorkspaceManager
import com.pyassist.di.AppEntryPoint
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * 录制泛化发起器（主进程）：录制停止后把泛化指令经 internal:assistant 通道送静默 agent
 * （Kotlin→Python：ExecutionBus.startExecutionWithPath → :py 进程内置助手）。发起契约照抄
 * ReflectionScheduler：force_agent=1 + skill_template + voice_config=VoiceWakeService.assistantConfigJson(silent=true)
 * （无头红线：只传 silent 会回落已失效的内置 MiMo 端点 401）。agent.py 不改一行——泛化全靠
 * skill_template 教它读录制产物、生成脚本、试跑自修、notify 汇报。
 */
object RecordGeneralizer {

    private const val TAG = "RecordGeneralizer"
    private const val EMPTY_NOTICE_ID = 1006
    private const val META_SUMMARY_MAX = 600

    /** 停止后等录制器尾沿去抖落定的宽限（RecordingController 输入 500ms/滚动 800ms 补写窗口）。 */
    private const val SETTLE_GRACE_MS = 1200L

    /**
     * 泛化指令模板：%1$s = 录制目录（工作区相对路径，agent 用 ws_read 直接读），%2$s = meta 摘要。
     * 教 agent 的要点：文本定位优先（wait_text/click_text 带超时容错）、viewId 次之、bounds 中心坐标
     * 仅兜底（按 meta 分辨率换算）；每步 wait+assert；具体值提为 # @param 顶部参数；语义节点缺失回落
     * vision.ocr；create_script 落库 → run_script 试跑 → 失败自修（≤3 轮）；notify 汇报并留「告诉我哪里不对」。
     */
    val GENERALIZE_PROMPT = """
【录制泛化】你是自动化脚本工程师。用户刚手动演示了一遍手机操作，录制产物在工作区目录 %1${'$'}s/：
- events.jsonl：语义事件流，每行一个事件——tap/long_tap（input 含 viewId/text/bounds）、input（文本终值）、scroll（dir）、page（包名/activity 切换）
- nodes/：每步页面的富节点快照（{"t","d","i","c","b","clk"}），用来核对事件语义与可选定位依据
- shots/：每步截图（jpg），语义节点缺失时的判图依据
- meta.json：设备与录制元信息（含屏幕分辨率，坐标换算依据）
录制概况：%2${'$'}s
任务：把这次演示泛化成一个健壮的 Python 自动化脚本。要求：
1. 先用 ws_read 读 %1${'$'}s/events.jsonl（太长就用 offset 分段读完再动手，别只读开头）；nodes/ 快照与 shots/ 截图按需抽查核对
2. 定位策略按优先级：① pyext.a11y 的 wait_text/click_text 文本定位（带超时容错，等不到要有分支处理）；② viewId 定位次之；③ bounds 中心坐标仅作兜底——必须按 meta.json 分辨率换算到当前屏幕再点
3. 每步操作前先 wait 目标出现，操作后 assert 预期结果（页面变化/关键文本出现），禁止裸 sleep 串点击
4. 把录制中的具体值（输入的文本、点击的目标等）提成脚本顶部参数，带 # @param 标注（惯例如：# @param keyword str label=搜索词 default=示例值）
5. WebView/自绘界面语义节点缺失时，回落 vision.ocr 找文字定位
6. 写好后 create_script 落库（起个见名知意的名字），然后 run_script 试跑；失败就分析报错根因自修再跑，最多 3 轮，修不好如实说明原因
7. 最后用 notify 通知用户：脚本名 + 试跑结果（成功/失败一句话）；回复末尾附一句「如果不准，告诉我哪里不对，我来修」
    """.trimIndent()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 录制停止后调用（任意线程）：宽限录制器尾沿落定后判空——空录制直接通知，否则发起静默泛化。 */
    fun generalize(ctx: Context, session: String) {
        val appCtx = ctx.applicationContext
        scope.launch {
            try {
                // 录制器（RecordingController）的输入/滚动行是去抖尾沿补写（最长 800ms），
                // 停止瞬间 events.jsonl 可能还差最后一两条；宽限 1.2s 再判空/读 meta
                delay(SETTLE_GRACE_MS)
                val relDir = "recordings/$session"
                val dir = File(WorkspaceManager.rootOf(appCtx), relDir)
                val events = File(dir, "events.jsonl")
                if (!events.isFile || events.length() == 0L) {
                    Log.i(TAG, "录制为空，不发起泛化：$session")
                    notifyEmpty(appCtx)
                    return@launch
                }
                val prompt = GENERALIZE_PROMPT.format(relDir, buildMetaSummary(dir, events))
                val ep = EntryPointAccessors.fromApplication(appCtx, AppEntryPoint::class.java)
                val extras = mapOf(
                    TriggerManager.KEY_TRIGGER to "record",
                    "voice_command" to "把录制 $session 泛化成脚本",
                    "force_agent" to "1",
                    "skill_name" to "录制泛化",
                    "skill_template" to prompt,
                    // 无头预授权：用户点「教一遍就会」即委托「生成脚本+试跑+自修」——这是本功能的
                    // 既定语义，泛化任务里 run_script/ws_run 等 mid 执行面不再被无头短路拦截
                    // （high 级删除/触发器仍每次确认，不在授权内）。trigger="record" 属无头场景，
                    // 无此键时确认闸直接短路、泛化永远卡死在试跑步（2026-09-24 真机 logId 2281）
                    "auto_allow" to "mid",
                    // 泛化结果主动写进 AI 页（P1 主动消息通道：assistant 收尾时 chatPost）
                    "chat_post" to "1",
                    "voice_config" to VoiceWakeService.assistantConfigJson(appCtx, silent = true)
                )
                // 回主进程总线发起：本组件随无障碍服务驻留 :py 进程，:py 侧自建 ExecutionBus
                // 会抢输出路由并把主进程 RUNNING 误置 KILLED（2026-09-29 事故）——必须经
                // ExecutionOpsService.MSG_START_PATH 由主进程代发起（与 stopExecution 同模式）
                val extrasJson = org.json.JSONObject(extras).toString()
                val OP = com.pyassist.engine.ExecutionOpsService
                val r = OP.call(
                    appCtx, OP.MSG_START_PATH,
                    androidx.core.os.bundleOf(
                        OP.KEY_EXTRAS_JSON to extrasJson,
                        OP.KEY_SCRIPT_ID to 0L,
                        OP.KEY_PATH to "internal:assistant",
                        OP.KEY_NAME to "录制泛化·$session",
                        OP.KEY_TRIGGER_TYPE to "RECORD",
                        OP.KEY_TIMEOUT_MS to 20 * 60 * 1000L
                    )
                )
                Log.i(TAG, "录制泛化已发起：$session → $r")
            } catch (t: Throwable) {
                Log.w(TAG, "录制泛化发起失败：$session", t)
            }
        }
    }

    /** meta 摘要：事件条数 + meta.json 原文（截断）——schema 归录制器所有，原样透传最稳。 */
    private fun buildMetaSummary(dir: File, events: File): String {
        val count = runCatching { events.bufferedReader().useLines { it.count() } }.getOrDefault(-1)
        val meta = File(dir, "meta.json")
        val metaText = runCatching {
            if (meta.isFile) meta.readText().take(META_SUMMARY_MAX).trim() else ""
        }.getOrDefault("")
        return buildString {
            append("事件 ").append(if (count >= 0) count.toString() else "?").append(" 条")
            append(if (metaText.isNotEmpty()) "；meta.json：$metaText" else "；meta.json 缺失")
        }
    }

    /** 空录制一次性通知（CHANNEL_RESULT，点击即消）。 */
    private fun notifyEmpty(ctx: Context) {
        val n = NotificationCompat.Builder(ctx, PyAssistApp.CHANNEL_RESULT)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle("录制是空的")
            .setContentText("没有录到任何操作，未生成脚本")
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(ctx).notify(EMPTY_NOTICE_ID, n)
        } catch (_: SecurityException) {
        }
    }
}
