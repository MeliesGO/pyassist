package com.pyassist.ui.skills

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.SkillRepository
import com.pyassist.data.db.SkillEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Skill 管理页 ViewModel。 */
@HiltViewModel
class SkillViewModel @Inject constructor(
    private val repository: SkillRepository,
    scriptRepository: com.pyassist.data.ScriptRepository
) : ViewModel() {

    val skills: StateFlow<List<SkillEntity>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 全部脚本（编辑器「附带脚本」多选数据源）。 */
    val allScripts: StateFlow<List<com.pyassist.data.db.ScriptEntity>> = scriptRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun save(entity: SkillEntity) {
        viewModelScope.launch { repository.save(entity) }
    }

    fun setEnabled(id: Long, enabled: Boolean) {
        viewModelScope.launch { repository.setEnabled(id, enabled) }
    }

    fun delete(id: Long) {
        viewModelScope.launch { repository.delete(id) }
    }

    /** 内置模板清单（assets/skills）。 */
    val builtinSkills: List<Pair<String, String>> = repository.listBuiltinSkills()

    /** 从文件导入技能包（.md=SKILL.md / .json=组合包，按内容自适应），回调提示。 */
    fun importFromFile(uri: android.net.Uri, ctx: android.content.Context) {
        viewModelScope.launch {
            val text = try {
                ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
            } catch (_: Exception) {
                null
            }
            val id = if (text.isNullOrBlank()) null else repository.importSkillText(text)
            android.widget.Toast.makeText(
                ctx,
                if (id != null) "已导入技能" else "导入失败或已存在同名技能",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }
    /** 导入内置模板（同名跳过），回调提示。 */
    fun importBuiltin(assetName: String, ctx: android.content.Context) {
        viewModelScope.launch {
            val id = repository.importBuiltinSkill(assetName)
            android.widget.Toast.makeText(
                ctx,
                if (id != null) "已导入内置技能" else "已存在同名技能，跳过",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** 回滚到上一版；无可回滚版本时回调 false。 */
    fun rollback(id: Long, onResult: (Boolean) -> Unit) {
        viewModelScope.launch { onResult(repository.rollback(id)) }
    }

    /** 导出组合包到 Downloads（模板+附带脚本完整代码），Toast 告知路径。 */
    fun exportSkill(id: Long, ctx: android.content.Context) {
        viewModelScope.launch {
            val json = repository.exportSkill(id)
            if (json == null) {
                android.widget.Toast.makeText(ctx, "导出失败", android.widget.Toast.LENGTH_SHORT).show()
                return@launch
            }
            try {
                val dir = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS), "PyAssistSkills")
                dir.mkdirs()
                val name = repository.getById(id)?.name ?: "skill_$id"
                val f = java.io.File(dir, "$name.json")
                f.writeText(json)
                android.widget.Toast.makeText(ctx, "已导出：${f.absolutePath}", android.widget.Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                android.widget.Toast.makeText(ctx, "导出失败：${e.message}", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
}
