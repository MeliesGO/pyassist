package com.pyassist.node

import android.content.Context
import com.pyassist.data.WorkspaceManager
import com.pyassist.data.db.NodeDao
import com.pyassist.data.db.NodeEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 节点仓库：脚本正文真相源 = `<ws>/nodes/<名称>.py` 文件（`# @uuid` 身份行，nodes 表 uuid/scriptPath
 * 索引）；旧行正文在 filesDir/nodes/{id}.py 的按 scriptPath 原样可读（迁入动作一次性搬运）。
 */
@Singleton
class NodeRepository @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val nodeDao: NodeDao,
    private val workspace: WorkspaceManager
) {
    /** 当前节点目录（`<ws>/nodes`；执行期 nodes_dir 兜底参数，实际加载以各行 scriptPath 为准）。 */
    val nodesDir get() = workspace.nodesDir()

    /** 旧版节点目录（files/nodes，只读兼容）。 */
    private val legacyNodesDir get() = File(ctx.filesDir, "nodes")

    fun observeAll(): Flow<List<NodeEntity>> = nodeDao.observeAll()

    fun observeByCategory(category: String): Flow<List<NodeEntity>> = nodeDao.observeByCategory(category)

    suspend fun getById(id: Long): NodeEntity? = nodeDao.getById(id)

    /** 注册一个新节点：正文先落 `<ws>/nodes/<名称>.py`（补身份行），再插元数据行。返回 id。 */
    suspend fun register(
        name: String,
        category: String,
        description: String,
        nodeType: String,
        scriptContent: String,
        manifestJson: String,
        isBuiltIn: Boolean = false
    ): Long {
        val now = System.currentTimeMillis()
        val uuid = UUID.randomUUID().toString()
        val scriptFile = withContext(Dispatchers.IO) {
            WorkspaceManager.uniqueScriptFile(workspace.nodesDir(), name, "py").apply {
                writeText(WorkspaceManager.ensureUuidHeader(scriptContent, LANG_PYTHON, uuid))
            }
        }
        return nodeDao.insert(
            NodeEntity(
                name = name,
                category = category,
                description = description,
                nodeType = nodeType,
                scriptPath = scriptFile.absolutePath,
                manifestJson = manifestJson,
                isBuiltIn = isBuiltIn,
                uuid = uuid,
                createdAt = now,
                updatedAt = now
            )
        )
    }

    suspend fun readScript(id: Long): String = withContext(Dispatchers.IO) {
        val entity = nodeDao.getById(id) ?: return@withContext ""
        val f = scriptFileOf(entity)
        if (f.exists()) f.readText() else ""
    }

    /**
     * 内置节点升级（NodeBuiltinLoader 用）：manifest/脚本/描述与内置版本不一致时覆盖更新，
     * 保留节点 id（已建工作流里的引用不断）。返回是否有实际变更。
     */
    suspend fun updateBuiltinIfStale(
        existing: com.pyassist.data.db.NodeEntity,
        meta: NodeBuiltinLoader.NodeMeta,
        scriptContent: String
    ): Boolean {
        if (existing.manifestJson == meta.manifest &&
            existing.description == meta.desc &&
            existing.category == meta.category &&
            existing.nodeType == meta.type &&
            // 工作区正文带 `# @uuid` 身份行，资产文件没有——比对前剥掉
            WorkspaceManager.stripUuidHeader(readScript(existing.id), LANG_PYTHON) == scriptContent
        ) return false
        saveScript(existing.id, scriptContent)
        nodeDao.update(
            existing.copy(
                category = meta.category,
                description = meta.desc,
                nodeType = meta.type,
                manifestJson = meta.manifest,
                updatedAt = System.currentTimeMillis()
            )
        )
        return true
    }

    /** 覆盖写节点脚本（原位写回；身份行被抹掉时按行 uuid 补回）。 */
    suspend fun saveScript(id: Long, content: String) {
        val entity = nodeDao.getById(id)
        withContext(Dispatchers.IO) {
            val f = entity?.let { scriptFileOf(it) } ?: File(legacyNodesDir, "$id.py").apply { parentFile?.mkdirs() }
            val uuid = entity?.uuid.orEmpty()
            f.writeText(
                if (uuid.isBlank()) content
                else WorkspaceManager.ensureUuidHeader(content, LANG_PYTHON, uuid)
            )
        }
        nodeDao.touch(id, System.currentTimeMillis())
    }

    suspend fun delete(id: Long) {
        val entity = nodeDao.getById(id)
        withContext(Dispatchers.IO) {
            (entity?.let { scriptFileOf(it) } ?: File(legacyNodesDir, "$id.py")).delete()
        }
        nodeDao.deleteById(id)
    }

    /** 节点正文文件解析：scriptPath 非空 → 该绝对路径（工作区/旧位统一）；空 → 旧版 {id}.py 兜底。 */
    fun scriptFileOf(entity: NodeEntity): File =
        if (entity.scriptPath.isNotBlank()) File(entity.scriptPath)
        else File(legacyNodesDir, "${entity.id}.py")

    /** 按名称查找节点（内置节点去重判断用）。 */
    suspend fun getByName(name: String): NodeEntity? = nodeDao.getByName(name)

    /** 获取所有分类列表。 */
    suspend fun getAllCategories(): List<String> = nodeDao.getAllCategories()

    /** 获取所有内置节点。 */
    suspend fun getBuiltIn(): List<NodeEntity> = nodeDao.getBuiltIn()

    private companion object {
        private const val LANG_PYTHON = "python"
    }
}
