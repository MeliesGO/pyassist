package com.pyassist.ui.logs

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.LogRepository
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.RunLogEntity
import com.pyassist.data.db.RunLogSummary
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.voice.VoiceCommandDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 日志页 ViewModel：轻量摘要列表（SQL 侧筛选/搜索/统计）+ 详情按 id 订阅全文 + 停止/删除操作。 */
@HiltViewModel
class LogViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val logRepository: LogRepository,
    scriptRepository: ScriptRepository,
    private val executionBus: ExecutionBus
) : ViewModel() {

    /** 过滤脚本 id；LOGS 路由无此参数时为 null（显示全部）。 */
    val scriptId: Long? = savedStateHandle.get<Long>("scriptId")?.takeIf { it > 0 }

    /** 分类筛选条件：null = 全部。脚本筛选仅在 LOGS 路由（scriptId 为空）下有意义。 */
    val filterScriptId = MutableStateFlow<Long?>(null)
    val filterStatus = MutableStateFlow<String?>(null)
    val filterTrigger = MutableStateFlow<String?>(null)

    /** 分类筛选（script/agent/system/external；null=全部；分类日志 P1）。 */
    val filterCategory = MutableStateFlow<String?>(null)

    /** 搜索关键词（SQL 侧同时匹配输出内容与脚本名）。 */
    val searchQuery = MutableStateFlow("")

    private data class LogQuery(
        val scriptId: Long?, val status: String?, val trigger: String?, val q: String?, val category: String?
    )

    /**
     * 日志列表（轻量投影流）：筛选/搜索全部下推 SQL，单条只带输出尾部 200 字符摘要，
     * 不再全量加载 output（原实现 500 条 × 最大 100KB 全进内存；假分页死代码已删）。
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val logs: StateFlow<List<RunLogSummary>> =
        combine(filterScriptId, filterStatus, filterTrigger, searchQuery, filterCategory) { fsid, st, tr, q, cat ->
            LogQuery(scriptId ?: fsid, st, tr, q, cat)
        }.flatMapLatest { spec ->
            logRepository.observeFilteredSummaries(spec.scriptId, spec.status, spec.trigger, spec.q, spec.category)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 详情页单条日志实时流（含完整 output）。 */
    fun observeLog(logId: Long): Flow<RunLogEntity?> = logRepository.observeById(logId)

    /** agent 结构化步骤流（详情页步骤时间线；普通脚本为空表）。 */
    fun observeStepsForLog(logId: Long): Flow<List<com.pyassist.data.db.RunStepEntity>> =
        logRepository.observeStepsForLog(logId)

    /** 近 24h 分类统计（统计卡按类聚合行）。 */
    val categoryStats: StateFlow<List<com.pyassist.data.db.CategoryStat>> =
        logRepository.observeCategoryStats()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 一条运行的完整排障报告（复制分享）。 */
    suspend fun buildReport(logId: Long): String = logRepository.buildReport(logId)

    /** 日志统计信息（SQL 聚合，不加载实体；口径与原来一致：failed 仅 FAILED）。 */
    data class LogStats(
        val total: Int = 0,
        val success: Int = 0,
        val failed: Int = 0,
        val running: Int = 0,
        val avgDurationMs: Long = 0,
        val successRate: Float = 0f
    )

    val stats: StateFlow<LogStats> = logRepository.observeStats().map { s ->
        LogStats(
            total = s.total,
            success = s.success,
            failed = s.failed,
            running = s.running,
            avgDurationMs = s.avgDurationMs?.toLong() ?: 0L,
            successRate = if (s.finished > 0) s.success.toFloat() / s.finished else 0f
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), LogStats())

    /** scriptId → 脚本名，用于列表展示与标题。 */
    val scriptNames: StateFlow<Map<Long, String>> = scriptRepository.observeAll()
        .map { list ->
            val names = list.associate { it.id to it.name }.toMutableMap()
            // 内置语音助手（App 本体能力，无脚本实体）：日志页按保留 id 显示名称
            names[VoiceCommandDispatcher.INTERNAL_ASSISTANT_ID] = "语音助手"
            names
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** 触发类型候选（筛选器用，全量去重不随筛选收缩）。 */
    val triggerTypes: StateFlow<List<String>> = logRepository.observeTriggerTypes()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 当前正在运行的脚本名（ExecutionBus 内存态），顶栏小字状态用；null = 无运行中。 */
    val runningScriptName: StateFlow<String?> = executionBus.runningScriptName

    /** 停止运行中的脚本（任务级取消，终态由 ExecutionBus/主进程归一为 KILLED）。 */
    fun stop(logId: Long) = executionBus.stopExecution(logId)

    fun delete(logId: Long) {
        viewModelScope.launch { logRepository.delete(logId) }
    }

    /** 批量删除选中的日志（多选模式）。 */
    fun deleteAll(ids: Set<Long>) {
        viewModelScope.launch { logRepository.deleteAll(ids) }
    }

    /** 一键清空当前筛选范围（含搜索词与分类，与列表展示范围一致）：无筛选删全部；脚本子页固定按路由 scriptId 删除。 */
    fun clearFiltered() {
        val sid = scriptId ?: filterScriptId.value
        val st = filterStatus.value
        val tr = filterTrigger.value
        val q = searchQuery.value
        val cat = filterCategory.value
        viewModelScope.launch { logRepository.deleteMatching(sid, st, tr, q, cat) }
    }
}
