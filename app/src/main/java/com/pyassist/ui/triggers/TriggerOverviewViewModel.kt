package com.pyassist.ui.triggers

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.TriggerDao
import com.pyassist.data.db.TriggerEntity
import com.pyassist.data.db.TriggerLogDao
import com.pyassist.data.db.TriggerLogEntity
import com.pyassist.engine.CronEval
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.schedule.NextRunCalculator
import com.pyassist.trigger.schedule.ScheduleCoordinator
import com.pyassist.workflow.WorkflowRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 触发器总览页 ViewModel：跨脚本/工作流的全部触发器列表 + 全局启停。
 * 排序：启用的在前；其中定时类按下次触发时间升序（最近要跑的最显眼）。
 */
@HiltViewModel
class TriggerOverviewViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val savedStateHandle: androidx.lifecycle.SavedStateHandle,
    private val triggerDao: TriggerDao,
    private val triggerLogDao: TriggerLogDao,
    private val scriptRepository: ScriptRepository,
    private val workflowRepository: WorkflowRepository,
    private val nextRunCalculator: NextRunCalculator
) : ViewModel() {

    /** 全部触发器（排序：停用沉底 → 定时按 nextRunAt 升序 → id）。 */
    val triggers: StateFlow<List<TriggerEntity>> = triggerDao.observeAll()
        .map { list ->
            list.sortedWith(
                compareBy(
                    { !it.enabled },
                    { if (it.type == TriggerManager.TYPE_SCHEDULE && it.nextRunAt > 0) it.nextRunAt else Long.MAX_VALUE },
                    { it.id }
                )
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** scriptId → 脚本名。 */
    val scriptNames: StateFlow<Map<Long, String>> = scriptRepository.observeAll()
        .map { list -> list.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** workflowId → 工作流名。 */
    val workflowNames: StateFlow<Map<Long, String>> = workflowRepository.observeAll()
        .map { list -> list.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** triggerId → 最近评估日志（D1 排障可见性：展开卡片查看触发/未触发原因；主/:py 写入都会刷）。 */
    val recentLogs: StateFlow<Map<Long, List<TriggerLogEntity>>> = triggerLogDao.observeRecent(300)
        .map { list -> list.groupBy { it.triggerId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    // ─── 焦点过滤（P2 触发器统一：triggers/{scriptId} 与工作流铃铛都跳这里带焦点） ───

    /** 焦点目标（isWorkflow, id）；来自导航 query 参数 focus=script:N / workflow:N。 */
    data class Focus(val isWorkflow: Boolean, val id: Long)

    companion object {
        /** 解析焦点串（"script:42"→(false,42)；非法/空 → null）。纯函数，单测直调。 */
        internal fun parseFocus(raw: String?): Focus? {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return null
            val i = s.indexOf(':')
            if (i <= 0) return null
            val id = s.substring(i + 1).toLongOrNull() ?: return null
            return when (s.substring(0, i)) {
                "script" -> Focus(false, id)
                "workflow" -> Focus(true, id)
                else -> null
            }
        }

        /** 焦点匹配（纯函数）：工作流触发器 targetType=WORKFLOW 且 scriptId=工作流 id；否则脚本 id 直等。 */
        internal fun matchesFocus(t: TriggerEntity, f: Focus): Boolean =
            if (f.isWorkflow) t.targetType == "WORKFLOW" && t.scriptId == f.id
            else t.targetType == "SCRIPT" && t.scriptId == f.id
    }

    /** 当前焦点（无焦点=null；新建表单预选用）。 */
    val currentFocus: Focus? get() = focus

    /** 当前焦点（无焦点=null）。 */
    private val focus: Focus? = parseFocus(savedStateHandle.get<String>("focus"))

    /** 只看焦点目标开关（有焦点时默认开，用户可切回全景）。 */
    val focusedOnly = MutableStateFlow(focus != null)

    /** 焦点信息（标题栏副标题/横幅用）：焦点目标名。 */
    val focusLabel: StateFlow<String?> = combine(
        scriptNames, workflowNames
    ) { sn, wn ->
        focus?.let { f ->
            if (f.isWorkflow) "工作流：" + (wn[f.id] ?: "#${f.id}")
            else sn[f.id] ?: "脚本 #${f.id}"
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** 应用焦点过滤后的展示清单。 */
    val visibleTriggers: StateFlow<List<TriggerEntity>> =
        combine(triggers, focusedOnly) { list, only ->
            if (only && focus != null) list.filter { matchesFocus(it, focus) } else list
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 启停切换；SCHEDULE 联动排程/取消（与单脚本触发器页同一套协调器）。 */
    fun setEnabled(trigger: TriggerEntity, enabled: Boolean) {
        viewModelScope.launch {
            val updated = trigger.copy(enabled = enabled)
            triggerDao.update(updated)
            if (updated.type == TriggerManager.TYPE_SCHEDULE) {
                ScheduleCoordinator.apply(ctx, updated, nextRunCalculator)
            }
        }
    }

    // ─── 新建（P2 回补：创建入口从 TriggerScreen/WorkflowTriggersDialog 收敛到本页） ───

    /** 校验 cron 并计算下次触发（新建表单实时校验用）。Kotlin→Python（经 :py 进程）。 */
    suspend fun evalCron(cron: String): CronEval = nextRunCalculator.eval(cron)

    /** 已装应用列表（通知/前台事件配置多选用）：实现是 NotifyDialog.kt 捞回的共享函数。 */
    suspend fun installedApps(): List<InstalledApp> = loadInstalledApps(ctx)

    /**
     * 新建触发器：脚本目标直插 triggerDao，工作流目标走 workflowRepository.createTrigger（targetType=WORKFLOW）；
     * SCHEDULE 落库后立即排程（不排等于死触发器）。
     */
    fun create(isWorkflow: Boolean, targetId: Long, type: String, configJson: String) {
        if (targetId <= 0L) return
        viewModelScope.launch {
            val id = if (isWorkflow) {
                workflowRepository.createTrigger(targetId, type, configJson)
            } else {
                triggerDao.insert(
                    TriggerEntity(scriptId = targetId, type = type, configJson = configJson, enabled = true,
                        createdAt = System.currentTimeMillis())
                )
            }
            if (type == TriggerManager.TYPE_SCHEDULE) {
                triggerDao.getById(id)?.let { ScheduleCoordinator.apply(ctx, it, nextRunCalculator) }
            }
        }
    }

    /** 保存触发器多条件（conditionsJson 写回；空列表=清除）。 */
    fun saveConditions(trigger: TriggerEntity, conditions: List<com.pyassist.trigger.condition.TriggerCondition>) {
        viewModelScope.launch {
            triggerDao.update(
                trigger.copy(conditionsJson = com.pyassist.trigger.condition.TriggerCondition.listToJson(conditions))
            )
        }
    }

    /** 删除触发器：SCHEDULE 先取消两条排程通道再删行（与旧单脚本页/WebAppTriggersDialog 同路径）；列表 Flow 自动刷新。 */
    fun delete(trigger: TriggerEntity) {
        viewModelScope.launch {
            if (trigger.type == TriggerManager.TYPE_SCHEDULE) {
                ScheduleCoordinator.cancel(ctx, trigger.id)
            }
            triggerDao.delete(trigger)
        }
    }

    /** 重配（编辑）触发器：configJson 写回原行，SCHEDULE 立即重排程。目标与类型不可改（要改=删旧建新）。 */
    fun updateConfig(trigger: TriggerEntity, configJson: String) {
        viewModelScope.launch {
            val updated = trigger.copy(configJson = configJson)
            triggerDao.update(updated)
            if (updated.type == TriggerManager.TYPE_SCHEDULE) {
                ScheduleCoordinator.apply(ctx, updated, nextRunCalculator)
            }
        }
    }
}
