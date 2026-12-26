package com.pyassist.ui.tools

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.api.VectorDbApi
import com.pyassist.data.StateStore
import com.pyassist.di.AppEntryPoint
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.TriggerManager
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import javax.inject.Inject

/**
 * 知识库页 ViewModel（E）：文档导入（internal:kbimport 通道，轮询 run_logs 等终态）/
 * 注册表（state.db state_kv[kb_docs]）列表与删除（确定性 pk 号段 forget，双库兜底已在 VectorDbApi 内）/
 * 语义搜索（VectorDbApi.recallText，shared:kb 空间）。
 */
@HiltViewModel
class KnowledgeBaseViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val executionBus: ExecutionBus
) : ViewModel() {

    /** 文档注册表条目（与 pyext/kbimport.register_doc 同契约）。 */
    data class KbDoc(
        val docId: String, val name: String, val source: String, val space: String,
        val kind: String, val segments: Int, val chars: Int, val importedAt: Long
    )

    /** 搜索结果条目（docName 从 meta 提取）。 */
    data class KbHit(val pk: String, val score: Double, val docName: String, val content: String)

    private val _docs = MutableStateFlow<List<KbDoc>>(emptyList())
    val docs: StateFlow<List<KbDoc>> = _docs

    private val _hits = MutableStateFlow<List<KbHit>>(emptyList())
    val hits: StateFlow<List<KbHit>> = _hits

    /** 非空 = 正在导入的文档名（页面显示进度遮罩）。 */
    private val _importing = MutableStateFlow<String?>(null)
    val importing: StateFlow<String?> = _importing

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching

    /** 一次性消息（页面 toast 展示后 consumeMessage 清掉）。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    private val ep get() = EntryPointAccessors.fromApplication(ctx, AppEntryPoint::class.java)
    private val store get() = StateStore.get(ctx)
    private val legacyRegistryFile get() = StateStore.kbDocsFile(ctx)

    init {
        loadDocs()
    }

    fun consumeMessage() {
        _message.value = null
    }

    /** 读文档注册表（损坏/缺失按空表降级）。 */
    fun loadDocs() {
        _docs.value = runCatching {
            val arr = JSONArray(store.getJson(StateStore.domainKbDocs(), legacyRegistryFile, "[]"))
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                KbDoc(
                    docId = o.getString("doc_id"), name = o.getString("name"),
                    source = o.optString("source"), space = o.optString("space", "shared:kb"),
                    kind = o.optString("kind", "doc"), segments = o.optInt("segments"),
                    chars = o.optInt("chars"), importedAt = o.optLong("imported_at")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun importUrl(name: String, url: String) = fireImport(
        name.ifBlank { url.removePrefix("http").take(24) },
        mapOf("action" to "import_url", "doc_name" to name, "url" to url)
    )

    fun importText(name: String, text: String) = fireImport(
        name, mapOf("action" to "import_text", "doc_name" to name, "text" to text)
    )

    /** 文件导入：先拷入 workspace/kb_inbox（content:// 路径 :py 进程不可读），再发 import_file。 */
    fun importFile(uri: Uri, displayName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val inbox = File(ctx.filesDir, "workspace/kb_inbox").apply { mkdirs() }
            val safe = displayName.replace(Regex("[/\\\\]"), "_")
            val target = File(inbox, "${System.currentTimeMillis()}_$safe")
            val ok = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    target.outputStream().use { input.copyTo(it) }
                } != null
            }.getOrDefault(false)
            if (!ok) {
                _message.value = "文件读取失败"
                return@launch
            }
            fireImport(
                displayName.substringBeforeLast('.'),
                mapOf(
                    "action" to "import_file",
                    "doc_name" to displayName.substringBeforeLast('.'),
                    "path" to target.absolutePath
                )
            )
        }
    }

    /** 发起 internal:kbimport 并轮询终态（大文档不设强杀，轮询上限 30 分钟仅决定 UI 提示），完成后刷新列表。 */
    private fun fireImport(label: String, extras: Map<String, String>) {
        if (_importing.value != null) return
        viewModelScope.launch(Dispatchers.IO) {
            _importing.value = label
            try {
                val logId = executionBus.startExecutionWithPath(
                    0L, "internal:kbimport", "知识库导入", "manual",
                    extras + (TriggerManager.KEY_TRIGGER to "manual"),
                    // 免强杀：批量写库后大文档约几分钟，但耗时随云端嵌入波动——
                    // 杀掉只会留下注册表外的孤儿段（真机 1176 段文档 20 分钟强杀踩过），不杀没有坏处
                    timeoutMs = 0L
                )
                val deadline = System.currentTimeMillis() + 30 * 60 * 1000L
                var log = ep.runLogDao().getById(logId)
                while (log != null && log.status == "RUNNING" && System.currentTimeMillis() < deadline) {
                    // 进度遮罩实时显示「已写入 N/M 段」
                    val p = Regex("已写入 (\\d+)/(\\d+) 段").findAll(log.output ?: "").lastOrNull()
                    _importing.value = if (p != null) "$label（${p.groupValues[1]}/${p.groupValues[2]} 段）" else label
                    delay(1500)
                    log = ep.runLogDao().getById(logId)
                }
                val tail = (log?.output ?: "").lineSequence()
                    .filter { it.contains("[kbimport]") }.toList().takeLast(2).joinToString("\n")
                _message.value = when {
                    log == null -> "运行记录缺失"
                    log.status == "SUCCESS" -> "导入完成" + (if (tail.isNotBlank()) "：$tail" else "")
                    log.status == "RUNNING" ->
                        "文档较大，已转后台继续导入，完成后请刷新列表（进度见日志页）"
                    else -> "导入失败（${log.status}）" + (if (tail.isNotBlank()) "：$tail" else "")
                }
                loadDocs()
            } finally {
                _importing.value = null
            }
        }
    }

    /** 删除文档：确定性 pk 号段（kb_<docId>_sNNNN）逐号 forget + 注册表同步（StateStore 事务读改写）。 */
    fun deleteDoc(doc: KbDoc) {
        viewModelScope.launch(Dispatchers.IO) {
            val pks = JSONArray()
            for (i in 0 until doc.segments) pks.put("kb_${doc.docId}_s" + "%04d".format(i))
            val removed = runCatching { VectorDbApi(ctx).forget(pks.toString(), doc.space) }.getOrDefault(0)
            runCatching {
                store.mutateJson(StateStore.domainKbDocs(), legacyRegistryFile, "[]") { current ->
                    val arr = runCatching { JSONArray(current) }.getOrNull() ?: JSONArray()
                    val out = JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optString("doc_id") != doc.docId) out.put(o)
                    }
                    out.toString()
                }
            }
            _message.value = "已删除文档「${doc.name}」（$removed 段）"
            loadDocs()
        }
    }

    /** 语义搜索（shared:kb 空间，recallText 双库兜底）。 */
    fun search(query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            _hits.value = emptyList()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _searching.value = true
            try {
                val arr = JSONArray(VectorDbApi(ctx).recallText(q, "shared:kb", 8))
                _hits.value = (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val meta = o.opt("meta")
                    KbHit(
                        o.getString("pk"), o.optDouble("score"),
                        if (meta is org.json.JSONObject) meta.optString("doc_name") else "",
                        o.optString("content")
                    )
                }
            } catch (t: Throwable) {
                _message.value = "检索失败：${t.message}"
            } finally {
                _searching.value = false
            }
        }
    }
}
