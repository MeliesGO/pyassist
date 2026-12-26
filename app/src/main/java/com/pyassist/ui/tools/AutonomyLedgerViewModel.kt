package com.pyassist.ui.tools

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.AutonomyLedger
import com.pyassist.data.db.ProposalDao
import com.pyassist.data.db.RunLogDao
import com.pyassist.data.db.RunStepDao
import com.pyassist.data.db.SkillDao
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

/**
 * 自主账本页 ViewModel（S4b）：聚合四类账目——无头任务账（近 7 天）/提案账/技能账/行为指标（近 30 天）。
 * IO 全在这里（Room + ai_usage.jsonl 文件），聚合计算全部委托 AutonomyLedger 纯函数。
 */
@HiltViewModel
class AutonomyLedgerViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val runLogDao: RunLogDao,
    private val runStepDao: RunStepDao,
    private val proposalDao: ProposalDao,
    private val skillDao: SkillDao
) : ViewModel() {

    /** 页面状态（loading 期间各字段为空态默认值）。 */
    data class UiState(
        val loading: Boolean = true,
        val days: List<AutonomyLedger.DayBucket> = emptyList(),
        val tasks: List<AutonomyLedger.TaskEntry> = emptyList(),
        val proposals: AutonomyLedger.ProposalLedger = AutonomyLedger.ProposalLedger(0, 0, 0, 0),
        val skills: List<AutonomyLedger.SkillEntry> = emptyList(),
        val metrics: AutonomyLedger.BehaviorMetrics =
            AutonomyLedger.BehaviorMetrics(0, 0, 0, 0, 0, 0, 0, 0.0)
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val since7d = now - TASK_DAYS * DAY_MS
            val since30d = now - METRIC_DAYS * DAY_MS
            // 用量记录（:py 进程写入的 jsonl；读近 7 天即可覆盖趋势与任务归属两个用途）
            val usage = readUsage().filter { it.tsMs >= since7d }
            val runs = runLogDao.getInternalRunsSince(since7d, TASK_LIMIT)
            val completion = runLogDao.internalCompletionSince(since30d)
            val stats = runStepDao.behaviorStatsSince(since30d, AutonomyLedger.DANGER_CONFIRM_TOOLS)
            val proposals = proposalDao.countByStatus()
            val skills = skillDao.observeAll().first()
            _state.value = UiState(
                loading = false,
                days = AutonomyLedger.dailyBuckets(usage, TASK_DAYS, now),
                tasks = AutonomyLedger.taskLedger(runs, usage, now),
                proposals = AutonomyLedger.proposalLedger(proposals),
                skills = AutonomyLedger.skillLedger(skills, now),
                metrics = AutonomyLedger.behaviorMetrics(completion, stats, completion?.total ?: 0)
            )
        }
    }

    /** 读 filesDir/ai_usage.jsonl 全部行（坏行跳过；文件不存在=空）。 */
    private fun readUsage(): List<AutonomyLedger.UsageRec> {
        val f = File(ctx.filesDir, "ai_usage.jsonl")
        if (!f.isFile) return emptyList()
        return runCatching {
            f.readLines().mapNotNull { AutonomyLedger.parseUsageLine(it) }
        }.getOrDefault(emptyList())
    }

    private companion object {
        const val TASK_DAYS = 7
        const val METRIC_DAYS = 30
        const val TASK_LIMIT = 60
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
