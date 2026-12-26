package com.pyassist.data

import android.content.Context
import com.pyassist.api.VectorDbApi
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/** 一条向量记忆（管理界面展示投影；id 为主键字符串——zvec 时代 pk 是 md5/m<id> 等字符串）。 */
data class VectorMemoryEntry(
    val id: String,
    val kind: String,
    val content: String,
    val meta: String,
    val hits: Int,
    val updatedAt: Long,
    /** 所在空间（agent/webapp:xx/shared:xx/script:N）。 */
    val space: String = "agent",
    /** 所在库：main=主库（本地哈希 256 维）/ sem=语义库（云端嵌入）/ legacy=旧 SQLite。 */
    val library: String = "main"
)

/** 向量记忆库分类统计。 */
data class VectorMemoryStats(val total: Int, val byKind: Map<String, Int>)

/** meta JSON 里的来源标记（agent=机内助手写入 / mcp=外部 AI 经 MCP 写入 / 其他自定义）；
 *  无 source 键或坏 JSON → null。kotlinx 实现（org.json 在本地单测是桩会抛异常）。 */
internal fun sourceOfMeta(meta: String): String? {
    if (meta.isBlank()) return null
    val o = try {
        kotlinx.serialization.json.Json.parseToJsonElement(meta) as? kotlinx.serialization.json.JsonObject
    } catch (_: Exception) {
        null
    } ?: return null
    return (o["source"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
        ?.takeIf { it.isNotEmpty() }
}

/** 条目按来源过滤（null 筛选=全部；来源缺失的条目只在「全部」出现）。纯函数，单测直调。 */
internal fun filterBySource(entries: List<VectorMemoryEntry>, source: String?): List<VectorMemoryEntry> =
    if (source == null) entries else entries.filter { sourceOfMeta(it.meta) == source }

/** 实际出现过的来源集合（动态收集，排序稳定：agent/mcp 在前，其余字母序）。纯函数，单测直调。 */
internal fun collectSources(entries: List<VectorMemoryEntry>): List<String> {
    val found = entries.mapNotNull { sourceOfMeta(it.meta) }.toSet()
    return listOf("agent", "mcp").filter { it in found } + (found - setOf("agent", "mcp")).sorted()
}

/** 引擎状态（native 可用 / 用户禁用 / 实际生效 / 版本 / 云端语义库：开启+维度+已建库）。 */
data class VectorEngineInfo(
    val nativeOk: Boolean, val disabled: Boolean, val effective: Boolean, val version: String,
    val semEnabled: Boolean = false, val semDims: Int = 0, val semReady: Boolean = false
)

/** 一个空间的配额配置快照（count=-1 表示引擎侧尚未统计；customized=有自定义配置，否则为默认值）。 */
data class SpaceQuotaInfo(
    val space: String,
    val maxEntries: Int,
    val policy: String,
    val count: Long,
    val customized: Boolean
)

/** 空间的 embedding 后端绑定（P5：backend=cloud|local，dims 为绑定维度，lib 为所在语义库目录）。 */
data class SpaceBindingInfo(
    val space: String,
    val backend: String,
    val model: String,
    val dims: Int,
    val lib: String
) {
    /** 展示用后端标签（与 pyext/embedder._backend_label 同口径）。 */
    val backendLabel: String
        get() = when (backend) {
            "cloud" -> "云端"
            "local" -> "本地 bge"
            else -> backend
        }
}

/**
 * Agent 持久向量记忆库的 Kotlin 管理面（P2：从直连 SQLite 换成 zvec 引擎面 VectorDbApi）。
 * 主进程与 :py 共用同一 collection——引擎按操作持句柄 + 锁竞争重试（VectorDbApi 内部处理）。
 * zvec 不可用/被禁用时本面只读旧 SQLite（agent_memory.db，降级期间 :py 双写保温）。
 */
@Singleton
class VectorMemoryStore @Inject constructor(@ApplicationContext private val ctx: Context) {

    private val api = VectorDbApi(ctx)

    fun engineInfo(): VectorEngineInfo {
        val o = JSONObject(api.engineInfo())
        return VectorEngineInfo(
            nativeOk = o.optBoolean("native"),
            disabled = o.optBoolean("disabled"),
            effective = o.optBoolean("effective"),
            version = o.optString("version"),
            semEnabled = o.optBoolean("sem_enabled"),
            semDims = o.optInt("sem_dims"),
            semReady = o.optBoolean("sem_ready")
        )
    }

    fun setEngineDisabled(disabled: Boolean) = api.setDisabled(disabled)

    /** 全部已知空间的配额快照（agent/script:N/webapp:* /shared:*；纯 prefs，降级期可读）。 */
    fun spaceQuotas(): List<SpaceQuotaInfo> {
        val arr = org.json.JSONArray(api.spaceList())
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SpaceQuotaInfo(
                space = o.optString("space"),
                maxEntries = o.optInt("maxEntries"),
                policy = o.optString("policy"),
                count = o.optLong("count", -1),
                customized = o.optBoolean("customized")
            )
        }
    }

    /** 配置空间配额（policy=reject|evict_lru；非法值由 VectorDbApi 校验上抛）。 */
    fun setQuota(space: String, maxEntries: Int, policy: String) =
        api.setSpaceQuota(space, maxEntries, policy)

    /** 全部空间的 embedding 后端绑定（space → 绑定；未绑定的空间不在表内）。 */
    fun spaceBindings(): Map<String, SpaceBindingInfo> {
        val o = JSONObject(api.spaceBindings())
        val out = mutableMapOf<String, SpaceBindingInfo>()
        for (k in o.keys()) {
            val b = o.optJSONObject(k) ?: continue
            out[k] = SpaceBindingInfo(
                space = k,
                backend = b.optString("backend"),
                model = b.optString("model"),
                dims = b.optInt("dims"),
                lib = b.optString("lib")
            )
        }
        return out
    }

    /** 清除空间自定义配额（回落默认 500/evict_lru）。 */
    fun resetQuota(space: String) = api.clearSpaceQuota(space)

    /** 库是否存在数据（zvec 或旧 SQLite 任一）。 */
    fun exists(): Boolean = runCatching { stats().total > 0 }.getOrDefault(false) ||
        java.io.File(ctx.filesDir, "agent_memory.db").exists()

    /** 分类统计（多库合并后的全局口径；条目列表按筛选走 queryAll）。 */
    fun stats(): VectorMemoryStats {
        val entries = if (api.available()) queryAll(limit = 5000) else query(limit = 5000)
        val byKind = entries.groupingBy { it.kind }.eachCount()
        return VectorMemoryStats(entries.size, byKind)
    }

    // ─── 多库视图（P4 后：主库 256 维哈希 + 语义库云端向量并存） ───

    /**
     * 双库合并扫描：rawScan(main) + rawScan(sem) 按 (space,pk) 去重——同键取语义库副本
     * （重建迁移后它是较新的一份）。降级（zvec 不可用/被禁用）回退 query() 的旧通道。
     * spaceFilter 非空时只留该空间；kind/search 客户端过滤（与 scan 同语义）。
     */
    fun queryAll(kind: String? = null, search: String? = null, spaceFilter: String? = null, limit: Int = 800): List<VectorMemoryEntry> {
        if (!api.available()) {
            return query(kind, search, limit)  // 降级通道（agent 空间/旧 SQLite）
        }
        val merged = mergeScanResults(
            org.json.JSONArray(api.rawScan("main", null, 5000)),
            org.json.JSONArray(api.rawScan("sem", null, 5000))
        )
        val q = search?.trim().orEmpty()
        return merged
            .filter { spaceFilter.isNullOrBlank() || it.space == spaceFilter }
            .filter { kind.isNullOrBlank() || it.kind == kind }
            .filter { q.isEmpty() || it.content.contains(q) }
            .sortedByDescending { it.updatedAt }
            .take(limit)
    }

    /** 空间清单（扫描真值计数，非 prefs 近似计数器）：[(space, count)] 按条数降序。 */
    fun spaces(): List<Pair<String, Int>> {
        if (!api.available()) return listOf(SPACE_AGENT to (stats().total))
        val merged = mergeScanResults(
            org.json.JSONArray(api.rawScan("main", null, 5000)),
            org.json.JSONArray(api.rawScan("sem", null, 5000))
        )
        return merged.groupingBy { it.space }.eachCount()
            .entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    /** 条目列表（updated_at 倒序；kind/search 可选过滤）。 */
    fun query(kind: String? = null, search: String? = null, limit: Int = 500): List<VectorMemoryEntry> {
        if (api.available()) {
            val arr = org.json.JSONArray(api.scan(SPACE_AGENT, kind, search, limit))
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                VectorMemoryEntry(
                    id = o.optString("pk"),
                    kind = o.optString("kind"),
                    content = o.optString("content"),
                    meta = o.optString("meta"),
                    hits = o.optInt("hits"),
                    updatedAt = o.optLong("updated_at")
                )
            }
        }
        return legacyQuery(kind, search, limit)
    }

    /** 删除单条；zvec 生效删 zvec，降级删旧 SQLite。返回删除条数。 */
    fun delete(id: String): Int {
        if (api.available()) {
            return api.forget(org.json.JSONArray().put(id).toString(), SPACE_AGENT)
        }
        return legacyDelete(id.toLongOrNull() ?: id.removePrefix("m").toLongOrNull() ?: return 0)
    }

    /** 降级通道：运行召回基准（internal:vdbbench，:py 侧新旧引擎 A/B），返回 logId。 */
    // 基准执行走 ExecutionBus，由 Screen 侧发起（Store 不持有总线依赖）。

    // ─── 旧 SQLite 通道（降级期/历史数据；agent_memory.db 由 memdb SQLite 后端双写保温） ───

    private fun legacyQuery(kind: String?, search: String?, limit: Int): List<VectorMemoryEntry> {
        val file = java.io.File(ctx.filesDir, "agent_memory.db")
        if (!file.exists()) return emptyList()
        return try {
            android.database.sqlite.SQLiteDatabase.openDatabase(
                file.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
            ).use { db ->
                val sql = StringBuilder(
                    "SELECT id, kind, content, IFNULL(meta,''), IFNULL(hits,0), " +
                        "COALESCE(updated_at, created_at, 0) FROM memories")
                val args = mutableListOf<String>()
                if (!kind.isNullOrBlank()) {
                    sql.append(" WHERE kind = ?")
                    args += kind
                }
                val q = search?.trim().orEmpty()
                if (q.isNotEmpty()) {
                    sql.append(if (args.isEmpty()) " WHERE" else " AND").append(" content LIKE ?")
                    args += "%$q%"
                }
                sql.append(" ORDER BY COALESCE(updated_at, created_at, 0) DESC LIMIT ?")
                args += limit.toString()
                db.rawQuery(sql.toString(), args.toTypedArray()).use { c ->
                    val out = mutableListOf<VectorMemoryEntry>()
                    while (c.moveToNext()) {
                        out += VectorMemoryEntry(
                            id = "m" + c.getLong(0),
                            kind = c.getString(1) ?: "",
                            content = c.getString(2) ?: "",
                            meta = c.getString(3) ?: "",
                            hits = c.getInt(4),
                            updatedAt = c.getLong(5)
                        )
                    }
                    out
                }
            }
        } catch (e: Exception) {
            throw IllegalStateException("降级库读取失败：${e.message}", e)
        }
    }

    private fun legacyDelete(id: Long): Int {
        val file = java.io.File(ctx.filesDir, "agent_memory.db")
        if (!file.exists()) return 0
        return android.database.sqlite.SQLiteDatabase.openDatabase(
            file.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
        ).use { db ->
            db.delete("memories", "id = ?", arrayOf(id.toString()))
        }
    }

    companion object {
        /** Agent 全局空间（与 pyext/memdb.ZvecMemoryDB._SPACE 同词）。 */
        private const val SPACE_AGENT = "agent"

        /**
         * 双库扫描结果合并（纯函数，JVM 可测）：sem 在后覆盖同 (space,pk) 的 main 条目。
         * 返回按 updatedAt 未排序的全量列表（排序在调用方）。
         */
        internal fun mergeScanResults(
            main: org.json.JSONArray, sem: org.json.JSONArray
        ): List<VectorMemoryEntry> {
            fun toEntry(o: org.json.JSONObject, lib: String) = VectorMemoryEntry(
                id = o.optString("pk"),
                kind = o.optString("kind"),
                content = o.optString("content"),
                meta = o.optString("meta"),
                hits = o.optInt("hits"),
                updatedAt = o.optLong("updated_at"),
                space = o.optString("space"),
                library = lib
            )
            val byKey = LinkedHashMap<Pair<String, String>, VectorMemoryEntry>()
            for (i in 0 until main.length()) {
                val e = toEntry(main.getJSONObject(i), "main")
                byKey[e.space to e.id] = e
            }
            for (i in 0 until sem.length()) {
                val e = toEntry(sem.getJSONObject(i), "sem")
                byKey[e.space to e.id] = e  // 同键覆盖：语义库副本为准
            }
            return byKey.values.toList()
        }
    }
}
