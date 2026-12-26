package com.pyassist.ui.settings

import com.pyassist.data.StateStore

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.pyassist.ui.theme.LiquidTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 体设置页（主动智能/追求/交情/感官/飞轮的可视化开关）。
 * P4 重排：按「什么时候开口 / 最近触发回看 / 它还会做什么」三组组织，开关存储键一律不动。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BodySettingsScreen(onBack: () -> Unit, onOpenLog: (Long) -> Unit = {}) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("body_settings", Context.MODE_PRIVATE) }

    // 主动智能
    var proactiveEnabled by remember { mutableStateOf(prefs.getBoolean("proactive_enabled", true)) }
    var morningGreeting by remember { mutableStateOf(prefs.getBoolean("morning_greeting", true)) }
    var eveningReview by remember { mutableStateOf(prefs.getBoolean("evening_review", true)) }
    var nightReminder by remember { mutableStateOf(prefs.getBoolean("night_reminder", true)) }
    var eventSpeak by remember { mutableStateOf(prefs.getBoolean("event_speak", true)) }
    var breakWindow by remember { mutableStateOf(prefs.getBoolean("break_window", true)) }

    // 追求
    var pursuitEnabled by remember { mutableStateOf(prefs.getBoolean("pursuit_enabled", true)) }
    var pursuitScan by remember { mutableStateOf(prefs.getBoolean("pursuit_scan", true)) }

    // 交情
    var rapportEnabled by remember { mutableStateOf(prefs.getBoolean("rapport_enabled", true)) }
    var moodAwareness by remember { mutableStateOf(prefs.getBoolean("mood_awareness", true)) }

    // 感官
    var foresightEnabled by remember { mutableStateOf(prefs.getBoolean("foresight_enabled", true)) }
    var situationEnabled by remember { mutableStateOf(prefs.getBoolean("situation_enabled", true)) }

    // 管家
    var butlerEnabled by remember { mutableStateOf(prefs.getBoolean("butler_enabled", true)) }
    var revisitEnabled by remember { mutableStateOf(prefs.getBoolean("revisit_enabled", true)) }

    // 飞轮
    var feedbackEnabled by remember { mutableStateOf(prefs.getBoolean("feedback_enabled", true)) }

    // 组二「最近触发回看」：各主动模块最近一次触发（best-effort，文件/库损坏显示「暂无记录」）
    val moduleRuns by produceState<List<ModuleRun>>(emptyList()) {
        value = withContext(Dispatchers.IO) { loadModuleRuns(context) }
    }

    fun save(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    Scaffold(
        topBar = { LiquidTopBar(title = "主动行为", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            SettingsContentScope {

                // ── 组一：什么时候开口 ──
                SettingsGroupHeader("什么时候开口")
                SettingsCard {
                    SwitchRow(
                        "主动智能", "总开关：关掉后早安/晚安/深夜/事件提醒全部不再发起",
                        proactiveEnabled
                    ) {
                        proactiveEnabled = it
                        save("proactive_enabled", it)
                    }
                    if (proactiveEnabled) {
                        SwitchRow("早安问候", "07:30 早安问候定时任务（带上你的目标）——关掉=少跑这个任务", morningGreeting) {
                            morningGreeting = it; save("morning_greeting", it)
                        }
                        SwitchRow("晚间复盘", "21:00 复盘报告定时任务——关掉=晚上不再收复盘通知", eveningReview) {
                            eveningReview = it; save("evening_review", it)
                        }
                        SwitchRow("深夜提醒", "23:30 深夜提醒定时任务（屏幕还亮才提）——关掉=深夜不再提醒", nightReminder) {
                            nightReminder = it; save("night_reminder", it)
                        }
                        SwitchRow("事件开口", "到家/取件码/电量低等事件开口——关掉=少发这类主动通知", eventSpeak) {
                            eventSpeak = it; save("event_speak", it)
                        }
                        SwitchRow("破窗通知", "真紧急时悬浮通知打断你（电量告急/会议）——关掉=紧急也不再弹窗", breakWindow) {
                            breakWindow = it; save("break_window", it)
                        }
                    }
                }

                // ── 组二：最近触发回看（置顶第二位）──
                SettingsGroupHeader("最近触发回看")
                SettingsCard {
                    Text(
                        "各主动模块最近一次触发的时间与结果，点击可跳运行日志查看当次详情。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                    moduleRuns.forEach { run ->
                        ModuleRunRow(run) { onOpenLog(run.scriptId) }
                    }
                }

                // ── 身份（你是谁）──
                SettingsGroupHeader("身份（你是谁）")
                SettingsCard {
                    var userName by remember { mutableStateOf(prefs.getString("user_name", "") ?: "") }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("你的称呼", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "主动消息会用你的名字（如「早安，小明～」）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        androidx.compose.material3.OutlinedTextField(
                            value = userName,
                            onValueChange = {
                                userName = it
                                prefs.edit().putString("user_name", it).apply()
                            },
                            placeholder = { Text("小明") },
                            singleLine = true,
                            modifier = Modifier.width(120.dp)
                        )
                    }
                }

                // ── 地点（你在哪）──
                SettingsGroupHeader("地点（你在哪）")
                SettingsCard {
                    Text(
                        "配置家/公司的位置，「体」才能感知你在哪里。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                    var showLocationDialog by remember { mutableStateOf<String?>(null) }
                    LocationRow(
                        title = "家",
                        subtitle = if (prefs.contains("home_lat")) {
                            "已配置：" + (prefs.getString("home_name", "家") ?: "家")
                        } else "未配置——点此设置",
                        onClick = { showLocationDialog = "home" }
                    )
                    LocationRow(
                        title = "公司",
                        subtitle = if (prefs.contains("work_lat")) {
                            "已配置：" + (prefs.getString("work_name", "公司") ?: "公司")
                        } else "未配置——点此设置",
                        onClick = { showLocationDialog = "work" }
                    )
                    // 地址设置对话框
                    showLocationDialog?.let { key ->
                        LocationDialog(
                            title = if (key == "home") "设置家" else "设置公司",
                            initialName = prefs.getString("${key}_name", "") ?: "",
                            initialLat = prefs.getString("${key}_lat", "") ?: "",
                            initialLng = prefs.getString("${key}_lng", "") ?: "",
                            initialRadius = prefs.getString("${key}_radius", "200") ?: "200",
                            onSave = { name, lat, lng, radius ->
                                prefs.edit()
                                    .putString("${key}_name", name)
                                    .putString("${key}_lat", lat)
                                    .putString("${key}_lng", lng)
                                    .putString("${key}_radius", radius)
                                    .apply()
                                // 自动建地理围栏触发器（感知升级：地址→围栏→真实感知）；
                                // 保存 toast 补一句围栏副作用（五件套：家/公司 × 新建/已存在/失败）
                                createGeofenceTrigger(context, key, name, lat, lng, radius) { msg ->
                                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                                        android.widget.Toast.makeText(
                                            context, "已保存｜$msg", android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                                showLocationDialog = null
                            },
                            onDismiss = { showLocationDialog = null }
                        )
                    }
                }

                // ── 组三：它还会做什么 ──
                SettingsGroupHeader("它还会做什么")

                // 追求
                SettingsCard {
                    SwitchRow(
                        "追求引擎", "它主动找机会帮你推进目标，不只等你开口",
                        pursuitEnabled
                    ) {
                        pursuitEnabled = it; save("pursuit_enabled", it)
                    }
                    if (pursuitEnabled) {
                        SwitchRow("找机会", "每 2 小时扫一次情境×目标，有机会才开口（宁缺毋滥）", pursuitScan) {
                            pursuitScan = it; save("pursuit_scan", it)
                        }
                    }
                }

                // 交情
                SettingsCard {
                    SwitchRow(
                        "交情记忆", "记录你们的共同经历与偏好，聊天时自然带出",
                        rapportEnabled
                    ) {
                        rapportEnabled = it; save("rapport_enabled", it)
                    }
                    if (rapportEnabled) {
                        SwitchRow("情绪感知", "按时间和场景调语气（深夜少打扰/周末更轻快）", moodAwareness) {
                            moodAwareness = it; save("mood_awareness", it)
                        }
                    }
                }

                // 感官
                SettingsCard {
                    SwitchRow(
                        "情境感知", "汇总 30+ 系统事件判断情境（到家/充电/深夜…），其他能力都靠它",
                        situationEnabled
                    ) {
                        situationEnabled = it; save("situation_enabled", it)
                    }
                    SwitchRow(
                        "预见提醒", "每小时读日历：15 分钟内的事破窗提醒，1 小时内的发条消息",
                        foresightEnabled
                    ) {
                        foresightEnabled = it; save("foresight_enabled", it)
                    }
                }

                // 管家
                SettingsCard {
                    SwitchRow(
                        "管家巡检", "每天 20:30 检查触发器健康，异常才提建议（无异常不打扰）",
                        butlerEnabled
                    ) {
                        butlerEnabled = it; save("butler_enabled", it)
                    }
                    SwitchRow(
                        "贴心回访", "每天 12:30 查待回访清单，到期问一句「上次那个事咋样了」",
                        revisitEnabled
                    ) {
                        revisitEnabled = it; save("revisit_enabled", it)
                    }
                }

                // 飞轮
                SettingsCard {
                    SwitchRow(
                        "反馈回流", "你对消息的点赞/点踩写进记忆与偏好，越用越懂你",
                        feedbackEnabled
                    ) {
                        feedbackEnabled = it; save("feedback_enabled", it)
                    }
                }

                // ── 说明 ──
                SettingsCard {
                    Text(
                        "这些能力共同构成「体」的感知/记忆/行动/主动四环。" +
                            "关掉任一环，飞轮会变慢；全部关掉，它就退回「工具」。" +
                            "建议保持开启，让它越用越懂你。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }
    }
}

/** 组二「最近触发回看」的一行数据：模块名 + 最近触发时间 + 结果徽标 + 跳转参数。 */
private data class ModuleRun(
    val name: String,
    /** 最近触发时间（ms）；null = 暂无记录。 */
    val tsMs: Long?,
    /** run_logs 终态（SUCCESS/FAILED/KILLED/TIMEOUT/RUNNING）；null = 无状态（proactive_state 来源，开口即成功）。 */
    val status: String?,
    /** 日志页路由参数（Routes.LOG_DETAIL 先例）；内部模块恒为 0（打开全量日志列表）。 */
    val scriptId: Long = 0L
)

/** 主动开口场景时间（proactive_state.json spoken 元素）。 */
private data class SpokenEvent(val scene: String, val tsSec: Long)

/**
 * 加载各主动模块最近一次触发（Kotlin→文件/数据库，best-effort：任何一块失败只跳过该块）。
 * 数据源：proactive_state.json（早安/晚安/深夜/事件开口的 scene+ts）、companion_state.json（回访兜底）、
 * run_logs 按 triggerType 查最近一条（管家/回访/追求/预见/反思/目标推进）。
 */
private fun loadModuleRuns(ctx: Context): List<ModuleRun> {
    // ① proactive_state.json：spoken = [{scene, ts(秒)}]
    val spoken = mutableListOf<SpokenEvent>()
    runCatching {
        val json = StateStore.get(ctx).getJson(
            StateStore.domainProactive(), StateStore.proactiveStateFile(ctx), "{}"
        )
        val arr = org.json.JSONObject(json).optJSONArray("spoken") ?: org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            spoken.add(SpokenEvent(o.optString("scene"), o.optLong("ts")))
        }
    }
    // ② run_logs：内部主动模块的 triggerType 集合，按时间倒序取一批，各模块取首条
    val logs = runCatching {
        val ep = dagger.hilt.android.EntryPointAccessors.fromApplication(
            ctx, com.pyassist.di.AppEntryPoint::class.java
        )
        kotlinx.coroutines.runBlocking {
            ep.runLogDao().recentForTriggerTypes(
                listOf("PROACTIVE", "BUTLER", "COMPANION", "PURSUIT", "FORESIGHT", "REFLECTION", "GOAL"),
                60
            )
        }
    }.getOrNull() ?: emptyList()
    fun lastLog(type: String) = logs.firstOrNull { it.triggerType == type }
    fun lastScene(vararg scenes: String): SpokenEvent? =
        spoken.filter { it.scene in scenes }.maxByOrNull { it.tsSec }
    // 事件开口 = spoken 里非早/晚/深夜的场景；没有则兜底 run_logs 里最近一条 PROACTIVE
    val event = spoken.filter { it.scene !in listOf("morning", "evening", "night") }
        .maxByOrNull { it.tsSec }
    val eventLog = if (event == null) lastLog("PROACTIVE") else null
    // ③ companion_state.json：回访 run_logs 缺失时兜底（取最近一条 resolved/created 时间）
    val companionTs = run {
        val log = lastLog("COMPANION")
        if (log != null) return@run log.startedAt
        runCatching {
            val json = StateStore.get(ctx).getJson(
                StateStore.domainCompanion(), StateStore.companionStateFile(ctx), "{}"
            )
            val items = org.json.JSONObject(json).optJSONArray("items") ?: return@run null
            var ts = 0L
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                ts = maxOf(ts, o.optLong("resolved_at"), o.optLong("created"), o.optLong("due"))
            }
            if (ts > 0) ts * 1000 else null
        }.getOrNull()
    }
    val companionLog = lastLog("COMPANION")
    val pursuitLog = lastLog("PURSUIT")
    val butlerLog = lastLog("BUTLER")
    val foresightLog = lastLog("FORESIGHT")
    val reflectionLog = lastLog("REFLECTION")
    val goalLog = lastLog("GOAL")
    return listOf(
        ModuleRun("早安问候", lastScene("morning")?.let { it.tsSec * 1000 }, null),
        ModuleRun("晚间复盘", lastScene("evening")?.let { it.tsSec * 1000 }, null),
        ModuleRun("深夜提醒", lastScene("night")?.let { it.tsSec * 1000 }, null),
        ModuleRun("事件开口", event?.let { it.tsSec * 1000 } ?: eventLog?.startedAt, eventLog?.status),
        ModuleRun("追求（找机会/晚间复盘）", pursuitLog?.startedAt, pursuitLog?.status),
        ModuleRun("管家巡检", butlerLog?.startedAt, butlerLog?.status),
        ModuleRun("朋友回访", companionTs, companionLog?.status),
        ModuleRun("预见提醒", foresightLog?.startedAt, foresightLog?.status),
        ModuleRun("每日反思", reflectionLog?.startedAt, reflectionLog?.status),
        ModuleRun("每日目标推进", goalLog?.startedAt, goalLog?.status),
    )
}

/** 相对时间格式化：刚刚 / N 分钟前 / N 小时前 / N 天前 / yyyy-MM-dd。 */
private fun formatRelativeTime(tsMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val diff = nowMs - tsMs
    if (diff < 60_000) return "刚刚"
    if (diff < 3_600_000) return "${diff / 60_000} 分钟前"
    if (diff < 86_400_000) return "${diff / 3_600_000} 小时前"
    if (diff < 7 * 86_400_000) return "${diff / 86_400_000} 天前"
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = tsMs }
    return "%04d-%02d-%02d".format(
        cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1,
        cal.get(java.util.Calendar.DAY_OF_MONTH)
    )
}

/** 组二触发回看行：模块名 + 相对时间 + 结果徽标。 */
@Composable
private fun ModuleRunRow(run: ModuleRun, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(run.name, style = MaterialTheme.typography.titleSmall)
            Text(
                run.tsMs?.let { formatRelativeTime(it) } ?: "暂无记录",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        // 结果徽标：成功/失败/运行中/暂无记录（语义色）
        val (badge, color) = when {
            run.tsMs == null -> "暂无记录" to MaterialTheme.colorScheme.onSurfaceVariant
            run.status == null -> "成功" to MaterialTheme.colorScheme.primary
            run.status == "SUCCESS" -> "成功" to MaterialTheme.colorScheme.primary
            run.status == "RUNNING" -> "运行中" to MaterialTheme.colorScheme.primary
            else -> "失败" to MaterialTheme.colorScheme.error
        }
        Text(
            badge,
            style = MaterialTheme.typography.bodySmall,
            color = color,
            modifier = Modifier.padding(end = 4.dp)
        )
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 开关行（标题 + 副标题 + Switch）。 */
@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** 地点配置行（标题 + 状态 + 点击设置）。 */
@Composable
private fun LocationRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Icon(
            androidx.compose.material.icons.Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * 地址保存后自动建地理围栏触发器（感知升级）。
 * onResult 在主线程外回调一句结果文案，由调用方拼进「已保存｜…」toast。
 */
private fun createGeofenceTrigger(
    context: android.content.Context,
    key: String,
    name: String,
    lat: String,
    lng: String,
    radius: String,
    onResult: (String) -> Unit = {}
) {
    val latD = lat.toDoubleOrNull() ?: return
    val lngD = lng.toDoubleOrNull() ?: return
    val radiusI = radius.toIntOrNull() ?: 200
    if (latD == 0.0 && lngD == 0.0) return
    android.util.Log.i("BodySettings", "createGeofenceTrigger: key=$key lat=$latD lng=$lngD r=$radiusI")
    Thread {
        try {
            val ep = dagger.hilt.android.EntryPointAccessors.fromApplication(
                context, com.pyassist.di.AppEntryPoint::class.java
            )
            val dao = ep.triggerDao()
            val existing = kotlinx.coroutines.runBlocking {
                dao.getEnabled().find {
                    it.type == "EVENT" && it.configJson.contains("geofence")
                }
            }
            if (existing != null) {
                android.util.Log.i("BodySettings", "围栏已存在，跳过创建")
                onResult("地理围栏触发器已存在")
                return@Thread
            }
            val configJson = org.json.JSONObject().apply {
                put("event", "geofence")
                put("lat", latD)
                put("lng", lngD)
                put("radius_m", radiusI)
                put("transition", "enter")
            }.toString()
            kotlinx.coroutines.runBlocking {
                dao.insert(
                    com.pyassist.data.db.TriggerEntity(
                        scriptId = 0,
                        type = "EVENT",
                        configJson = configJson,
                        enabled = true,
                        createdAt = System.currentTimeMillis()
                    )
                )
            }
            android.util.Log.i("BodySettings", "✅ 地理围栏已建：$name ($latD,$lngD) r=$radiusI")
            onResult("已创建地理围栏触发器")
        } catch (t: Throwable) {
            android.util.Log.w("BodySettings", "❌ 地理围栏创建失败", t)
            onResult("地理围栏创建失败（可稍后重试）")
        }
    }.start()
}

/** 地址设置对话框。 */
@Composable
private fun LocationDialog(
    title: String,
    initialName: String = "",
    initialLat: String = "",
    initialLng: String = "",
    initialRadius: String = "200",
    onSave: (name: String, lat: String, lng: String, radius: String) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf(initialName) }
    var lat by remember { mutableStateOf(initialLat) }
    var lng by remember { mutableStateOf(initialLng) }
    var radius by remember { mutableStateOf(initialRadius) }

    com.pyassist.ui.theme.GlassDialog(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("名称") },
                placeholder = { Text("家 / 公司") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = lat,
                onValueChange = { lat = it },
                label = { Text("纬度") },
                placeholder = { Text("如 39.9042") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = lng,
                onValueChange = { lng = it },
                label = { Text("经度") },
                placeholder = { Text("如 116.4074") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            // 获取当前位置按钮
            Spacer(modifier = Modifier.height(8.dp))
            val context = androidx.compose.ui.platform.LocalContext.current
            var locating by remember { mutableStateOf(false) }
            TextButton(onClick = {
                locating = true
                // 异步取定位（DeviceApi.locationJson 最后已知位置）
                Thread {
                    try {
                        val ep = dagger.hilt.android.EntryPointAccessors.fromApplication(
                            context, com.pyassist.di.AppEntryPoint::class.java
                        )
                        val json = com.pyassist.api.DeviceApi(context).locationJson()
                        val o = org.json.JSONObject(json)
                        val la = o.optDouble("lat", 0.0)
                        val ln = o.optDouble("lng", 0.0)
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            if (la != 0.0 || ln != 0.0) {
                                lat = la.toString()
                                lng = ln.toString()
                            }
                            locating = false
                        }
                    } catch (_: Throwable) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            locating = false
                        }
                    }
                }.start()
            }, enabled = !locating) {
                Text(if (locating) "定位中…" else "获取当前位置")
            }
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = radius,
                onValueChange = { radius = it },
                label = { Text("半径（米）") },
                placeholder = { Text("200") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row {
                TextButton(onClick = onDismiss) { Text("取消") }
                Spacer(modifier = Modifier.width(8.dp))
                TextButton(onClick = {
                    onSave(name, lat, lng, radius)
                }) { Text("保存") }
            }
        }
    }
}
