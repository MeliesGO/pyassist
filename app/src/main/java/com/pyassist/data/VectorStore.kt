package com.pyassist.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 一行向量记忆的标量投影（向量本体只在召回热路径内部解码）。 */
data class VectorRow(
    val pk: String,
    val space: String,
    val kind: String,
    val content: String,
    val meta: String,
    val hits: Long,
    val updatedAt: Long,
    val dim: Int
)

/** 召回结果行：标量投影 + 相关性分（语义见 [VectorStore.recallDense]/[VectorStore.recallFts]）。 */
data class ScoredRow(val row: VectorRow, val score: Double)

/**
 * SQLite 空间向量库（2026-11 完全弃用 zvec 后的唯一存储内核）：
 * `filesDir/vdb.db` 单表 entries，(space, pk) 主键，向量按行存 dim
 * （256 哈希 / 512 本地 bge / 1024 云端可混存一表）。
 *
 * 检索 = 稠密余弦（仅同维行参与）+ 关键词重合（kws 特征集 Jaccard）；
 * 打分语义与旧 zvec 桥契约一致：稠密腿出**余弦距离**（0=完全相同）、关键词腿出越大越相关的重合分，
 * 融合（0.7/0.3）留在上层（VectorDbApi.recallText / pyassist.vdb.recall_fused）。
 *
 * 双进程共享（主进程 MCP/UI 与 :py 桥各自持连接），WAL + busy_timeout 串行化写冲突；
 * (space, pk) 主键顺带修复旧 zvec「同内容跨空间互相覆盖」的隐患（pk=md5 内容摘要，旧 collection pk 全局唯一）。
 */
class VectorStore private constructor(ctx: Context) {

    private val lock = Any()
    private val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(
        File(ctx.filesDir, DB_NAME), null
    ).apply {
        // PRAGMA journal_mode 会返回一行结果，Android 的 execSQL 不接受有结果集的语句（SQLiteException），
        // 必须走 rawQuery 消费结果行
        rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        rawQuery("PRAGMA busy_timeout=5000", null).use { it.moveToFirst() }
        execSQL(
            "CREATE TABLE IF NOT EXISTS entries ("
                + "space TEXT NOT NULL,"
                + "pk TEXT NOT NULL,"
                + "kind TEXT NOT NULL DEFAULT 'knowledge',"
                + "content TEXT,"
                + "meta TEXT,"
                + "vec BLOB NOT NULL,"
                + "dim INTEGER NOT NULL,"
                + "kws TEXT NOT NULL DEFAULT '',"
                + "hits INTEGER NOT NULL DEFAULT 0,"
                + "updated_at INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY (space, pk))"
        )
        execSQL("CREATE INDEX IF NOT EXISTS idx_entries_space ON entries(space)")
    }

    /** 写入/覆盖一条（同 space+pk 覆盖）；keepHits=true 时覆盖保留旧 hits（掌握度不被清零）。 */
    fun upsert(
        pk: String, space: String, kind: String, content: String?, meta: String?,
        hits: Long, updatedAt: Long, vec: FloatArray, keepHits: Boolean = false
    ) {
        val kws = HashEmbed.features(content.orEmpty()).keys.joinToString(" ")
        val blob = vecToBlob(vec)
        synchronized(lock) {
            val effHits = if (keepHits) {
                db.rawQuery("SELECT hits FROM entries WHERE space=? AND pk=?", arrayOf(space, pk))
                    .use { c -> if (c.moveToFirst()) c.getLong(0) else hits }
            } else hits
            db.execSQL(
                "INSERT OR REPLACE INTO entries(space,pk,kind,content,meta,vec,dim,kws,hits,updated_at)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                arrayOf(space, pk, kind.ifEmpty { "knowledge" }, content, meta, blob, vec.size, kws, effHits, updatedAt)
            )
        }
    }

    /** (space, pk) 是否已存在（配额判定「覆盖更新不占新名额」用）。 */
    fun exists(space: String, pk: String): Boolean = synchronized(lock) {
        db.rawQuery("SELECT 1 FROM entries WHERE space=? AND pk=? LIMIT 1", arrayOf(space, pk))
            .use { it.moveToFirst() }
    }

    /**
     * 批量「只补缺」写入（zvec 收编用）：(space, pk) 已存在则**跳过**，绝不覆盖——
     * 收编发生在 SQLite 已开始接收新写入之后，旧 zvec 行覆盖进来会回滚用户的新数据。
     * 返回实际新增条数。
     */
    fun insertMissingBatch(docs: List<BatchDoc>): Int {
        var added = 0
        synchronized(lock) {
            db.beginTransaction()
            try {
                for (d in docs) {
                    val kws = HashEmbed.features(d.content.orEmpty()).keys.joinToString(" ")
                    db.execSQL(
                        "INSERT OR IGNORE INTO entries(space,pk,kind,content,meta,vec,dim,kws,hits,updated_at)"
                            + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                        arrayOf(
                            d.space, d.pk, d.kind.ifEmpty { "knowledge" }, d.content, d.meta,
                            vecToBlob(d.vec), d.vec.size, kws, d.hits, d.updatedAt
                        )
                    )
                    added += db.compileStatement("SELECT changes()").simpleQueryForLong().toInt()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return added
    }

    /** 批量写入（迁移/重建用；收尾统一 WAL checkpoint 由 SQLite 自理）。返回写入条数。 */
    fun upsertBatch(docs: List<BatchDoc>): Int {
        synchronized(lock) {
            db.beginTransaction()
            try {
                for (d in docs) {
                    upsert(d.pk, d.space, d.kind, d.content, d.meta, d.hits, d.updatedAt, d.vec)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return docs.size
    }

    /** 批量写入条目（[VectorStore.upsertBatch] 的入参形态）。 */
    data class BatchDoc(
        val pk: String, val space: String, val kind: String, val content: String?,
        val meta: String?, val hits: Long, val updatedAt: Long, val vec: FloatArray
    )

    /** 浏览（updated_at 降序）：kind 精确过滤、search 对 content 子串过滤（都可空）。 */
    fun scan(space: String?, kind: String?, search: String?, limit: Int): List<VectorRow> {
        val where = StringBuilder("1=1")
        val args = mutableListOf<String>()
        if (!space.isNullOrBlank()) {
            where.append(" AND space=?")
            args += space
        }
        if (!kind.isNullOrBlank()) {
            where.append(" AND kind=?")
            args += kind
        }
        if (!search.isNullOrBlank()) {
            where.append(" AND content LIKE ?")
            args += "%$search%"
        }
        where.append(" ORDER BY updated_at DESC LIMIT ?")
        args += limit.coerceIn(1, 5000).toString()
        synchronized(lock) {
            db.rawQuery(
                "SELECT pk,space,kind,IFNULL(content,''),IFNULL(meta,''),hits,updated_at,dim FROM entries WHERE $where",
                args.toTypedArray()
            ).use { c -> return c.readRows() }
        }
    }

    /** 稠密召回：与 [vec] 同维的行算余弦，score=余弦距离（0=完全相同，1.0-score=相似度）。
     *  space 为空 = 全库视图。返回距离升序 top-k。 */
    fun recallDense(vec: FloatArray, space: String?, topk: Int): List<ScoredRow> {
        val out = ArrayList<ScoredRow>()
        synchronized(lock) {
            val (sql, args) = selectForRecall(space, vec.size)
            db.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) {
                    val row = c.readRow()
                    out += ScoredRow(row, cosineDistance(vec, blobToVec(c.getBlob(8))))
                }
            }
        }
        out.sortBy { it.score }
        return out.take(topk.coerceIn(1, 1000))
    }

    /** 关键词召回：查询特征集与行 kws 特征集的重合度（Jaccard），score 越大越相关。 */
    fun recallFts(query: String, space: String?, topk: Int): List<ScoredRow> {
        val qk = HashEmbed.features(query).keys
        if (qk.isEmpty()) return emptyList()
        val out = ArrayList<ScoredRow>()
        synchronized(lock) {
            val (sql, args) = selectForRecall(space, dim = null)
            db.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) {
                    val row = c.readRow()
                    val rk = c.getString(9).orEmpty().split(' ').filter { it.isNotEmpty() }.toSet()
                    if (rk.isEmpty()) continue
                    val s = keywordJaccard(qk, rk)
                    if (s <= 0.0) continue
                    out += ScoredRow(row, s)
                }
            }
        }
        out.sortByDescending { it.score }
        return out.take(topk.coerceIn(1, 1000))
    }

    /** 按主键删除；space 非空时限定该空间，空则全空间按 pk 删。返回删除条数。 */
    fun forget(pks: List<String>, space: String?): Int =
        runDeletes(forgetStatements(pks, space, dimFilter = null, semanticOnly = false))

    /** 执行删除语句组（分块，同一事务），返回累计删除条数。 */
    private fun runDeletes(stmts: List<Pair<String, Array<String>>>): Int {
        if (stmts.isEmpty()) return 0
        var removed = 0
        synchronized(lock) {
            db.beginTransaction()
            try {
                for ((sql, args) in stmts) {
                    db.execSQL(sql, args)
                    removed += db.compileStatement("SELECT changes()").simpleQueryForLong().toInt()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return removed
    }

    /**
     * 按主键 + 维度族删除（vdbrebuild「移动」收尾用）：dimFilter 限定具体维；semanticOnly=全部语义行。
     * **space 必填限定**：pk = 内容 md5，同内容会存在于多个空间（agent / script:* / webapp:*），
     * 不限空间会把重建空间之外的同 pk 行一并删掉（实测：重建 webapp:A 吃掉 agent 与 script:7 的记忆）。
     * space 为空只允许调用方显式要求全库（保持旧签名语义），重建路径一律传空间。
     */
    fun forgetDim(pks: List<String>, dimFilter: Int?, semanticOnly: Boolean, space: String? = null): Int =
        runDeletes(forgetStatements(pks, space, dimFilter, semanticOnly))

    /** 分类计数（总量 + 按 kind）。 */
    fun counts(): Pair<Int, Map<String, Int>> {
        val byKind = LinkedHashMap<String, Int>()
        var total = 0
        synchronized(lock) {
            db.rawQuery("SELECT kind, COUNT(*) FROM entries GROUP BY kind", null).use { c ->
                while (c.moveToNext()) {
                    val n = c.getInt(1)
                    byKind[c.getString(0)] = n
                    total += n
                }
            }
        }
        return total to byKind
    }

    /** 各空间条数（管理页空间清单用）。 */
    fun spaceCounts(): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        synchronized(lock) {
            db.rawQuery("SELECT space, COUNT(*) FROM entries GROUP BY space ORDER BY COUNT(*) DESC", null)
                .use { c ->
                    while (c.moveToNext()) out[c.getString(0)] = c.getInt(1)
                }
        }
        return out
    }

    /** 该空间行的向量维度众数（绑定推断用）；无行返回 null。 */
    fun dimOf(space: String): Int? {
        synchronized(lock) {
            db.rawQuery("SELECT dim, COUNT(*) FROM entries WHERE space=? GROUP BY dim ORDER BY COUNT(*) DESC LIMIT 1", arrayOf(space))
                .use { c -> return if (c.moveToFirst()) c.getInt(0) else null }
        }
    }

    /** 供 rawScan 语义用的全量/分维扫描（lib 归属由调用方按 dim 标注）。 */
    fun scanDim(space: String?, dimFilter: Int?, semanticOnly: Boolean, limit: Int): List<VectorRow> {
        val where = StringBuilder("1=1")
        val args = mutableListOf<String>()
        if (!space.isNullOrBlank()) {
            where.append(" AND space=?")
            args += space
        }
        if (dimFilter != null) {
            where.append(" AND dim=?")
            args += dimFilter.toString()
        } else if (semanticOnly) {
            where.append(" AND dim!=?")
            args += HASH_DIM.toString()
        }
        where.append(" ORDER BY updated_at DESC LIMIT ?")
        args += limit.coerceIn(1, 5000).toString()
        synchronized(lock) {
            db.rawQuery(
                "SELECT pk,space,kind,IFNULL(content,''),IFNULL(meta,''),hits,updated_at,dim FROM entries WHERE $where",
                args.toTypedArray()
            ).use { c -> return c.readRows() }
        }
    }

    private fun selectForRecall(space: String?, dim: Int?): Pair<String, Array<String>> {
        val where = StringBuilder("1=1")
        val args = mutableListOf<String>()
        if (!space.isNullOrBlank()) {
            where.append(" AND space=?")
            args += space
        }
        if (dim != null) {
            where.append(" AND dim=?")
            args += dim.toString()
        }
        // 召回热路径额外带 vec/kws（打分在进程内算，正文标量同读）
        val sql = "SELECT pk,space,kind,IFNULL(content,''),IFNULL(meta,''),hits,updated_at,dim,vec,kws FROM entries WHERE $where"
        return sql to args.toTypedArray()
    }

    private fun android.database.Cursor.readRow(): VectorRow = VectorRow(
        pk = getString(0), space = getString(1), kind = getString(2),
        content = getString(3), meta = getString(4), hits = getLong(5),
        updatedAt = getLong(6), dim = getInt(7)
    )

    private fun android.database.Cursor.readRows(): List<VectorRow> {
        val out = ArrayList<VectorRow>(count)
        while (moveToNext()) out += readRow()
        return out
    }

    companion object {
        const val DB_NAME = "vdb.db"
        /** 本地哈希嵌入维度（旧 zvec 主库 DIM 同值；dim==它的行 = 哈希/离线保底行）。 */
        const val HASH_DIM = 256

        /** 进程级单例（WAL 下多线程/多实例共享一条连接；双进程各自持连接由 SQLite WAL 串行化）。 */
        @Volatile
        private var instance: VectorStore? = null

        fun get(ctx: Context): VectorStore =
            instance ?: synchronized(this) {
                instance ?: VectorStore(ctx.applicationContext).also { instance = it }
            }

        fun vecToBlob(vec: FloatArray): ByteArray =
            ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN).run {
                for (f in vec) putFloat(f)
                array()
            }

        fun blobToVec(b: ByteArray): FloatArray {
            val buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val out = FloatArray(buf.remaining())
            buf.get(out)
            return out
        }

        /** 单条 DELETE 的 pk 绑定上限：AOSP SQLite 单语句变量上限 999，留足余量按 500 分块。 */
        internal const val DELETE_CHUNK = 500

        /**
         * 构造删除语句组（纯函数，JVM 直测）。语义：
         * - space 非空 → 限定该空间（pk=内容 md5，同内容存在于多个空间，不限空间会跨空间误删）；
         * - dimFilter 非空 → 限定该维；否则 semanticOnly → 限定非哈希维（语义行）；
         * - pks 按 [DELETE_CHUNK] 分块，避免 `IN (?,…)` 超 SQLite 变量上限（重建大空间时会直接抛异常）。
         */
        internal fun forgetStatements(
            pks: List<String>, space: String?, dimFilter: Int?, semanticOnly: Boolean
        ): List<Pair<String, Array<String>>> {
            if (pks.isEmpty()) return emptyList()
            return pks.chunked(DELETE_CHUNK).map { chunk ->
                val args = ArrayList<String>(chunk.size + 2)
                args += chunk
                val sb = StringBuilder("DELETE FROM entries WHERE pk IN (")
                    .append(chunk.joinToString(",") { "?" }).append(")")
                if (!space.isNullOrBlank()) {
                    sb.append(" AND space=?")
                    args += space
                }
                if (dimFilter != null) {
                    sb.append(" AND dim=?")
                    args += dimFilter.toString()
                } else if (semanticOnly) {
                    sb.append(" AND dim!=?")
                    args += HASH_DIM.toString()
                }
                sb.toString() to args.toTypedArray()
            }
        }

        /** 余弦相似度（[-1,1]）；零向量/维度不齐 → 0。纯函数，JVM 直测。 */
        fun cosineSim(a: FloatArray, b: FloatArray): Double {
            if (a.size != b.size) return 0.0
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in a.indices) {
                dot += a[i].toDouble() * b[i]
                na += a[i].toDouble() * a[i]
                nb += b[i].toDouble() * b[i]
            }
            if (na <= 0.0 || nb <= 0.0) return 0.0
            return (dot / (kotlin.math.sqrt(na) * kotlin.math.sqrt(nb))).coerceIn(-1.0, 1.0)
        }

        /** 余弦距离（0=同向，2=反向）；零向量返回 1（视为不相关）。纯函数，JVM 直测。 */
        fun cosineDistance(a: FloatArray, b: FloatArray): Double = 1.0 - cosineSim(a, b)

        /** 关键词重合度（Jaccard）：|∩|/|∪|，任一空集 → 0。纯函数，JVM 直测。 */
        fun keywordJaccard(qk: Set<String>, rk: Set<String>): Double {
            if (qk.isEmpty() || rk.isEmpty()) return 0.0
            var inter = 0
            for (k in qk) if (k in rk) inter++
            return inter.toDouble() / (qk.size + rk.size - inter)
        }
    }
}
