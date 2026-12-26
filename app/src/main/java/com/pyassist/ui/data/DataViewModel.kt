package com.pyassist.ui.data

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.ScriptRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import javax.inject.Inject

/** 数据页 ViewModel：扫描 files/scriptdata 下的 .json（pyext.dstore 产物），按脚本聚合展示。 */
@HiltViewModel
class DataViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    scriptRepository: ScriptRepository
) : ViewModel() {

    /** 一个脚本的数据概览：键数量 + 最近更新时间。 */
    data class ScriptDataSummary(val scriptId: Long, val keyCount: Int, val updatedAt: Long)

    /** 一条键值（展示用）：key、格式化后的 value、写入时间。 */
    data class DataEntry(val key: String, val value: String, val ts: Long)

    private val dir get() = File(ctx.filesDir, "scriptdata")
    private val json = Json { ignoreUnknownKeys = true }
    private val pretty = Json { prettyPrint = true }

    /** 手动刷新信号：文件存储无 Room 流，靠 ON_RESUME/刷新按钮触发重扫。 */
    private val refreshTick = MutableStateFlow(0)

    /** scriptId → 脚本名。 */
    val scriptNames: StateFlow<Map<Long, String>> = scriptRepository.observeAll()
        .map { list -> list.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /** 有数据的脚本概览列表，按最近更新倒序。 */
    val summaries: StateFlow<List<ScriptDataSummary>> = refreshTick
        .map { scanSummaries() }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun refresh() {
        refreshTick.value += 1
    }

    private fun scanSummaries(): List<ScriptDataSummary> {
        val files = dir.listFiles { f -> f.isFile && f.extension == "json" } ?: return emptyList()
        return files.mapNotNull { f ->
            val id = f.nameWithoutExtension.toLongOrNull() ?: return@mapNotNull null
            val obj = readObject(f) ?: return@mapNotNull null
            val updatedAt = obj.values.mapNotNull { (it as? JsonObject)?.get("ts")?.jsonPrimitive?.long }.maxOrNull() ?: 0L
            ScriptDataSummary(id, obj.size, updatedAt)
        }.sortedByDescending { it.updatedAt }
    }

    /** 读取某脚本的全部键值，按写入时间倒序。 */
    suspend fun entries(scriptId: Long): List<DataEntry> = withContext(Dispatchers.IO) {
        val obj = readObject(File(dir, "$scriptId.json")) ?: return@withContext emptyList()
        obj.entries.mapNotNull { (key, el) ->
            val item = el as? JsonObject ?: return@mapNotNull null
            val ts = item["ts"]?.jsonPrimitive?.long ?: 0L
            val value = item["value"]?.let { formatValue(it) } ?: return@mapNotNull null
            DataEntry(key, value, ts)
        }.sortedByDescending { it.ts }
    }

    /** 删除某脚本的一个键（回写文件）。 */
    fun deleteKey(scriptId: Long, key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val file = File(dir, "$scriptId.json")
            val obj = readObject(file) ?: return@launch
            val mutable = obj.toMutableMap()
            if (mutable.remove(key) != null) {
                file.writeText(JsonObject(mutable).toString())
                refresh()
            }
        }
    }

    /** 删除某脚本的整个数据文件。 */
    fun deleteScriptData(scriptId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            File(dir, "$scriptId.json").delete()
            refresh()
        }
    }

    private fun readObject(file: File): JsonObject? = try {
        if (file.exists()) json.parseToJsonElement(file.readText()).jsonObject else null
    } catch (t: Throwable) {
        null
    }

    /** 值渲染：对象/数组用带缩进 JSON，标量直接转字符串。 */
    private fun formatValue(el: JsonElement): String =
        if (el is JsonObject || el is kotlinx.serialization.json.JsonArray) {
            pretty.encodeToString(JsonElement.serializer(), el)
        } else {
            el.jsonPrimitive.content
        }
}
