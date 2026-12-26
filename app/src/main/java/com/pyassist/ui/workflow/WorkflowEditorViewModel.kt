package com.pyassist.ui.workflow

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.db.NodeEntity
import com.pyassist.data.db.TriggerEntity
import com.pyassist.data.db.WorkflowEntity
import com.pyassist.data.db.WorkflowRunEntity
import com.pyassist.node.NodeRepository
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.condition.TriggerCondition
import com.pyassist.trigger.notify.NotifyConfig
import com.pyassist.workflow.WorkflowRepository
import com.pyassist.workflow.WorkflowRunner
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject

/** 画布节点实例（工作流图中的一个节点）。 */
data class CanvasNode(
    val id: String,
    val nodeId: Long,       // NodeEntity.id（节点定义 ID）
    val type: String,       // "action"|"trigger"|"control"|"data"
    val position: Offset,
    val config: Map<String, String> = emptyMap()
)

/** 画布连线。 */
data class CanvasEdge(
    val id: String,
    val sourceNodeId: String,
    val sourcePortId: String,
    val targetNodeId: String,
    val targetPortId: String,
    val transform: String = ""
)

/** 端口定义（从 NodeEntity.manifestJson 解析）。 */
data class PortDef(
    val id: String,
    val label: String,
    val type: String,
    val required: Boolean = false
)

/** 节点定义（从 NodeEntity 提取的画布渲染所需信息）。 */
data class NodeDef(
    val id: Long,
    val name: String,
    val category: String,
    val nodeType: String,
    val description: String,
    val inputs: List<PortDef>,
    val outputs: List<PortDef>,
    val configFields: List<ConfigField>
)

/** 配置字段。 */
data class ConfigField(
    val key: String,
    val label: String,
    val type: String,    // "text"|"number"|"select"|"boolean"|"code"
    val default: String = "",
    val options: List<String> = emptyList(),
    val required: Boolean = false
)

/** 图 JSON 解析失败时的统一提示（加载报错与保存/运行拦截共用）。 */
private const val MSG_GRAPH_CORRUPT = "工作流数据损坏，已禁止保存以防覆盖；如需继续，请放弃本画布并重新建工作流"

/** 删除撤销栈条目：节点删除存节点+其连线，连线删除存单边。 */
sealed interface DeletedEntry {
    data class Node(val node: CanvasNode, val edges: List<CanvasEdge>) : DeletedEntry
    data class Edge(val edge: CanvasEdge) : DeletedEntry
}

/** 最近删除事件（seq 自增，保证连续删同内容对象也能重复弹 Snackbar）。 */
data class DeletedEvent(val seq: Long, val label: String, val entry: DeletedEntry)

/** 工作流编辑器 ViewModel：可视化画布 + 保存/运行 + 触发器管理。 */
@HiltViewModel
class WorkflowEditorViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val ctx: Context,
    private val workflowRepository: WorkflowRepository,
    private val workflowRunner: WorkflowRunner,
    private val nodeRepository: NodeRepository
) : ViewModel() {

    private val workflowId: Long = savedStateHandle.get<Long>("workflowId") ?: 0L

    private val _workflow = MutableStateFlow<WorkflowEntity?>(null)
    val workflow: StateFlow<WorkflowEntity?> = _workflow.asStateFlow()

    // --- 画布状态 ---

    private val _nodes = MutableStateFlow<List<CanvasNode>>(emptyList())
    val nodes: StateFlow<List<CanvasNode>> = _nodes.asStateFlow()

    private val _edges = MutableStateFlow<List<CanvasEdge>>(emptyList())
    val edges: StateFlow<List<CanvasEdge>> = _edges.asStateFlow()

    private val _selectedNodeId = MutableStateFlow<String?>(null)
    val selectedNodeId: StateFlow<String?> = _selectedNodeId.asStateFlow()

    private val _canvasOffset = MutableStateFlow(Offset.Zero)
    val canvasOffset: StateFlow<Offset> = _canvasOffset.asStateFlow()

    private val _zoom = MutableStateFlow(1f)
    val zoom: StateFlow<Float> = _zoom.asStateFlow()

    // --- 节点定义库 ---

    private val _nodeDefs = MutableStateFlow<Map<Long, NodeDef>>(emptyMap())
    val nodeDefs: StateFlow<Map<Long, NodeDef>> = _nodeDefs.asStateFlow()

    private val _nodeDefList = MutableStateFlow<List<NodeDef>>(emptyList())
    val nodeDefList: StateFlow<List<NodeDef>> = _nodeDefList.asStateFlow()

    // --- UI 状态 ---

    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _showNodePicker = MutableStateFlow(false)
    val showNodePicker: StateFlow<Boolean> = _showNodePicker.asStateFlow()

    private val _showLogPanel = MutableStateFlow(false)
    val showLogPanel: StateFlow<Boolean> = _showLogPanel.asStateFlow()

    private val _logLines = MutableStateFlow<List<String>>(emptyList())
    val logLines: StateFlow<List<String>> = _logLines.asStateFlow()

    // 画布相对已保存快照是否有改动（P0 脏标记：有脏时退出前需弹确认）
    private val _isDirty = MutableStateFlow(false)
    val isDirty: StateFlow<Boolean> = _isDirty.asStateFlow()

    // 图 JSON 解析失败置 true：进入禁止保存状态，绝不允许空图覆盖原始数据
    private val _saveBlocked = MutableStateFlow(false)
    val saveBlocked: StateFlow<Boolean> = _saveBlocked.asStateFlow()

    val runs: StateFlow<List<WorkflowRunEntity>> = workflowRepository.observeRuns(workflowId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // 最近一条运行记录（observeRuns 按 startedAt DESC 排序，首条即最新）：LogPanel 运行状态回显的数据源
    val latestRun: StateFlow<WorkflowRunEntity?> = runs
        .map { it.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val triggers: StateFlow<List<TriggerEntity>> = workflowRepository.observeTriggers(workflowId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var nextInstanceNum = 1

    init {
        // 加载节点定义库（持续观察）
        viewModelScope.launch {
            nodeRepository.observeAll().collect { list ->
                val defs = mutableMapOf<Long, NodeDef>()
                val defList = mutableListOf<NodeDef>()
                list.forEach { entity ->
                    val def = parseNodeDef(entity)
                    if (def != null) {
                        defs[entity.id] = def
                        defList.add(def)
                    }
                }
                _nodeDefs.value = defs
                _nodeDefList.value = defList.sortedBy { it.category + it.name }
            }
        }
        // 加载工作流图（正文以文件为准）
        viewModelScope.launch {
            val entity = workflowRepository.getById(workflowId)
            _workflow.value = entity
            entity?.let { loadGraphFromJson(workflowRepository.readGraph(it)) }
        }
    }

    // --- 图 JSON 序列化/反序列化 ---

    private fun loadGraphFromJson(json: String) {
        try {
            val graph = JSONObject(json)
            val nodesArr = graph.optJSONArray("nodes") ?: JSONArray()
            val edgesArr = graph.optJSONArray("edges") ?: JSONArray()

            val loadedNodes = mutableListOf<CanvasNode>()
            for (i in 0 until nodesArr.length()) {
                val n = nodesArr.getJSONObject(i)
                loadedNodes.add(
                    CanvasNode(
                        id = n.getString("id"),
                        nodeId = n.getLong("nodeId"),
                        type = n.optString("type", "action"),
                        position = Offset(
                            n.optJSONObject("position")?.optDouble("x", 0.0)?.toFloat() ?: 0f,
                            n.optJSONObject("position")?.optDouble("y", 0.0)?.toFloat() ?: 0f
                        ),
                        config = parseConfigMap(n.optJSONObject("config"))
                    )
                )
            }

            val loadedEdges = mutableListOf<CanvasEdge>()
            for (i in 0 until edgesArr.length()) {
                val e = edgesArr.getJSONObject(i)
                val src = e.getJSONObject("source")
                val tgt = e.getJSONObject("target")
                loadedEdges.add(
                    CanvasEdge(
                        id = e.getString("id"),
                        sourceNodeId = src.getString("nodeId"),
                        sourcePortId = src.getString("portId"),
                        targetNodeId = tgt.getString("nodeId"),
                        targetPortId = tgt.getString("portId"),
                        transform = e.optString("transform", "")
                    )
                )
            }

            _nodes.value = loadedNodes
            _edges.value = loadedEdges
            nextInstanceNum = loadedNodes.size + 1
        } catch (_: Exception) {
            // 解析失败：画布置空（原有行为）并进入禁止保存状态，绝不允许空图覆盖原 JSON
            _nodes.value = emptyList()
            _edges.value = emptyList()
            _saveBlocked.value = true
            _message.value = MSG_GRAPH_CORRUPT
        }
    }

    private fun buildGraphJson(): String {
        val nodesArr = JSONArray()
        _nodes.value.forEach { node ->
            val configObj = JSONObject()
            node.config.forEach { (k, v) -> configObj.put(k, v) }
            nodesArr.put(
                JSONObject()
                    .put("id", node.id)
                    .put("nodeId", node.nodeId)
                    .put("type", node.type)
                    .put("position", JSONObject().put("x", node.position.x).put("y", node.position.y))
                    .put("config", configObj)
            )
        }
        val edgesArr = JSONArray()
        _edges.value.forEach { edge ->
            edgesArr.put(
                JSONObject()
                    .put("id", edge.id)
                    .put("source", JSONObject().put("nodeId", edge.sourceNodeId).put("portId", edge.sourcePortId))
                    .put("target", JSONObject().put("nodeId", edge.targetNodeId).put("portId", edge.targetPortId))
                    .put("transform", edge.transform)
            )
        }
        return JSONObject()
            .put("nodes", nodesArr)
            .put("edges", edgesArr)
            .put("variables", JSONObject().put("global", JSONObject()))
            .toString(2)
    }

    private fun parseConfigMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = mutableMapOf<String, String>()
        obj.keys().forEach { key -> map[key] = obj.optString(key, "") }
        return map
    }

    private fun parseNodeDef(entity: NodeEntity): NodeDef? {
        return try {
            val manifest = JSONObject(entity.manifestJson)
            val ports = manifest.optJSONObject("ports")
            val inputs = parsePortList(ports?.optJSONArray("inputs"))
            val outputs = parsePortList(ports?.optJSONArray("outputs"))
            val configObj = manifest.optJSONObject("config")
            val fields = parseConfigFields(configObj?.optJSONArray("fields"))
            NodeDef(
                id = entity.id,
                name = entity.name,
                category = entity.category,
                nodeType = entity.nodeType,
                description = entity.description,
                inputs = inputs,
                outputs = outputs,
                configFields = fields
            )
        } catch (_: Exception) { null }
    }

    private fun parsePortList(arr: JSONArray?): List<PortDef> {
        if (arr == null) return emptyList()
        val list = mutableListOf<PortDef>()
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            list.add(
                PortDef(
                    id = p.getString("id"),
                    label = p.optString("label", p.getString("id")),
                    type = p.optString("type", "any"),
                    required = p.optBoolean("required", false)
                )
            )
        }
        return list
    }

    private fun parseConfigFields(arr: JSONArray?): List<ConfigField> {
        if (arr == null) return emptyList()
        val list = mutableListOf<ConfigField>()
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            val options = mutableListOf<String>()
            f.optJSONArray("options")?.let { opts ->
                for (j in 0 until opts.length()) options.add(opts.getString(j))
            }
            list.add(
                ConfigField(
                    key = f.getString("key"),
                    label = f.optString("label", f.getString("key")),
                    type = f.optString("type", "text"),
                    default = f.optString("default", ""),
                    options = options,
                    required = f.optBoolean("required", false)
                )
            )
        }
        return list
    }

    // --- 画布操作 ---

    fun selectNode(nodeId: String?) {
        _selectedNodeId.value = nodeId
    }

    fun addNode(nodeDefId: Long, position: Offset) {
        val def = _nodeDefs.value[nodeDefId] ?: return
        val id = "n${System.currentTimeMillis()}_${nextInstanceNum++}"
        val node = CanvasNode(
            id = id,
            nodeId = nodeDefId,
            type = def.nodeType,
            position = position,
            config = def.configFields.associate { it.key to it.default }
        )
        _nodes.value = _nodes.value + node
        _selectedNodeId.value = id
        _isDirty.value = true
    }

    fun moveNode(nodeId: String, newPosition: Offset) {
        _nodes.value = _nodes.value.map {
            if (it.id == nodeId) it.copy(position = newPosition) else it
        }
        _isDirty.value = true
    }

    fun deleteNode(nodeId: String) {
        val node = _nodes.value.find { it.id == nodeId } ?: return
        val removedEdges = _edges.value.filter { it.sourceNodeId == nodeId || it.targetNodeId == nodeId }
        pushDeleted(
            DeletedEntry.Node(node, removedEdges),
            "节点 ${_nodeDefs.value[node.nodeId]?.name ?: node.id}"
        )
        _nodes.value = _nodes.value.filter { it.id != nodeId }
        _edges.value = _edges.value.filter { it.sourceNodeId != nodeId && it.targetNodeId != nodeId }
        if (_selectedNodeId.value == nodeId) _selectedNodeId.value = null
        _isDirty.value = true
    }

    fun updateNodeConfig(nodeId: String, key: String, value: String) {
        _nodes.value = _nodes.value.map {
            if (it.id == nodeId) it.copy(config = it.config + (key to value)) else it
        }
        _isDirty.value = true
    }

    fun addEdge(sourceNodeId: String, sourcePortId: String, targetNodeId: String, targetPortId: String) {
        // 防止重复连线
        if (_edges.value.any {
                it.sourceNodeId == sourceNodeId && it.sourcePortId == sourcePortId &&
                    it.targetNodeId == targetNodeId && it.targetPortId == targetPortId
            }) return
        // 防止自连
        if (sourceNodeId == targetNodeId) return
        val id = "e${System.currentTimeMillis()}"
        _edges.value = _edges.value + CanvasEdge(id, sourceNodeId, sourcePortId, targetNodeId, targetPortId)
        _isDirty.value = true
    }

    fun deleteEdge(edgeId: String) {
        val edge = _edges.value.find { it.id == edgeId } ?: return
        pushDeleted(DeletedEntry.Edge(edge), "连线")
        _edges.value = _edges.value.filter { it.id != edgeId }
        _isDirty.value = true
    }

    // --- 删除撤销栈（上限 20，新删除挤最早的） ---

    private val deletedStack = ArrayDeque<DeletedEntry>()

    private val _lastDeleted = MutableStateFlow<DeletedEvent?>(null)
    val lastDeleted: StateFlow<DeletedEvent?> = _lastDeleted.asStateFlow()

    private var deleteSeq = 0L

    private fun pushDeleted(entry: DeletedEntry, label: String) {
        deletedStack.addLast(entry)
        while (deletedStack.size > 20) deletedStack.removeFirst()
        _lastDeleted.value = DeletedEvent(++deleteSeq, label, entry)
    }

    /** 恢复一次删除：节点回原位置（id 保持不变）+ 其连线重连。 */
    fun restoreDeleted(entry: DeletedEntry) {
        when (entry) {
            is DeletedEntry.Node -> {
                if (_nodes.value.none { it.id == entry.node.id }) {
                    _nodes.value = _nodes.value + entry.node
                    val existingIds = _edges.value.map { it.id }.toSet()
                    _edges.value = _edges.value + entry.edges.filter { it.id !in existingIds }
                }
            }
            is DeletedEntry.Edge -> {
                if (_edges.value.none { it.id == entry.edge.id }) {
                    _edges.value = _edges.value + entry.edge
                }
            }
        }
        deletedStack.remove(entry)
        _isDirty.value = true
    }

    fun setCanvasOffset(offset: Offset) {
        _canvasOffset.value = offset
    }

    fun setZoom(z: Float) {
        _zoom.value = z.coerceIn(0.3f, 3f)
    }

    fun toggleNodePicker() {
        _showNodePicker.value = !_showNodePicker.value
    }

    fun hideNodePicker() {
        _showNodePicker.value = false
    }

    fun toggleLogPanel() {
        _showLogPanel.value = !_showLogPanel.value
    }

    fun clearLog() {
        _logLines.value = emptyList()
    }

    fun appendLog(text: String) {
        _logLines.value = (_logLines.value + text).takeLast(500)
    }

    // --- 保存/运行 ---

    /** 保存图；[onSaved] 仅在保存成功后回调（退出确认框"保存并退出"用）。 */
    fun save(onSaved: (() -> Unit)? = null) {
        // 数据损坏状态下禁止保存：点击仅再提示，绝不允许空图覆盖原 JSON
        if (_saveBlocked.value) {
            _message.value = MSG_GRAPH_CORRUPT
            return
        }
        viewModelScope.launch {
            _saving.value = true
            try {
                workflowRepository.saveGraph(workflowId, buildGraphJson())
                _isDirty.value = false
                _message.value = "已保存"
                onSaved?.invoke()
            } catch (e: Exception) {
                _message.value = "保存失败: ${e.message}"
            } finally {
                _saving.value = false
            }
        }
    }

    fun run() {
        // 运行前会先落盘图，同样受禁止保存约束（防止空图覆盖原 JSON）
        if (_saveBlocked.value) {
            _message.value = MSG_GRAPH_CORRUPT
            return
        }
        viewModelScope.launch {
            _running.value = true
            // 先展开日志面板：运行中/终态经 latestRun（Room workflow_runs）实时回显
            _showLogPanel.value = true
            appendLog("正在运行工作流…")
            try {
                workflowRepository.saveGraph(workflowId, buildGraphJson())
                _isDirty.value = false
                // workflowRunner.run 挂起直到 :py 进程执行完并回写 workflow_runs 终态后才返回 runId
                val runId = workflowRunner.run(workflowId)
                // 读终态行补一条可留存的结果日志（实时状态由 latestRun 驱动）
                val finalRun = workflowRepository.observeRun(runId).first()
                if (finalRun?.status == "SUCCESS") {
                    _message.value = "运行成功 #$runId"
                    appendLog("运行成功 #$runId")
                } else {
                    val err = finalRun?.error?.take(120).orEmpty().ifEmpty { "未知结果" }
                    _message.value = "运行失败 #$runId"
                    appendLog("运行失败 #${runId}（${finalRun?.status ?: "?"}）: $err")
                }
            } catch (e: Exception) {
                _message.value = "运行失败: ${e.message}"
                appendLog("运行失败: ${e.message}")
            } finally {
                _running.value = false
            }
        }
    }

    fun clearMessage() {
        _message.value = null
    }

    // --- 触发器 ---

    fun setTriggerEnabled(trigger: TriggerEntity, enabled: Boolean) {
        viewModelScope.launch { workflowRepository.setTriggerEnabled(trigger.id, enabled) }
    }

    fun deleteTrigger(trigger: TriggerEntity) {
        viewModelScope.launch { workflowRepository.deleteTrigger(trigger.id) }
    }

}
