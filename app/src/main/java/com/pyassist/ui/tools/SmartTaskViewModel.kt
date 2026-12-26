package com.pyassist.ui.tools

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.SkillRepository
import com.pyassist.data.SmartTaskTemplates
import com.pyassist.data.db.RunLogDao
import com.pyassist.data.db.TriggerDao
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「智能任务」页 ViewModel：定时型智能任务（scheduleCron 非空的技能）的清单/启停/立即运行/删除/模板创建。
 * 存储零新增：技能=SkillRepository（save 自动同步 SCHEDULE 触发器），上次运行=run_logs 按时间窗软关联。
 */
@HiltViewModel
class SmartTaskViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val skillRepository: SkillRepository,
    private val triggerDao: TriggerDao,
    private val runLogDao: RunLogDao,
    private val executionBus: com.pyassist.engine.ExecutionBus
) : ViewModel() {

    /** 任务行（上次运行状态单独异步补齐）。 */
    data class TaskUi(
        val row: SmartTaskTemplates.Row,
        val lastStatus: String? = null,   // SUCCESS/FAILED/…（null=从未跑过或还没查到）
        val lastRunAt: Long = 0
    )

    private val _tasks = MutableStateFlow<List<TaskUi>>(emptyList())
    val tasks: StateFlow<List<TaskUi>> = _tasks

    /** 一次性提示（创建成功/运行已发起等），UI 读完即清空。 */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice

    init {
        viewModelScope.launch {
            combine(skillRepository.observeAll(), triggerDao.observeAll()) { skills, triggers ->
                SmartTaskTemplates.selectRows(skills, triggers)
            }.collect { rows ->
                val lastRuns = withContext(Dispatchers.IO) {
                    rows.associate { r ->
                        // 时间窗软关联（哨兵 scriptId=0 与旧宿主 id 都能查；触发器缺失则跳过）
                        val log = if (r.lastFiredAt > 0 && r.triggerId != null) {
                            runCatching {
                                runLogDao.latestScheduleRunNear(
                                    r.assistantScriptId, r.lastFiredAt - 60_000, r.lastFiredAt + 600_000
                                )
                            }.getOrNull()
                        } else null
                        r.skillId to log
                    }
                }
                _tasks.value = rows.map { r ->
                    TaskUi(r, lastRuns[r.skillId]?.status, lastRuns[r.skillId]?.startedAt ?: 0L)
                }
            }
        }
    }

    /** 启停：写技能 enabled——SkillRepository.save 内部 syncTrigger 会联动触发器开关与重排程。 */
    fun setEnabled(task: TaskUi, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val skill = skillRepository.getById(task.row.skillId) ?: return@launch
            skillRepository.save(skill.copy(enabled = enabled))
        }
    }

    /** 立即运行：按 AlarmReceiver 同款 extras 走 internal:assistant 哨兵直挂（E1：不再借宿主脚本；
     *  静默，结果进运行日志；triggerType 沿用 SCHEDULE 保持「上次运行」时间窗软关联可查）。 */
    fun runNow(task: TaskUi) {
        viewModelScope.launch(Dispatchers.IO) {
            val skill = skillRepository.getById(task.row.skillId) ?: return@launch
            executionBus.startExecutionWithPath(
                0L, "internal:assistant", "定时任务·${skill.name}", TriggerManager.TYPE_SCHEDULE,
                mapOf(
                    TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_MANUAL_RUN,
                    "force_agent" to "1",
                    "skill_name" to skill.name,
                    "skill_template" to skill.promptTemplate,
                    "skill_tools" to skill.allowedToolsJson,
                    "voice_command" to "手动立即执行技能「${skill.name}」",
                    // 无头 agent 调用必须走 assistantConfigJson（对照 ReflectionScheduler），裸传 silent 会回落已失效内置端点
                    "voice_config" to VoiceWakeService.assistantConfigJson(ctx, silent = true)
                ),
                timeoutMs = 10 * 60 * 1000L
            )
            _notice.value = "已发起运行「${skill.name}」，结果见运行日志"
        }
    }

    /** 删除：技能行 + 关联触发器级联清理（取消排程含在 SkillRepository.delete 内，单一职责收口）。 */
    fun delete(task: TaskUi) {
        viewModelScope.launch(Dispatchers.IO) {
            skillRepository.delete(task.row.skillId)
            _notice.value = "已删除「${task.row.name}」"
        }
    }

    /** 从内置模板一键创建（save 即同步触发器并排程）。 */
    fun createFromTemplate(templateIndex: Int) {
        val tpl = SmartTaskTemplates.ALL.getOrNull(templateIndex) ?: return
        viewModelScope.launch(Dispatchers.IO) {
            skillRepository.save(tpl.copy())
            _notice.value = "已创建「${tpl.name}」（${SmartTaskTemplates.cronHuman(tpl.scheduleCron)}）"
        }
    }

    /** UI 读完提示后清空。 */
    fun consumeNotice() {
        _notice.value = null
    }
}
