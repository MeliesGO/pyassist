package com.pyassist.ui.today

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.ChatRepository
import com.pyassist.data.LogRepository
import com.pyassist.data.StateStore
import com.pyassist.data.db.ChatSessionEntity
import com.pyassist.data.db.RunLogStats
import com.pyassist.data.db.RunLogSummary
import com.pyassist.engine.ExecutionBus
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONArray
import javax.inject.Inject

/** 目标摘要（今日页进度展示用，来源 state.db[domain=goals]；含下一步与当前卡点）。 */
data class GoalBrief(
    val id: String, val title: String, val done: Int, val total: Int,
    val nextAction: String = "", val blocker: String = ""
)

/** 解析活跃目标摘要：status=active（空视为 active），忽略归档项；损坏 JSON 返回空表。 */
internal fun parseActiveGoals(json: String): List<GoalBrief> {
    val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val status = o.optString("status", "active").ifBlank { "active" }
        if (status != "active") return@mapNotNull null
        val plan = o.optJSONArray("plan") ?: JSONArray()
        var done = 0
        var total = 0
        var stepBlocker = ""
        for (j in 0 until plan.length()) {
            val s = plan.optJSONObject(j) ?: continue
            val tasks = s.optJSONArray("tasks")
            if (tasks != null && tasks.length() > 0) {
                for (k in 0 until tasks.length()) {
                    val t = tasks.optJSONObject(k) ?: continue
                    total++
                    if (t.optString("status") == "done") done++
                    if (stepBlocker.isBlank() && t.optString("status") != "done" &&
                        t.optString("blocker").isNotBlank()
                    ) {
                        stepBlocker = t.optString("blocker")
                    }
                }
            } else {
                total++
                if (s.optString("status") == "done") done++
                if (stepBlocker.isBlank() && s.optString("status") != "done" &&
                    s.optString("blocker").isNotBlank()
                ) {
                    stepBlocker = s.optString("blocker")
                }
            }
        }
        GoalBrief(
            id = o.optString("id"),
            title = o.optString("title").ifBlank { "未命名目标" },
            done = done,
            total = total,
            nextAction = o.optString("next_action"),
            blocker = o.optString("blocker").ifBlank { stepBlocker }
        )
    }
}

/** 首页问候语（按小时）。 */
internal fun greetingForHour(hour: Int): String = when (hour) {
    in 5..10 -> "早上好"
    in 11..13 -> "中午好"
    in 14..17 -> "下午好"
    in 18..22 -> "晚上好"
    else -> "夜深了"
}

/** 「今日」首页 ViewModel：聚合会话/运行统计/活跃目标（只读轻量投影）。 */
@HiltViewModel
class TodayViewModel @Inject constructor(
    @ApplicationContext private val appCtx: Context,
    private val chatRepository: ChatRepository,
    private val logRepository: LogRepository,
    executionBus: ExecutionBus
) : ViewModel() {

    val sessions: StateFlow<List<ChatSessionEntity>> = chatRepository.observeSessions()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val stats: StateFlow<RunLogStats> = logRepository.observeStats()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), RunLogStats(0, 0, 0, 0, 0, null))

    val recentLogs: StateFlow<List<RunLogSummary>> = logRepository
        .observeFilteredSummaries(null, null, null, null, null)
        .map { it.take(4) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val runningScriptName: StateFlow<String?> = executionBus.runningScriptName
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _goals = MutableStateFlow<List<GoalBrief>>(emptyList())
    val goals: StateFlow<List<GoalBrief>> = _goals.asStateFlow()

    init { refreshGoals() }

    /** 重读 goals 域（页面回到前台/从目标页返回后刷新）。Kotlin→StateStore 同步读，放 IO。 */
    fun refreshGoals() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val json = StateStore.get(appCtx).getJson(
                    StateStore.domainGoals(), StateStore.goalsFile(appCtx), "[]"
                )
                _goals.value = parseActiveGoals(json)
            }
        }
    }

    /** 清除全部失败运行日志（今日页「待处理 · 失败运行」清理；统计流随 Room 失效自动回落）。 */
    fun clearFailedRuns() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { logRepository.deleteFailed() }
        }
    }

    /** 新建会话并回调会话 id（首页「问问助手」入口）。 */
    fun createNew(onCreated: (Long) -> Unit) {
        viewModelScope.launch {
            onCreated(chatRepository.createSession("新对话"))
        }
    }
}
