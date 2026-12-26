package com.pyassist.ui.automation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.LogRepository
import com.pyassist.data.ScriptRepository
import com.pyassist.engine.ExecutionBus
import com.pyassist.workflow.WorkflowRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** 自动化总览摘要：脚本/工作流数量与运行统计（只读投影）。 */
data class AutomationOverviewStats(
    val scripts: Int = 0,
    val workflows: Int = 0,
    val enabledWorkflows: Int = 0,
    val totalRuns: Int = 0,
    val failedRuns: Int = 0
)

/** 自动化总览 ViewModel：聚合脚本、工作流与运行统计流。 */
@HiltViewModel
class AutomationOverviewViewModel @Inject constructor(
    scriptRepository: ScriptRepository,
    workflowRepository: WorkflowRepository,
    logRepository: LogRepository,
    executionBus: ExecutionBus
) : ViewModel() {

    val stats: StateFlow<AutomationOverviewStats> = combine(
        scriptRepository.observeAll(),
        workflowRepository.observeAll(),
        logRepository.observeStats()
    ) { scripts, workflows, runs ->
        AutomationOverviewStats(
            scripts = scripts.count { it.webappId.isBlank() },
            workflows = workflows.size,
            enabledWorkflows = workflows.count { it.enabled },
            totalRuns = runs.total,
            failedRuns = runs.failed
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AutomationOverviewStats())

    val runningScriptName: StateFlow<String?> = executionBus.runningScriptName
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
}
