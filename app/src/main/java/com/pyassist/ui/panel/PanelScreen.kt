package com.pyassist.ui.panel

import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Settings
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassIconButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.pyassist.ui.theme.LiquidTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.pyassist.di.AppEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

/** 网格条目：分节头或一张卡（携带定位 ref 供编辑/拖拽）。 */
private sealed class GridEntry {
    data class Header(val section: Int, val title: String, val icon: String = "") : GridEntry()
    data class Card(val section: Int, val card: Int, val spec: CardSpec2, val error: String, val raw: JsonObject?) : GridEntry()

    /** 解析失败的卡（坏卡本体可见，不再贴错到好卡头上；card 为 load 索引，仅供定位展示）。 */
    data class BadCard(val section: Int, val card: Int, val error: String, val raw: JsonObject?) : GridEntry()
}

/** 卡片在 sections 里的定位。 */
private data class FlatRef(val section: Int, val card: Int)

/**
 * 面板 2.0 渲染 + 低代码编辑（docs/面板2.0方案.md §三/§六）：
 * 磁贴网格渲染；+ 进编辑器（选脚本→推荐形态→表单）；长按卡片菜单（编辑/删除）；
 * 排列模式长按拖拽排序（跨节移动）；状态回流走 filesDir/panel_state/{面板id}.json 轮询。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun PanelScreen(
    panelPath: String,
    scriptDir: String,
    onBack: () -> Unit = {},
    /** link 原语的面板间导航（panelPath, scriptDir）；由 NavHost 注入，缺省 no-op。 */
    onOpenPanel: (String, String) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current

    var activeFile by remember { mutableStateOf<File?>(null) }
    var spec by remember { mutableStateOf<PanelSpec2?>(null) }
    // 卡片实例身份表（拖拽/重组期间 key 稳定，避免节点重建杀手势）；reload 时随旧实例一起作废
    val cardIds = remember { java.util.IdentityHashMap<CardSpec2, String>() }
    fun idOf(card: CardSpec2): String = cardIds.getOrPut(card) { "k${System.nanoTime()}" }
    var loadError by remember { mutableStateOf("") }
    // 首次加载的坏卡（含解析失败原因与原始 JSON）：网格直接遍历 load 结果渲染，坏卡可见不错位
    var loadSections by remember { mutableStateOf<List<SectionLoadResult>>(emptyList()) }
    // B9：解析失败的卡原始 JSON（分区 title → 原始定义列表），persist 时插回防静默抹掉
    var badCards by remember { mutableStateOf<Map<String, List<JsonObject>>>(emptyMap()) }
    // 模型不认识的根字段（前向兼容）：persist 原样写回
    var extraRoot by remember { mutableStateOf<Map<String, JsonElement>>(emptyMap()) }

    val stateValues = remember { mutableStateMapOf<String, String>() }
    val logLines = remember { mutableStateOf<List<String>>(emptyList()) }

    /** 乐观值确认超时：脚本应在此窗口内 panel.set 确认，否则回拨并标错。 */
    val OPTIMISTIC_TIMEOUT_MS = 10_000L

    var showJsonEditor by remember { mutableStateOf(false) }
    /** 待确认的卡片执行（confirm 文案非空时先弹窗；card 用于执行态定位）。 */
    data class PendingRun(val card: CardSpec2, val script: String, val extras: Map<String, String>, val confirm: String)

    var confirmReq by remember { mutableStateOf<PendingRun?>(null) }
    var editorOpen by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<Pair<FlatRef, CardSpec2>?>(null) }
    var menuRef by remember { mutableStateOf<FlatRef?>(null) }
    // 待确认删除的卡片（长按菜单「删除此卡」先弹二次确认，确认后才删卡落盘）
    var deleteCardTarget by remember { mutableStateOf<Pair<FlatRef, CardSpec2>?>(null) }
    var arrangeMode by remember { mutableStateOf(false) }
    // R0-B4：面板级设置（名称/图标/列数/分区管理——此前只能手改 JSON）
    var showPanelSettings by remember { mutableStateOf(false) }

    val stateDir = remember { File(context.filesDir, "panel_state").apply { mkdirs() } }
    val panelId = activeFile?.parentFile?.name ?: ""
    val scope = rememberCoroutineScope()
    // 库引用（@uuid）解析入口；remember 住避免每次组合重建 EntryPoint
    val scriptRepo = remember {
        EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java).scriptRepository()
    }

    fun reload(file: File) {
        try {
            val result = PanelStore.load(file)
            spec = result.spec
            loadSections = result.sections
            extraRoot = result.extraRoot
            cardIds.clear()
            val bad = mutableMapOf<String, MutableList<JsonObject>>()
            result.sections.forEach { sec ->
                sec.cards.forEach { c ->
                    if (c.error.isNotBlank() && c.raw != null) bad.getOrPut(sec.title) { mutableListOf() }.add(c.raw)
                }
            }
            badCards = bad
            loadError = ""
        } catch (e: Exception) {
            loadError = "面板定义解析失败：${e.message}"
            spec = null
        }
    }

    LaunchedEffect(panelPath) {
        // 深链/绑定存的绝对路径可能已随面板迁入 `<ws>/panels`：失踪按目录名兜底解析
        val f = PanelDirs.resolvePanelFile(context, panelPath)
        val resolved = withContext(Dispatchers.IO) { PanelStore.migrateIfLegacy(f) }
        if (resolved == null) {
            loadError = "旧面板 panel.yaml 解析失败，无法迁移"
            return@LaunchedEffect
        }
        activeFile = resolved
        reload(resolved)
    }

    // ─── 状态回流（R1 重构：FileObserver 事件驱动 + 60s 兜底对时，替代 300ms 轮询+主线程 IO） ───

    /** 乐观值追踪：stateKey → (期望值, 写入前的旧值, 截止时刻)。点按翻转只写内存不落盘，
     *  脚本 panel.set 写文件被 FileObserver 捕获后核对：命中=确认；超时未写=回拨+标错（假状态消灭）。 */
    val optimistic = remember { mutableStateMapOf<String, Triple<String, String?, Long>>() }

    /** 卡片执行态：key → RUNNING/SUCCESS/ERROR（SUCCESS 1.2s 后自动清）。R0-B9：按键粒度订阅，
     *  单卡状态流转只重组读到该 key 的卡，不再整 Map 触发全网格重组。 */
    val cardExecStates = remember { mutableStateMapOf<String, String>() }

    LaunchedEffect(panelId) {
        if (panelId.isBlank()) return@LaunchedEffect
        val stateFile = File(stateDir, "${panelId}.json")
        var lastMod = 0L
        var lastFileMap: Map<String, String>? = null  // 最近一次读到的文件值；null=文件不存在
        var fileKeys = emptySet<String>()             // 上次从文件合并进来的键（B14 残留清理用）

        // B4 修复：乐观超时标错要按状态键找到卡片实例 exec 键——叠加层以 idOf(card) 读取，键不一致角标永远不显示
        fun markStateError(stateKey: String) {
            val hit = spec?.sections?.asSequence()?.flatMap { it.cards }
                ?.firstOrNull { PanelState.ownsKey(it, stateKey) }
            if (hit != null) {
                cardExecStates[idOf(hit)] = "ERROR"
            } else {
                // 找不到持卡卡片（状态键悬空）：写死条目永不显示也永不清理，只落日志
                android.util.Log.w("PanelState", "乐观回拨无持卡卡片: $stateKey")
            }
        }

        /** 乐观对账（主线程；fileMap=null 表示状态文件不存在）：命中确认 / 超时回拨+标错。
         *  B3 修复：与文件读取解耦，每秒都会跑——10s 回拨不再依赖文件变更事件。
         *  确认匹配：精确相等或布尔词等价（脚本写 Python True → "True" 也认，见 PanelState.sameBool）。 */
        fun reconcileOptimistic(fileMap: Map<String, String>?) {
            val now = System.currentTimeMillis()
            val it = optimistic.entries.iterator()
            while (it.hasNext()) {
                val (k, triple) = it.next()
                val (expect, oldValue, deadline) = triple
                when {
                    fileMap != null && (fileMap[k] == expect || PanelState.sameBool(fileMap[k], expect)) -> it.remove()  // 脚本已确认
                    now > deadline -> {
                        it.remove()
                        val fv = fileMap?.get(k)
                        if (fv == null || fv == oldValue) {
                            // 脚本根本没写（失败/哑巴脚本）→ 回拨内存值 + 标错
                            stateValues[k] = oldValue ?: ""
                            markStateError(k)
                        } else {
                            stateValues[k] = fv  // 脚本写了别的值 → 以文件为准
                        }
                    }
                }
            }
        }

        suspend fun readIfChanged() {
            withContext(Dispatchers.IO) {
                try {
                    if (!stateFile.exists()) {
                        lastFileMap = null
                        withContext(Dispatchers.Main) {
                            reconcileOptimistic(null)
                            // 状态文件被删（面板重置等）：清掉此前从文件合并进来的键，内存不留残留旧值
                            fileKeys.forEach { if (!optimistic.containsKey(it)) stateValues.remove(it) }
                            fileKeys = emptySet()
                            logLines.value = emptyList()
                        }
                        return@withContext
                    }
                    val mod = stateFile.lastModified()
                    if (mod == lastMod) {
                        // 文件没变也要对账（B3：脚本没写文件时回拨不被跳过）
                        withContext(Dispatchers.Main) { reconcileOptimistic(lastFileMap) }
                        return@withContext
                    }
                    lastMod = mod
                    val obj = org.json.JSONObject(stateFile.readText())
                    val values = obj.optJSONObject("values") ?: org.json.JSONObject()
                    val map = mutableMapOf<String, String>()
                    for (k in values.keys()) map[k] = values.optString(k)
                    // 数据层并轨：data_append 的列表键以 JSON 数组字符串并入状态图（list 原语的渲染出口）；
                    // values 同名键优先（两通道键空间独立，冲突时卡面状态通道说了算）
                    val data = obj.optJSONObject("data")
                    if (data != null) {
                        for (k in data.keys()) {
                            if (k !in map) {
                                val arr = data.optJSONArray(k)
                                if (arr != null) map[k] = arr.toString()
                            }
                        }
                    }
                    val log = obj.optJSONArray("log")
                    val logs = if (log == null) emptyList() else (0 until log.length()).map { log.optString(it) }
                    withContext(Dispatchers.Main) {
                        reconcileOptimistic(map)
                        // B2 修复：仍在乐观窗口内的键不被文件旧值覆盖（防开关闪烁/假回拨）
                        map.forEach { (k, v) -> if (!optimistic.containsKey(k)) stateValues[k] = v }
                        // B14：文件里移除的键同步从内存清掉（乐观窗口内的键除外）
                        (fileKeys - map.keys).forEach { if (!optimistic.containsKey(it)) stateValues.remove(it) }
                        fileKeys = map.keys
                        lastFileMap = map
                        logLines.value = logs
                        // R4：状态变化同步刷新绑定本面板的卡级桌面小组件
                        if (panelId.isNotBlank()) {
                            com.pyassist.trigger.manual.PanelCardWidgetProvider.refreshForPanel(context, panelId)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        val observer = object : android.os.FileObserver(
            stateDir,
            android.os.FileObserver.CREATE or android.os.FileObserver.MODIFY or android.os.FileObserver.MOVED_TO
        ) {
            override fun onEvent(event: Int, path: String?) {
                if (path == stateFile.name) launch { readIfChanged() }
            }
        }
        observer.startWatching()
        try {
            readIfChanged()  // 进面板先读一次
            var tick = 0
            while (true) {
                // B3 修复：每秒对账一次（纯内存操作，不读盘），10s 回拨名实相符；
                // 每 60  tick 兜底对时一次（FileObserver 漏事件保险）
                delay(1_000)
                withContext(Dispatchers.Main) { reconcileOptimistic(lastFileMap) }
                if (++tick >= 60) {
                    tick = 0
                    readIfChanged()
                }
            }
        } finally {
            observer.stopWatching()
        }
    }

    /** 乐观状态写：只更新内存（不落盘），等脚本 panel.set 经 FileObserver 确认；超时未确认自动回拨。 */
    fun setState(key: String, value: String) {
        if (key.isBlank()) return
        optimistic[key] = Triple(value, stateValues[key], System.currentTimeMillis() + OPTIMISTIC_TIMEOUT_MS)
        stateValues[key] = value
    }

    /** 远程/HTTP 数据源状态合并回本机 panel_state 文件。
     *  R1：跨进程文件锁（.lock 旁车，与 Python panel.py 同一把 fcntl 记录锁）+ 锁内读-合并-原子写
     *  ——与脚本快照写入并发不再互相覆盖（B7 跨进程根治）。
     *  B5：抢锁失败短暂重试 3 次（此前直接放弃，远程/HTTP 状态静默丢失）；仍不长时间阻塞调用方。 */
    fun writeStateFileSync(values: Map<String, String>) {
        if (panelId.isBlank() || values.isEmpty()) return
        val stateFile = File(stateDir, "${panelId}.json")
        val lockFile = File(stateDir, "${panelId}.json.lock")
        try {
            java.io.RandomAccessFile(lockFile, "rw").use { raf ->
                var lock: java.nio.channels.FileLock? = null
                for (attempt in 1..3) {
                    lock = try { raf.channel.tryLock() } catch (_: Exception) { null }
                    if (lock != null) break
                    try { Thread.sleep(50) } catch (_: InterruptedException) { return }
                }
                if (lock == null) return  // Python 侧持续占锁：放弃本次，绝不带锁阻塞调用方
                try {
                    val obj = if (stateFile.exists()) org.json.JSONObject(stateFile.readText()) else org.json.JSONObject()
                    val v = obj.optJSONObject("values") ?: org.json.JSONObject()
                    values.forEach { (k, value) -> v.put(k, value) }
                    obj.put("values", v)
                    val tmp = File(stateDir, "${panelId}.json.tmp")
                    tmp.writeText(obj.toString())
                    tmp.renameTo(stateFile)
                } finally {
                    lock.release()
                }
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 跨端执行（卡片 device 非空）：RemoteApi.call 同步等对端结果（wait 模式），
     * 响应 output/result_text 末行 {"panel":{...}} 合并回本机状态文件（与本机兜底哲学同款）。
     */
    fun runRemoteScript(card: CardSpec2, script: String, extras: Map<String, String>, displayName: String) {
        val execKey = idOf(card)
        cardExecStates[execKey] = "RUNNING"
        scope.launch(Dispatchers.IO) {
            val resp = com.pyassist.api.RemoteApi(context)
                .call(card.device, script, org.json.JSONObject(extras).toString(), wait = true, timeoutSec = 30)
            var ok = false
            try {
                val obj = org.json.JSONObject(resp)
                ok = obj.optBoolean("ok") && obj.optString("status") == "SUCCESS"
                // 状态合并：对端脚本在输出末行（或 _result.txt）写 {"panel":{...}} 即回流本机卡面
                val out = obj.optString("output") + "\n" + obj.optString("result_text")
                val panelLine = out.lines().lastOrNull { it.trim().startsWith("{\"panel\"") }
                if (panelLine != null) {
                    val pv = org.json.JSONObject(panelLine.trim()).optJSONObject("panel")
                    val map = mutableMapOf<String, String>()
                    pv?.keys()?.forEach { k -> map[k] = pv.optString(k) }
                    if (map.isNotEmpty()) writeStateFileSync(map)
                }
            } catch (_: Exception) {
            }
            withContext(Dispatchers.Main) {
                cardExecStates[execKey] = if (ok) "SUCCESS" else "ERROR"
                if (ok) {
                    scope.launch {
                        kotlinx.coroutines.delay(1200)
                        cardExecStates.remove(execKey)
                    }
                } else {
                    Toast.makeText(context, "远程执行失败：$displayName@${card.device}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun runScript(card: CardSpec2, script: String, extras: Map<String, String>, confirm: String) {
        if (script.isBlank()) {
            Toast.makeText(context, "该卡片未绑定脚本", Toast.LENGTH_SHORT).show()
            return
        }
        val execKey = idOf(card)
        // 跨端分叉：device 非空 → 远程执行（script=对端暴露别名，不查本地文件）
        if (card.device.isNotBlank()) {
            val doRemote = { runRemoteScript(card, script, extras, card.label.ifBlank { script }) }
            if (confirm.isNotBlank()) confirmReq = PendingRun(card, script, extras, confirm) else doRemote()
            return
        }
        // 库引用（@uuid）要查 Room 解析，统一走协程；状态写回（confirmReq）发生在主线程
        scope.launch {
            val resolved = withContext(Dispatchers.IO) { PanelScripts.resolve(scriptRepo, scriptDir, script) }
            if (!resolved.file.exists()) {
                Toast.makeText(context, "脚本不存在: $script", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val doRun = {
                // 库脚本：记运行次数 + 携带显示名/数字 id（日志页关联到真实脚本）
                if (resolved.entityId > 0) {
                    scope.launch(Dispatchers.IO) { scriptRepo.incrementRunCount(resolved.entityId) }
                }
                val all = extras.toMutableMap()
                all["__panel_id"] = panelId
                all["__panel_state_dir"] = stateDir.absolutePath
                if (resolved.entityName.isNotBlank()) all["__display_name"] = resolved.entityName
                if (resolved.entityId > 0) all["__script_id"] = resolved.entityId.toString()
                // 执行态跟踪：RUNNING → 终态（SUCCESS 亮 1.2s 后回落 / ERROR 留角标待查看）
                cardExecStates[execKey] = "RUNNING"
                scope.launch(Dispatchers.IO) {
                    try {
                        val ep = EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
                        val bus = ep.executionBus()
                        val scriptName = all.remove("__display_name")
                            ?: resolved.file.nameWithoutExtension
                        val scriptId = all.remove("__script_id")?.toLongOrNull() ?: 0L
                        val logId = bus.startExecutionWithPath(
                            scriptId = scriptId, customScriptPath = resolved.file.absolutePath,
                            displayName = scriptName, triggerType = "panel", extras = all
                        )
                        // B6：本机执行补 stdout 兜底——脚本没调 panel.set 时，取输出末行 {"panel":{...}} 合并
                        // （此前只在远程路径做了，方案 §五.2 承诺的零声明兜底本机缺失）
                        val outLines = java.util.Collections.synchronizedList(mutableListOf<String>())
                        val outJob = launch {
                            bus.outputEvents.collect { if (it.logId == logId) outLines.add(it.text) }
                        }
                        val st = withTimeoutOrNull(130_000) { bus.statusEvents.first { it.logId == logId }.status }
                        outJob.cancel()
                        outLines.lastOrNull { it.trim().startsWith("{\"panel\"") }?.let { panelLine ->
                            try {
                                val pv = org.json.JSONObject(panelLine.trim()).optJSONObject("panel")
                                val map = mutableMapOf<String, String>()
                                pv?.keys()?.forEach { k -> map[k] = pv.optString(k) }
                                if (map.isNotEmpty()) writeStateFileSync(map)
                            } catch (_: Exception) {
                            }
                        }
                        withContext(Dispatchers.Main) {
                            val ok = st == "SUCCESS"
                            cardExecStates[execKey] = if (ok) "SUCCESS" else "ERROR"
                            if (ok) {
                                scope.launch {
                                    delay(1200)
                                    cardExecStates.remove(execKey)
                                }
                            } else {
                                // 失败给明确反馈（角标 + 提示），卡面不再静默
                                Toast.makeText(
                                    context,
                                    "执行${if (st == null) "超时" else "失败"}：${scriptName}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    } catch (t: Throwable) {
                        // 发车/IPC 中途异常必须收尾，否则卡片永久转圈
                        withContext(Dispatchers.Main) {
                            cardExecStates[execKey] = "ERROR"
                            Toast.makeText(context, "执行异常：${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            if (confirm.isNotBlank()) confirmReq = PendingRun(card, script, extras, confirm) else doRun()
        }
    }

    // 场景序列执行状态：运行中卡的稳定 key + 步数进度
    var sceneRunningKey by remember { mutableStateOf<String?>(null) }
    val sceneProgress = remember { mutableStateMapOf<String, Pair<Int, Int>>() }  // R0-B9：按键粒度
    var sceneConfirm by remember { mutableStateOf<SceneCard2?>(null) }

    fun runScene(card: SceneCard2, confirmed: Boolean = false) {
        if (card.steps.isEmpty()) {
            Toast.makeText(context, "场景没有步骤", Toast.LENGTH_SHORT).show()
            return
        }
        if (card.confirm.isNotBlank() && !confirmed) {
            sceneConfirm = card
            return
        }
        val key = idOf(card)
        if (sceneRunningKey == key) {
            Toast.makeText(context, "该场景正在执行", Toast.LENGTH_SHORT).show()
            return
        }
        sceneRunningKey = key
        scope.launch(Dispatchers.IO) {
            val ep = EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
            val bus = ep.executionBus()
            // 并行分支多协程并发 add，必须线程安全容器
            val fails = java.util.Collections.synchronizedList(mutableListOf<String>())

            /** 执行单步：解析 → 发车 → 等终态（120s 上限）；返回 null=条件跳过，否则终态字符串。 */
            suspend fun execStep(i: Int, step: SceneStep2): String? {
                if (step.cond.isNotBlank() && !PanelExpr.visible(step.cond, stateValues)) return null
                val resolved = PanelScripts.resolve(scriptRepo, scriptDir, step.script)
                if (!resolved.file.exists()) return "脚本不存在"
                if (resolved.entityId > 0) scriptRepo.incrementRunCount(resolved.entityId)
                val logId = bus.startExecutionWithPath(
                    scriptId = resolved.entityId, customScriptPath = resolved.file.absolutePath,
                    displayName = step.label.ifBlank { resolved.entityName.ifBlank { step.script } },
                    triggerType = "panel",
                    extras = step.fixed + mapOf(
                        "trigger" to "panel",
                        "__panel_id" to panelId,
                        "__panel_state_dir" to stateDir.absolutePath
                    )
                )
                return withTimeoutOrNull(120_000) { bus.statusEvents.first { it.logId == logId }.status } ?: "超时"
            }

            try {
                if (card.mode == "parallel") {
                    // R2 并行：条件不过的步骤直接跳过，其余全部并发发车，等全部终态（进度=完成数/总数）
                    val total = card.steps.size
                    val done = java.util.concurrent.atomic.AtomicInteger(0)
                    card.steps.mapIndexed { i, step ->
                        launch {
                            val st = execStep(i, step)
                            val d = done.incrementAndGet()
                            sceneProgress[key] = d to total
                            if (st != "SUCCESS" && st != null) fails.add("${i + 1}.${step.label.ifBlank { step.script }}: $st")
                        }
                    }.joinAll()
                } else {
                    // R2 串行：条件跳过 + abortOnFail 中止（默认保持「失败继续」）
                    for ((i, step) in card.steps.withIndex()) {
                        sceneProgress[key] = i + 1 to card.steps.size
                        val st = execStep(i, step)
                        if (st == null) continue  // 条件不满足，跳过
                        if (st != "SUCCESS") {
                            fails.add("${i + 1}.${step.label.ifBlank { step.script }}: $st")
                            if (step.abortOnFail) break
                        }
                    }
                }
            } finally {
                // 中途异常（Room/文件/IPC）也必须复位，否则场景卡永久「执行中」
                sceneProgress.remove(key)
                sceneRunningKey = null
            }
            val msg = if (fails.isEmpty()) "场景执行完成（${card.steps.size} 步）" else "场景中断：${fails.first()}"
            withContext(Dispatchers.Main) {
                Toast.makeText(context, msg, if (fails.isEmpty()) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
            }
        }
    }

    val act = CardActions(
        run = ::runScript,
        setState = ::setState,
        hint = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() },
        runScene = { card -> runScene(card) },
        // link 原语：面板互为兄弟目录（同挂 scripts 根下），按目录名解析目标 panel.json
        openPanel = { name ->
            val dir = activeFile?.parentFile?.parentFile?.let { File(it, name) }
            val pj = dir?.let { File(it, "panel.json") }
            if (pj != null && pj.exists()) onOpenPanel(pj.absolutePath, dir!!.absolutePath)
            else Toast.makeText(context, "面板不存在: $name", Toast.LENGTH_SHORT).show()
        }
    )

    // ─── 面板 4.0 R1：数据源运行时（script 轮询 / http 拉取 → 统一写状态仓，卡面对来源透明） ───

    /** 静默跑一个脚本源（复用执行总线；不 Toast 不执行态角标——轮询失败只落日志防刷屏）。 */
    fun runSourceScript(src: PanelSource3) {
        scope.launch(Dispatchers.IO) {
            try {
                val resolved = PanelScripts.resolve(scriptRepo, scriptDir, src.script)
                if (!resolved.file.exists()) {
                    android.util.Log.w("PanelSource", "脚本源不存在: ${src.script}")
                    return@launch
                }
                if (resolved.entityId > 0) scriptRepo.incrementRunCount(resolved.entityId)
                val extras = mapOf(
                    "trigger" to "panel_source",
                    "__panel_id" to panelId,
                    "__panel_state_dir" to stateDir.absolutePath
                )
                val ep = EntryPointAccessors.fromApplication(context.applicationContext, AppEntryPoint::class.java)
                val logId = ep.executionBus().startExecutionWithPath(
                    scriptId = resolved.entityId, customScriptPath = resolved.file.absolutePath,
                    displayName = resolved.entityName.ifBlank { src.id }, triggerType = "panel_source",
                    extras = extras + if (resolved.entityName.isNotBlank()) mapOf("__display_name" to resolved.entityName) else emptyMap()
                )
                val st = withTimeoutOrNull(120_000) { ep.executionBus().statusEvents.first { it.logId == logId }.status }
                if (st != "SUCCESS") android.util.Log.w("PanelSource", "脚本源 ${src.id} 执行：$st")
            } catch (t: Throwable) {
                android.util.Log.w("PanelSource", "脚本源异常", t)
            }
        }
    }

    /** HTTP 源：GET url → JSON 按 keys（状态键→点路径）取值 → 合并写状态文件（FileObserver 联动卡面）。 */
    fun runSourceHttp(src: PanelSource3) {
        scope.launch(Dispatchers.IO) {
            try {
                val conn = (java.net.URL(src.url).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                    src.headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                // 响应上限 1MB：异常端点不得拖爆内存
                val body = conn.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(8192)
                    val sb = StringBuilder()
                    var total = 0
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 1024 * 1024) throw java.io.IOException("HTTP 源响应超过 1MB")
                        sb.append(buf, 0, n)
                    }
                    sb.toString()
                }
                conn.disconnect()
                val root = org.json.JSONObject(body)
                val mapped = mutableMapOf<String, String>()
                src.keys.forEach { (stateKey, path) ->
                    jsonDotPath(root, path)?.let { mapped[stateKey] = it }
                }
                if (mapped.isNotEmpty()) withContext(Dispatchers.IO) { writeStateFileSync(mapped) }
            } catch (t: Throwable) {
                android.util.Log.w("PanelSource", "HTTP 源 ${src.id} 拉取失败: ${t.message}")
            }
        }
    }

    /** DataSpace 源（A+B Phase 1）：只读查询 files/dataspace.db → 行对象 JSON 数组（旧→新）写状态键。
     *  与 Python 侧 pyext/dspace.py 共享同一 SQLite 文件（default journal，OPEN_READWRITE 避 WAL shm 问题）。 */
    fun runSourceDataspace(src: PanelSource3) {
        scope.launch(Dispatchers.IO) {
            try {
                val dbFile = java.io.File(context.filesDir, "dataspace.db")
                if (!dbFile.exists()) {
                    android.util.Log.w("PanelSource", "数据空间库不存在（脚本尚未 append 过）: ${src.space}")
                    return@launch
                }
                val db = android.database.sqlite.SQLiteDatabase.openDatabase(
                    dbFile.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
                )
                val rows = org.json.JSONArray()
                try {
                    val args = mutableListOf(src.space)
                    var sql = "SELECT ts, data FROM entries WHERE space = ?"
                    if (src.sinceSecs > 0) {
                        sql += " AND ts >= ?"
                        args.add((System.currentTimeMillis() - src.sinceSecs * 1000).toString())
                    }
                    sql += " ORDER BY ts ASC LIMIT 500"
                    db.rawQuery(sql, args.toTypedArray()).use { c ->
                        while (c.moveToNext()) {
                            val obj = try { org.json.JSONObject(c.getString(1)) } catch (_: Exception) { null } ?: continue
                            obj.put("ts", c.getLong(0))
                            rows.put(obj)
                        }
                    }
                } finally {
                    db.close()
                }
                if (rows.length() > 0) {
                    withContext(Dispatchers.IO) { writeStateFileSync(mapOf(src.effectiveKey to rows.toString())) }
                }
            } catch (t: Throwable) {
                android.util.Log.w("PanelSource", "数据空间源 ${src.id} 查询失败: ${t.message}")
            }
        }
    }

    // 数据源调度：面板打开立即各执行一次；every>0 的源按秒轮询（key 用内容签名，拖拽/保存引起的 spec 拷贝不重启循环）
    LaunchedEffect(spec?.sources?.hashCode()) {
        val sources = spec?.sources ?: return@LaunchedEffect
        sources.forEach { src ->
            launch {
                fun once() = when (src.type) {
                    "http" -> runSourceHttp(src)
                    "dataspace" -> runSourceDataspace(src)
                    else -> runSourceScript(src)
                }
                once()
                while (src.every > 0) {
                    kotlinx.coroutines.delay(src.every * 1000L)
                    once()
                }
            }
        }
    }

    /** 自写保护：本机 persist 落盘后的 lastModified，panel.json 监听跳过自己触发的变更（防重放动画）。 */
    var selfSavedMod by remember { mutableStateOf(0L) }
    // 主宫格态提升：顶栏 scroll edge 进度源
    val panelGridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()

    fun persist() {
        val s = spec ?: return
        val f = activeFile ?: return
        try {
            PanelStore.save(f, s, badCards, extraRoot)
            selfSavedMod = f.lastModified()
        } catch (e: Exception) {
            Toast.makeText(context, "保存失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // R0-B8：panel.json 变更监听——WebIDE/AI/外部改动 500ms 防抖后自动重载（此前必须重进面板页才生效）
    LaunchedEffect(activeFile) {
        val f = activeFile ?: return@LaunchedEffect
        var lastMod = f.lastModified()
        val observer = object : android.os.FileObserver(
            f.parentFile!!,
            android.os.FileObserver.MODIFY or android.os.FileObserver.MOVED_TO or android.os.FileObserver.CREATE
        ) {
            override fun onEvent(event: Int, path: String?) {
                if (path == f.name) launch {
                    kotlinx.coroutines.delay(500)  // 防抖：tmp+rename/连续保存合并为一次
                    withContext(Dispatchers.Main) {
                        val m = f.lastModified()
                        if (m != lastMod && m != selfSavedMod) {
                            lastMod = m
                            reload(f)
                        } else if (m != lastMod) {
                            lastMod = m  // 自写变更只推进水位，不重载
                        }
                    }
                }
            }
        }
        observer.startWatching()
        try {
            while (true) delay(60_000)  // 事件驱动，挂起保活
        } finally {
            observer.stopWatching()
        }
    }

    // 排列模式拖拽状态（稳定 key 基：key 用卡片实例身份，交换/重组不变化，手势不中断）
    var dragKey by remember { mutableStateOf<String?>(null) }
    var dragStartCenter by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) } // 拖起瞬间中心（未平移）
    var dragDelta by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }       // 手指累计位移（交换不清零）
    val itemBounds = remember { mutableStateMapOf<String, List<Float>>() } // 稳定key → [left,top,right,bottom]（外层测量，不含平移）

    fun locate(key: String): FlatRef? {
        val s = spec ?: return null
        s.sections.forEachIndexed { si, sec ->
            sec.cards.forEachIndexed { ci, c -> if (idOf(c) == key) return FlatRef(si, ci)
            }
        }
        return null
    }

    /** 最近槽位模型：把拖拽卡插到目标卡前/后（after 决定）。 */
    fun moveCardNear(fromKey: String, toKey: String, after: Boolean) {
        val s = spec ?: return
        val srcR = locate(fromKey) ?: return
        val dstR = locate(toKey) ?: return
        if (srcR == dstR) return
        val card = s.sections[srcR.section].cards[srcR.card]
        val newSections = s.sections.toMutableList()
        val srcCards = newSections[srcR.section].cards.toMutableList()
        srcCards.removeAt(srcR.card)
        newSections[srcR.section] = newSections[srcR.section].copy(cards = srcCards)
        // 移除后目标的新序号（同节且源在目标前，目标前移一位）
        val t = if (srcR.section == dstR.section && srcR.card < dstR.card) dstR.card - 1 else dstR.card
        val dstCards = newSections[dstR.section].cards.toMutableList()
        val insertAt = (t + if (after) 1 else 0).coerceIn(0, dstCards.size)
        dstCards.add(insertAt, card)
        newSections[dstR.section] = newSections[dstR.section].copy(cards = dstCards)
        spec = s.copy(sections = newSections)
    }

    /** 拖到节头 = 放到该节开头（空节唯一入口）。 */
    fun moveCardToSection(fromKey: String, sectionIdx: Int) {
        val s = spec ?: return
        val srcR = locate(fromKey) ?: return
        if (srcR.section == sectionIdx && srcR.card == 0) return
        val card = s.sections[srcR.section].cards[srcR.card]
        val newSections = s.sections.toMutableList()
        val srcCards = newSections[srcR.section].cards.toMutableList()
        srcCards.removeAt(srcR.card)
        newSections[srcR.section] = newSections[srcR.section].copy(cards = srcCards)
        val dstCards = newSections[sectionIdx].cards.toMutableList()
        dstCards.add(0, card)
        newSections[sectionIdx] = newSections[sectionIdx].copy(cards = dstCards)
        spec = s.copy(sections = newSections)
    }

    Scaffold(
        topBar = {
            LiquidTopBar(
                title = spec?.name ?: "面板",
                onBack = onBack,
                subtitle = spec?.let { s ->
                    "${s.sections.sumOf { it.cards.size }} 张卡片 · ${s.sections.size} 个分区"
                },
                scrollProgress = com.pyassist.ui.theme.topBarScrollProgress(panelGridState),
                actions = {
                    GlassIconButton(onClick = { showPanelSettings = true }) {
                        Icon(
                            Icons.Filled.Settings,
                            contentDescription = "面板设置",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    GlassIconButton(onClick = { arrangeMode = !arrangeMode }) {
                        Icon(
                            androidx.compose.ui.res.painterResource(com.pyassist.R.drawable.ic_pan_sliders),
                            contentDescription = if (arrangeMode) "完成排列" else "排列",
                            tint = if (arrangeMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    GlassIconButton(onClick = { editTarget = null; editorOpen = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "添加卡片",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    }
                    GlassIconButton(onClick = { showJsonEditor = true }) {
                        Icon(
                            Icons.Filled.Edit,
                            contentDescription = "编辑面板 JSON",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            )
        }
    ) { padding ->
        when {
            loadError.isNotBlank() -> Column(
                Modifier.fillMaxSize().padding(padding).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                IconBadge("bell", size = 56.dp, tint = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(14.dp))
                Text(loadError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                Text("可点右上角编辑按钮查看或修正定义 JSON",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            spec == null -> Column(
                Modifier.fillMaxSize().padding(padding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                IconBadge("phone", size = 64.dp, active = true)
                Spacer(Modifier.height(14.dp))
                Text(
                    "正在加载面板…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // R1：空面板引导（原来白屏零提示，新用户不知道点哪）
            spec!!.sections.sumOf { it.cards.size } == 0 -> Column(
                Modifier.fillMaxSize().padding(padding).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                IconBadge("grid", size = 64.dp)
                Spacer(Modifier.height(14.dp))
                Text("这个面板还没有卡片", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    "从脚本库选脚本添加卡片；也可以去脚本列表导入示例面板，或在 AI 页让伊迪丝帮你搭",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                Spacer(Modifier.height(18.dp))
                androidx.compose.material3.Button(onClick = { editTarget = null; editorOpen = true }) {
                    Text("＋ 添加第一张卡片")
                }
            }
            else -> {
                val s = spec!!
                val flat = mutableListOf<GridEntry>()
                // 网格遍历 load 结果（含坏卡）：坏卡本体可见（ErrorCardView），错误不再错位贴到好卡头上。
                // 好卡的 ci 用 spec 索引（编辑/删除菜单按 spec.sections 寻址），与坏卡序号解耦。
                loadSections.forEachIndexed { si, sec ->
                    // 匿名分区在排列模式也给占位节头（空节拖卡入口，否则永远拖不进去）
                    if (sec.title.isNotBlank() || arrangeMode)
                        flat.add(GridEntry.Header(si, sec.title.ifBlank { "未命名分区" }, s.icon))
                    var specCi = 0
                    sec.cards.forEachIndexed { ci, c ->
                        val card = c.card
                        when {
                            card == null -> flat.add(GridEntry.BadCard(si, ci, c.error, c.raw))
                            // R1：组合卡显隐表达式——false 的卡不进网格（不占槽位、无空壳）
                            card is CompositeCard2 && !PanelExpr.visible(card.visible, stateValues) -> specCi++
                            else -> flat.add(GridEntry.Card(si, specCi, card, c.error, c.raw)).also { specCi++ }
                        }
                    }
                }

                LazyVerticalGrid(
                    // R3：宽度自适应（手机竖屏 2 列、横屏/平板 3-4 列）；panel.json 显式 columns>0 时尊重面板配置
                    state = panelGridState,
                    columns = if (s.columns > 0) GridCells.Fixed(s.columns.coerceIn(1, 3))
                              else GridCells.Adaptive(170.dp),
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentPadding = PaddingValues(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    itemsIndexed(
                        flat,
                        key = { _, entry ->
                            when (entry) {
                                is GridEntry.Header -> "h_${entry.section}"
                                is GridEntry.Card -> idOf(entry.spec)
                                is GridEntry.BadCard -> "bad_${entry.section}_${entry.card}"
                            }
                        },
                        span = { _, entry ->
                            when {
                                entry is GridEntry.Header -> GridItemSpan(maxLineSpan)
                                entry is GridEntry.BadCard -> GridItemSpan(maxLineSpan)
                                entry is GridEntry.Card && entry.spec is OutputCard2 -> GridItemSpan(maxLineSpan)
                                // 网页卡通栏（WebView 半栏宽度过窄不可用）
                                entry is GridEntry.Card && entry.spec is WebCard2 -> GridItemSpan(maxLineSpan)
                                entry is GridEntry.Card && entry.spec is CustomCard2 &&
                                    (entry.spec as CustomCard2).layout == "wide" -> GridItemSpan(maxLineSpan)
                                // R1：组合卡 span 自由跨列（1..3，钳制到当前行）
                                entry is GridEntry.Card && entry.spec is CompositeCard2 ->
                                    GridItemSpan((entry.spec as CompositeCard2).span.coerceIn(1, maxLineSpan))
                                else -> GridItemSpan(1)
                            }
                        }
                    ) { flatIdx, entry ->
                        // 逐卡入场：fade + 上浮 stagger（完成后恒等，不影响排列模式拖拽测量）
                        val enter = remember { androidx.compose.animation.core.Animatable(0f) }
                        LaunchedEffect(Unit) {
                            delay((flatIdx * 35L).coerceAtMost(350L))
                            enter.animateTo(1f, androidx.compose.animation.core.tween(220))
                        }
                        val cardKey = if (entry is GridEntry.Card) idOf(entry.spec) else null
                        var itemModifier = Modifier.fillMaxWidth()
                        if (arrangeMode && cardKey != null) {
                            val k = cardKey
                            itemModifier = itemModifier
                                .zIndex(if (dragKey == k) 1f else 0f)
                                .onGloballyPositioned { coords ->
                                    // 外层测量：不含平移的真实槽位位置（平移在内层 Box 上，不污染测量）
                                    val b = coords.boundsInRoot()
                                    itemBounds[k] = listOf(b.left, b.top, b.right, b.bottom)
                                }
                                .pointerInput(k) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            val b = itemBounds[k] ?: return@detectDragGesturesAfterLongPress
                                            dragKey = k
                                            dragStartCenter = androidx.compose.ui.geometry.Offset((b[0] + b[2]) / 2, (b[1] + b[3]) / 2)
                                            dragDelta = androidx.compose.ui.geometry.Offset.Zero
                                        },
                                        onDragEnd = { persist(); dragKey = null },
                                        onDragCancel = { dragKey = null },
                                        onDrag = { change, amount ->
                                            val dk = dragKey ?: return@detectDragGesturesAfterLongPress
                                            if (dk != k) return@detectDragGesturesAfterLongPress
                                            change.consume()
                                            dragDelta += amount
                                            val finger = dragStartCenter + dragDelta
                                            // 最近槽位模型：目标 = 距手指中心最近的卡/节头（空节、节尾空白都有解）
                                            var bestKey: String? = null
                                            var bestDist = Float.MAX_VALUE
                                            for ((kk, b) in itemBounds) {
                                                if (kk == dk) continue
                                                val cx = (b[0] + b[2]) / 2
                                                val cy = (b[1] + b[3]) / 2
                                                val d = (finger.x - cx) * (finger.x - cx) + (finger.y - cy) * (finger.y - cy)
                                                if (d < bestDist) { bestDist = d; bestKey = kk }
                                            }
                                            val target = bestKey ?: return@detectDragGesturesAfterLongPress
                                            if (target.startsWith("h_")) {
                                                moveCardToSection(dk, target.removePrefix("h_").toInt())
                                            } else {
                                                val b = itemBounds[target] ?: return@detectDragGesturesAfterLongPress
                                                // 手指在目标中心之下/右侧 → 插到它后面，否则前面
                                                val after = (finger.y - (b[1] + b[3]) / 2) > 0
                                                moveCardNear(dk, target, after)
                                            }
                                        }
                                    )
                                }
                        }
                        Column(Modifier.graphicsLayer {
                            alpha = enter.value
                            translationY = (1f - enter.value) * 24f
                        }.animateItem(
                            placementSpec = if (dragKey != null && entry is GridEntry.Card && idOf(entry.spec) == dragKey) null
                            else androidx.compose.animation.core.spring(stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow)
                        ).then(itemModifier)) {
                            // 平移画在内层：外层测量值不含平移，拖拽跟随自校正不飞
                            Box(Modifier.graphicsLayer {
                                val dk = dragKey
                                val slot = cardKey?.let { itemBounds[it] }
                                if (dk != null && cardKey != null && dk == cardKey && slot != null) {
                                    translationX = dragStartCenter.x + dragDelta.x - (slot[0] + slot[2]) / 2
                                    translationY = dragStartCenter.y + dragDelta.y - (slot[1] + slot[3]) / 2
                                }
                            }) {
                            when (entry) {
                                is GridEntry.BadCard -> ErrorCardView(entry.error)
                                is GridEntry.Header -> Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .onGloballyPositioned { coords ->
                                            val b = coords.boundsInRoot()
                                            itemBounds["h_${entry.section}"] = listOf(b.left, b.top, b.right, b.bottom)
                                        }
                                        .padding(top = 8.dp, bottom = 2.dp)
                                ) {
                                    // 品牌渐变竖条 + 标题 + 细分隔线（信息层级一目了明）
                                    Box(
                                        Modifier
                                            .size(4.dp, 18.dp)
                                            .background(PanelBrandGradient, RoundedCornerShape(50))
                                    )
                                    Spacer(Modifier.size(8.dp))
                                    if (entry.icon.isNotBlank()) {
                                        PanelGlyph(
                                            entry.icon, size = 15.dp,
                                            tint = MaterialTheme.colorScheme.primary, fallbackFontSize = 13.sp
                                        )
                                        Spacer(Modifier.size(5.dp))
                                    }
                                    Text(entry.title, style = MaterialTheme.typography.titleSmall)
                                    Spacer(Modifier.size(10.dp))
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .height(1.dp)
                                            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                                    )
                                }
                                is GridEntry.Card -> {
                                    // 长按菜单经 CardActions 传入卡片内部（外层会被内层 clickable 消费，弹不出来）
                                    val cardAct = if (arrangeMode) act else act.copy(
                                        menu = { menuRef = FlatRef(entry.section, entry.card) }
                                    )
                                    Box {
                                        // R2：渲染统一走注册表（与编辑器预览同一入口，消灭双分发表）
                                        val c = entry.spec
                                        val customErrs = when (c) {
                                            is CustomCard2 -> {
                                                // R0-B9：校验结果按 (raw, card) 记忆，重组不再逐次跑正则
                                                val liveErrs = remember(entry.raw, c) {
                                                    entry.raw?.let { CustomCardValidator.validate(it, c, scriptDir) } ?: emptyList()
                                                }
                                                listOf(entry.error).filter { it.isNotBlank() } + liveErrs
                                            }
                                            // R1：组合卡实时校验（原语树结构/表达式/脚本存在性）
                                            is CompositeCard2 -> {
                                                val liveErrs = remember(c, scriptDir) {
                                                    CompositeCardValidator.validate(c, scriptDir)
                                                }
                                                listOf(entry.error).filter { it.isNotBlank() } + liveErrs
                                            }
                                            else -> emptyList()
                                        }
                                        CardRegistry.Render(
                                            c,
                                            CardRenderEnv(
                                                state = stateValues, act = cardAct,
                                                logLines = logLines.value, customErrors = customErrs,
                                                sceneRunning = sceneRunningKey == idOf(c),
                                                sceneProgress = sceneProgress[idOf(c)]
                                            )
                                        )
                                        // R1：执行态叠加层（全卡型统一）——RUNNING 转圈 / ERROR 警示角标
                                        when (cardExecStates[idOf(entry.spec)]) {
                                            "RUNNING" -> CircularProgressIndicator(
                                                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            "ERROR" -> Box(
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .padding(8.dp)
                                                    .size(10.dp)
                                                    .background(MaterialTheme.colorScheme.error, RoundedCornerShape(50))
                                            )
                                        }
                                        // R2：排列模式下组合卡的跨列徽标（点按循环 1→2→3，立即可视）
                                        if (arrangeMode && entry.spec is CompositeCard2) {
                                            val cc = entry.spec as CompositeCard2
                                            Text(
                                                "${cc.span.coerceIn(1, 3)} 列",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier
                                                    .align(Alignment.TopStart)
                                                    .padding(6.dp)
                                                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(6.dp))
                                                    .clickable {
                                                        val s = spec ?: return@clickable
                                                        val newSpan = if (cc.span >= 3) 1 else cc.span + 1
                                                        val secs = s.sections.toMutableList()
                                                        val cards = secs[entry.section].cards.toMutableList()
                                                        cards[entry.card] = cc.copy(span = newSpan)
                                                        secs[entry.section] = secs[entry.section].copy(cards = cards)
                                                        spec = s.copy(sections = secs)
                                                        persist()
                                                    }
                                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                        // 跨端标识：远程卡左下角设备名小标（与本机卡一眼区分）
                                        if (entry.spec.device.isNotBlank()) {
                                            Text(
                                                "☁ ${entry.spec.device}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.tertiary,
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            }
                        }
                    }
                }
            }
        }
    }

    // 长按菜单：编辑 / 删除
    menuRef?.let { ref ->
        val card = spec?.sections?.getOrNull(ref.section)?.cards?.getOrNull(ref.card)
        if (card == null) {
            menuRef = null
        } else {
            GlassDialog(
                onDismissRequest = { menuRef = null },
                title = { Text("「${card.label.ifBlank { typeOf(card) }}」") },
                text = {
                    Column {
                        if (card is CompositeCard2) {
                            // R2：组合卡跨列快捷调整（1→2→3→1 循环，立即落盘）
                            Text(
                                "跨列：${card.span.coerceIn(1, 3)} 列（点按切换）",
                                modifier = Modifier.fillMaxWidth()
                                    .clickable {
                                        val s = spec ?: return@clickable
                                        val newSpan = if (card.span >= 3) 1 else card.span + 1
                                        val secs = s.sections.toMutableList()
                                        val cards = secs[ref.section].cards.toMutableList()
                                        cards[ref.card] = card.copy(span = newSpan)
                                        secs[ref.section] = secs[ref.section].copy(cards = cards)
                                        spec = s.copy(sections = secs)
                                        persist()
                                    }
                                    .padding(vertical = 10.dp)
                            )
                        }
                        if (card is CompositeCard2) {
                            // R3 卡片包 v1：组合卡可存为用户模板（模板库「我的」分区，可导入导出）
                            Text(
                                "存为模板（卡片库复用）",
                                modifier = Modifier.fillMaxWidth()
                                    .clickable {
                                        menuRef = null
                                        PanelUserTemplates.add(
                                            context, card.label.ifBlank { "未命名模板" }, card.icon.ifBlank { "star" }, card
                                        )
                                        Toast.makeText(context, "已存入模板库：${card.label.ifBlank { "未命名模板" }}", Toast.LENGTH_SHORT).show()
                                    }
                                    .padding(vertical = 10.dp)
                            )
                        }
                        Text(
                            "编辑此卡",
                            modifier = Modifier.fillMaxWidth()
                                .clickable {
                                    menuRef = null; editTarget = ref to card; editorOpen = true
                                }
                                .padding(vertical = 10.dp)
                        )
                        Text(
                            "删除此卡",
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.fillMaxWidth()
                                .clickable {
                                    // 不直接删：先弹二次确认（下方 deleteCardTarget 对话框）
                                    menuRef = null
                                    deleteCardTarget = ref to card
                                }
                                .padding(vertical = 10.dp)
                        )
                    }
                },
                confirmButton = {},
                dismissButton = { TextButton(onClick = { menuRef = null }) { Text("取消") } }
            )
        }
    }

    // 删卡二次确认（persist 立即落盘、无回收站，确认前不动 spec）
    deleteCardTarget?.let { (ref, card) ->
        GlassDialog(
            onDismissRequest = { deleteCardTarget = null },
            title = { Text("删除卡片「${card.label.ifBlank { typeOf(card) }}」？") },
            text = { Text("删除后立即保存到面板定义文件，此操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    deleteCardTarget = null
                    val s = spec ?: return@TextButton
                    val sec = s.sections[ref.section]
                    val cards = sec.cards.toMutableList().apply { removeAt(ref.card) }
                    spec = s.copy(
                        sections = s.sections.toMutableList()
                            .apply { this[ref.section] = sec.copy(cards = cards) }
                    )
                    persist()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteCardTarget = null }) { Text("取消") } }
        )
    }

    // 低代码编辑器
    if (editorOpen) {
        PanelEditorSheet(
            scriptDir = scriptDir,
            stateValues = stateValues,
            initial = editTarget?.second,
            onDismiss = { editorOpen = false; editTarget = null },
            onSave = { card ->
                val s = spec ?: return@PanelEditorSheet
                val newSections = s.sections.toMutableList()
                val target = editTarget
                if (target != null) {
                    val (si, ci) = target.first
                    val sec = newSections[si]
                    newSections[si] = sec.copy(cards = sec.cards.toMutableList().apply { set(ci, card) })
                } else {
                    if (newSections.isEmpty()) newSections.add(SectionSpec2(""))
                    val last = newSections.last()
                    newSections[newSections.lastIndex] = last.copy(cards = last.cards + card)
                }
                spec = s.copy(sections = newSections)
                persist()
                editorOpen = false
                editTarget = null
            }
        )
    }

    // 场景执行确认弹窗
    sceneConfirm?.let { card ->
        GlassDialog(
            onDismissRequest = { sceneConfirm = null },
            title = { Text("确认执行场景") },
            text = { Text(card.confirm) },
            confirmButton = {
                TextButton(onClick = { sceneConfirm = null; runScene(card, confirmed = true) }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { sceneConfirm = null }) { Text("取消") } }
        )
    }

    // confirm 确认弹窗
    confirmReq?.let { pending ->
        GlassDialog(
            onDismissRequest = { confirmReq = null },
            title = { Text("确认执行") },
            text = { Text(pending.confirm) },
            confirmButton = {
                TextButton(onClick = {
                    confirmReq = null
                    runScript(pending.card, pending.script, pending.extras, "")
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { confirmReq = null }) { Text("取消") } }
        )
    }

    // R0-B4：面板级设置（名称/图标/列数/分区增删改名排序——此前只能手改 JSON）
    if (showPanelSettings && spec != null) {
        PanelSettingsDialog(
            initial = spec!!,
            onDismiss = { showPanelSettings = false },
            onSave = { newSpec ->
                spec = newSpec
                persist()
                showPanelSettings = false
            },
            onError = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() }
        )
    }

    // 定义 JSON 查看/编辑
    if (showJsonEditor && activeFile != null) {
        var text by remember(activeFile) { mutableStateOf(activeFile!!.readText()) }
        GlassDialog(
            onDismissRequest = { showJsonEditor = false },
            title = { Text("面板定义 (JSON)") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().height(360.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        val tmp = File(activeFile!!.parentFile, "panel_edit.tmp")
                        tmp.writeText(text)
                        PanelStore.load(tmp)
                        tmp.delete()
                        activeFile!!.writeText(text)
                        // 自写保护：标记本次落盘 mtime，panel.json 监听器跳过（防 500ms 后再 reload 重放入场动画）
                        selfSavedMod = activeFile!!.lastModified()
                        reload(activeFile!!)
                        showJsonEditor = false
                    } catch (e: Exception) {
                        Toast.makeText(context, "JSON 不合法：${e.message}", Toast.LENGTH_LONG).show()
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showJsonEditor = false }) { Text("取消") } }
        )
    }
}


/**
 * R0-B4 面板级设置对话框：名称/图标/列数 + 分区管理（改名/排序/增删）。
 * 此前这些属性只能手改 panel.json（构建器最大的完成度缺口）；分区含卡片时禁止删除（防误删整节）。
 */
@Composable
private fun PanelSettingsDialog(
    initial: PanelSpec2,
    onDismiss: () -> Unit,
    onSave: (PanelSpec2) -> Unit,
    onError: (String) -> Unit
) {
    var name by remember { mutableStateOf(initial.name) }
    var icon by remember { mutableStateOf(initial.icon) }
    var columns by remember { mutableStateOf(initial.columns.coerceIn(0, 3)) }
    var sections by remember { mutableStateOf(initial.sections) }
    // 数据源（面板 4.0 R1 起只能手写 JSON）：编辑下标，null=未打开；-1=新增
    var sources by remember { mutableStateOf(initial.sources) }
    var srcEditIdx by remember { mutableStateOf<Int?>(null) }

    fun moveSection(idx: Int, delta: Int) {
        val to = idx + delta
        if (to < 0 || to >= sections.size) return
        val list = sections.toMutableList()
        list[to] = list[idx].also { list[idx] = list[to] }
        sections = list
    }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("面板设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(value = name, onValueChange = { name = it },
                    label = { Text("面板名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(value = icon, onValueChange = { icon = it.take(8) },
                    label = { Text("图标（emoji 或矢量键名）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("列数", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    // 0=宽度自适应（渲染层 GridCells.Adaptive）；此前入口只给 1~3，自适应面板保存即被改回 1 列
                    listOf(0 to "自适应", 1 to "1 列", 2 to "2 列", 3 to "3 列").forEachIndexed { i, (v, lbl) ->
                        SegmentedButton(
                            selected = columns == v,
                            onClick = { columns = v },
                            shape = SegmentedButtonDefaults.itemShape(index = i, count = 4)
                        ) { Text(lbl, fontSize = 12.sp) }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("分区（${sections.size}）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                sections.forEachIndexed { i, sec ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = sec.title,
                            onValueChange = { t -> sections = sections.toMutableList().apply { set(i, sec.copy(title = t)) } },
                            label = { Text("分区 ${i + 1}（${sec.cards.size} 卡）") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { moveSection(i, -1) }, enabled = i > 0) {
                            Icon(
                                Icons.Filled.KeyboardArrowUp,
                                contentDescription = "上移分区",
                                tint = if (i > 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outlineVariant
                            )
                        }
                        IconButton(onClick = { moveSection(i, 1) }, enabled = i < sections.lastIndex) {
                            Icon(
                                Icons.Filled.KeyboardArrowDown,
                                contentDescription = "下移分区",
                                tint = if (i < sections.lastIndex) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outlineVariant
                            )
                        }
                        IconButton(onClick = {
                            if (sec.cards.isNotEmpty()) onError("「${sec.title.ifBlank { "分区${i + 1}" }}」还有 ${sec.cards.size} 张卡片，先移走再删")
                            else sections = sections.toMutableList().apply { removeAt(i) }
                        }) {
                            Icon(Icons.Filled.Delete, contentDescription = "删除分区", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                TextButton(onClick = { sections = sections + SectionSpec2("") }) { Text("＋ 新增分区") }
                Spacer(Modifier.height(10.dp))
                // 数据源管理（script 轮询 / http 拉取）：此前只能手写 panel.json sources 数组
                Text("数据源（${sources.size}）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                sources.forEachIndexed { i, src ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Text(src.id, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                            Text(
                                buildString {
                                    when (src.type) {
                                        "http" -> append("HTTP")
                                        "dataspace" -> append("数据空间 ${src.space}")
                                        else -> append("脚本 ${src.script}")
                                    }
                                    append(if (src.every > 0) " · 每 ${src.every}s" else " · 仅打开时")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(onClick = { srcEditIdx = i }) { Icon(Icons.Filled.Edit, contentDescription = "编辑数据源") }
                        IconButton(onClick = { sources = sources.toMutableList().apply { removeAt(i) } }) {
                            Icon(Icons.Filled.Delete, contentDescription = "删除数据源", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                TextButton(onClick = { srcEditIdx = -1 }) { Text("＋ 新增数据源") }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (name.isBlank()) { onError("面板名称不能为空"); return@TextButton }
                onSave(initial.copy(name = name.trim(), icon = icon.trim(), columns = columns, sections = sections, sources = sources))
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )

    // 数据源编辑子对话框（srcEditIdx=-1 新增；保存只回写内存态，随设置对话框统一落盘）
    val editIdx = srcEditIdx
    if (editIdx != null) {
        val editing = sources.getOrNull(editIdx) ?: PanelSource3(id = "")
        SourceEditDialog(
            initial = editing,
            isNew = editIdx !in sources.indices,
            existingIds = sources.mapIndexedNotNull { i, s -> if (i != editIdx) s.id else null }.toSet(),
            onDismiss = { srcEditIdx = null },
            onSave = { src ->
                sources = if (editIdx in sources.indices) {
                    sources.toMutableList().apply { set(editIdx, src) }
                } else {
                    sources + src
                }
                srcEditIdx = null
            },
            onError = onError
        )
    }
}

/** "名=值" 多行文本 ↔ Map（数据源 headers/keys 的表单编辑格式）；任一行缺 '=' 返回 null。 */
private fun pairsToText(m: Map<String, String>): String =
    m.entries.joinToString("\n") { "${it.key}=${it.value}" }

private fun textToPairs(text: String): Map<String, String>? {
    val m = LinkedHashMap<String, String>()
    for (line in text.lines()) {
        if (line.isBlank()) continue
        val i = line.indexOf('=')
        if (i <= 0) return null
        m[line.substring(0, i).trim()] = line.substring(i + 1).trim()
    }
    return m
}

/**
 * 数据源编辑对话框（面板设置内嵌）：script 源（脚本名）/ http 源（URL + 请求头 + 取值映射）+
 * 轮询间隔。headers/keys 用「每行 名=值」编辑，避免给 Map 做复杂表单。
 */
@Composable
private fun SourceEditDialog(
    initial: PanelSource3,
    isNew: Boolean,
    existingIds: Set<String>,
    onDismiss: () -> Unit,
    onSave: (PanelSource3) -> Unit,
    onError: (String) -> Unit
) {
    var id by remember { mutableStateOf(initial.id) }
    var type by remember { mutableStateOf(initial.type) }
    var every by remember { mutableStateOf(initial.every.toString()) }
    var script by remember { mutableStateOf(initial.script) }
    var url by remember { mutableStateOf(initial.url) }
    var headers by remember { mutableStateOf(pairsToText(initial.headers)) }
    var keys by remember { mutableStateOf(pairsToText(initial.keys)) }
    var space by remember { mutableStateOf(initial.space) }
    var sinceSecs by remember { mutableStateOf(initial.sinceSecs.takeIf { it > 0 }?.toString() ?: "") }
    var stateKey by remember { mutableStateOf(initial.key) }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "新增数据源" else "编辑数据源") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(value = id, onValueChange = { id = it },
                    label = { Text("ID（英文小写）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("script" to "脚本轮询", "http" to "HTTP 拉取", "dataspace" to "数据空间")
                        .forEachIndexed { i, (v, lbl) ->
                            SegmentedButton(
                                selected = type == v,
                                onClick = { type = v },
                                shape = SegmentedButtonDefaults.itemShape(index = i, count = 3)
                            ) { Text(lbl, fontSize = 12.sp) }
                        }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = every,
                    onValueChange = { every = it.filter { c -> c.isDigit() } },
                    label = { Text("轮询间隔（秒，0=仅打开面板时）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (type == "script") {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = script, onValueChange = { script = it },
                        label = { Text("脚本名（面板目录文件或 @库引用）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                } else if (type == "dataspace") {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = space, onValueChange = { space = it },
                        label = { Text("数据空间名（脚本里 dspace.append 的 space）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = sinceSecs, onValueChange = { sinceSecs = it.filter { c -> c.isDigit() } },
                        label = { Text("只取最近 N 秒（留空 = 全部）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = stateKey, onValueChange = { stateKey = it },
                        label = { Text("写入状态键（留空 = 用空间名）") }, singleLine = true,
                        supportingText = { Text("值 = 行对象 JSON 数组（旧→新，含 ts），趋势/WebApp 卡直接消费") },
                        modifier = Modifier.fillMaxWidth())
                } else {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = url, onValueChange = { url = it },
                        label = { Text("URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = headers, onValueChange = { headers = it },
                        label = { Text("请求头（每行 名=值，可空）") }, minLines = 2,
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(value = keys, onValueChange = { keys = it },
                        label = { Text("取值映射（每行 状态键=JSON点路径）") }, minLines = 2,
                        placeholder = { Text("温度=current.temperature_2m", style = MaterialTheme.typography.bodySmall) },
                        modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val sid = id.trim()
                if (sid.isBlank()) { onError("数据源 ID 不能为空"); return@TextButton }
                if (sid in existingIds) { onError("数据源 ID 重复: $sid"); return@TextButton }
                val sec = every.toIntOrNull() ?: -1
                if (sec < 0) { onError("轮询间隔必须是非负整数"); return@TextButton }
                if (type == "script") {
                    if (script.isBlank()) { onError("脚本源缺脚本名"); return@TextButton }
                    onSave(PanelSource3(id = sid, type = "script", script = script.trim(), every = sec))
                } else if (type == "dataspace") {
                    if (space.isBlank()) { onError("数据空间源缺空间名"); return@TextButton }
                    onSave(
                        PanelSource3(
                            id = sid, type = "dataspace", space = space.trim(), every = sec,
                            sinceSecs = sinceSecs.toLongOrNull() ?: 0L, key = stateKey.trim()
                        )
                    )
                } else {
                    val u = url.trim()
                    if (!u.startsWith("http://") && !u.startsWith("https://")) {
                        onError("URL 必须以 http(s):// 开头"); return@TextButton
                    }
                    val h = textToPairs(headers)
                    if (h == null) { onError("请求头格式错误：每行一个 名=值"); return@TextButton }
                    val k = textToPairs(keys)
                    if (k == null) { onError("取值映射格式错误：每行一个 状态键=点路径"); return@TextButton }
                    if (k.isEmpty()) { onError("取值映射至少一行（状态键=点路径）"); return@TextButton }
                    onSave(PanelSource3(id = sid, type = "http", url = u, every = sec, keys = k, headers = h))
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/** JSON 点路径取值（面板 4.0 R1 HTTP 数据源）："a.b.0.c" 支持数组下标；命中返回字符串值。 */
private fun jsonDotPath(node: org.json.JSONObject, path: String): String? {
    var cur: Any = node
    for (seg in path.split('.')) {
        cur = when (cur) {
            is org.json.JSONObject -> cur.opt(seg) ?: return null
            is org.json.JSONArray -> cur.opt(seg.toIntOrNull() ?: return null) ?: return null
            else -> return null
        }
    }
    return when (cur) {
        // 显式 JSON null 不是字符串 "null"（否则状态键被写成 "null" 文本）
        org.json.JSONObject.NULL -> null
        is org.json.JSONObject -> cur.toString()
        is org.json.JSONArray -> cur.toString()
        else -> cur.toString()
    }
}
