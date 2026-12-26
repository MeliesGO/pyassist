package com.pyassist.ui.editor

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.LogRepository
import com.pyassist.data.ScriptRepository
import com.pyassist.data.ScriptVersion
import com.pyassist.data.db.RunLogEntity
import com.pyassist.data.db.ScriptEntity
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.manual.ShortcutHelper
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 编辑器页 ViewModel：加载脚本元数据与正文，承载防抖自动保存；运行后按 logId 绑定输出面板。 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
@HiltViewModel
class EditorViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val ctx: Context,
    private val repository: ScriptRepository,
    private val triggerManager: TriggerManager,
    private val logRepository: LogRepository,
    private val executionBus: ExecutionBus
) : ViewModel() {

    private val scriptId: Long = checkNotNull(savedStateHandle["scriptId"]) { "缺少 scriptId 参数" }

    /** 深链行号定位（日志详情「打开脚本」跳转传入，1-based；-1 = 无）。 */
    private val jumpLine: Int = savedStateHandle.get<Int>("line") ?: -1

    /** 行号定位是否已消费（正文灌入编辑器后一次性定位，配置重建不重复跳）。 */
    private var jumpLineConsumed = false

    /**
     * 消费深链行号：首次调用返回正整数（1-based 行号），其后返回 null。
     * EditorScreen 在正文灌入后调用，setSelection 定位并滚动。
     */
    fun consumeJumpLine(): Int? {
        if (jumpLineConsumed) return null
        jumpLineConsumed = true
        return jumpLine.takeIf { it > 0 }
    }

    private val _script = MutableStateFlow<ScriptEntity?>(null)

    /** 当前脚本元数据（顶栏显示名称用），null 表示加载中。 */
    val script: StateFlow<ScriptEntity?> = _script.asStateFlow()

    private val _content = MutableStateFlow<String?>(null)

    /** 最新正文（init 加载磁盘值，随后随用户编辑同步），null 表示加载中；配置变更重建时灌入编辑器的真相源。 */
    val content: StateFlow<String?> = _content.asStateFlow()

    /** 待保存正文，StateFlow 天然合流只留最新值；null 表示尚无改动。 */
    private val pendingSave = MutableStateFlow<String?>(null)

    /** 最近一次已落盘正文（加载值/保存值）；与 [content] 比对得出脏标记。 */
    private val lastSaved = MutableStateFlow<String?>(null)

    /** 脏标记：正文与上次落盘不一致（防抖保存窗口内也亮，防静默丢失无感知）。 */
    val isDirty: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(
        _content, lastSaved
    ) { c, s -> c != null && s != null && c != s }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** 输出面板当前绑定的 logId（最近一次从编辑器发起的运行）；null = 尚未运行过。 */
    private val currentLogId = MutableStateFlow<Long?>(null)

    /** 输出面板观察的运行日志：logId 变化即自动重绑（flatMapLatest），实时反映 output/status。 */
    val currentLog: StateFlow<RunLogEntity?> = currentLogId.flatMapLatest { id ->
        if (id == null) flowOf(null) else logRepository.observeById(id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** 最近一次已知正文（加载值或用户编辑值），用于跳过无变化的保存请求。 */
    private var lastText: String? = null

    init {
        viewModelScope.launch {
            _script.value = repository.getById(scriptId)
            val text = repository.readContent(scriptId)
            lastText = text
            lastSaved.value = text
            _content.value = text
        }
        // 防抖自动保存：停止输入 1.5s 后落盘
        viewModelScope.launch {
            pendingSave.filterNotNull()
                .debounce(AUTO_SAVE_DELAY_MS)
                .collect {
                    repository.saveContent(scriptId, it)
                    lastSaved.value = it
                }
        }
    }

    /** 编辑器内容变化回调；与已知正文一致时忽略（避免打开即触发保存，程序性 setText 也因此不会回写）。 */
    fun onContentChanged(text: String) {
        if (text == lastText) return
        lastText = text
        // 同步最新正文：修复配置变更重建后 LaunchedEffect 把 init 旧正文灌回编辑器并回写磁盘的 bug
        _content.value = text
        pendingSave.value = text
    }

    /** 立即保存（返回键退出前调用），完成后回调 onSaved。 */
    fun saveNow(text: String, onSaved: () -> Unit) {
        lastText = text
        pendingSave.value = null
        viewModelScope.launch {
            repository.saveContent(scriptId, text)
            lastSaved.value = text
            onSaved()
        }
    }

    /** 运行脚本：先落盘当前正文，再经 TriggerManager 统一入口发起执行，并把输出面板绑定到本次 logId。 */
    fun run(currentText: String) {
        lastText = currentText
        pendingSave.value = null
        viewModelScope.launch {
            repository.saveContent(scriptId, currentText)
            lastSaved.value = currentText
            repository.incrementRunCount(scriptId)
            val logId = triggerManager.fire(
                ctx,
                scriptId,
                TriggerManager.TYPE_MANUAL_RUN,
                mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_MANUAL_RUN)
            )
            currentLogId.value = logId
        }
    }

    /** 停止输出面板当前绑定的运行（复用 ExecutionBus.stopExecution：任务级取消，终态由主进程归一为 KILLED）。 */
    fun stopRun() {
        currentLogId.value?.let { executionBus.stopExecution(it) }
    }

    /** 创建/更新该脚本的桌面快捷方式（编辑器溢出菜单入口）。 */
    fun createShortcut() {
        viewModelScope.launch {
            val name = repository.getById(scriptId)?.name ?: "脚本$scriptId"
            ShortcutHelper.createOrUpdate(ctx, scriptId, name)
        }
    }

    // ─── 版本管理 ───

    /** 版本列表。 */
    private val _versions = MutableStateFlow<List<ScriptVersion>>(emptyList())
    val versions: StateFlow<List<ScriptVersion>> = _versions.asStateFlow()

    /** 是否显示版本历史弹窗。 */
    private val _showVersions = MutableStateFlow(false)
    val showVersions: StateFlow<Boolean> = _showVersions.asStateFlow()

    /** 加载版本历史。 */
    fun loadVersions() {
        viewModelScope.launch {
            _versions.value = repository.getVersions(scriptId)
            _showVersions.value = true
        }
    }

    /** 关闭版本历史弹窗。 */
    fun dismissVersions() {
        _showVersions.value = false
    }

    /** 恢复到指定版本。 */
    fun revertToVersion(timestamp: Long, currentText: String) {
        viewModelScope.launch {
            // 先保存当前版本
            repository.saveContent(scriptId, currentText)
            // 恢复
            val success = repository.revertToVersion(scriptId, timestamp)
            if (success) {
                val text = repository.readContent(scriptId)
                lastText = text
                lastSaved.value = text
                _content.value = text
                _showVersions.value = false
            }
        }
    }

    companion object {
        private const val AUTO_SAVE_DELAY_MS = 1500L
    }
}
