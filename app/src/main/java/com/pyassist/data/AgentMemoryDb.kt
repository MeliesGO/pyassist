package com.pyassist.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** agent 记忆行（与 pyext/memdb memories 表同构；向量 256 维哈希）。 */
data class AgentRow(
    val id: Long,
    val kind: String,
    val content: String,
    val meta: String,
    val vec: FloatArray,
    val kws: Set<String>,
    val hits: Long,
    val updatedAt: Long
)

/** agent 召回结果行（score 语义与 memdb.recall 一致：融合相似度，越大越相关）。 */
data class AgentScored(val row: AgentRow, val score: Double)

/**
 * agent 私有记忆的 Kotlin 侧门面（P0-4 空间归一）：`filesDir/agent_memory.db`——
 * 与 pyext/memdb.MemoryDB **同一张表**（memories），双进程/双语言共读共写，
 * `vdb_*(space="agent")` 与 `memory_*` 因此指向同一真相源（治「删了还在/新记忆看不见」）。
 *
 * 打分公式与 memdb.recall 严格一致（[AgentScoring.score]，跨语言黄金用例对拍）：
 * score = 0.75·余弦 + 0.25·关键词重合(Jaccard) + meta 反馈权重(completed±0.05 / user_adj±0.4)；
 * 召回跳过 meta.status=expired/superseded（Dream 睡眠巩固只改状态不删行，scan 仍全量可见）。
 * 行主键外显为 `m<id>`（与 VectorMemoryStore.legacyQuery 同约定）。
 */
class AgentMemoryDb private constructor(ctx: Context) {

    private val lock = Any()
    private val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(
        File(ctx.filesDir, DB_NAME), null
    ).apply {
        // PRAGMA 会返回结果集，Android execSQL 不接受（SQLiteException），必须走 rawQuery
        rawQuery("PRAGMA busy_timeout=5000", null).use { it.moveToFirst() }
        // schema 与 pyext/memdb.MemoryDB.__init__ 严格一致（缺表才建；不改列）
        execSQL(
            "CREATE TABLE IF NOT EXISTS memories ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "kind TEXT NOT NULL,"
                + "content TEXT NOT NULL UNIQUE,"
                + "meta TEXT,"
                + "vec BLOB NOT NULL,"
                + "kws TEXT NOT NULL,"
                + "hits INTEGER DEFAULT 0,"
                + "created_at REAL, updated_at REAL)"
        )
        execSQL("CREATE INDEX IF NOT EXISTS idx_memories_kind ON memories(kind)")
    }

    /** 写入/更新（content UNIQUE 去重；hits=null 时覆盖保留旧 hits，同 memdb.remember 语义）。返回行 id。 */
    fun upsert(kind: String, content: String, meta: String?, updatedAt: Long = 0, hits: Long? = null): Long {
        val vec = HashEmbed.embed(content)
            ?: throw IllegalArgumentException("内容无有效特征（CJK/ASCII 词元）")
        val kws = HashEmbed.features(content).keys.joinToString(" ")
        val blob = VectorStore.vecToBlob(vec)
        val now = updatedAt.takeIf { it > 0 } ?: (System.currentTimeMillis() / 1000)
        synchronized(lock) {
            db.rawQuery("SELECT id FROM memories WHERE content = ?", arrayOf(content)).use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(0)
                    if (hits != null) {
                        db.execSQL(
                            "UPDATE memories SET kind=?, meta=?, vec=?, kws=?, hits=?, updated_at=? WHERE id=?",
                            arrayOf(kind.ifEmpty { "knowledge" }, meta, blob, kws, hits, now, id)
                        )
                    } else {
                        db.execSQL(
                            "UPDATE memories SET kind=?, meta=?, vec=?, kws=?, updated_at=? WHERE id=?",
                            arrayOf(kind.ifEmpty { "knowledge" }, meta, blob, kws, now, id)
                        )
                    }
                    return id
                }
            }
            db.execSQL(
                "INSERT INTO memories(kind, content, meta, vec, kws, hits, created_at, updated_at)"
                    + " VALUES(?,?,?,?,?,?,?,?)",
                arrayOf(kind.ifEmpty { "knowledge" }, content, meta, blob, kws, hits ?: 0L,
                    now.toDouble(), now.toDouble())
            )
            return db.compileStatement("SELECT last_insert_rowid()").simpleQueryForLong()
        }
    }

    /** 浏览（updated_at 降序；kind 精确过滤、search 对 content 子串过滤）。 */
    fun scan(kind: String?, search: String?, limit: Int): List<AgentRow> {
        val where = StringBuilder("1=1")
        val args = mutableListOf<String>()
        if (!kind.isNullOrBlank()) {
            where.append(" AND kind=?")
            args += kind
        }
        if (!search.isNullOrBlank()) {
            where.append(" AND content LIKE ?")
            args += "%$search%"
        }
        where.append(" ORDER BY COALESCE(updated_at, created_at, 0) DESC LIMIT ?")
        args += limit.coerceIn(1, 5000).toString()
        synchronized(lock) {
            db.rawQuery("SELECT $COLS FROM memories WHERE $where", args.toTypedArray())
                .use { c -> return c.readRows() }
        }
    }

    /** 语义检索（memdb.recall 同款打分；kinds=null 全类目）。返回融合分降序 top-k。 */
    fun recall(query: String, kind: String?, topK: Int, minScore: Double = 0.12): List<AgentScored> {
        if (HashEmbed.features(query).isEmpty()) return emptyList()
        synchronized(lock) {
            val rows = db.rawQuery("SELECT $COLS FROM memories", null).use { c -> c.readRows() }
            val out = ArrayList<AgentScored>()
            for (row in rows) {
                if (kind != null && row.kind != kind) continue
                if (!AgentScoring.isActive(row.meta)) continue
                val s = AgentScoring.score(query, row) ?: continue
                if (s >= minScore) out += AgentScored(row, s)
            }
            out.sortByDescending { it.score }
            val top = out.take(topK.coerceIn(1, 100))
            // hits+1（memdb.recall 同语义：命中即计掌握度）
            db.execSQL(
                "UPDATE memories SET hits = hits + 1 WHERE id IN (${top.joinToString(",") { "?" }})",
                top.map { it.row.id.toString() }.toTypedArray()
            )
            return top
        }
    }

    /** 按行 id 删。返回删除条数。 */
    fun forget(id: Long): Int = synchronized(lock) {
        db.execSQL("DELETE FROM memories WHERE id = ?", arrayOf(id.toString()))
        db.compileStatement("SELECT changes()").simpleQueryForLong().toInt()
    }

    /** 按内容删（vdb pk=m<id> 之外的 hex 摘要 pk 反查用；与 memdb.forget_contents 同语义）。 */
    fun forgetByContent(contents: List<String>): Int {
        if (contents.isEmpty()) return 0
        synchronized(lock) {
            db.execSQL(
                "DELETE FROM memories WHERE content IN (${contents.joinToString(",") { "?" }})",
                contents.toTypedArray()
            )
            return db.compileStatement("SELECT changes()").simpleQueryForLong().toInt()
        }
    }

    /** 规模统计（kind → count）。 */
    fun counts(): Pair<Int, Map<String, Int>> {
        val byKind = LinkedHashMap<String, Int>()
        var total = 0
        synchronized(lock) {
            db.rawQuery("SELECT kind, COUNT(*) FROM memories GROUP BY kind", null).use { c ->
                while (c.moveToNext()) {
                    val n = c.getInt(1)
                    byKind[c.getString(0)] = n
                    total += n
                }
            }
        }
        return total to byKind
    }

    private fun android.database.Cursor.readRows(): List<AgentRow> {
        val out = ArrayList<AgentRow>(count)
        while (moveToNext()) {
            val vb = getBlob(3)
            out += AgentRow(
                id = getLong(0), kind = getString(1), content = getString(2),
                meta = getString(4).orEmpty(), vec = VectorStore.blobToVec(vb),
                kws = getString(5).orEmpty().split(' ').filter { it.isNotEmpty() }.toSet(),
                hits = getLong(6), updatedAt = (getDouble(7)).toLong()
            )
        }
        return out
    }

    companion object {
        const val DB_NAME = "agent_memory.db"
        private const val COLS = "id, kind, content, vec, meta, kws, hits, COALESCE(updated_at, created_at, 0)"

        @Volatile
        private var instance: AgentMemoryDb? = null

        fun get(ctx: Context): AgentMemoryDb =
            instance ?: synchronized(this) {
                instance ?: AgentMemoryDb(ctx.applicationContext).also { instance = it }
            }
    }
}

/**
 * agent 记忆打分（pyext/memdb.recall 的 Kotlin 精确移植；黄金用例对拍防漂移）：
 * score = 0.75·余弦 + 0.25·关键词重合(Jaccard) + meta 反馈权重。纯函数，JVM 直测。
 */
object AgentScoring {

    /** meta 反馈权重：completed ±0.05 + user_adj（clamp ±0.4）；坏 JSON → 0。 */
    fun metaAdj(metaJson: String?): Double {
        if (metaJson.isNullOrBlank()) return 0.0
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(metaJson) as? kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: return 0.0
        var adj = 0.0
        when ((obj["completed"] as? kotlinx.serialization.json.JsonPrimitive)?.content) {
            "true" -> adj += 0.05
            "false" -> adj -= 0.05
        }
        val u = (obj["user_adj"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()
        if (u != null) adj += maxOf(-0.4, minOf(0.4, u))
        return adj
    }

    /** 生命周期有效标记（与 pyext/memdb._meta_state 同口径）：status=expired/superseded → false；
     *  缺省/active/坏 JSON → true（旧数据无状态照常召回）。 */
    fun isActive(metaJson: String?): Boolean {
        if (metaJson.isNullOrBlank()) return true
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(metaJson) as? kotlinx.serialization.json.JsonObject
        }.getOrNull() ?: return true
        val status = ((obj["status"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "active")
            .trim().lowercase()
        return status != "expired" && status != "superseded"
    }

    /** 单行打分（查询无特征 / 行零向量 → null 跳过）。 */
    fun score(query: String, row: AgentRow): Double? {
        val qk = HashEmbed.features(query).keys
        if (qk.isEmpty()) return null
        val qv = HashEmbed.embed(query) ?: return null
        val inter = qk.count { it in row.kws }
        val union = qk.size + row.kws.size - inter
        val overlap = if (union == 0) 0.0 else inter.toDouble() / union
        return 0.75 * VectorStore.cosineSim(qv, row.vec) + 0.25 * overlap + metaAdj(row.meta)
    }
}
