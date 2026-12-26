package com.pyassist.ui.tools

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.SpaceBindingInfo
import com.pyassist.data.SpaceQuotaInfo
import com.pyassist.data.VectorEngineInfo
import com.pyassist.data.VectorMemoryEntry
import com.pyassist.data.VectorMemoryStats
import com.pyassist.data.VectorMemoryStore
import com.pyassist.engine.ExecutionBus
import com.pyassist.trigger.TriggerManager
import com.pyassist.trigger.reflect.MemDistillScheduler
import com.pyassist.trigger.voice.VoiceWakeService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * 向量记忆库查看页 ViewModel：分类统计 + 条目列表（kind 筛选 / 内容搜索 / 单条删除 / 刷新）
 * + 引擎状态（zvec/SQLite 降级与强制开关）+ 召回基准执行（internal:vdbbench）。
 */
@HiltViewModel
class VectorMemoryViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val store: VectorMemoryStore,
    private val executionBus: ExecutionBus
) : ViewModel() {

    /** kind 筛选（null=全部）。 */
    val kindFilter = MutableStateFlow<String?>(null)

    /** 空间筛选（null=全部空间）。 */
    val spaceFilter = MutableStateFlow<String?>(null)

    /** 来源筛选（null=全部；读 meta.source——agent=机内助手 / mcp=外部 AI / 其他动态收集）。 */
    val sourceFilter = MutableStateFlow<String?>(null)

    /** 实际出现过的来源（从当前条目动态收集：agent/mcp 在前，其余字母序）。 */
    private val _sources = MutableStateFlow<List<String>>(emptyList())
    val sources: StateFlow<List<String>> = _sources

    /** 空间清单（扫描真值计数）：[(space, count)] 条数降序。 */
    private val _spaces = MutableStateFlow<List<Pair<String, Int>>>(emptyList())
    val spaces: StateFlow<List<Pair<String, Int>>> = _spaces

    /** 搜索词（content 子串，300ms 防抖）。 */
    val search = MutableStateFlow("")

    private val _stats = MutableStateFlow<VectorMemoryStats?>(null)
    val stats: StateFlow<VectorMemoryStats?> = _stats

    private val _entries = MutableStateFlow<List<VectorMemoryEntry>>(emptyList())
    val entries: StateFlow<List<VectorMemoryEntry>> = _entries

    /** 当前库查询的未按来源过滤的原始清单（来源筛选的基数）。 */
    private var rawEntries: List<VectorMemoryEntry> = emptyList()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _engineInfo = MutableStateFlow<VectorEngineInfo?>(null)
    val engineInfo: StateFlow<VectorEngineInfo?> = _engineInfo

    /** 全部已知空间的配额快照（配额配置 UI）。 */
    private val _quotas = MutableStateFlow<List<SpaceQuotaInfo>>(emptyList())
    val quotas: StateFlow<List<SpaceQuotaInfo>> = _quotas

    /** 空间的 embedding 后端绑定（space → 绑定；未绑定空间不在表内）。 */
    private val _bindings = MutableStateFlow<Map<String, SpaceBindingInfo>>(emptyMap())
    val bindings: StateFlow<Map<String, SpaceBindingInfo>> = _bindings

    /** 单空间重建（用当前默认后端重建此空间）运行中标记：null=未在跑，否则为空间名。 */
    private val _rebuildSpace = MutableStateFlow<String?>(null)
    val rebuildSpace: StateFlow<String?> = _rebuildSpace
    private val _rebuildText = MutableStateFlow<String?>(null)
    val rebuildText: StateFlow<String?> = _rebuildText

    /**
     * 用当前默认后端重建指定空间（internal:vdbrebuild 单空间模式，:py 侧 pyext/vdbrebuild）。
     * 条目重嵌后移动到对应维度库并改写绑定；只动该空间，不清任何库。
     */
    fun rebuildSpace(space: String) {
        if (_rebuildSpace.value != null) return
        _rebuildSpace.value = space
        _rebuildText.value = "重建 $space 中…（条目按当前默认后端重新嵌入）"
        viewModelScope.launch {
            val sb = StringBuilder()
            try {
                val logId = withContext(Dispatchers.IO) {
                    executionBus.startExecutionWithPath(
                        REBUILD_SCRIPT_ID, "internal:vdbrebuild", "空间重建·$space", "manual",
                        mapOf("vdb_space" to space),
                        timeoutMs = 600_000
                    )
                }
                val collector = launch {
                    executionBus.outputEvents.collect { ev ->
                        if (ev.logId == logId) sb.append(ev.text)
                    }
                }
                kotlinx.coroutines.withTimeoutOrNull(600_000) {
                    executionBus.statusEvents.first { it.logId == logId }
                }
                collector.cancel()
                _rebuildText.value = sb.toString().ifBlank { "（无输出，可查看运行日志）" }
            } catch (t: Throwable) {
                _rebuildText.value = "重建失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _rebuildSpace.value = null
                load()
            }
        }
    }

    /** 召回基准运行中标记与报告文本（null=未运行过）。 */
    private val _benchmarkRunning = MutableStateFlow(false)
    val benchmarkRunning: StateFlow<Boolean> = _benchmarkRunning
    private val _benchmarkText = MutableStateFlow<String?>(null)
    val benchmarkText: StateFlow<String?> = _benchmarkText

    // ─── 记忆蒸馏（P3：读写 MemDistillScheduler prefs，改动即重排程；「立即蒸馏」走 internal:memdistill） ───

    private val _distillEnabled = MutableStateFlow(MemDistillScheduler.isEnabled(ctx))
    /** 记忆蒸馏开关（默认开）。 */
    val distillEnabled: StateFlow<Boolean> = _distillEnabled

    private val _distillIntervalDays = MutableStateFlow(MemDistillScheduler.intervalDays(ctx))
    /** 蒸馏间隔天数（1-14，默认 3）。 */
    val distillIntervalDays: StateFlow<Int> = _distillIntervalDays

    private val _distillTime = MutableStateFlow(MemDistillScheduler.hour(ctx) to MemDistillScheduler.minute(ctx))
    /** 蒸馏触发时刻（默认 3:30）：first=hour，second=minute。 */
    val distillTime: StateFlow<Pair<Int, Int>> = _distillTime

    /** 立即蒸馏运行中标记与结果文本（null=未运行过）。 */
    private val _distillRunning = MutableStateFlow(false)
    val distillRunning: StateFlow<Boolean> = _distillRunning
    private val _distillText = MutableStateFlow<String?>(null)
    val distillText: StateFlow<String?> = _distillText

    fun setDistillEnabled(enabled: Boolean) {
        MemDistillScheduler.setEnabled(ctx, enabled)
        _distillEnabled.value = enabled
    }

    fun setDistillIntervalDays(days: Int) {
        MemDistillScheduler.setIntervalDays(ctx, days)
        _distillIntervalDays.value = MemDistillScheduler.intervalDays(ctx)
    }

    fun setDistillTime(hour: Int, minute: Int) {
        MemDistillScheduler.setTime(ctx, hour, minute)
        _distillTime.value = MemDistillScheduler.hour(ctx) to MemDistillScheduler.minute(ctx)
    }

    /** 立即蒸馏：:py 侧跑 pyext/memdistill（5 分钟超时），收集输出为结果文本（真机验证入口）。 */
    fun runDistillNow() {
        if (_distillRunning.value) return
        _distillRunning.value = true
        _distillText.value = "蒸馏运行中…"
        viewModelScope.launch {
            val sb = StringBuilder()
            try {
                val logId = withContext(Dispatchers.IO) {
                    executionBus.startExecutionWithPath(
                        0L, "internal:memdistill", "记忆蒸馏", "MEMDISTILL",
                        mapOf(
                            TriggerManager.KEY_TRIGGER to TriggerManager.TRIGGER_MANUAL_RUN,
                            "voice_config" to VoiceWakeService.assistantConfigJson(ctx, silent = true)
                        ),
                        timeoutMs = 300_000
                    )
                }
                val collector = launch {
                    executionBus.outputEvents.collect { ev ->
                        if (ev.logId == logId) sb.append(ev.text)
                    }
                }
                kotlinx.coroutines.withTimeoutOrNull(300_000) {
                    executionBus.statusEvents.first { it.logId == logId }
                }
                collector.cancel()
                _distillText.value = sb.toString().ifBlank { "（无输出，可查看运行日志）" }
            } catch (t: Throwable) {
                _distillText.value = "蒸馏执行失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _distillRunning.value = false
            }
        }
    }

    private var searchJob: Job? = null

    init {
        load()
    }

    fun refresh() = load()

    fun setKind(kind: String?) {
        kindFilter.value = kind
        load()
    }

    fun setSpace(space: String?) {
        spaceFilter.value = space
        load()
    }

    /** 来源筛选是客户端过滤（查询层不懂 meta.source），不重查库。 */
    fun setSource(source: String?) {
        sourceFilter.value = source
        _entries.value = com.pyassist.data.filterBySource(rawEntries, source)
    }

    fun setSearch(text: String) {
        search.value = text
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(300)
            load()
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { store.delete(id) }
                load()
            } catch (t: Throwable) {
                _error.value = t.message ?: "删除失败"
            }
        }
    }

    /** 强制 SQLite 开关（禁用 zvec；:py 进程下次重建引擎面生效）。 */
    fun setEngineDisabled(disabled: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.setEngineDisabled(disabled) }
            load()
        }
    }

    /** 保存空间配额（maxEntries>0；policy=reject|evict_lru），失败进 error 流。 */
    fun setQuota(space: String, maxEntries: Int, policy: String) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { store.setQuota(space, maxEntries, policy) }
                load()
            } catch (t: Throwable) {
                _error.value = t.message ?: "配额保存失败"
            }
        }
    }

    /** 清除空间自定义配额（回落默认）。 */
    fun resetQuota(space: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { store.resetQuota(space) }
            load()
        }
    }

    /** 召回基准：:py 侧跑 pyext/vdbbench（新旧引擎同语料 A/B），收集输出为报告。 */
    fun runBenchmark() {
        if (_benchmarkRunning.value) return
        _benchmarkRunning.value = true
        _benchmarkText.value = "基准运行中…"
        viewModelScope.launch {
            val sb = StringBuilder()
            try {
                val logId = withContext(Dispatchers.IO) {
                    executionBus.startExecutionWithPath(
                        BENCH_SCRIPT_ID, "internal:vdbbench", "召回基准", "manual",
                        timeoutMs = 120_000
                    )
                }
                val collector = launch {
                    executionBus.outputEvents.collect { ev ->
                        if (ev.logId == logId) sb.append(ev.text)
                    }
                }
                kotlinx.coroutines.withTimeoutOrNull(120_000) {
                    executionBus.statusEvents.first { it.logId == logId }
                }
                collector.cancel()
                _benchmarkText.value = sb.toString().ifBlank { "（无输出，可查看运行日志）" }
            } catch (t: Throwable) {
                _benchmarkText.value = "基准执行失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _benchmarkRunning.value = false
            }
        }
    }

    private fun load() {
        viewModelScope.launch {
            _loading.value = true
            _error.value = null
            try {
                val kind = kindFilter.value
                val q = search.value
                val sp = spaceFilter.value
                val (st, list, info) = withContext(Dispatchers.IO) {
                    Triple(store.stats(), store.queryAll(kind, q, sp), store.engineInfo())
                }
                _stats.value = st
                rawEntries = list
                _sources.value = com.pyassist.data.collectSources(list)
                // 来源失效自愈：筛选的来源在新数据里消失了 → 回「全部」
                val src = sourceFilter.value
                if (src != null && src !in _sources.value) sourceFilter.value = null
                _entries.value = com.pyassist.data.filterBySource(list, sourceFilter.value)
                _engineInfo.value = info
                _quotas.value = withContext(Dispatchers.IO) { store.spaceQuotas() }
                _bindings.value = withContext(Dispatchers.IO) { store.spaceBindings() }
                _spaces.value = withContext(Dispatchers.IO) { store.spaces() }
            } catch (t: Throwable) {
                _error.value = t.message ?: "读取失败"
            } finally {
                _loading.value = false
            }
        }
    }

    companion object {
        /** internal: 通道保留脚本 id（-1=assistant 已占用）。 */
        private const val BENCH_SCRIPT_ID = -2L

        /** internal:vdbrebuild 通道保留脚本 id（与设置页「重建语义索引」同通道）。 */
        private const val REBUILD_SCRIPT_ID = -3L
    }
}
