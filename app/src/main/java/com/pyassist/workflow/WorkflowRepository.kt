package com.pyassist.workflow

import com.pyassist.data.WorkspaceManager
import com.pyassist.data.db.NodeDao
import com.pyassist.data.db.TriggerDao
import com.pyassist.data.db.TriggerEntity
import com.pyassist.data.db.WorkflowDao
import com.pyassist.data.db.WorkflowEntity
import com.pyassist.data.db.WorkflowRunDao
import com.pyassist.data.db.WorkflowRunEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 工作流仓库：图正文真相源 = `<ws>/workflows/<名称>.workflow.json` 文件（filePath 索引），
 * workflows 表 graphJson 列保存时镜像（文件失踪/旧行兜底）；管理 workflows 表、workflow_runs 表和工作流触发器。
 */
@Singleton
class WorkflowRepository @Inject constructor(
    private val workflowDao: WorkflowDao,
    private val workflowRunDao: WorkflowRunDao,
    private val triggerDao: TriggerDao,
    private val nodeDao: NodeDao,
    private val workspace: WorkspaceManager
) {
    fun observeAll(): Flow<List<WorkflowEntity>> = workflowDao.observeAll()

    suspend fun getById(id: Long): WorkflowEntity? = workflowDao.getById(id)

    /** 新建工作流：图正文直接落 `<ws>/workflows/<名称>.workflow.json`（重名 -2 递增），DB 登记索引行。 */
    suspend fun create(name: String, description: String = "", graphJson: String = "{}", triggerJson: String = ""): Long {
        val now = System.currentTimeMillis()
        val file = withContext(Dispatchers.IO) {
            WorkspaceManager.uniqueScriptFile(workspace.workflowsDir(), name, WORKFLOW_FILE_EXT)
                .apply { writeText(graphJson.ifBlank { "{}" }) }
        }
        return workflowDao.insert(
            WorkflowEntity(
                name = name,
                description = description,
                graphJson = graphJson,
                triggerJson = triggerJson,
                filePath = file.absolutePath,
                createdAt = now,
                updatedAt = now
            )
        )
    }

    /** 读图正文（执行/编辑唯一正确入口）：filePath 指向的文件在 → 以文件为准；否则 graphJson 镜像兜底。 */
    suspend fun readGraph(entity: WorkflowEntity): String = withContext(Dispatchers.IO) {
        if (entity.filePath.isNotBlank()) {
            val f = File(entity.filePath)
            if (f.isFile) return@withContext f.readText()
        }
        entity.graphJson
    }

    suspend fun update(entity: WorkflowEntity) {
        workflowDao.update(entity.copy(updatedAt = System.currentTimeMillis()))
    }

    /** 保存图：写正文文件（filePath 失踪时按当前名称重新分配），镜像同步进 graphJson 列。 */
    suspend fun saveGraph(id: Long, graphJson: String) {
        val entity = workflowDao.getById(id) ?: return
        val now = System.currentTimeMillis()
        val file = withContext(Dispatchers.IO) {
            val cur = entity.filePath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
                ?: WorkspaceManager.uniqueScriptFile(workspace.workflowsDir(), entity.name, WORKFLOW_FILE_EXT)
            cur.writeText(graphJson)
            cur
        }
        workflowDao.update(
            entity.copy(graphJson = graphJson, filePath = file.absolutePath, updatedAt = now)
        )
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) {
        workflowDao.setEnabled(id, enabled, System.currentTimeMillis())
    }

    /** 删除工作流：DB 行 + 正文文件一并清（触发器由调用方按既有路径级联）。 */
    suspend fun delete(id: Long) {
        val entity = workflowDao.getById(id)
        workflowDao.deleteById(id)
        if (entity != null && entity.filePath.isNotBlank()) {
            withContext(Dispatchers.IO) { File(entity.filePath).delete() }
        }
    }

    suspend fun getEnabled(): List<WorkflowEntity> = workflowDao.getEnabled()

    /**
     * 执行前富化（纯查询不回写）：给图里每个带 nodeId 的节点注入当前 scriptPath 绝对路径——
     * workflow_runner.py 优先按 scriptPath 加载，节点文件改名/搬工作区后旧图也能跑。
     * 解析失败/无 nodes 数组 → 原文返回。
     */
    suspend fun enrichScriptPaths(graphJson: String): String {
        val graph = runCatching { JSONObject(graphJson) }.getOrNull() ?: return graphJson
        val nodes = graph.optJSONArray("nodes") ?: return graphJson
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            val nodeId = node.optLong("nodeId", -1L)
            if (nodeId <= 0) continue
            val path = nodeDao.getById(nodeId)?.scriptPath ?: continue
            if (path.isNotBlank()) node.put("scriptPath", path)
        }
        return graph.toString()
    }

    // --- 运行日志 ---

    fun observeRuns(workflowId: Long): Flow<List<WorkflowRunEntity>> =
        workflowRunDao.observeForWorkflow(workflowId)

    fun observeAllRuns(): Flow<List<WorkflowRunEntity>> = workflowRunDao.observeAll()

    fun observeRun(runId: Long): Flow<WorkflowRunEntity?> = workflowRunDao.observeById(runId)

    suspend fun startRun(workflowId: Long, triggerType: String): Long {
        return workflowRunDao.insert(
            WorkflowRunEntity(
                workflowId = workflowId,
                triggerType = triggerType,
                startedAt = System.currentTimeMillis(),
                status = "RUNNING"
            )
        )
    }

    suspend fun finishRun(runId: Long, status: String, nodeOutputs: String, error: String = "") {
        val run = workflowRunDao.getById(runId) ?: return
        workflowRunDao.update(
            run.copy(
                finishedAt = System.currentTimeMillis(),
                status = status,
                nodeOutputs = nodeOutputs,
                error = error
            )
        )
    }

    // --- 工作流触发器 ---

    /** 为工作流创建触发器。 */
    suspend fun createTrigger(
        workflowId: Long,
        type: String,
        configJson: String = "",
        conditionsJson: String = ""
    ): Long {
        return triggerDao.insert(
            TriggerEntity(
                scriptId = workflowId,
                type = type,
                configJson = configJson,
                conditionsJson = conditionsJson,
                targetType = "WORKFLOW",
                createdAt = System.currentTimeMillis()
            )
        )
    }

    /** 获取工作流的触发器列表。 */
    fun observeTriggers(workflowId: Long): Flow<List<TriggerEntity>> =
        triggerDao.observeForWorkflow(workflowId)

    /** 获取工作流的触发器列表（非 Flow）。 */
    suspend fun getTriggers(workflowId: Long): List<TriggerEntity> =
        triggerDao.getForWorkflow(workflowId)

    /** 删除工作流的触发器。 */
    suspend fun deleteTrigger(triggerId: Long) = triggerDao.deleteById(triggerId)

    /** 更新工作流触发器（configJson/conditionsJson 写回）。 */
    suspend fun updateTrigger(trigger: TriggerEntity) = triggerDao.update(trigger)

    /** 启用/禁用触发器。 */
    suspend fun setTriggerEnabled(triggerId: Long, enabled: Boolean) {
        val trigger = triggerDao.getById(triggerId) ?: return
        triggerDao.update(trigger.copy(enabled = enabled))
    }

    private companion object {
        /** 工作流正文文件扩展名（产出 `<名称>.workflow.json`）。 */
        private const val WORKFLOW_FILE_EXT = "workflow.json"
    }
}
