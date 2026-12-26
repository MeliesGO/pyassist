package com.pyassist.api

import android.content.Context
import android.util.Log
import com.pyassist.data.HashEmbed
import com.pyassist.data.QuotaDecision
import com.pyassist.data.StateStore
import com.pyassist.data.SpaceQuota
import com.pyassist.data.VectorDbQuota
import com.pyassist.data.VectorRow
import com.pyassist.data.VectorStore
import com.pyassist.data.ScoredRow
import com.pyassist.engine.zvec.ZvecMigrator
import org.json.JSONArray
import org.json.JSONObject

/**
 * 向量数据库桥接面（pyassist.vdb 的 Kotlin 端）：空间路由 + 配额闸门 + **SQLite 存储内核**（2026-11 完全弃用 zvec）。
 *
 * 存储：[VectorStore]（`filesDir/vdb.db` 单表，(space, pk) 主键，向量按行存 dim 可混维）。
 * zvec 存量由 [ZvecMigrator] 在 prewarm 时带向量一次性收编；zvec 本体仅剩迁移器在用（随 S3 摘除）。
 *
 * 双库读写语义（P4 云端 embedding）保留：webapp:/shared: 走语义后端（绑定/配置决定 dims），
 * 其余（agent/script:）恒本地哈希 256 维；256 维保底行与语义行同表共存——稠密腿按行 dim
 * 自然分流（同维才打分），FTS 腿全量，旧「主库保底回退副本」不再需要独立库。
 *
 * 检索契约与旧 zvec 时代一致：recall() 稠密腿 score=余弦距离（0=完全相同）、关键词腿 score 越大越相关
 * （融合在 Python 侧 vdb.recall_fused / 本类 recallText 做）。
 *
 * 空间→后端绑定（P5，与 pyext/embedder 同构）：语义空间记创建时实际生效后端到
 * filesDir/state.db（domain=vdb_space_bind；旧 vdb_space_bind.json 首次读取幂等导入），
 * 路由一律绑定优先；切换全局默认只影响新建空间。
 *
 * 方法签名保持 Chaquopy 友好（String/int/bool），错误以 RuntimeException 上抛。
 */
class VectorDbApi(private val ctx: Context) {

    private val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val store: VectorStore = VectorStore.get(ctx)

    fun available(): Boolean = !prefs.getBoolean(KEY_DISABLED, false)

    fun setDisabled(disabled: Boolean) {
        prefs.edit().putBoolean(KEY_DISABLED, disabled).apply()
    }

    fun disabled(): Boolean = prefs.getBoolean(KEY_DISABLED, false)

    /** SQLite 内核恒可用（旧 zvec native 门的语义随 zvec 摘除）。 */
    fun nativeAvailable(): Boolean = true

    fun version(): String = "sqlite"

    /**
     * 后台预热（P1 挂载点保留）：zvec 存量一次性收编（迁移器自带进程锁与幂等）+
     * 存量语义空间绑定推断。失败仅记日志（下次操作惰性重试）。
     */
    fun prewarm() {
        runCatching { ZvecMigrator.migrate(ctx) }
            .onFailure { Log.w(TAG, "zvec 收编失败（下次预热重试）: ${it.message}") }
            .onSuccess { if (it.isNotEmpty()) Log.i(TAG, it) }
        // 收编全部终态后统一清理旧库残留（原目录 + 历史 .corrupt.bak 套娃/.prevrebuild），回收磁盘；
        // 不依赖 native 可用性（.so 可能不在包内），只读 done 记录 + 文件操作，持迁移锁跨进程互斥
        runCatching { ZvecMigrator.reclaimLegacy(ctx) }
            .onFailure { Log.w(TAG, "zvec 残留清理失败（下次预热重试）: ${it.message}") }
            .onSuccess { if (it.isNotEmpty()) Log.i(TAG, it) }
        runCatching { inferLegacyBindings() }
            .onFailure { Log.w(TAG, "存量绑定推断失败（下次惰性推断）: ${it.message}") }
    }

    /** 兼容旧调用面：SQLite 内核无句柄缓存，幂等空操作。 */
    fun invalidateCache() = Unit

    // ─── 空间→后端绑定（P5；与 pyext/embedder 同构，state.db domain=vdb_space_bind 双进程共享） ───
    // 每个语义空间记下创建时实际生效的后端（backend+model+dims+lib）；lib 字段自 zvec 起为
    // 历史遗留（单表后不参与路由），解析保留以兼容旧绑定记录。

    /** 读绑定（每次直读 state.db：双进程共享不缓存；损坏/缺失 → 空）。first=libs 维度钉住，second=空间绑定。 */
    private fun loadBindings(): Pair<Map<String, Int>, Map<String, SpaceBinding>> =
        parseBindings(runCatching {
            StateStore.get(ctx).getJson(
                StateStore.domainVdbSpaceBind(), StateStore.vdbSpaceBindFile(ctx), "{}"
            )
        }.getOrNull())

    /** 空间的绑定记录（无语义空间/未绑定 → null）。 */
    internal fun bindingOf(space: String?): SpaceBinding? =
        if (space == null || !isSemSpace(space)) null else loadBindings().second[space]

    /** 绑定读-改-写（事务内更新 state_kv；失败仅记日志——调用方路径有旧行为兜底）。 */
    private fun mutateBindFile(mutate: (JSONObject) -> Unit) {
        runCatching {
            StateStore.get(ctx).mutateJson(
                StateStore.domainVdbSpaceBind(), StateStore.vdbSpaceBindFile(ctx), "{}"
            ) { cur ->
                val root = runCatching { JSONObject(cur) }.getOrDefault(JSONObject())
                if (!root.has("version")) root.put("version", 1)
                mutate(root)
                root.toString()
            }
        }.onFailure { Log.w(TAG, "绑定写入失败: ${it.message}") }
    }

    private fun saveBinding(space: String, b: SpaceBinding) = mutateBindFile { root ->
        val spaces = root.optJSONObject("spaces") ?: JSONObject().also { root.put("spaces", it) }
        spaces.put(space, b.toJson())
    }

    /**
     * Python→Kotlin：空间绑定查询 + 存量推断（embedder 嵌入 query 前调用，保证首次读就走对后端）。
     * 已有绑定直接返回；无绑定的语义空间且库内确有该空间条目 → 按行维度推断
     * （512→local/bge，其它语义维度→cloud，模型名取当前云端配置）并持久化；否则返回 ""。
     */
    fun spaceBinding(space: String): String {
        bindingOf(space)?.let { return it.toJson().toString() }
        if (!isSemSpace(space)) return ""
        val dim = store.dimOf(space) ?: return ""
        if (dim == VectorStore.HASH_DIM) return "" // 哈希保底行不代表语义后端
        val local = dim == LOCAL_EMBED_DIMS
        val b = SpaceBinding(
            backend = if (local) "local" else "cloud",
            model = if (local) LOCAL_MODEL_NAME else embCfg()?.optString("model").orEmpty(),
            dims = dim, lib = DIR_SEM
        )
        saveBinding(space, b)
        Log.i(TAG, "存量空间 $space 推断绑定：${b.backend} · ${b.dims} 维")
        return b.toJson().toString()
    }

    /** 管理界面：全部空间绑定（{space:{backend,model,dims,lib}}；无绑定文件 → 空对象）。 */
    fun spaceBindings(): String {
        val out = JSONObject()
        loadBindings().second.forEach { (s, b) -> out.put(s, b.toJson()) }
        return out.toString()
    }

    /** 已知语义空间的存量绑定推断（预热时批量做，首次查询不再付扫描成本）。 */
    private fun inferLegacyBindings() {
        val spaces = sortedSetOf<String>()
        spaces += store.spaceCounts().keys
        prefs.all.keys.forEach { k ->
            when {
                k.startsWith("quota_") -> spaces += k.removePrefix("quota_")
                k.startsWith("cnt_") -> spaces += k.removePrefix("cnt_")
            }
        }
        val bound = loadBindings().second
        for (s in spaces) {
            if (s in bound) continue
            runCatching { spaceBinding(s) } // 逐个惰性推断（内部有 isSemSpace/维度守卫）
        }
    }

    /** 云端 embedding 配置（state.db domain=embedding_config，设置页写入；读失败=未启用）。 */
    private fun embCfg(): JSONObject? = runCatching {
        val raw = StateStore.get(ctx).getJson(
            StateStore.domainEmbeddingConfig(), StateStore.embeddingConfigFile(ctx), "{}"
        )
        JSONObject(raw)
    }.getOrNull()

    private fun semEnabled(): Boolean =
        embCfg()?.let { it.optBoolean("enabled") && it.optString("url").isNotBlank() && it.optString("model").isNotBlank() } == true

    private fun semDims(): Int = embCfg()?.optInt("dims", 1024) ?: 1024

    /** 语义空间族（webapp:/shared:）判定；与 pyext/embedder.is_sem_space 同契约。 */
    private fun isSemSpace(space: String?): Boolean =
        space != null && (space.startsWith("webapp:") || space.startsWith("shared:"))

    /** 把 embedding 配置的 dims 纠正为 [actual]（state_kv 事务写；失败静默）。 */
    private fun correctSemDims(actual: Int) {
        runCatching {
            StateStore.get(ctx).mutateJson(
                StateStore.domainEmbeddingConfig(), StateStore.embeddingConfigFile(ctx), "{}"
            ) { cur ->
                val cfg = runCatching { JSONObject(cur) }.getOrNull() ?: return@mutateJson cur
                cfg.put("dims", actual)
                cfg.toString()
            }
        }
    }

    // ─── 写入 ───

    /**
     * Python→Kotlin：写入/更新一条向量记忆。space 白名单校验（防 filter 注入）；
     * 超限按空间配额策略 reject（返回 "rejected_quota"）或 evict_lru（淘汰最旧后放行）。
     * vecJson = float 的 JSON 数组字符串（桥边界统一 JSON，规避 Chaquopy 数组映射歧义）。
     * @return "ok" | "rejected_quota"
     */
    fun remember(
        pk: String, space: String, kind: String, content: String?, meta: String?,
        hits: Int, updatedAt: Long, vecJson: String
    ): String {
        require(VectorDbQuota.isValidSpace(space)) { "非法空间名：$space" }
        val parsed = parseVecAny(vecJson)
        // 自愈：语义空间的向量实际维度与配置 dims 不符（用户改错 dims / 换模型未重建）——
        // 以向量实际维度纠正配置（与 vdbrebuild 探针同语义：以模型实际产出为准）。
        // P5：已绑定空间不动全局配置（维度归绑定记录管；正常路径 embedder 已按绑定维度嵌入）
        if (bindingOf(space) == null && semEnabled() && isSemSpace(space) &&
            parsed.size != semDims() && parsed.size != VectorStore.HASH_DIM
        ) {
            correctSemDims(parsed.size)
        }
        return rememberWithVec(pk, space, kind, content, meta, hits, updatedAt, parsed, keepHits = false)
    }

    /**
     * Kotlin 侧文本级写入（WebApp 桥 / MCP 等原生调用方用，不经 Chaquopy）：嵌入本地算
     * （HashEmbed 与 memdb._embed 同算法，跨语言同向量空间）；pk 缺省 = 内容 MD5 前 16 位
     * （与 pyassist/vdb.py 同约定，同内容天然去重不膨胀）。
     * @return {"status": "ok"|"rejected_quota", "pk": "<实际主键>"}
     */
    fun rememberText(space: String, kind: String, content: String, meta: String?, pk: String? = null): String {
        val c = content.trim().take(500)
        require(c.isNotEmpty()) { "内容为空" }
        require(VectorDbQuota.isValidSpace(space)) { "非法空间名：$space" }
        val realPk = pk?.trim()?.takeIf { it.isNotEmpty() } ?: md5Hex16(c)
        val vec = HashEmbed.embed(c) ?: throw IllegalArgumentException("内容无有效特征（CJK/ASCII 词元）")
        // 256 维哈希写语义空间 = 离线保底行（同表共存，稠密腿按 dim 分流；重建语义索引时重嵌搬正）
        val status = rememberWithVec(
            realPk, space, kind.trim().ifEmpty { "knowledge" }, c, meta,
            0, System.currentTimeMillis() / 1000, vec, keepHits = true
        )
        return JSONObject().put("status", status).put("pk", realPk).toString()
    }

    /**
     * @param keepHits true（rememberText 路径）时：同 pk 覆盖更新保留旧 hits（掌握度/反馈计数不被
     * 清零），且覆盖不占配额新名额；false（Python remember 路径）则 hits 以调用方显式传值为准。
     */
    private fun rememberWithVec(
        pk: String, space: String, kind: String, content: String?, meta: String?,
        hits: Int, updatedAt: Long, vec: FloatArray, keepHits: Boolean
    ): String {
        val quota = quotaOf(space)
        var current = countOf(space)
        if (current < 0) {
            // 计数缺失：惰性统计一次（空间规模有配额上限，一次扫描可承受）
            current = store.scan(space, null, null, quota.maxEntries + 1).size.toLong()
        }
        // 覆盖更新不占新名额：只有「keepHits 路径 且 该 (space,pk) 已存在」才记 0。
        // 旧写法 `if (keepHits) 0 else 1` 让 rememberText（恒 keepHits）的全新条目也不占名额、不计数，
        // WebApp 桥/MCP 写入因此永远绕过配额（重构回归，旧版有存在性判断）。
        val incoming = incomingFor(keepHits, keepHits && store.exists(space, pk))
        when (val d = VectorDbQuota.decide(current, quota, incoming)) {
            is QuotaDecision.Reject -> return "rejected_quota"
            is QuotaDecision.Evict -> {
                val entries = store.scan(space, null, null, quota.maxEntries + 1)
                val candidates = entries.map { Triple(it.pk, it.hits, it.updatedAt) }
                val evictPks = VectorDbQuota.evictCandidates(candidates, d.evictCount)
                if (evictPks.isNotEmpty()) {
                    val removed = store.forget(evictPks, space)
                    current -= removed
                }
            }
            QuotaDecision.Accept -> Unit
        }
        store.upsert(pk, space, kind, content, meta, hits.toLong(), updatedAt, vec, keepHits = keepHits)
        setCount(space, current + incoming)
        return "ok"
    }

    /** Kotlin 侧文本级混合召回（WebApp 桥/MCP 用）：稠密（余弦距离→相似度 0.7）+ 关键词（Jaccard 归一 0.3）
     * 双路融合，权重与阈值语义与旧实现一致（不含 agent 记忆专属的 completed 反馈调整）。
     * 无特征查询直接返回空（同 memdb 守卫）。
     * @return JSON 数组 [{pk,score,kind,content,meta,hits,updated_at}]，score=融合相似度降序；
     *         meta 为合法 JSON 时解析为对象/数组，否则原样字符串（空→空对象）。
     */
    fun recallText(query: String, space: String, topk: Int, minScore: Double = 0.12): String {
        require(VectorDbQuota.isValidSpace(space)) { "非法空间名：$space" }
        val q = query.trim()
        val vec = HashEmbed.embed(q) ?: return "[]"
        val k = topk.coerceIn(1, 100)
        val fetch = maxOf(k * 2, 6)
        val dense = LinkedHashMap<String, Pair<VectorRow, Double>>()
        val fts = LinkedHashMap<String, Pair<VectorRow, Double>>()
        // 稠密腿（score=距离 → 相似度 clamp [0,1]，同维行才参赛）
        for (r in store.recallDense(vec, space, fetch)) {
            val sim = (1.0 - r.score).coerceIn(0.0, 1.0)
            val old = dense[r.row.pk]
            if (old == null || sim > old.second) dense[r.row.pk] = r.row to sim
        }
        // 关键词腿：score 越大越相关，取每 pk 最大值后统一按本批最大值归一化
        for (r in store.recallFts(q, space, fetch)) {
            val old = fts[r.row.pk]
            if (old == null || r.score > old.second) fts[r.row.pk] = r.row to r.score
        }
        val maxFts = fts.values.maxOfOrNull { it.second } ?: 0.0
        val merged = LinkedHashMap<String, Pair<VectorRow, Double>>()
        for ((pk, p) in dense) merged[pk] = p.first to 0.7 * p.second
        for ((pk, p) in fts) {
            val norm = if (maxFts > 0) p.second / maxFts else 0.0
            merged[pk] = p.first to ((merged[pk]?.second ?: 0.0) + 0.3 * norm)
        }
        val out = JSONArray()
        merged.entries
            .filter { it.value.second >= minScore }
            .sortedByDescending { it.value.second }
            .take(k)
            .forEach { (pk, p) ->
                val row = p.first
                out.put(JSONObject()
                    .put("pk", pk)
                    .put("score", Math.round(p.second * 1000.0) / 1000.0)
                    .put("kind", row.kind)
                    .put("content", row.content)
                    .put("meta", parseMeta(row.meta))
                    .put("hits", row.hits)
                    .put("updated_at", row.updatedAt))
            }
        return out.toString()
    }

    /**
     * Python→Kotlin：混合召回。vecJson（稠密向量）与 ftsText（全文检索）至少给一个；
     * space 非空时按空间过滤。返回 JSON 数组字符串（pk/score/space/kind/content/meta/hits/updated_at）。
     * 契约：稠密腿 score 是**余弦距离**（0=完全相同），关键词腿 score 越大越相关——
     * 相似度换算/混合打分在 Python 适配层做（vdb.recall_fused）。都给则两路各自返回由调用方融合。
     */
    fun recall(vecJson: String?, ftsText: String?, space: String?, topk: Int): String {
        if (!space.isNullOrBlank()) require(VectorDbQuota.isValidSpace(space)) { "非法空间名：$space" }
        val parsed = vecJson?.takeIf { it.isNotBlank() }?.let { parseVecAny(it) }
        require(parsed != null || !ftsText.isNullOrBlank()) { "vec 与 ftsText 至少给一个" }
        val k = topk.coerceIn(1, 1000)
        val out = JSONArray()
        fun emit(row: VectorRow, score: Double) {
            out.put(JSONObject()
                .put("pk", row.pk)
                .put("score", score)
                .put("space", row.space)
                .put("kind", row.kind)
                .put("content", row.content)
                .put("meta", row.meta)
                .put("hits", row.hits)
                .put("updated_at", row.updatedAt))
        }
        parsed?.let { v -> store.recallDense(v, space, k).forEach { emit(it.row, it.score) } }
        ftsText?.takeIf { it.isNotBlank() }?.let { q ->
            store.recallFts(q, space, k).forEach { emit(it.row, it.score) }
        }
        return out.toString()
    }

    // ─── 删除 ───

    /** Python→Kotlin：按主键删除（pksJson = 字符串数组 JSON；space 非空时限定空间）。返回实际删除条数。 */
    fun forget(pksJson: String, space: String?): Int {
        val arr = JSONArray(pksJson)
        if (arr.length() == 0) return 0
        if (!space.isNullOrBlank()) require(VectorDbQuota.isValidSpace(space)) { "非法空间名：$space" }
        val pks = (0 until arr.length()).map { arr.getString(it) }
        val removed = store.forget(pks, space)
        if (!space.isNullOrBlank() && removed > 0 && countOf(space) >= 0) {
            setCount(space, (countOf(space) - removed).coerceAtLeast(0))
        }
        return removed
    }

    // ─── 配额 ───

    private fun quotaOf(space: String): SpaceQuota =
        SpaceQuota.fromJson(prefs.getString("quota_$space", null))

    /** 空间计数（近似值：写入 +1/删除 -N，upsert 覆盖会轻微高估——只会更早触发淘汰，不丢数据）。 */
    private fun countOf(space: String): Long = prefs.getLong("cnt_$space", -1L)

    private fun setCount(space: String, v: Long) {
        prefs.edit().putLong("cnt_$space", v).apply()
    }

    /** Python→Kotlin：配置空间配额（maxEntries>0；policy=reject|evict_lru）。 */
    fun setSpaceQuota(space: String, maxEntries: Int, policy: String) {
        require(VectorDbQuota.isValidSpace(space)) { "非法空间名：$space" }
        require(maxEntries > 0) { "maxEntries 必须 >0" }
        val q = SpaceQuota(maxEntries, policy)
        prefs.edit().putString("quota_$space", q.toJson()).apply()
    }

    /** Python→Kotlin：全部空间配额配置（JSON：{space:{maxEntries,policy}}，含计数快照）。 */
    fun spaceQuotas(): String {
        val out = JSONObject()
        prefs.all.keys.filter { it.startsWith("quota_") }.forEach { k ->
            val space = k.removePrefix("quota_")
            val q = quotaOf(space)
            out.put(space, JSONObject(q.toJson()).put("count", countOf(space)))
        }
        return out.toString()
    }

    /**
     * 管理界面：全部已知空间清单（quota_/cnt_ 键并集 + 库内实有空间 + 恒含 agent），
     * JSON 数组 [{space,maxEntries,policy,count,customized}]；count=-1 表示尚未统计。
     */
    fun spaceList(): String {
        val spaces = sortedSetOf("agent")
        prefs.all.keys.forEach { k ->
            when {
                k.startsWith("quota_") -> spaces += k.removePrefix("quota_")
                k.startsWith("cnt_") -> spaces += k.removePrefix("cnt_")
            }
        }
        spaces += store.spaceCounts().keys
        val out = JSONArray()
        for (s in spaces) {
            val q = quotaOf(s)
            val cnt = countOf(s).takeIf { it >= 0 } ?: store.spaceCounts()[s]?.toLong() ?: -1L
            out.put(JSONObject()
                .put("space", s)
                .put("maxEntries", q.maxEntries)
                .put("policy", q.policy)
                .put("count", cnt)
                .put("customized", prefs.contains("quota_$s")))
        }
        return out.toString()
    }

    /** 管理界面：清除空间自定义配额（回落默认 500/evict_lru）。 */
    fun clearSpaceQuota(space: String) {
        prefs.edit().remove("quota_$space").apply()
    }

    // ─── 统计 / 浏览 ───

    /** Python→Kotlin：总量统计（精确 COUNT）。 */
    fun stats(): String {
        val (total, _) = store.counts()
        return JSONObject()
            .put("total", total)
            .put("engine", "sqlite")
            .put("version", version())
            .toString()
    }

    /** 管理界面：空间条目列表（updated_at 倒序；search 对 content 子串过滤；kind 精确过滤）。 */
    fun scan(space: String?, kind: String?, search: String?, limit: Int): String {
        if (!space.isNullOrBlank()) require(VectorDbQuota.isValidSpace(space)) { "非法空间名：$space" }
        val rows = store.scan(space, kind, search, limit)
        val out = JSONArray()
        for (row in rows) {
            out.put(JSONObject()
                .put("pk", row.pk)
                .put("space", row.space)
                .put("kind", row.kind)
                .put("content", row.content)
                .put("meta", row.meta)
                .put("hits", row.hits)
                .put("updated_at", row.updatedAt))
        }
        return out.toString()
    }

    /** 引擎信息（管理界面展示）。 */
    fun engineInfo(): String = JSONObject()
        .put("native", true)   // SQLite 内核恒可用（字段名沿用旧契约）
        .put("disabled", disabled())
        .put("effective", available())
        .put("version", version())
        .put("sem_enabled", semEnabled())
        .put("sem_dims", semDims())
        .put("sem_ready", store.scanDim(null, null, semanticOnly = true, limit = 1).isNotEmpty())
        .toString()

    /** Python→Kotlin：迁移批量写入（不逐条落盘）；pk 冲突覆盖，幂等。按行 vec 维度原样入库。 */
    fun batchUpsert(docs: String): Int {
        val arr = JSONArray(docs)
        val list = ArrayList<VectorStore.BatchDoc>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val vecArr = o.getJSONArray("vec")
            val vec = FloatArray(vecArr.length()) { j -> vecArr.getDouble(j).toFloat() }
            list += VectorStore.BatchDoc(
                pk = o.getString("pk"), space = o.getString("space"),
                kind = o.optString("kind", "knowledge"),
                content = o.optString("content").ifEmpty { null },
                meta = o.optString("meta").ifEmpty { null },
                hits = o.optLong("hits"), updatedAt = o.optLong("updated_at"), vec = vec
            )
        }
        return store.upsertBatch(list)
    }

    // ─── 迁移原语（vdbrebuild 用；which 按维度族映射到单表） ───

    /**
     * 扫描指定族的全量条目（可限空间）。which 映射（纯函数 [rawDimFilterOf]）：
     * "main"/"zvec_vdb" → dim==256 行；"sem"/"zvec_vdb_sem" → 全部语义行（dim!=256）；
     * "zvec_vdb_sem_d<N>" → dim==N 行。返回条目带 lib 字段（按行 dim 派生，兼容旧调用面）。
     */
    fun rawScan(which: String, space: String?, limit: Int): String {
        if (!space.isNullOrBlank()) require(VectorDbQuota.isValidSpace(space)) { "非法空间名：$space" }
        val (dimFilter, semanticOnly) = rawDimFilterOf(which)
        val rows = store.scanDim(space, dimFilter, semanticOnly, limit.coerceIn(1, 5000))
        val out = JSONArray()
        for (row in rows) {
            out.put(JSONObject()
                .put("pk", row.pk)
                .put("space", row.space)
                .put("kind", row.kind)
                .put("content", row.content)
                .put("meta", row.meta)
                .put("hits", row.hits)
                .put("updated_at", row.updatedAt)
                .put("lib", libTagOf(row.dim)))
        }
        return out.toString()
    }

    /** 批量写入（which 不参与路由——单表按行 vec 维度入库；维度校验由行自身携带）。 */
    fun rawBatchUpsert(which: String, docs: String): Int = batchUpsert(docs)

    /**
     * 从指定维度族按 pk 删除（重建「移动」语义收尾用；同 pk 跨空间同族行亦在删除面——
     * 单表世界 upsert 已就地覆盖，此调用只兜「旧副本残留」场景）。
     */
    fun rawForget(which: String, pksJson: String): Int = rawForget(which, pksJson, null)

    /**
     * 同上，但限定空间（Python→Kotlin；Chaquopy 按参数个数选重载）。**重建路径必须传空间**：
     * pk=内容 md5，同内容会存在于多个空间，不限空间会误删重建空间之外的同 pk 行。
     */
    fun rawForget(which: String, pksJson: String, space: String?): Int {
        if (!space.isNullOrBlank()) require(VectorDbQuota.isValidSpace(space)) { "非法空间名：$space" }
        val (dimFilter, semanticOnly) = rawDimFilterOf(which)
        val arr = JSONArray(pksJson)
        val pks = (0 until arr.length()).map { arr.getString(it) }
        return store.forgetDim(pks, dimFilter, semanticOnly, space)
    }

    /** 不校验维度的解析（recall 路径先解析再按目标库维度决定稠密腿开关）。 */
    private fun parseVecAny(vecJson: String): FloatArray {
        val arr = JSONArray(vecJson)
        return FloatArray(arr.length()) { arr.getDouble(it).toFloat() }
    }

    private fun md5Hex16(s: String): String {
        val d = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** meta 字段出参整形：合法 JSON 解析为对象/数组，空→空对象，坏 JSON 原样字符串。 */
    private fun parseMeta(meta: String): Any =
        if (meta.isBlank()) {
            JSONObject()
        } else {
            runCatching { org.json.JSONTokener(meta).nextValue() }.getOrDefault(meta)
        }

    companion object {
        private const val TAG = "VectorDb"
        private const val PREFS = "vdb_spaces"
        private const val DIR_SEM = "zvec_vdb_sem"   // 历史遗留名（绑定文件 lib 字段沿用）
        private const val KEY_DISABLED = "vdb_disable"

        /**
         * 本次写入占几个配额名额（纯函数，JVM 可测）：仅「keepHits 路径 且 目标 (space,pk) 已存在」= 覆盖更新记 0，
         * 其余（含 keepHits 路径的全新条目）记 1。exists 只在 keepHits 时才有意义（调用方短路求值）。
         */
        internal fun incomingFor(keepHits: Boolean, exists: Boolean): Int = if (keepHits && exists) 0 else 1

        /** 本地后端模型名（与 pyext/embedder._LOCAL_MODEL_NAME 同词）。 */
        internal const val LOCAL_MODEL_NAME = "bge-small-zh-v1.5"

        /** 本地 bge 嵌入维度（与 UpyWorkerCore.LOCAL_EMBED_DIMS 同值）。 */
        private const val LOCAL_EMBED_DIMS = 512

        /**
         * raw* 迁移原语的 which → (dimFilter, semanticOnly)（纯函数，JVM 可测）：
         * main 族 → (256, false)；sem 族（"sem"/"zvec_vdb_sem"）→ (null, true)；
         * "zvec_vdb_sem_d<N>" → (N, false)；其余（含空串）→ (null, false) 全量。
         * 与 pyext/embedder.lib_for_dims 的命名契约一致（同一命名两端执行）。
         */
        internal fun rawDimFilterOf(which: String): Pair<Int?, Boolean> = when {
            which == "main" || which == "zvec_vdb" -> VectorStore.HASH_DIM to false
            which == "sem" || which == DIR_SEM -> null to true
            which.startsWith("${DIR_SEM}_d") -> {
                (which.removePrefix("${DIR_SEM}_d").toIntOrNull() ?: VectorStore.HASH_DIM) to false
            }
            else -> null to false
        }

        /** 行维度 → raw* 输出的 lib 标签（旧命名兼容：256→zvec_vdb，其余→zvec_vdb_sem_d<dims>）。 */
        internal fun libTagOf(dim: Int): String =
            if (dim == VectorStore.HASH_DIM) "zvec_vdb" else "${DIR_SEM}_d$dim"

        /**
         * 绑定文件解析（纯函数，JVM 可测；与 pyext/embedder._load_bind 同构宽容）。
         * 返回 (libs 维度钉住 map, 空间绑定 map)；缺键/坏 JSON/非法条目一律宽容跳过。
         */
        internal fun parseBindings(raw: String?): Pair<Map<String, Int>, Map<String, SpaceBinding>> {
            val libs = mutableMapOf<String, Int>()
            val spaces = mutableMapOf<String, SpaceBinding>()
            if (raw.isNullOrBlank()) return libs to spaces
            runCatching {
                val root = JSONObject(raw)
                root.optJSONObject("libs")?.let { l ->
                    for (k in l.keys()) l.optInt(k, 0).takeIf { it > 0 }?.let { libs[k] = it }
                }
                root.optJSONObject("spaces")?.let { s ->
                    for (k in s.keys()) {
                        val o = s.optJSONObject(k) ?: continue
                        val dims = o.optInt("dims", 0)
                        val backend = o.optString("backend")
                        val lib = o.optString("lib")
                        if (dims > 0 && backend.isNotBlank() && lib.isNotBlank()) {
                            spaces[k] = SpaceBinding(backend, o.optString("model"), dims, lib)
                        }
                    }
                }
            }
            return libs to spaces
        }

        /**
         * zvec open 失败是否为「库本身损坏」（迁移隔离判据）。
         * 匹配 zvec 恢复期确定性失败：recovery delete store failed（del.0 失踪前科）、
         * manifest/idmap 损坏、校验和错误。**排除** lock 竞争（多进程正常态，下次重试）。
         */
        internal fun isCorruptOpenError(t: Throwable): Boolean {
            val m = t.message.orEmpty().lowercase()
            if (m.contains("lock")) return false
            return m.contains("recovery") ||
                m.contains("delete store") ||
                m.contains("corrupt") ||
                m.contains("checksum") ||
                m.contains("manifest")
        }
    }
}

/** 空间→后端绑定记录（P5）：创建空间时实际生效的后端 + 维度 + 库目录（lib 历史遗留）。 */
internal data class SpaceBinding(
    val backend: String, val model: String, val dims: Int, val lib: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("backend", backend).put("model", model).put("dims", dims).put("lib", lib)
}
