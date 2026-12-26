package com.pyassist.ui.scripts

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.BackupHelper
import com.pyassist.data.ExportResult
import com.pyassist.data.ScriptRepository
import com.pyassist.data.db.ScriptEntity
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 脚本排序模式（持久化到 pyassist_prefs）。 */
enum class ScriptSortMode(val label: String) {
    UPDATED("按更新时间"), NAME("按名称"), RUN_COUNT("按运行次数")
}

/** 脚本列表页 ViewModel：观察脚本列表，承载新建/重命名/删除/直接运行。 */
@HiltViewModel
class ScriptListViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repository: ScriptRepository,
    private val triggerManager: TriggerManager,
    private val backupHelper: BackupHelper,
    private val logRepository: com.pyassist.data.LogRepository,
    private val executionBus: ExecutionBus,
    private val webAppScriptSync: com.pyassist.webapp.WebAppScriptSync,
    private val resourceImpact: com.pyassist.data.ResourceImpact
) : ViewModel() {

    /** 输出抽屉的单条日志实时流（含 output 全文）。 */
    fun observeLog(logId: Long): kotlinx.coroutines.flow.Flow<com.pyassist.data.db.RunLogEntity?> =
        logRepository.observeById(logId)

    /** 停止输出抽屉对应的运行（任务级取消，终态由主进程归一为 KILLED）。 */
    fun stopRun(logId: Long) = executionBus.stopExecution(logId)

    private val prefs = ctx.getSharedPreferences("pyassist_prefs", Context.MODE_PRIVATE)

    /** 搜索关键词（匹配名称/描述，不区分大小写）。 */
    val searchQuery = kotlinx.coroutines.flow.MutableStateFlow("")

    /** 排序模式（持久化；影响文件夹内排序，文件夹仍按名称分组排列）。 */
    val sortMode = kotlinx.coroutines.flow.MutableStateFlow(
        ScriptSortMode.entries.firstOrNull {
            it.name == prefs.getString(KEY_SORT_MODE, null)
        } ?: ScriptSortMode.UPDATED
    )

    /** 语言选项卡（JS 收编脚本库，P2）：python / javascript，内存态不持久化。 */
    val languageTab = kotlinx.coroutines.flow.MutableStateFlow(ScriptRepository.LANG_PYTHON)

    /** 分类（文件夹）筛选：null=全部；""=未分类；其他=指定文件夹。内存态不持久化。 */
    val folderFilter = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** 当前语言下已有的分类（文件夹）清单（筛选菜单枚举用；基于未做分类筛选的全量集）。 */
    val folders: StateFlow<List<String>> = kotlinx.coroutines.flow.combine(
        repository.observeAll(), languageTab
    ) { list, lang ->
        list.filter { (it.language.ifBlank { ScriptRepository.LANG_PYTHON }) == lang }
            .map { it.folder }.filter { it.isNotBlank() }.distinct().sorted()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val scripts: StateFlow<List<ScriptEntity>> = kotlinx.coroutines.flow.combine(
        repository.observeAll(), searchQuery, sortMode, languageTab, folderFilter
    ) { list, q, sort, lang, folder ->
        list
            .filter { (it.language.ifBlank { ScriptRepository.LANG_PYTHON }) == lang }
            .filter { folder == null || it.folder == folder }
            .filter { q.isBlank() || it.name.contains(q, true) || it.description.contains(q, true) }
            .let { filtered ->
                when (sort) {
                    ScriptSortMode.NAME -> filtered.sortedBy { it.name }
                    ScriptSortMode.RUN_COUNT -> filtered.sortedByDescending { it.runCount }
                    ScriptSortMode.UPDATED -> filtered.sortedByDescending { it.updatedAt }
                }
            }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 切换排序模式并持久化。 */
    fun setSortMode(mode: ScriptSortMode) {
        sortMode.value = mode
        prefs.edit().putString(KEY_SORT_MODE, mode.name).apply()
    }

    /** 当前正在运行的脚本名（ExecutionBus 内存态），顶栏小字状态用；null = 无运行中。 */
    val runningScriptName: StateFlow<String?> = executionBus.runningScriptName

    /** 面板列表：扫描 scripts 目录下的 panel.json（优先）与 panel.yaml（旧格式，打开时自动迁移）。 */
    data class PanelInfo(val name: String, val icon: String, val panelPath: String, val scriptDir: String)

    private val panelsFlow = kotlinx.coroutines.flow.MutableStateFlow<List<PanelInfo>>(emptyList())

    /** 面板列表（init 时扫一次，新建/导入后调 refreshPanels 刷新）。 */
    val panels: StateFlow<List<PanelInfo>> = panelsFlow

    init {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            panelsFlow.value = scanPanels()
        }
        refreshWebApps()
    }

    /** 扫描面板目录（P2 起 `<ws>/panels` 新根 + 旧根合并，桌面小组件同源）。 */
    private fun scanPanels(): List<PanelInfo> =
        com.pyassist.ui.panel.PanelDirs.scan(ctx).map { (name, icon, f) ->
            PanelInfo(name, icon, f.absolutePath, f.parentFile?.absolutePath ?: "")
        }

    /** 刷新面板列表（新建/导入后调用）。 */
    fun refreshPanels() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            panelsFlow.value = scanPanels()
            com.pyassist.trigger.manual.PanelListWidgetProvider.notifyDataChanged(ctx)
        }
    }

    // ─── WebApp 容器（面板新体系：React/htm 前端 + 双引擎逻辑层，与旧面板并存隔离） ───

    /** WebApp 列表项（appId=目录名；pinned=用户置顶，排前）。 */
    data class WebAppItem(val appId: String, val name: String, val icon: String, val pinned: Boolean = false)

    private val webappsFlow = kotlinx.coroutines.flow.MutableStateFlow<List<WebAppItem>>(emptyList())

    /** WebApp 容器列表（init 扫一次，新建/删除后调 refreshWebApps）；置顶项排前（同组内按名称）。 */
    val webapps: StateFlow<List<WebAppItem>> = webappsFlow

    private fun scanWebApps(): List<WebAppItem> {
        val pinned = com.pyassist.webapp.WebAppStore.pinnedSet(ctx)
        return com.pyassist.webapp.WebAppStore.scan(ctx)
            .map { WebAppItem(it.appId, it.name, it.icon, it.appId in pinned) }
            .sortedWith(compareByDescending<WebAppItem> { it.pinned }.thenBy { it.name })
    }

    /** 刷新 WebApp 列表（ON_RESUME 与增删后调用）；先同步容器脚本登记行（脚本页可见/可跑/可暴露）。 */
    fun refreshWebApps() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            webAppScriptSync.syncAll()
            webappsFlow.value = scanWebApps()
        }
    }

    /** 置顶/取消置顶（立即重扫生效）。 */
    fun toggleWebAppPin(appId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            com.pyassist.webapp.WebAppStore.setPinned(
                ctx, appId, appId !in com.pyassist.webapp.WebAppStore.pinnedSet(ctx))
            refreshWebApps()
        }
    }

    /** 重命名容器（展示名；appId 目录名不动），完成回调是否成功。 */
    fun renameWebApp(appId: String, newName: String, onComplete: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = com.pyassist.webapp.WebAppStore.rename(ctx, appId, newName)
            refreshWebApps()
            withContext(Dispatchers.Main) { onComplete(ok) }
        }
    }

    /** 新建 WebApp 容器（manifest + htm 模板入口 + hello.py 冒烟脚本），完成回调 appId。 */
    fun createWebApp(name: String, onComplete: (String) -> Unit) {
        if (name.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val appId = com.pyassist.webapp.WebAppStore.create(ctx, name)
            refreshWebApps()
            withContext(Dispatchers.Main) { onComplete(appId) }
        }
    }

    /** 删除 WebApp 容器（目录/状态/授权/快捷方式/定时触发器/脚本登记行级联清，无回收站——调用方先二次确认）。 */
    fun deleteWebApp(appId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // 级联：容器的 WEBAPP 触发器先取消排程再删行（防残留闹钟到点空跑/排异孤儿）
            val ep = dagger.hilt.android.EntryPointAccessors.fromApplication(
                ctx.applicationContext, com.pyassist.di.AppEntryPoint::class.java
            )
            val dao = ep.triggerDao()
            val list = dao.observeForWebapp("webapps/$appId/").first()
            list.forEach { com.pyassist.trigger.schedule.ScheduleCoordinator.cancel(ctx, it.id) }
            dao.deleteForWebapp("webapps/$appId/")
            // 级联：脚本库里的登记行逐行走 repo.delete（只摘登记不碰容器文件——
            // customPath 行 delete 跳过正文删除；容器文件由下面 WebAppStore.delete 整体清）
            repository.getByWebapp(appId).forEach { repository.delete(it.id) }
            webAppScriptSync.clearSuppressionsFor(appId)
            com.pyassist.webapp.WebAppStore.delete(ctx, appId)
            refreshWebApps()
        }
    }

    /** 导出容器 zip 到 /sdcard/Documents（回调提示文案；无「所有文件访问」权限时提示去授权）。 */
    fun exportWebApp(appId: String, onResult: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val f = com.pyassist.webapp.WebAppStore.exportZip(ctx, appId)
            val msg = if (f != null) "已导出到：${f.name}"
            else "导出失败：需要「所有文件访问」权限（设置 → 权限 → 备份相关）"
            withContext(Dispatchers.Main) { onResult(msg) }
        }
    }

    /** 从 zip 导入容器（回调提示文案；成功刷新列表）。 */
    fun importWebApp(uri: android.net.Uri, onResult: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val id = com.pyassist.webapp.WebAppStore.importZip(ctx, uri)
            if (id != null) refreshWebApps()
            val msg = if (id != null) "已导入应用：$id" else "导入失败：不是有效的 PyAssist 应用包"
            withContext(Dispatchers.Main) { onResult(msg) }
        }
    }

    /** 创建示例 WebApp「3D 天气」：assets/webapp_examples/weather3d 整树复制到 webapps/（幂等覆盖示例目录）。 */
    fun createExampleWebApp(onComplete: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = java.io.File(com.pyassist.webapp.WebAppStore.rootDir(ctx), "3D天气示例")
            copyAssetsRecursively("webapp_examples/weather3d", dir)
            refreshWebApps()
            withContext(Dispatchers.Main) { onComplete(dir.name) }
        }
    }

    /** assets 目录树递归复制（assets.list 对文件返回空数组，据此分叉）。 */
    private fun copyAssetsRecursively(src: String, dst: java.io.File) {
        val children = ctx.assets.list(src).orEmpty()
        if (children.isEmpty()) {
            dst.parentFile?.mkdirs()
            ctx.assets.open(src).use { input -> dst.outputStream().use { input.copyTo(it) } }
        } else {
            dst.mkdirs()
            children.forEach { copyAssetsRecursively("$src/$it", java.io.File(dst, it)) }
        }
    }

    /** 面板名消毒（目录名安全：去路径分隔符与相对路径片段）+ 重名目录去重（面板名(2)…）。 */
    private fun sanitizePanelName(name: String): String =
        name.trim().replace(Regex("""[/\\]"""), "_").replace("..", "_").ifBlank { "面板" }

    private fun uniquePanelDir(name: String): java.io.File {
        val base = sanitizePanelName(name)
        val root = com.pyassist.ui.panel.PanelDirs.root(ctx)
        var dir = java.io.File(root, base)
        var seq = 2
        while (dir.exists()) dir = java.io.File(root, "$base(${seq++})")
        return dir
    }

    /** 创建新面板（目录 + panel.json 空定义；同名自动加序号，不覆盖已有面板）。 */
    fun createPanel(name: String, icon: String, onComplete: (String, String) -> Unit) {
        if (name.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val dir = uniquePanelDir(name)
            dir.mkdirs()
            val panelFile = java.io.File(dir, "panel.json")
            // org.json 拼装，杜绝 name/icon 含引号/反斜杠时生成坏 JSON
            panelFile.writeText(
                org.json.JSONObject()
                    .put("name", dir.name).put("icon", icon)
                    .put("columns", 2).put("sections", org.json.JSONArray())
                    .toString()
            )
            onComplete(panelFile.absolutePath, dir.absolutePath)
            refreshPanels()
        }
    }

    /**
     * 一键创建示例智能家居面板（docs/面板2.0方案.md P1 验收项）：
     * 从 assets/panel_examples/smart_home 复制 panel.json（toggle/slider/segmented/scene/custom 卡型）
     * + 3 个演示脚本（pyassist.panel 状态回流演示）到 <工作区>/panels/智能家居示例/（P2 起新根）。
     */
    fun createExamplePanel(onComplete: (String, String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = java.io.File(com.pyassist.ui.panel.PanelDirs.root(ctx), "智能家居示例")
            dir.mkdirs()
            try {
                for (name in listOf("panel.json", "light.py", "speaker.py", "weather.py")) {
                    // 示例文件每次覆盖（演示资产，保证逻辑最新；用户自建面板不受影响）
                    ctx.assets.open("panel_examples/smart_home/$name").use { input ->
                        java.io.File(dir, name).outputStream().use { output -> input.copyTo(output) }
                    }
                }
            } catch (_: Exception) {
            }
            val panelFile = java.io.File(dir, "panel.json")
            onComplete(panelFile.absolutePath, dir.absolutePath)
            refreshPanels()
        }
    }

    /** 从选中脚本自动生成面板：卡片以 @uuid 引用脚本库（不复制副本，面板脚本始终留在脚本体系内）。 */
    fun createPanelFromScripts(
        selectedScripts: List<ScriptEntity>,
        panelName: String,
        panelIcon: String,
        onComplete: (String, String) -> Unit
    ) {
        if (selectedScripts.isEmpty() || panelName.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val panelDir = uniquePanelDir(panelName)
            panelDir.mkdirs()

            val cards = selectedScripts.map { s ->
                com.pyassist.ui.panel.ActionCard2(
                    id = "act_${s.uuid.take(8)}", label = s.name, icon = "bolt",
                    script = "@${s.uuid}"
                )
            }
            val spec = com.pyassist.ui.panel.PanelSpec2(
                name = panelDir.name, icon = panelIcon, columns = 2,
                sections = listOf(
                    com.pyassist.ui.panel.SectionSpec2(
                        "", cards + com.pyassist.ui.panel.OutputCard2(id = "out", label = "输出"))
                )
            )
            val panelFile = java.io.File(panelDir, "panel.json")
            com.pyassist.ui.panel.PanelStore.save(panelFile, spec)

            onComplete(panelFile.absolutePath, panelDir.absolutePath)
            refreshPanels()
        }
    }

    /**
     * 面板脚本入库：面板目录的本地 .py 注册进脚本库（文件夹=面板名），
     * panel.json 引用重写为 @uuid 后删除本地文件。幂等：无本地 .py 时为零操作。
     */
    fun importPanelScriptsToLibrary(panelPath: String, scriptDir: String, onDone: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val panelFile = com.pyassist.ui.panel.PanelStore.migrateIfLegacy(java.io.File(panelPath))
            if (panelFile == null) {
                onDone("面板定义解析失败")
                return@launch
            }
            val loadResult = com.pyassist.ui.panel.PanelStore.load(panelFile)
            val spec = loadResult.spec
            val dir = java.io.File(scriptDir)
            val files = dir.listFiles()?.filter { it.isFile && it.extension == "py" } ?: emptyList()
            if (files.isEmpty()) {
                onDone("没有需要入库的本地脚本")
                return@launch
            }
            val mapping = mutableMapOf<String, String>()
            for (f in files) {
                try {
                    val id = repository.createWithMeta(f.nameWithoutExtension, f.readText())
                    repository.setFolder(id, spec.name)
                    val uuid = repository.getById(id)?.uuid ?: continue
                    mapping[f.name] = "@$uuid"
                } catch (_: Exception) {
                }
            }
            if (mapping.isNotEmpty()) {
                // B9 防回归：全量重写必须带上坏卡原始定义（按分区名插回），否则解析失败的卡被这次保存抹掉
                val bad = mutableMapOf<String, MutableList<kotlinx.serialization.json.JsonObject>>()
                loadResult.sections.forEach { sec ->
                    sec.cards.forEach { c ->
                        if (c.error.isNotBlank() && c.raw != null) bad.getOrPut(sec.title) { mutableListOf() }.add(c.raw)
                    }
                }
                com.pyassist.ui.panel.PanelStore.save(
                    panelFile, com.pyassist.ui.panel.PanelScripts.rewriteRefs(spec, mapping), bad, loadResult.extraRoot)
                files.filter { it.name in mapping }.forEach { it.delete() }
            }
            refreshPanels()
            onDone("已入库 ${mapping.size} 个脚本到「${spec.name}」文件夹")
        }
    }

    /** 删除面板（panel.json + 目录下所有本地脚本 + panel_state 快照/数据层；已入库的库脚本不受影响）。 */
    fun deletePanel(panelPath: String, scriptDir: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = java.io.File(scriptDir)
            dir.deleteRecursively()
            // 面板 4.0 R1：状态/数据层快照（panel_state/{面板目录名}.json）随面板一并清理，不留孤儿文件
            // （路径修复：快照在 filesDir/panel_state，不是 scripts/panel_state——此前取错 parentFile 永不删除）
            runCatching {
                val snapshot = java.io.File(ctx.filesDir, "panel_state/${dir.name}.json")
                if (snapshot.exists()) snapshot.delete()
                val lock = java.io.File(ctx.filesDir, "panel_state/${dir.name}.json.lock")
                if (lock.exists()) lock.delete()
            }
            // 卡级桌面小组件解绑（绑定残留会让小组件永久显示「加载失败」）
            runCatching { com.pyassist.trigger.manual.PanelCardWidgetProvider.clearForPanel(ctx, panelPath) }
            // 删完必须刷新面板列表（面板页是 MutableStateFlow 手动扫描，不会自动感知文件删除）
            refreshPanels()
        }
    }

    /** 在面板目录下创建新脚本。 */
    fun createPanelScript(scriptDir: String, scriptName: String, onCreated: (String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val file = java.io.File(scriptDir, "$scriptName.py")
            file.writeText("\"\"\"$scriptName 脚本。\"\"\"\nfrom pyassist import panel\n\n# 在此编写脚本逻辑\npanel.set(\"status\", \"就绪\")\n")
            onCreated(file.name)
        }
    }

    /** 保存 panel.yaml 内容。 */
    fun savePanelYaml(panelPath: String, content: String) {
        viewModelScope.launch(Dispatchers.IO) {
            java.io.File(panelPath).writeText(content)
        }
    }

    /** 新建脚本；language 缺省 python，JS 选项卡传 javascript（模板与扩展名随之）。 */
    fun create(name: String, language: String = ScriptRepository.LANG_PYTHON) {
        if (name.isBlank()) return
        viewModelScope.launch {
            repository.create(
                name.trim(),
                content = if (language == ScriptRepository.LANG_JS) ScriptRepository.DEFAULT_JS_TEMPLATE
                else ScriptRepository.DEFAULT_TEMPLATE,
                language = language
            )
        }
    }

    fun rename(id: Long, newName: String) {
        if (newName.isBlank()) return
        viewModelScope.launch { repository.rename(id, newName.trim()) }
    }

    /** UR 层 P2：删除确认弹窗的反向引用清单（实时推导；空=无引用可放心删）。 */
    val deleteRefs = kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())

    /** 查某脚本的引用者（触发器/队列任务/插件登记），确认弹窗展示用。 */
    fun loadDeleteRefs(id: Long) {
        viewModelScope.launch {
            deleteRefs.value = resourceImpact.scriptRefs(id).map { "${it.label}——${it.detail}" }
        }
    }

    fun delete(id: Long) {
        viewModelScope.launch {
            // webapp 登记行：删行前压墓碑（防下次同步按容器文件复活）；repo.delete 对 customPath 行只摘登记不删容器正文
            repository.getById(id)?.let { webAppScriptSync.suppress(it) }
            repository.delete(id)
        }
    }

    /** 批量删除确认弹窗的汇总引用清单（「脚本名：引用者——影响」；空=所选脚本都没有被引用）。 */
    val batchDeleteRefs = kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())

    /** 汇总所选脚本的反向引用（先清空再查，避免弹窗闪现上一次的结果）。 */
    fun loadBatchDeleteRefs(targets: List<ScriptEntity>) {
        batchDeleteRefs.value = emptyList()
        viewModelScope.launch {
            batchDeleteRefs.value = targets.flatMap { s ->
                resourceImpact.scriptRefs(s.id).map { "${s.name}：${it.label}——${it.detail}" }
            }
        }
    }

    /**
     * 批量删除：逐个走与单删同一条路径（先压 webapp 墓碑再删行/文件/触发器），单个失败不影响其余；
     * onDone 回传成功删除的个数（主线程）。
     */
    fun deleteMany(ids: List<Long>, onDone: (deleted: Int, failed: Int) -> Unit = { _, _ -> }) {
        viewModelScope.launch {
            var ok = 0
            var failed = 0
            ids.forEach { id ->
                runCatching {
                    repository.getById(id)?.let { webAppScriptSync.suppress(it) }
                    repository.delete(id)
                }.onSuccess { ok++ }.onFailure { failed++ }
            }
            onDone(ok, failed)
        }
    }

    /** 批量移动到文件夹（空串=未分类）。 */
    fun setFolderMany(ids: List<Long>, folder: String) {
        viewModelScope.launch { ids.forEach { repository.setFolder(it, folder.trim()) } }
    }

    /** 运行中脚本的 logId（输出底部抽屉数据源；null=无展示中的运行）。 */
    val activeRunLogId = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)

    /** 直接从列表运行脚本（手动触发），onStarted 回传 logId（输出抽屉订阅用）。 */
    fun run(id: Long, onStarted: (Long) -> Unit = {}) {
        viewModelScope.launch {
            repository.incrementRunCount(id)
            val logId = triggerManager.fire(
                ctx,
                id,
                TriggerManager.TYPE_MANUAL_RUN,
                mapOf(TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_MANUAL_RUN)
            )
            onStarted(logId)
        }
    }

    /** 列表点运行：触发后弹出输出抽屉（免跳日志页）。 */
    fun runWithOutput(id: Long) = run(id) { logId -> activeRunLogId.value = logId }

    /** 移动脚本到文件夹（空串=未分类）。 */
    fun setFolder(id: Long, folder: String) {
        viewModelScope.launch { repository.setFolder(id, folder.trim()) }
    }

    /** 收藏开关（Step 46）：收藏夹列表小组件数据源。 */
    fun setStarred(id: Long, starred: Boolean) {
        viewModelScope.launch { repository.setStarred(id, starred) }
    }

    /** 小爱语音调用注册表（scriptId → 口令词，Step 36），徽章与弹窗初值用。 */
    val voiceIntents = com.pyassist.trigger.manual.VoiceIntentHelper.registrations(ctx)

    /** 开启/更新/关闭（phrase 空串=关闭）小爱语音调用，结果经 onResult 回调提示文案（主线程）。 */
    fun setVoiceIntent(id: Long, phrase: String, onResult: (String) -> Unit) {
        viewModelScope.launch {
            if (phrase.isBlank()) {
                com.pyassist.trigger.manual.VoiceIntentHelper.unregister(ctx, id)
                onResult("已关闭小爱语音调用")
            } else {
                com.pyassist.trigger.manual.VoiceIntentHelper.register(ctx, id, phrase.trim())
                onResult("已注册口令「${phrase.trim()}」，对小爱说「打开 PyAssist 的 ${phrase.trim()}」试试")
            }
        }
    }

    /** 设置/关闭脚本对外暴露（exposeName 空串=关闭），结果经 onResult 回调提示文案（主线程）。 */
    fun setExposure(id: Long, exposeName: String, onResult: (String) -> Unit) {
        viewModelScope.launch {
            val msg = when (repository.setExposure(id, exposeName.trim())) {
                com.pyassist.data.ExposureResult.OK ->
                    if (exposeName.isBlank()) "已关闭对外暴露" else "已暴露为：$exposeName"
                com.pyassist.data.ExposureResult.INVALID -> "别名只能用字母/数字/下划线/点/横线"
                com.pyassist.data.ExposureResult.CONFLICT -> "别名已被其他脚本占用，换一个"
            }
            onResult(msg)
        }
    }

    /** 文件夹重命名；newName 传空串 = 解散文件夹（脚本回到未分类）。 */
    fun renameFolder(oldName: String, newName: String) {
        viewModelScope.launch { repository.renameFolder(oldName, newName.trim()) }
    }

    /** 导入内置示例脚本，完成后通过 onResult 回调提示文案（主线程）。 */
    fun importExamples(onResult: (String) -> Unit) {
        viewModelScope.launch {
            val (imported, skipped) = repository.importExamples()
            val msg = when {
                skipped == 0 -> "已导入 $imported 个示例"
                imported == 0 -> "$skipped 个示例均已存在，未重复导入"
                else -> "已导入 $imported 个，$skipped 个已存在"
            }
            onResult(msg)
        }
    }

    /** 备份全部脚本到 /sdcard/Documents，完成后通过 onResult 回调提示文案（主线程）。 */
    fun exportBackup(onResult: (String) -> Unit) {
        viewModelScope.launch {
            val msg = when (val r = backupHelper.exportBackup()) {
                is ExportResult.Success -> "已备份到：${r.path}"
                ExportResult.NoPermission -> "未授权「所有文件访问」，请到设置页授权后再备份"
                is ExportResult.Error -> "备份失败：${r.msg}"
            }
            onResult(msg)
        }
    }

    /** 从备份 zip 恢复脚本（同名跳过），完成后通过 onResult 回调提示文案（主线程）。 */
    fun importBackup(uri: android.net.Uri, onResult: (String) -> Unit) {
        viewModelScope.launch {
            val msg = try {
                val (imported, skipped) = backupHelper.importBackup(uri)
                "导入 $imported 个，跳过 $skipped 个已存在"
            } catch (e: Exception) {
                "恢复失败：${e.message ?: e.javaClass.simpleName}"
            }
            onResult(msg)
        }
    }

    private companion object {
        const val KEY_SORT_MODE = "script_sort_mode"
    }
}

