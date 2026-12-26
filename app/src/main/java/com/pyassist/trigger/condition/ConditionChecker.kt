package com.pyassist.trigger.condition

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Calendar

/**
 * 条件评估器（多条件触发器）：触发链路 fire 前对 TriggerEntity.conditionsJson 逐条 AND 评估。
 * 空 conditionsJson → 放行；单条评估失败（系统服务拿不到/参数非法/读数无效）→ 放行并 Log.w
 * （避免状态读取失败把触发全卡死）；bt_mac 是纯 extras 匹配，总能评估，不适用放行特例。
 * ⚠️ llm 型例外（文档外决策）：LLM 评估失败/歧义 → **不放行**（fail-closed）——AI 过滤的意义是降噪，
 * 端点挂了就放行等于没过滤（通知类触发源会瞬间全漏进来）；判定经 ExecutionBus.llmJudge 同步通道。
 */
object ConditionChecker {

    private const val TAG = "ConditionChecker"

    /**
     * 全条件 AND 评估（带未满足原因，D1 排障可见性）：放行返回 (true, "")；
     * 拦下返回 (false, 首个未满足条件的人类可读摘要)（TriggerCondition.summary()，如「22:00-07:00」「电量≥80」）。
     */
    suspend fun evaluateDetailed(
        context: Context,
        conditionsJson: String,
        extras: Map<String, String>
    ): Pair<Boolean, String> {
        val conditions = TriggerCondition.parseList(conditionsJson)
        if (conditions.isEmpty()) return true to ""
        for (c in conditions) {
            if (!evaluateOne(context, c, extras)) return false to c.summary()
        }
        return true to ""
    }

    /** 全条件 AND 评估：true = 放行 fire。 */
    suspend fun evaluate(context: Context, conditionsJson: String, extras: Map<String, String>): Boolean =
        evaluateDetailed(context, conditionsJson, extras).first

    private suspend fun evaluateOne(context: Context, cond: TriggerCondition, extras: Map<String, String>): Boolean {
        // bt_mac：纯 extras 字符串匹配，不读系统状态；非事件触发/事件未带 mac → 不通过
        if (cond.type == TriggerCondition.TYPE_BT_MAC) {
            val expected = cond.mac?.trim().orEmpty()
            if (expected.isEmpty()) return false
            val actual = extras["mac"] ?: return false
            return actual.equals(expected, ignoreCase = true)
        }
        // llm：AI 判定（挂起调用 LLM；失败 fail-closed，不走 try 的放行特例）
        if (cond.type == TriggerCondition.TYPE_LLM) {
            return checkLlm(context, cond, extras)
        }
        return try {
            when (cond.type) {
                TriggerCondition.TYPE_TIME_RANGE -> checkTimeRange(cond)
                TriggerCondition.TYPE_CHARGING -> checkCharging(context, cond)
                TriggerCondition.TYPE_NETWORK -> checkNetwork(context, cond)
                TriggerCondition.TYPE_BATTERY_LEVEL -> checkBatteryLevel(context, cond)
                TriggerCondition.TYPE_SCREEN -> checkScreen(context, cond)
                TriggerCondition.TYPE_BT_CONNECTED -> checkBtConnected(context, cond)
                TriggerCondition.TYPE_WORKDAY -> checkWorkday(context, cond)
                else -> {
                    Log.w(TAG, "未知条件类型 ${cond.type}，放行")
                    true
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "条件评估失败，放行: ${cond.type}", t)
            true
        }
    }

    /**
     * llm 判定公共出口（Watch 语义条件等复用）：问题+上下文 → 是/否。
     * 调用失败/超时/回复歧义一律 false（fail-closed，理由见类 KDoc）。
     * LLM 配置复用语音助手同款 prefs（openai/ollama 双引擎）。
     */
    suspend fun llmJudge(context: Context, question: String, ctxText: String): Boolean {
        val config = llmConfigJson(context)
        return try {
            val bus = dagger.hilt.android.EntryPointAccessors.fromApplication(
                context.applicationContext, com.pyassist.di.AppEntryPoint::class.java
            ).executionBus()
            val pass = bus.llmJudge(question, ctxText, config)
            Log.i(TAG, "llm 判定「${question.take(20)}」→ $pass")
            pass
        } catch (t: Throwable) {
            Log.w(TAG, "llm 判定失败，按 false", t)
            false
        }
    }

    /** llm：触发 extras 格式化为上下文 + 用户判定问题 → LLM 答「是」才放行。空问题恒不满足。 */
    private suspend fun checkLlm(context: Context, cond: TriggerCondition, extras: Map<String, String>): Boolean {
        val question = cond.prompt?.trim().orEmpty()
        if (question.isEmpty()) {
            Log.w(TAG, "llm 条件缺 prompt，不放行")
            return false
        }
        // 上下文注入当前时间（extras 不含时间——「现在是白天吗」类问题没有它根本无从判定）
        val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val ctxText = ("当前时间: $now\n" +
            extras.entries.joinToString("\n") { (k, v) -> "$k: ${v.take(300)}" }).take(1500)
        return llmJudge(context, question, ctxText)
    }

    /** 语音助手同款 LLM 配置 → JSON（llm_judge 的 config 契约：llm_provider / openai 三件套 / ollama 两件套 / llm_timeout_sec）。 */
    private fun llmConfigJson(context: Context): String {
        val prefs = com.pyassist.trigger.voice.VoiceWakeService.prefs(context)
        return org.json.JSONObject()
            .put("llm_provider", com.pyassist.trigger.voice.VoiceWakeService.llmProvider(prefs))
            .put("openai_base_url", prefs.getString(com.pyassist.trigger.voice.VoiceWakeService.KEY_OPENAI_URL, ""))
            .put("openai_model", prefs.getString(com.pyassist.trigger.voice.VoiceWakeService.KEY_OPENAI_MODEL, ""))
            .put("openai_api_key", prefs.getString(com.pyassist.trigger.voice.VoiceWakeService.KEY_OPENAI_API_KEY, ""))
            .put("ollama_url", prefs.getString(com.pyassist.trigger.voice.VoiceWakeService.KEY_OLLAMA_URL, com.pyassist.trigger.voice.VoiceWakeService.DEFAULT_OLLAMA_URL))
            .put("ollama_model", prefs.getString(com.pyassist.trigger.voice.VoiceWakeService.KEY_OLLAMA_MODEL, com.pyassist.trigger.voice.VoiceWakeService.DEFAULT_OLLAMA_MODEL))
            .put("llm_timeout_sec", com.pyassist.trigger.voice.VoiceWakeService.llmTimeoutSec(prefs))
            .toString()
    }

    /** time_range：当前时间是否落在 [from, to] 窗内；from>to 时跨零点（如 22:00-07:00）。 */
    private fun checkTimeRange(cond: TriggerCondition): Boolean {
        val fromMin = parseHm(cond.from) ?: return fail("time_range from 非法: ${cond.from}")
        val toMin = parseHm(cond.to) ?: return fail("time_range to 非法: ${cond.to}")
        val now = Calendar.getInstance()
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return if (fromMin <= toMin) nowMin in fromMin..toMin
        else nowMin >= fromMin || nowMin <= toMin
    }

    /** charging：sticky ACTION_BATTERY_CHANGED 读充电状态（与 DeviceApi.battery 同法）。 */
    private fun checkCharging(context: Context, cond: TriggerCondition): Boolean {
        val expected = cond.value?.jsonPrimitive?.booleanOrNull
            ?: return fail("charging value 非法: ${cond.value}")
        val statusIntent: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = statusIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        return charging == expected
    }

    /** network：ConnectivityManager 当前传输 → "wifi"|"cellular"|"disconnected"。 */
    private fun checkNetwork(context: Context, cond: TriggerCondition): Boolean {
        val expected = cond.value?.jsonPrimitive?.contentOrNull
            ?: return fail("network value 非法: ${cond.value}")
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val actual = when {
            caps == null -> TriggerCondition.NETWORK_DISCONNECTED
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TriggerCondition.NETWORK_WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> TriggerCondition.NETWORK_CELLULAR
            else -> "other"
        }
        return actual == expected
    }

    /** battery_level：BatteryManager 读电量百分比，按 op（>=/<=）与阈值比较。 */
    private fun checkBatteryLevel(context: Context, cond: TriggerCondition): Boolean {
        val threshold = cond.value?.jsonPrimitive?.intOrNull
            ?: return fail("battery_level value 非法: ${cond.value}")
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (level < 0) return fail("电量读取失败: $level")
        return when (cond.op) {
            ">=" -> level >= threshold
            "<=" -> level <= threshold
            else -> fail("battery_level op 非法: ${cond.op}")
        }
    }

    /** screen：PowerManager.isInteractive。 */
    private fun checkScreen(context: Context, cond: TriggerCondition): Boolean {
        val expected = cond.value?.jsonPrimitive?.contentOrNull
            ?: return fail("screen value 非法: ${cond.value}")
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return (expected == "on") == pm.isInteractive
    }

    /**
     * bt_connected：蓝牙音频设备当前是否处于连接状态（AudioManager.getDevices 输出侧
     * A2DP/SCO 设备判定，无需蓝牙权限）。mac 为空=任意蓝牙音频设备；mac 指定=该设备在线。
     * 典型场景："耳机连着才语音播报微信通知"（value=true + mac=耳机地址）。
     */
    private fun checkBtConnected(context: Context, cond: TriggerCondition): Boolean {
        val expected = cond.value?.jsonPrimitive?.booleanOrNull
            ?: return fail("bt_connected value 非法: ${cond.value}")
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val btAudioDevices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        }
        val mac = cond.mac?.trim().orEmpty()
        val connected = if (mac.isEmpty()) {
            btAudioDevices.isNotEmpty()
        } else {
            btAudioDevices.any { it.address.equals(mac, ignoreCase = true) }
        }
        return connected == expected
    }

    /**
     * workday：法定节假日/调休表判定（B3）。value=true 要求当天是工作日，false 要求休息日。
     * 表数据 assets 内置 2025/2026 官方安排，filesDir/holiday_cn.json 可覆盖（HolidayTable）；
     * 表不可用/解析失败时按周一~周五规则兜底（fail-open，与类 KDoc 一致）。
     */
    private fun checkWorkday(context: Context, cond: TriggerCondition): Boolean {
        val expected = cond.value?.jsonPrimitive?.booleanOrNull
            ?: return fail("workday value 非法: ${cond.value}")
        val (holidays, workdays) = HolidayTable.load(context)
        if (holidays.isEmpty() && workdays.isEmpty()) {
            Log.w(TAG, "节假日表不可用，按周一~周五规则判定")
        }
        val now = Calendar.getInstance()
        val dateIso = String.format(
            java.util.Locale.US, "%04d-%02d-%02d",
            now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH)
        )
        val dowIso = when (now.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> 1
            Calendar.TUESDAY -> 2
            Calendar.WEDNESDAY -> 3
            Calendar.THURSDAY -> 4
            Calendar.FRIDAY -> 5
            Calendar.SATURDAY -> 6
            else -> 7
        }
        return HolidayTable.isWorkday(dateIso, dowIso, holidays, workdays) == expected
    }

    /** "HH:mm" → 分钟数（0-1439）；非法返回 null。 */
    private fun parseHm(s: String?): Int? {
        val m = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(s?.trim().orEmpty()) ?: return null
        val h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        if (h !in 0..23 || min !in 0..59) return null
        return h * 60 + min
    }

    /** 参数非法/读取失败：放行并告警（设计决策见类 KDoc）。 */
    private fun fail(msg: String): Boolean {
        Log.w(TAG, "$msg，放行")
        return true
    }
}
