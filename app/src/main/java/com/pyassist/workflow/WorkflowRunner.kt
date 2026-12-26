package com.pyassist.workflow

import android.content.Context
import android.util.Log
import com.pyassist.node.NodeRepository
import com.pyassist.engine.ExecutionBus
import com.pyassist.data.LogRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 工作流执行器：经 ExecutionBus 的 Messenger 通道送 :py 进程执行。
 * workflow_runner.py 在 :py 进程内解析图 JSON 并逐节点执行。
 * 终态监听：订阅 ExecutionBus.statusEvents，当对应 logId 终态到达时回写 workflow_runs。
 */
@Singleton
class WorkflowRunner @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val workflowRepository: WorkflowRepository,
    private val nodeRepository: NodeRepository,
    private val executionBus: ExecutionBus
) {
    companion object {
        private const val TAG = "WorkflowRunner"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** logId → (workflowRunId, workflowId)，用于终态回写。 */
    private val pendingRuns = mutableMapOf<Long, Pair<Long, Long>>()

    init {
        // 订阅执行终态，回写 workflow_runs
        scope.launch {
            executionBus.statusEvents.collect { event ->
                val pending = pendingRuns.remove(event.logId) ?: return@collect
                val (runId, workflowId) = pending
                val status = when (event.status) {
                    LogRepository.STATUS_SUCCESS -> "SUCCESS"
                    LogRepository.STATUS_FAILED -> "FAILED"
                    LogRepository.STATUS_KILLED -> "KILLED"
                    LogRepository.STATUS_TIMEOUT -> "TIMEOUT"
                    else -> event.status
                }
                workflowRepository.finishRun(
                    runId = runId,
                    status = status,
                    nodeOutputs = "{}",
                    error = if (status != "SUCCESS") "执行状态: $status" else ""
                )
                Log.i(TAG, "工作流 $workflowId 运行 $runId 终态: $status")
            }
        }
    }

    /**
     * 执行一个工作流。
     * @param workflowId 工作流 ID
     * @param triggerType 触发来源
     * @param variables 额外变量
     * @return 工作流运行日志 ID
     */
    suspend fun run(workflowId: Long, triggerType: String = "MANUAL", variables: Map<String, String> = emptyMap()): Long {
        Log.i(TAG, "WorkflowRunner.run() called with workflowId=$workflowId")
        val workflow = workflowRepository.getById(workflowId)
            ?: throw IllegalArgumentException("工作流不存在: $workflowId")

        Log.i(TAG, "Workflow loaded: ${workflow.name}")
        val runId = workflowRepository.startRun(workflowId, triggerType)
        Log.i(TAG, "Workflow run started, runId=$runId")

        try {
            val nodesDir = nodeRepository.nodesDir.absolutePath

            // 图正文以文件为准；节点注入当前 scriptPath（节点文件搬进工作区/改名后旧图也能跑）
            val graphJson = workflowRepository.enrichScriptPaths(workflowRepository.readGraph(workflow))

            // 合并全局变量和触发器变量
            val graphObj = JSONObject(graphJson)
            val globalVars = graphObj.optJSONObject("variables")?.optJSONObject("global") ?: JSONObject()
            val allVars = mutableMapOf<String, String>()
            globalVars.keys().forEach { key -> allVars[key] = globalVars.getString(key) }
            allVars.putAll(variables)
            // 将触发器 extras 存入 _trigger_extras 变量
            if (variables.isNotEmpty()) {
                allVars["_trigger_extras"] = JSONObject(variables as Map<*, *>).toString()
            }

            // 经 ExecutionBus 的 Messenger 通道送 :py 进程执行
            val (ok, resultJson, error) = executionBus.executeWorkflow(
                graphJson = graphJson,
                nodesDir = nodesDir,
                variables = allVars
            )

            // 解析结果
            val nodeOutputs = try {
                val result = JSONObject(resultJson)
                result.optJSONObject("node_outputs")?.toString() ?: "{}"
            } catch (_: Exception) { "{}" }

            workflowRepository.finishRun(
                runId = runId,
                status = if (ok) "SUCCESS" else "FAILED",
                nodeOutputs = nodeOutputs,
                error = error
            )

            Log.i(TAG, "工作流 $workflowId 执行${if (ok) "成功" else "失败"}，runId=$runId")

        } catch (e: Exception) {
            workflowRepository.finishRun(
                runId = runId,
                status = "FAILED",
                nodeOutputs = "{}",
                error = e.message ?: "未知错误"
            )
            Log.e(TAG, "工作流 $workflowId 执行异常", e)
        }

        return runId
    }
}
