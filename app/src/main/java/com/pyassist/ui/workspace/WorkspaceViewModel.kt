package com.pyassist.ui.workspace

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.ScriptDao
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/** 工作区目录条目（浏览列表行）。 */
data class WsEntry(
    val name: String,
    val rel: String,       // 相对工作区根的路径（/ 分隔）
    val isDir: Boolean,
    val size: Long,
    val mtime: Long
)

/**
 * 目录列表过滤排序（纯函数语义，单测直调）：排除 .snapshots 与点开头隐藏项，
 * 目录在前、目录/文件各自按名称（小写）排序。
 * rel = 相对工作区根的路径（/ 分隔）：baseRel 为当前列出目录的根相对路径（""=根），拼 name 得出。
 */
internal fun listEntries(dir: File, baseRel: String = ""): List<WsEntry> {
    val files = dir.listFiles() ?: return emptyList()
    return files
        .filter { it.name != ".snapshots" && !it.name.startsWith(".") }
        .map {
            WsEntry(
                name = it.name,
                rel = if (baseRel.isBlank()) it.name else "$baseRel/${it.name}",
                isDir = it.isDirectory,
                size = if (it.isFile) it.length() else 0,
                mtime = it.lastModified()
            )
        }
        .sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
}

/** 扩展名 → 脚本语言（仅 .py/.js 可转脚本，其余 null）。 */
internal fun languageOfExt(ext: String): String? = when (ext.lowercase()) {
    "py" -> ScriptRepository.LANG_PYTHON
    "js" -> ScriptRepository.LANG_JS
    else -> null
}

/**
 * 工作区页 ViewModel：浏览当前工作区根（跟随 WorkspaceManager 根配置；与 pyext/workspace.py
 * 经 workspace_root.json 标记解析的是同一目录，同源互指），目录下钻/删除（非空目录拒删）/转脚本。
 */
@HiltViewModel
class WorkspaceViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val scriptRepository: ScriptRepository,
    private val scriptDao: ScriptDao
) : ViewModel() {

    /** 工作区根（跟随 WorkspaceManager 当前根；缺省 files/workspace，与 pyext 标记同源）。 */
    private val rootDir: File get() = com.pyassist.data.WorkspaceManager.rootOf(ctx)

    /** 当前目录（相对根的路径，""=根）。 */
    val currentDir = MutableStateFlow("")

    private val _entries = MutableStateFlow<List<WsEntry>>(emptyList())

    /** 当前目录条目（已过滤排序，见 [listEntries]）。 */
    val entries: StateFlow<List<WsEntry>> = _entries

    /** 查看页文件内容（text + 是否截断）；null=加载中/不存在。 */
    private val _fileContent = MutableStateFlow<Pair<String, Boolean>?>(null)
    val fileContent: StateFlow<Pair<String, Boolean>?> = _fileContent

    init {
        refresh()
    }

    /** 刷新当前目录列表（根目录不存在自动建）。 */
    fun refresh() {
        viewModelScope.launch(Dispatchers.IO) {
            rootDir.mkdirs()
            _entries.value = listEntries(File(rootDir, currentDir.value), currentDir.value)
        }
    }

    /** 下钻进子目录。 */
    fun enterDir(rel: String) {
        currentDir.value = rel
        refresh()
    }

    /** 返回上级目录（根目录返回 false——调用方按返回键处理）。 */
    fun goUp(): Boolean {
        val cur = currentDir.value
        if (cur.isBlank()) return false
        currentDir.value = cur.substringBeforeLast('/', "")
        refresh()
        return true
    }

    /** 路径解析（沙箱：canonical 前缀校验，越界返回 null）。 */
    private fun resolve(rel: String): File? {
        val root = rootDir.canonicalFile
        val f = File(root, rel).canonicalFile
        return if (f.path == root.path || f.path.startsWith(root.path + File.separator)) f else null
    }

    /** 删文件/空目录（与 pyext ws_delete 同语义：目录非空拒删；快照由 Python 侧工具负责，UI 直删）。 */
    fun delete(rel: String, onResult: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val f = resolve(rel)
            val msg = when {
                f == null -> "非法路径"
                f.isFile || f.isDirectory && f.list()?.isEmpty() == true ->
                    if (f.delete()) "已删除" else "删除失败"
                f.isDirectory -> "目录非空，不提供递归删除（请逐文件删）"
                else -> "不存在"
            }
            withContext(Dispatchers.Main) { onResult(msg) }
            refresh()
        }
    }

    /** 读文件内容（查看页）：只读前 MAX_READ_BYTES 并标注截断。 */
    fun loadFile(rel: String) {
        _fileContent.value = null
        viewModelScope.launch(Dispatchers.IO) {
            val f = resolve(rel)
            _fileContent.value = if (f == null || !f.isFile) {
                "" to false
            } else {
                f.inputStream().use { ins ->
                    val buf = ByteArray(MAX_READ_BYTES)
                    val n = ins.read(buf)
                    val truncated = n >= MAX_READ_BYTES && ins.read() >= 0
                    String(buf, 0, n.coerceAtLeast(0), Charsets.UTF_8) to truncated
                }
            }
        }
    }

    /**
     * 转为脚本（拷贝登记：内容复制进脚本库，原文件保留在工作区）：
     * language 按扩展名（仅 .py/.js），uuid 由仓储层生成。
     */
    fun convertToScript(rel: String, name: String, description: String, folder: String, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val f = resolve(rel)
            val lang = f?.let { languageOfExt(it.extension) }
            if (f == null || !f.isFile || lang == null) {
                onDone("仅 .py/.js 文件可转为脚本")
                return@launch
            }
            val content = withContext(Dispatchers.IO) { f.readText() }
            val id = scriptRepository.create(name.trim(), content, language = lang)
            if (description.isNotBlank()) {
                scriptDao.getById(id)?.let { scriptDao.update(it.copy(description = description.trim())) }
            }
            if (folder.isNotBlank()) scriptRepository.setFolder(id, folder.trim())
            onDone("已转为脚本「${name.trim()}」（原文件保留在工作区）")
        }
    }

    companion object {
        /** 查看页读取上限（大文件截断标注）。 */
        const val MAX_READ_BYTES = 200 * 1024
    }
}
