package com.pyassist.ui.workflow

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.db.WorkflowEntity
import com.pyassist.data.db.WorkflowRunEntity
import com.pyassist.node.NodeRepository
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.condition.TriggerCondition
import com.pyassist.trigger.notify.NotifyConfig
import com.pyassist.workflow.WorkflowRepository
import com.pyassist.workflow.WorkflowRunner
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject

/** 工作流列表 ViewModel：列表/新建/删除/启用/运行 + 「微信语音播报」模板一键创建。 */
@HiltViewModel
class WorkflowListViewModel @Inject constructor(
    private val workflowRepository: WorkflowRepository,
    private val workflowRunner: WorkflowRunner,
    private val nodeRepository: NodeRepository
) : ViewModel() {

    val workflows: StateFlow<List<WorkflowEntity>> = workflowRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allRuns: StateFlow<List<WorkflowRunEntity>> = workflowRepository.observeAllRuns()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _message = MutableStateFlow<String?>(null)

    /** 一次性提示（模板创建结果等），Snackbar 展示后清掉。 */
    val message: StateFlow<String?> = _message.asStateFlow()

    fun createWorkflow(name: String, description: String = "") {
        viewModelScope.launch {
            workflowRepository.create(name, description)
        }
    }

    /**
     * 从「微信语音播报」模板创建：单节点图（内置节点 微信语音播报）+
     * 通知监听触发器（仅微信）+ 条件「蓝牙耳机连接状态=已连接」。
     * 蓝牙门控放在触发器条件里（AudioManager 判定，无需蓝牙权限），节点内 check_bt 关闭。
     */
    fun createWechatVoiceTemplate(name: String, description: String = "") {
        viewModelScope.launch {
            val node = nodeRepository.getByName(WECHAT_VOICE_NODE_NAME)
            if (node == null) {
                _message.value = "内置节点「$WECHAT_VOICE_NODE_NAME」未注册，请重启 App 后重试"
                return@launch
            }
            val workflowId = workflowRepository.create(
                name = name,
                description = description,
                graphJson = buildWechatVoiceGraphJson(node.id)
            )
            workflowRepository.createTrigger(
                workflowId = workflowId,
                type = TriggerManager.TYPE_NOTIFICATION,
                configJson = NotifyConfig(packages = listOf(WECHAT_PACKAGE)).toJson(),
                conditionsJson = TriggerCondition.listToJson(
                    listOf(
                        TriggerCondition(
                            TriggerCondition.TYPE_BT_CONNECTED,
                            value = JsonPrimitive(true)
                        )
                    )
                )
            )
            workflowRepository.setEnabled(workflowId, true)
            _message.value = "已创建「$name」：戴耳机时微信消息将自动语音播报"
        }
    }

    fun deleteWorkflow(id: Long) {
        viewModelScope.launch {
            workflowRepository.delete(id)
        }
    }

    fun toggleEnabled(id: Long, enabled: Boolean) {
        viewModelScope.launch {
            workflowRepository.setEnabled(id, enabled)
        }
    }

    fun runWorkflow(id: Long) {
        viewModelScope.launch {
            try {
                workflowRunner.run(id)
            } catch (_: Exception) {}
        }
    }

    fun clearMessage() {
        _message.value = null
    }

    /** 模板图 JSON：单个「微信语音播报」节点、无连线（触发器 extras 由引擎展开注入 inputs）。 */
    private fun buildWechatVoiceGraphJson(nodeId: Long): String {
        val node = JSONObject()
            .put("id", "n1")
            .put("nodeId", nodeId)
            .put("type", "action")
            .put("position", JSONObject().put("x", 120).put("y", 120))
            .put(
                "config", JSONObject()
                    // 蓝牙门控由触发器条件负责（无需蓝牙权限）；节点内检查关闭避免双重门控
                    .put("check_bt", false)
                    .put("announce_call", true)
                    .put("voice", "冰糖")
            )
        return JSONObject()
            .put("id", "wf_wechat_voice")
            .put("name", "微信语音播报")
            .put("version", 1)
            .put("nodes", JSONArray().put(node))
            .put("edges", JSONArray())
            .put(
                "variables", JSONObject()
                    .put("global", JSONObject())
                    .put("workflow", JSONObject())
            )
            .toString()
    }

    companion object {
        private const val WECHAT_VOICE_NODE_NAME = "微信语音播报"
        private const val WECHAT_PACKAGE = "com.tencent.mm"
    }
}
