package com.pyassist.ui.scene

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.SceneDao
import com.pyassist.data.db.SceneEntity
import com.pyassist.data.db.ScriptEntity
import com.pyassist.scene.SceneExecutor
import com.pyassist.ui.panel.PanelDirs
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 场景页 ViewModel：场景列表观察 + 编辑数据源（全部脚本/全部面板）+ 保存/删除/立即运行。 */
@HiltViewModel
class SceneViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val sceneDao: SceneDao,
    private val scriptRepository: ScriptRepository,
    private val sceneExecutor: SceneExecutor
) : ViewModel() {

    /** 场景列表（updatedAt 倒序，Dao 层定序）。 */
    val scenes: StateFlow<List<SceneEntity>> = sceneDao.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 全部脚本（编辑页 script 动作下拉数据源）。 */
    val allScripts: StateFlow<List<ScriptEntity>> = scriptRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val panelsFlow = MutableStateFlow<List<Pair<String, String>>>(emptyList())

    /** 全部面板（编辑页 panel_card 动作下拉数据源）：first=显示名，second=目录名。 */
    val panels: StateFlow<List<Pair<String, String>>> = panelsFlow

    init {
        viewModelScope.launch(Dispatchers.IO) {
            panelsFlow.value = PanelDirs.scan(ctx)
                .map { (name, _, f) -> name to (f.parentFile?.name ?: "") }
        }
    }

    /** 编辑页加载既有场景（sceneId<=0 表示新建，返回 null）。 */
    suspend fun getScene(id: Long): SceneEntity? = if (id > 0) sceneDao.getById(id) else null

    /** 新建/更新场景（id=0 新建补齐 createdAt），完成后回调（主线程）。 */
    fun save(scene: SceneEntity, onSaved: () -> Unit) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            if (scene.id == 0L) sceneDao.insert(scene.copy(createdAt = now, updatedAt = now))
            else sceneDao.update(scene.copy(updatedAt = now))
            onSaved()
        }
    }

    fun delete(id: Long) {
        viewModelScope.launch { sceneDao.deleteById(id) }
    }

    /** 立即执行场景（整体不限时——单动作上限 60s 已兜底），完成后回调结果摘要（主线程）。 */
    fun run(scene: SceneEntity, onDone: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val r = sceneExecutor.runScene(scene.id)
            val msg = when {
                r == null -> "场景不存在（可能已被删除）"
                r.results.isEmpty() -> "场景「${r.sceneName}」没有动作"
                r.ok -> "场景「${r.sceneName}」完成：${r.results.size} 个动作全部成功（${r.durationMs / 1000}s）"
                else -> {
                    val fails = r.results.count { !it.ok }
                    "场景「${r.sceneName}」完成：${r.results.size - fails} 成功 / $fails 失败"
                }
            }
            withContext(Dispatchers.Main) { onDone(msg) }
        }
    }
}
