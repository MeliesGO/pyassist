package com.pyassist.ui.logs

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.db.WorkflowEntity
import com.pyassist.data.db.WorkflowRunEntity
import com.pyassist.workflow.WorkflowRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** 工作流日志 ViewModel：加载工作流运行记录。 */
@HiltViewModel
class WorkflowLogViewModel @Inject constructor(
    workflowRepository: WorkflowRepository
) : ViewModel() {

    /** 所有工作流运行记录（按时间倒序）。 */
    val runs: StateFlow<List<WorkflowRunEntity>> = workflowRepository.observeAllRuns()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** workflowId → 工作流名称。 */
    val workflowNames: StateFlow<Map<Long, String>> = workflowRepository.observeAll()
        .map { list -> list.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())
}
