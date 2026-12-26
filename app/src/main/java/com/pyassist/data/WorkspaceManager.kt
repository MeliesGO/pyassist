package com.pyassist.data

import android.content.Context
import android.os.Environment
import com.pyassist.data.db.NodeDao
import com.pyassist.data.db.NodeEntity
import com.pyassist.data.db.ScriptDao
import com.pyassist.data.db.ScriptEntity
import com.pyassist.data.db.WorkflowDao
import com.pyassist.data.db.WorkflowEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 扫描到的工作区脚本文件（只读首两行取身份行，不读全文）。 */
data class ScannedScript(val file: File, val language: String, val uuid: String?)

/** 扫描到的工作流文件（图 JSON 本身体积小，读全文）。name = 文件名去掉 .workflow.json 后缀。 */
data class ScannedWorkflow(val file: File, val name: String, val graphJson: String)

/** 扫描到的节点脚本文件（只读首两行取 `# @uuid` 身份行）。 */
data class ScannedNode(val file: File, val uuid: String?)

/** 脚本对账计划（纯数据）：新登记行 / 无头文件补写 uuid / 外部重命名跟随。 */
data class ReconcilePlan(
    val inserts: List<ScriptEntity>,
    val headerPatches: Map<File, String>,
    val pathUpdates: List<ScriptEntity>
)

/** 工作流对账计划（纯数据）：新登记行 / 镜像刷新（外部改过文件，graphJson 列同步回最新）。 */
data class WorkflowReconcilePlan(
    val inserts: List<WorkflowEntity>,
    val mirrorSyncs: List<WorkflowEntity>
)

/** 节点对账计划（纯数据）：新登记行 / 无头文件补写身份行 / 重命名跟随与身份纠偏。 */
data class NodeReconcilePlan(
    val inserts: List<NodeEntity>,
    val headerPatches: Map<File, String>,
    val updates: List<NodeEntity>
)

/** 面板迁入计划（纯数据）：moves=可移动到 `<ws>/panels` 的目录名；conflicts=同名冲突保留旧位的目录名。 */
data class PanelsAdoptPlan(val moves: List<String>, val conflicts: List<String>)

/** 对账统计（设置页/日志展示用）：脚本三态 + 工作流/节点登记数。 */
data class ReconcileStats(
    val registered: Int, val patched: Int, val renamed: Int,
    val workflowsRegistered: Int = 0, val workflowsSynced: Int = 0,
    val nodesRegistered: Int = 0, val nodesPatched: Int = 0
)

/** 迁移统计（设置页结果展示用）：converted=旧格式转换数，movedScripts=随根搬家数，movedEntries=既有子目录移动数。 */
data class MigrateStats(val converted: Int, val movedScripts: Int, val movedEntries: Int, val failures: List<String>)

/** 存量迁入统计（「迁入 WebApp/工作流/节点」动作结果展示用；webapps 部分由 webapp 层另行统计合并）。 */
data class AdoptStats(val nodesMoved: Int, val workflowsConverted: Int, val failures: List<String>)

/** 存量检测（迁入动作可见性）：三族各自是否还有未进工作区的存量。 */
data class AdoptPending(val webapps: Boolean, val nodes: Boolean, val workflows: Boolean) {
    val any: Boolean get() = webapps || nodes || workflows
}

/**
 * 工作区管理：产物真相源 = 工作区文件，Room 退化为索引。
 * - 脚本：`<ws>/scripts/<名称>.py|js`（身份行 `# @uuid` / `// @uuid`，customPath 索引）
 * - WebApp 工程：`<ws>/webapps/<appId>/`（manifest.json 含 uuid；旧位置 files/webapps 只读兼容）
 * - 工作流：`<ws>/workflows/<名称>.workflow.json`（workflows.filePath 索引，graphJson 列为镜像）
 * - 自定义节点：`<ws>/nodes/<名称>.py`（身份行同脚本，nodes.uuid/scriptPath 索引）
 * - 面板定义：`<ws>/panels/<面板名>/panel.json`（P2 起；旧 filesDir/scripts 下存量启动迁入，未迁只读兼容）
 * - AI 产物：`<ws>/artifacts/outbox/<logId>/`（P2 起新产出落点；旧 outbox 只读兜底，见 ArtifactRoots）
 * 启动对账 reconcile 幂等可重入；工作区根默认 files/workspace，可自定义（prefs 记绝对路径，
 * 如 /sdcard/Documents/PyAssist；P2 起也可记 SAF tree uri——能映射绝对路径的转记路径走 File 通道，
 * 映射不了的经 familyIo SAF 兜底通道读写三族，登记行 customPath 记 `/saf/<族>/<名>` 伪路径，
 * 该形态脚本不可执行，选择时已明示）；当前根同步写 filesDir/workspace_root.json 供 :py 进程/pyext 跟随。
 */
@Singleton
class WorkspaceManager @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val scriptDao: ScriptDao,
    private val nodeDao: NodeDao,
    private val workflowDao: WorkflowDao
) {
    private val prefs get() = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 当前工作区根（默认 files/workspace；有自定义根用自定义；SAF 未映射根时回落默认——执行 cwd 用）。 */
    fun root(): File = rootOf(ctx)

    /** 是否自定义位置（false = 默认内部 files/workspace；SAF 自选目录也算自定义）。 */
    fun isCustomRoot(): Boolean = !prefs.getString(KEY_ROOT, null).isNullOrBlank() ||
        !prefs.getString(KEY_ROOT_URI, null).isNullOrBlank()

    /** 脚本正文目录 `<ws>/scripts`。 */
    fun scriptsDir(): File = File(root(), DIR_SCRIPTS).apply { mkdirs() }

    /** 工作流正文目录 `<ws>/workflows`。 */
    fun workflowsDir(): File = File(root(), DIR_WORKFLOWS).apply { mkdirs() }

    /** 节点脚本目录 `<ws>/nodes`。 */
    fun nodesDir(): File = File(root(), DIR_NODES).apply { mkdirs() }

    /** 面板定义目录 `<ws>/panels`（P2 起；旧 filesDir/scripts 下存量面板目录启动时迁入，未迁只读兼容）。 */
    fun panelsDir(): File = File(root(), DIR_PANELS).apply { mkdirs() }

    /** AI 产物目录 `<ws>/artifacts`（新产出 outbox 落其下；存量 `<ws>/outbox` 与 files/workspace/outbox 只读兜底）。 */
    fun artifactsDir(): File = File(root(), DIR_ARTIFACTS).apply { mkdirs() }

    // ─── SAF 自选目录根（P2）───

    /** 工作区根健康状态：Ok 可用；SafLost = SAF 权限被收回/目录不可达（回落默认根 + 提示，不崩）。 */
    sealed interface RootHealth {
        data object Ok : RootHealth
        data class SafLost(val treeUri: String) : RootHealth
    }

    /** 记录 SAF 自选目录根：能映射为绝对路径的走 KEY_ROOT（File 通道）；映射不了的存 tree uri（SAF 兜底通道）。 */
    fun setSafRoot(treeUri: String, mappedPath: File?) {
        if (mappedPath != null) {
            prefs.edit().putString(KEY_ROOT, mappedPath.absolutePath).remove(KEY_ROOT_URI).apply()
        } else {
            prefs.edit().putString(KEY_ROOT_URI, treeUri).remove(KEY_ROOT).apply()
        }
    }

    /** SAF 根健康检测（启动调用）：uri 根 → 持久权限在 + 树可列才 Ok；其余形态恒 Ok。 */
    fun rootHealth(): RootHealth {
        val uriStr = prefs.getString(KEY_ROOT_URI, null)
        if (uriStr.isNullOrBlank()) return RootHealth.Ok
        val uri = android.net.Uri.parse(uriStr)
        val persisted = ctx.contentResolver.persistedUriPermissions
            .any { it.uri == uri && it.isReadPermission }
        if (!persisted) return RootHealth.SafLost(uriStr)
        val listable = runCatching {
            val docId = android.provider.DocumentsContract.getTreeDocumentId(uri)
            val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(uri, docId)
            ctx.contentResolver.query(
                children, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null, null, null
            )?.use { true } == true
        }.getOrDefault(false)
        return if (listable) RootHealth.Ok else RootHealth.SafLost(uriStr)
    }

    /**
     * 当前三族（scripts/workflows/nodes）读写通道：SAF 未映射根且健康 → SAF 兜底通道；
     * 其余（含 SAF 权限丢失的临时回落）→ 绝对路径 File 通道。SAF 通道下 realFile=null，
     * 登记行 customPath 记伪路径 `/saf/<族>/<名>`（执行链不可用，浏览/对账/编辑可用）。
     */
    fun familyIo(): WorkspaceIo {
        val uriStr = prefs.getString(KEY_ROOT_URI, null)
        if (!uriStr.isNullOrBlank() && rootHealth() == RootHealth.Ok) {
            return SafWorkspaceIo(ctx, android.net.Uri.parse(uriStr))
        }
        return FileWorkspaceIo(root())
    }

    /** customPath 是否 SAF 伪路径（ScriptRepository 读写改道用；伪路径不是真实文件，禁止 File() 后当正文读）。 */
    fun isSafPath(customPath: String): Boolean = customPath.startsWith(SAF_PATH_PREFIX)

    /** SAF 伪路径 → (族目录, 文件名)；非伪路径返回 null。 */
    fun splitSafPath(customPath: String): Pair<String, String>? {
        if (!isSafPath(customPath)) return null
        val rest = customPath.removePrefix(SAF_PATH_PREFIX)
        val dir = rest.substringBefore('/', "")
        val name = rest.substringAfter('/', "")
        return if (dir.isNotBlank() && name.isNotBlank()) dir to name else null
    }

    /** 旧版节点目录（files/nodes，只读兼容；新写入一律工作区）。 */
    fun legacyNodesDir(): File = File(ctx.filesDir, DIR_NODES)

    /** 为新脚本分配唯一正文文件（名称消毒 + 重名 -2 递增）。 */
    fun uniqueScriptFile(name: String, language: String): File =
        uniqueScriptFile(scriptsDir(), name, ScriptRepository.extOf(language))

    /**
     * 建族目录正文文件（门面通道，File/SAF 透明；名称消毒 + 重名 -2 递增 + 写内容）。
     * @return 登记用的路径——File 通道=绝对路径，SAF 通道=`/saf/<族>/<名>` 伪路径
     */
    fun writeFamilyFile(dir: String, base: String, ext: String, content: String): String {
        val io = familyIo()
        val fileName = io.uniqueName(dir, base, ext)
        io.writeText(dir, fileName, content)
        return io.realFile(dir, fileName)?.absolutePath ?: (SAF_PATH_PREFIX + dir + "/" + fileName)
    }

    /** 把当前根写进 filesDir/workspace_root.json（PythonExecutor 的 cwd 与 pyext.workspace 跟随用；幂等）。 */
    fun writeRootMarker() {
        runCatching {
            val f = File(ctx.filesDir, MARKER_FILE)
            val path = root().absolutePath
            val content = "{\"root\":\"${path.replace("\\", "\\\\").replace("\"", "\\\"")}\"}"
            if (!f.isFile || runCatching { f.readText() }.getOrNull() != content) f.writeText(content)
        }
    }

    /**
     * 启动对账（主进程 IO 线程调，幂等可重入）：
     * - 脚本：扫三族通道 `<ws>/scripts` 顶层 .py/.js（只读首两行）——新文件登记（无头补写身份行）/
     *   同 uuid 路径变了跟随重命名 / 文件失踪行保留不删；webapp 登记行不动；
     * - 工作流：扫 `<ws>/workflows` 顶层 *.workflow.json——新文件登记行；已登记文件内容被外部改过 →
     *   graphJson 镜像同步（执行/编辑本就以文件为准）；失踪行保留；
     * - 节点：扫 `<ws>/nodes` 顶层 .py——新文件登记（无头补写身份行）/ 同 uuid 跟随重命名 / 失踪行保留；
     * - WebApp 容器族归 WebAppScriptSync.reconcileContainers（webapp 层，启动时紧随其后调用）；
     * - 收尾写 workspace_root.json 标记。
     * P2：扫描/补写经 familyIo 门面（SAF 未映射根走 SAF 通道，customPath 记 `/saf/<族>/<名>` 伪路径）。
     */
    suspend fun reconcile(): ReconcileStats = withContext(Dispatchers.IO) {
        val io = familyIo()
        // 伪路径 → (族, 文件名) 反查（SAF 通道补写身份行用；File 通道伪表为空，f 即真实文件）
        val pseudo = HashMap<String, Pair<String, String>>()
        fun fileOf(dir: String, name: String): File {
            val real = io.realFile(dir, name)
            if (real != null) return real
            val f = File(SAF_PATH_PREFIX + dir, name)
            pseudo[f.path] = dir to name
            return f
        }
        fun patchHeader(f: File, uuid: String) {
            val lang = if (f.extension.lowercase() == "js") ScriptRepository.LANG_JS else ScriptRepository.LANG_PYTHON
            val ref = pseudo[f.path]
            runCatching {
                if (ref == null) f.writeText(ensureUuidHeader(f.readText(), lang, uuid))
                else io.writeText(ref.first, ref.second, ensureUuidHeader(io.readText(ref.first, ref.second), lang, uuid))
            }
        }
        fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

        val now = System.currentTimeMillis()
        val scanned = io.list(DIR_SCRIPTS)
            .filter { extOf(it.name) in SCRIPT_EXTS }
            .map { e ->
                val lang = if (extOf(e.name) == "js") ScriptRepository.LANG_JS else ScriptRepository.LANG_PYTHON
                ScannedScript(fileOf(DIR_SCRIPTS, e.name), lang, parseUuidHeader(io.readHead(DIR_SCRIPTS, e.name, 2), lang))
            }
        val rows = scriptDao.observeAll().first()
        val plan = planReconcile(scanned, rows, now)
        // 补写身份行（只动缺头文件；读全文写回，一次性的）
        plan.headerPatches.forEach { (f, uuid) -> patchHeader(f, uuid) }
        plan.inserts.forEach { scriptDao.insert(it) }
        plan.pathUpdates.forEach { scriptDao.update(it) }

        // 工作流族
        val wfScanned = io.list(DIR_WORKFLOWS)
            .filter { it.name.endsWith(WORKFLOW_SUFFIX) }
            .mapNotNull { e ->
                runCatching {
                    ScannedWorkflow(
                        fileOf(DIR_WORKFLOWS, e.name), e.name.removeSuffix(WORKFLOW_SUFFIX),
                        io.readText(DIR_WORKFLOWS, e.name)
                    )
                }.getOrNull()
            }
        val wfPlan = planWorkflowReconcile(wfScanned, workflowDao.observeAll().first(), now)
        wfPlan.inserts.forEach { workflowDao.insert(it) }
        wfPlan.mirrorSyncs.forEach { workflowDao.update(it) }

        // 节点族
        val nodeScanned = io.list(DIR_NODES)
            .filter { extOf(it.name) == "py" }
            .map { e ->
                ScannedNode(fileOf(DIR_NODES, e.name), parseUuidHeader(io.readHead(DIR_NODES, e.name, 2), ScriptRepository.LANG_PYTHON))
            }
        val nodePlan = planNodeReconcile(nodeScanned, nodeDao.observeAll().first(), now)
        nodePlan.headerPatches.forEach { (f, uuid) -> patchHeader(f, uuid) }
        nodePlan.inserts.forEach { nodeDao.insert(it) }
        nodePlan.updates.forEach { nodeDao.update(it) }

        writeRootMarker()
        ReconcileStats(
            plan.inserts.size, plan.headerPatches.size, plan.pathUpdates.size,
            wfPlan.inserts.size, wfPlan.mirrorSyncs.size,
            nodePlan.inserts.size, nodePlan.headerPatches.size
        )
    }

    /**
     * 迁移工作区根到 targetRoot（两个方向共用；幂等，目标==当前根直接零操作返回）：
     * ① 旧格式脚本（customPath 空、正文在 files/scripts/{id}.py|js）按新命名复制进 `<新根>/scripts/`（补身份行），
     *    逐个校验写出后更新 customPath（源文件保留，旧目录转为只读兼容）；
     * ② 已在工作区的脚本文件随根搬家（移动，重名 -2 递增），customPath 跟随；
     * ③ 工作区既有子目录（outbox/shared/config.json/webapps/workflows/nodes 等，scripts 除外）移动，
     *    失败保留原样并记录；移动成功的三族目录，库内绝对路径（webapp 登记行 customPath /
     *    nodes.scriptPath / workflows.filePath）批量改写前缀；
     * ④ 落新根 + 跑一次对账（含 workspace_root.json 标记刷新）。
     */
    suspend fun migrateTo(targetRoot: File): MigrateStats = withContext(Dispatchers.IO) {
        val currentRoot = root()
        if (currentRoot.canonicalFile == targetRoot.canonicalFile) {
            // SAF 未映射根 → 恢复默认位置：根本就是默认回落，无文件可搬，只摘 SAF 配置并重新对账
            if (!prefs.getString(KEY_ROOT_URI, null).isNullOrBlank()) {
                prefs.edit().remove(KEY_ROOT_URI).apply()
                reconcile()
            }
            return@withContext MigrateStats(0, 0, 0, emptyList())
        }
        targetRoot.mkdirs()
        val targetScripts = File(targetRoot, DIR_SCRIPTS).apply { mkdirs() }
        val legacyDir = File(ctx.filesDir, "scripts")
        val oldScriptsDir = File(currentRoot, DIR_SCRIPTS)
        val now = System.currentTimeMillis()
        var converted = 0
        var moved = 0
        val failures = mutableListOf<String>()
        for (row in scriptDao.observeAll().first().filter { it.webappId.isBlank() }) {
            try {
                when {
                    row.customPath.isBlank() -> {
                        val src = ScriptRepository.resolveBody(legacyDir, row.id, "")
                        if (!src.isFile) continue
                        val uuid = row.uuid.ifBlank { UUID.randomUUID().toString() }
                        val ext = src.extension.ifBlank { ScriptRepository.extOf(row.language) }
                        val dst = uniqueScriptFile(targetScripts, row.name, ext)
                        dst.writeText(ensureUuidHeader(src.readText(), row.language, uuid))
                        if (!dst.isFile) { failures += row.name; continue }
                        scriptDao.update(row.copy(uuid = uuid, customPath = dst.absolutePath, updatedAt = now))
                        converted++
                    }
                    row.customPath.startsWith(oldScriptsDir.absolutePath + File.separator) -> {
                        val src = File(row.customPath)
                        if (!src.isFile) continue
                        val dst = uniqueScriptFile(targetScripts, src.nameWithoutExtension, src.extension)
                        val ok = src.renameTo(dst) || runCatching { src.copyTo(dst); src.delete() }.getOrDefault(false)
                        if (!ok || !dst.isFile) { failures += row.name; continue }
                        scriptDao.update(row.copy(customPath = dst.absolutePath, updatedAt = now))
                        moved++
                    }
                }
            } catch (e: Exception) {
                failures += row.name
            }
        }
        // 既有子目录/文件移动（scripts 已单独处理）；目标已存在或移动失败 → 保留原样并记录
        var entries = 0
        val movedTop = mutableSetOf<String>()
        currentRoot.listFiles()?.filter { it.name != DIR_SCRIPTS }?.forEach { child ->
            try {
                val dst = File(targetRoot, child.name)
                if (!dst.exists() && moveEntry(child, dst)) {
                    entries++
                    movedTop += child.name
                } else failures += child.name
            } catch (e: Exception) {
                failures += child.name
            }
        }
        // 三族目录随根搬成功后，库内绝对路径前缀改写（触发器 targetPath 是相对路径，天然随根无需改）
        if (DIR_WEBAPPS in movedTop) {
            val oldBase = File(currentRoot, DIR_WEBAPPS).absolutePath
            val newBase = File(targetRoot, DIR_WEBAPPS).absolutePath
            scriptDao.getWebappRegistered()
                .forEach { row ->
                    rebasePath(row.customPath, oldBase, newBase)?.let {
                        scriptDao.update(row.copy(customPath = it, updatedAt = now))
                    }
                }
        }
        if (DIR_NODES in movedTop) {
            val oldBase = File(currentRoot, DIR_NODES).absolutePath
            val newBase = File(targetRoot, DIR_NODES).absolutePath
            nodeDao.observeAll().first()
                .forEach { row ->
                    rebasePath(row.scriptPath, oldBase, newBase)?.let {
                        nodeDao.update(row.copy(scriptPath = it, updatedAt = now))
                    }
                }
        }
        if (DIR_WORKFLOWS in movedTop) {
            val oldBase = File(currentRoot, DIR_WORKFLOWS).absolutePath
            val newBase = File(targetRoot, DIR_WORKFLOWS).absolutePath
            workflowDao.observeAll().first()
                .forEach { row ->
                    rebasePath(row.filePath, oldBase, newBase)?.let {
                        workflowDao.update(row.copy(filePath = it, updatedAt = now))
                    }
                }
        }
        if (targetRoot.canonicalFile == defaultRoot().canonicalFile) {
            prefs.edit().remove(KEY_ROOT).remove(KEY_ROOT_URI).apply()
        } else {
            prefs.edit().putString(KEY_ROOT, targetRoot.absolutePath).remove(KEY_ROOT_URI).apply()
        }
        val stats = reconcile()
        MigrateStats(converted + stats.registered, moved, entries, failures)
    }

    /**
     * 存量迁入（「迁入 WebApp/工作流/节点」动作的库内两族；WebApp 容器族归 webapp 层，
     * 调用方接着跑 WebAppScriptSync.adoptLegacyContainers + syncAll）：幂等可重入。
     * - 节点：正文不在 `<ws>/nodes` 的行（旧 files/nodes/{id}.py 等）按名称落 `<ws>/nodes/<名称>.py`
     *   （补 `# @uuid` 身份行 + uuid 列），移动后删源文件；文件失踪的行只补 uuid 不挪；
     * - 工作流：filePath 空的库内行把 graphJson 落 `<ws>/workflows/<名称>.workflow.json` 并登记 filePath。
     */
    suspend fun adoptLegacyArtifacts(): AdoptStats = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val wsNodes = nodesDir().canonicalFile.path + File.separator
        var nodesMoved = 0
        var workflowsConverted = 0
        val failures = mutableListOf<String>()
        for (row in nodeDao.observeAll().first()) {
            try {
                val src = if (row.scriptPath.isNotBlank()) File(row.scriptPath)
                else File(legacyNodesDir(), "${row.id}.py")
                if (src.canonicalFile.path.startsWith(wsNodes)) continue   // 已在工作区
                if (!src.isFile) {
                    // 正文失踪：行保留（已建工作流引用不断），只补身份
                    if (row.uuid.isBlank()) nodeDao.update(row.copy(uuid = UUID.randomUUID().toString(), updatedAt = now))
                    continue
                }
                val uuid = row.uuid.ifBlank { UUID.randomUUID().toString() }
                val dst = uniqueScriptFile(nodesDir(), row.name, "py")
                dst.writeText(ensureUuidHeader(src.readText(), ScriptRepository.LANG_PYTHON, uuid))
                if (!dst.isFile) { failures += row.name; continue }
                src.delete()
                nodeDao.update(row.copy(scriptPath = dst.absolutePath, uuid = uuid, updatedAt = now))
                nodesMoved++
            } catch (e: Exception) {
                failures += row.name
            }
        }
        for (row in workflowDao.observeAll().first()) {
            if (row.filePath.isNotBlank()) continue
            try {
                val dst = uniqueScriptFile(workflowsDir(), row.name, WORKFLOW_FILE_EXT)
                dst.writeText(row.graphJson.ifBlank { "{}" })
                if (!dst.isFile) { failures += row.name; continue }
                workflowDao.update(row.copy(filePath = dst.absolutePath, updatedAt = now))
                workflowsConverted++
            } catch (e: Exception) {
                failures += row.name
            }
        }
        AdoptStats(nodesMoved, workflowsConverted, failures)
    }

    /**
     * 面板定义迁入（产物归工作区 P2，启动对账紧随其后调用，幂等可重入）：
     * 旧位置 filesDir/scripts 下含 panel.json/panel.yaml 的目录整体移动到 `<ws>/panels/`；
     * 目标已有同名目录 → 保留旧位（合并扫描新根遮蔽旧根，不丢数据）；
     * 面板状态 filesDir/panel_state 不动（按目录名键，搬家不影响）。
     * @return 本次移动的面板目录数
     */
    suspend fun adoptLegacyPanels(): Int = withContext(Dispatchers.IO) {
        val legacy = File(ctx.filesDir, DIR_SCRIPTS)
        val panels = panelsDir()
        val legacyPanels = legacy.listFiles()?.filter { isPanelDir(it) } ?: emptyList()
        if (legacyPanels.isEmpty()) return@withContext 0
        val taken = panels.listFiles()?.filter { it.isDirectory }?.map { it.name }?.toSet() ?: emptySet()
        val plan = planPanelsAdopt(legacyPanels.map { it.name }, taken)
        var moved = 0
        plan.moves.forEach { name ->
            if (moveEntry(File(legacy, name), File(panels, name))) moved++
        }
        moved
    }

    /** 存量检测（迁入动作可见性）：webapps=旧目录还有带 manifest 的容器；nodes=还有行未落在 `<ws>/nodes`；
     *  workflows=还有 filePath 空的库内行。 */
    suspend fun adoptionPending(): AdoptPending = withContext(Dispatchers.IO) {
        val webapps = File(ctx.filesDir, DIR_WEBAPPS).listFiles()
            ?.any { it.isDirectory && File(it, "manifest.json").isFile } == true
        val wsNodesPrefix = nodesDir().absolutePath + File.separator
        val nodes = nodeDao.observeAll().first().any {
            !(it.scriptPath.isNotBlank() && it.scriptPath.startsWith(wsNodesPrefix))
        }
        val workflows = workflowDao.observeAll().first().any { it.filePath.isBlank() }
        AdoptPending(webapps, nodes, workflows)
    }

    /**
     * 旧位置残留检测（产物归工作区 P3 清扫入口数据源；IO 线程，幂等只读）：
     * 三族「已迁出的副本」删除计划，判定纯函数见 WorkspaceCleanup（未迁出/孤儿/杂散一律不入选）。
     */
    suspend fun planLegacyCleanup(): CleanupPlan = withContext(Dispatchers.IO) {
        val exists = { p: String -> File(p).isFile }
        // ① files/scripts 旧格式正文：DB 行 customPath 已指向工作区且文件存在
        val scriptsDir = File(ctx.filesDir, DIR_SCRIPTS)
        val legacyScriptFiles = scriptsDir.listFiles()?.filter { it.isFile }?.map { it.name } ?: emptyList()
        val scriptPaths = scriptDao.observeAll().first().associate { it.id to it.customPath }
        val scripts = WorkspaceCleanup.planScripts(legacyScriptFiles, scriptPaths, exists)
            .map { File(scriptsDir, it) }
        // ③ files/nodes 旧节点文件：nodes 行 scriptPath 已迁出旧目录且文件存在
        val legacyNodes = legacyNodesDir()
        val legacyNodeFiles = legacyNodes.listFiles()?.filter { it.isFile }?.map { it.name } ?: emptyList()
        val nodePaths = nodeDao.observeAll().first().associate { it.id to it.scriptPath }
        val nodes = WorkspaceCleanup.planNodes(
            legacyNodeFiles, nodePaths, legacyNodes.absolutePath + File.separator, exists
        ).map { File(legacyNodes, it) }
        // ② files/webapps 旧容器：manifest uuid 命中工作区容器（无 manifest 杂散目录不动）
        val wsUuids = File(root(), DIR_WEBAPPS).listFiles()?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                runCatching { com.pyassist.webapp.WebAppStore.readManifest(dir).uuid }
                    .getOrNull()?.takeIf { it.isNotBlank() }
            }?.toSet() ?: emptySet()
        val legacyWebappsDir = File(ctx.filesDir, DIR_WEBAPPS)
        val legacyContainers = legacyWebappsDir.listFiles()?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                if (!File(dir, "manifest.json").isFile) return@mapNotNull null
                val uuid = runCatching { com.pyassist.webapp.WebAppStore.readManifest(dir).uuid }
                    .getOrNull()?.takeIf { it.isNotBlank() }
                dir.name to uuid
            }?.toMap() ?: emptyMap()
        val webapps = WorkspaceCleanup.planWebapps(legacyContainers, wsUuids)
            .map { File(legacyWebappsDir, it) }
        CleanupPlan(scripts, webapps, nodes)
    }

    /** 执行残留清扫（删除计划项；目录递归删，返回成功删除项数）。 */
    suspend fun executeLegacyCleanup(plan: CleanupPlan): Int = withContext(Dispatchers.IO) {
        var n = 0
        plan.scripts.forEach { if (it.delete()) n++ }
        plan.nodes.forEach { if (it.delete()) n++ }
        plan.webapps.forEach { if (it.deleteRecursively()) n++ }
        n
    }

    /** 默认工作区根（files/workspace）。 */
    private fun defaultRoot(): File = File(ctx.filesDir, "workspace")

    companion object {
        private const val PREFS = "pyassist_prefs"
        private const val KEY_ROOT = "workspace_root"

        /** SAF 自选目录根（tree uri 字符串；与 KEY_ROOT 互斥——能映射绝对路径的 SAF 树直接记 KEY_ROOT）。 */
        private const val KEY_ROOT_URI = "workspace_root_uri"
        private const val DIR_SCRIPTS = "scripts"
        private const val DIR_WEBAPPS = "webapps"
        private const val DIR_WORKFLOWS = "workflows"
        private const val DIR_NODES = "nodes"
        private const val DIR_PANELS = "panels"
        private const val DIR_ARTIFACTS = "artifacts"
        private const val WORKFLOW_SUFFIX = ".workflow.json"

        /** SAF 兜底通道登记行 customPath 的伪路径前缀（`/saf/<族>/<名>`；非真实文件，执行链不可用）。 */
        const val SAF_PATH_PREFIX = "/saf/"

        /** 工作流正文文件扩展名（uniqueFileName 的 ext 段，产出 `<名称>.workflow.json`）。 */
        private const val WORKFLOW_FILE_EXT = "workflow.json"

        /** 当前根标记文件（filesDir 下；PythonExecutor/pyext 跟随工作区根用）。 */
        const val MARKER_FILE = "workspace_root.json"
        private val SCRIPT_EXTS = setOf("py", "js")
        private val UUID_PY = Regex("""^#\s*@uuid\s+([0-9A-Za-z-]+)\s*$""")
        private val UUID_JS = Regex("""^//\s*@uuid\s+([0-9A-Za-z-]+)\s*$""")

        /** 当前工作区根（静态解析：webapp 层等无 Hilt 场景用；与 prefs KEY_ROOT 同源）。 */
        fun rootOf(ctx: Context): File =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ROOT, null)?.takeIf { it.isNotBlank() }?.let { File(it) }
                ?: File(ctx.filesDir, "workspace")

        /** 读 marker 文件里的根（:py 进程引擎用，纯函数可测；文件缺失/损坏/空 → fallback）。 */
        fun markedRoot(filesDir: File, fallback: File): File = runCatching {
            val f = File(filesDir, MARKER_FILE)
            if (!f.isFile) return fallback
            val m = Regex(""""root"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(f.readText()) ?: return fallback
            val path = m.groupValues[1].replace("\\\\", "\\").replace("\\\"", "\"")
            if (path.isBlank()) fallback else File(path)
        }.getOrDefault(fallback)

        /** 绝对路径根前缀改写（纯函数，migrateTo 三族批量改道用）：path 在 oldBase 下 → 换到 newBase 同相对路径，否则 null。 */
        fun rebasePath(path: String, oldBase: String, newBase: String): String? =
            if (path.startsWith(oldBase + File.separator)) newBase + path.substring(oldBase.length) else null

        /** 自定义位置候选（/sdcard/Documents/PyAssist；需 MANAGE_EXTERNAL_STORAGE）。 */
        fun documentsRoot(): File =
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "PyAssist")

        /** 文件名消毒（纯函数）：文件系统保留字符换下划线，空白回退「脚本」。 */
        fun sanitizeFileName(name: String): String =
            name.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "脚本" }

        /** 重名递增（纯函数）：base.ext 被占 → base-2.ext、base-3.ext…（taken 为目录内已占用完整文件名）。 */
        fun uniqueFileName(taken: Set<String>, base: String, ext: String): String {
            var candidate = "$base.$ext"
            var seq = 2
            while (candidate in taken) candidate = "$base-${seq++}.$ext"
            return candidate
        }

        /** 在 dir 内为 base 名脚本分配唯一文件（消毒 + -2 递增；只看目录现状，纯函数可测）。 */
        fun uniqueScriptFile(dir: File, base: String, ext: String): File {
            val taken = dir.listFiles()?.filter { it.isFile }?.map { it.name }?.toSet() ?: emptySet()
            return File(dir, uniqueFileName(taken, sanitizeFileName(base), ext))
        }

        /** 移动文件/目录（rename 优先，跨挂载点回落 复制+校验+删源；复制失败清残缺目标，源保留）。 */
        internal fun moveEntry(src: File, dst: File): Boolean {
            if (src.renameTo(dst)) return true
            return runCatching {
                if (src.copyRecursively(dst)) {
                    src.deleteRecursively()
                    dst.exists()
                } else {
                    dst.deleteRecursively()
                    false
                }
            }.getOrDefault(false)
        }

        /** 身份行（纯函数）：py `# @uuid x` / js `// @uuid x`。 */
        fun uuidHeaderLine(language: String, uuid: String): String =
            (if (language == ScriptRepository.LANG_JS) "// @uuid " else "# @uuid ") + uuid

        /** 从文件首几行提取身份行 uuid（纯函数；按语言匹配注释前缀），无则 null。 */
        fun parseUuidHeader(lines: List<String>, language: String): String? {
            val re = if (language == ScriptRepository.LANG_JS) UUID_JS else UUID_PY
            return lines.firstNotNullOfOrNull { re.matchEntire(it.trim())?.groupValues?.get(1) }
        }

        /** 确保正文带身份行（纯函数，幂等）：首三行已有身份行原样返回，否则头部补写一行。 */
        fun ensureUuidHeader(content: String, language: String, uuid: String): String {
            val head = content.lineSequence().take(3).toList()
            if (parseUuidHeader(head, language) != null) return content
            return uuidHeaderLine(language, uuid) + "\n" + content
        }

        /** 去掉首部身份行（纯函数）：首行是身份行则剥掉，否则原样（内置资产比对等需忽略身份的场景用）。 */
        fun stripUuidHeader(content: String, language: String): String {
            val first = content.lineSequence().firstOrNull() ?: return content
            val re = if (language == ScriptRepository.LANG_JS) UUID_JS else UUID_PY
            return if (re.matchEntire(first.trim()) != null) content.substringAfter('\n') else content
        }

        /**
         * 脚本对账计划（纯函数，单测直调）：文件 uuid 命中库行 → 路径漂移则跟随外部重命名（更新 name+customPath）；
         * 路径已登记但 uuid 漂移 → 以文件头为准纠偏；都不命中 → 新登记（无头文件生成 uuid 待补写）。
         * 文件失踪的库行不在此处理——行保留不删（触发器不丢）。webapp 登记行（webappId 非空）一律不动。
         */
        fun planReconcile(scanned: List<ScannedScript>, rows: List<ScriptEntity>, now: Long): ReconcilePlan {
            val wsRows = rows.filter { it.webappId.isBlank() }
            val byUuid = wsRows.filter { it.uuid.isNotBlank() }.associateBy { it.uuid }
            val byPath = wsRows.filter { it.customPath.isNotBlank() }.associateBy { it.customPath }
            val seen = HashSet<String>()
            val inserts = mutableListOf<ScriptEntity>()
            val patches = linkedMapOf<File, String>()
            val updates = mutableListOf<ScriptEntity>()
            for (s in scanned) {
                val path = s.file.absolutePath
                val pathRow = byPath[path]
                var uuid = s.uuid ?: pathRow?.uuid?.takeIf { it.isNotBlank() }
                if (uuid != null && uuid in seen) uuid = null   // 同次扫描身份撞车：后者按新身份处理
                if (uuid == null) {
                    uuid = UUID.randomUUID().toString()
                    patches[s.file] = uuid
                } else if (s.uuid == null) {
                    patches[s.file] = uuid   // 头被外部删了但行还在：按行 uuid 补回头
                }
                seen += uuid
                val uuidRow = byUuid[uuid]
                when {
                    uuidRow != null -> {
                        if (uuidRow.customPath != path) {
                            updates += uuidRow.copy(
                                name = s.file.nameWithoutExtension, customPath = path, updatedAt = now
                            )
                        }
                    }
                    pathRow != null -> {
                        // 路径在库但身份对不上（外部改了身份行）：以文件头为准纠偏 uuid，名字跟随现文件名
                        updates += pathRow.copy(uuid = uuid, name = s.file.nameWithoutExtension, updatedAt = now)
                    }
                    else -> inserts += ScriptEntity(
                        name = s.file.nameWithoutExtension, createdAt = now, updatedAt = now,
                        uuid = uuid, language = s.language, customPath = path
                    )
                }
            }
            return ReconcilePlan(inserts, patches, updates)
        }

        /**
         * 工作流对账计划（纯函数，单测直调）：filePath 已登记 → 文件内容被外部改过时同步 graphJson 镜像；
         * 未登记 → 新行（名称=文件名，图正文镜像进 graphJson 列，filePath 记绝对路径）。
         * 外部重命名=新文件再登记一行（旧行 filePath 失踪仍保留，镜像兜底可跑）。
         */
        fun planWorkflowReconcile(
            scanned: List<ScannedWorkflow>, rows: List<WorkflowEntity>, now: Long
        ): WorkflowReconcilePlan {
            val byPath = rows.filter { it.filePath.isNotBlank() }.associateBy { it.filePath }
            val inserts = mutableListOf<WorkflowEntity>()
            val syncs = mutableListOf<WorkflowEntity>()
            for (s in scanned) {
                val row = byPath[s.file.absolutePath]
                when {
                    row == null -> inserts += WorkflowEntity(
                        name = s.name, graphJson = s.graphJson, filePath = s.file.absolutePath,
                        createdAt = now, updatedAt = now
                    )
                    row.graphJson != s.graphJson -> syncs += row.copy(graphJson = s.graphJson, updatedAt = now)
                }
            }
            return WorkflowReconcilePlan(inserts, syncs)
        }

        /**
         * 节点对账计划（纯函数，单测直调；语义同脚本 planReconcile）：uuid 命中 → 路径漂移跟随外部重命名
         * （更新 name+scriptPath）；路径已登记但 uuid 漂移 → 以文件头为准纠偏；都不命中 → 新登记
         * （分类「自定义」/action，manifest 从简——与语音建节点的 "{}" 兜底同级）。失踪行保留不删。
         */
        fun planNodeReconcile(scanned: List<ScannedNode>, rows: List<NodeEntity>, now: Long): NodeReconcilePlan {
            val byUuid = rows.filter { it.uuid.isNotBlank() }.associateBy { it.uuid }
            val byPath = rows.filter { it.scriptPath.isNotBlank() }.associateBy { it.scriptPath }
            val seen = HashSet<String>()
            val inserts = mutableListOf<NodeEntity>()
            val patches = linkedMapOf<File, String>()
            val updates = mutableListOf<NodeEntity>()
            for (s in scanned) {
                val path = s.file.absolutePath
                val pathRow = byPath[path]
                var uuid = s.uuid ?: pathRow?.uuid?.takeIf { it.isNotBlank() }
                if (uuid != null && uuid in seen) uuid = null
                if (uuid == null) {
                    uuid = UUID.randomUUID().toString()
                    patches[s.file] = uuid
                } else if (s.uuid == null) {
                    patches[s.file] = uuid
                }
                seen += uuid
                val uuidRow = byUuid[uuid]
                when {
                    uuidRow != null -> {
                        if (uuidRow.scriptPath != path) {
                            updates += uuidRow.copy(
                                name = s.file.nameWithoutExtension, scriptPath = path, updatedAt = now
                            )
                        }
                    }
                    pathRow != null -> {
                        updates += pathRow.copy(uuid = uuid, name = s.file.nameWithoutExtension, updatedAt = now)
                    }
                    else -> inserts += NodeEntity(
                        name = s.file.nameWithoutExtension, category = "自定义", nodeType = "action",
                        scriptPath = path, manifestJson = "{}", uuid = uuid,
                        createdAt = now, updatedAt = now
                    )
                }
            }
            return NodeReconcilePlan(inserts, patches, updates)
        }

        /** 目录是否面板定义目录（含 panel.json / panel.yaml / panel.yml；单测直调）。 */
        fun isPanelDir(dir: File): Boolean =
            dir.isDirectory && (File(dir, "panel.json").isFile ||
                File(dir, "panel.yaml").isFile || File(dir, "panel.yml").isFile)

        /**
         * 面板迁入计划（纯函数，单测直调）：旧位面板目录名 × `<ws>/panels` 已占名 →
         * moves=可移动（目标无占用），conflicts=同名冲突保留旧位（合并扫描新根遮蔽旧根，不丢数据）。
         */
        fun planPanelsAdopt(legacyPanelNames: List<String>, takenNames: Set<String>): PanelsAdoptPlan {
            val seen = HashSet(takenNames)
            val moves = mutableListOf<String>()
            val conflicts = mutableListOf<String>()
            for (n in legacyPanelNames.sorted()) {
                if (seen.add(n)) moves += n else conflicts += n
            }
            return PanelsAdoptPlan(moves, conflicts)
        }
    }
}
