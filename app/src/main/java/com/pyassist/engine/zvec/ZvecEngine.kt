package com.pyassist.engine.zvec

import org.json.JSONArray
import java.io.File

/**
 * zvec 向量库引擎（JNI 薄封装，全方法 synchronized(ZvecEngine) 串行）。
 * 句柄治理在 P1 服务层已实现：进程级缓存 + 重试/失效/指纹自愈见 api/VectorDbApi 用的
 * [VdbHandleCache]——勿再按操作 open/close（open 全量加载索引，重开极贵）。
 * native 库缺失（非 arm64 设备/未下载 .so）时 [available]=false，调用方回退 memdb。
 */
object ZvecEngine {
    /** 主库维度（哈希嵌入）；语义库维度由调用方按 embedding 配置传入 open(path, dim)。 */
    const val DIM = 256

    /** native 库是否可用（loadLibrary 失败即全部降级，不抛异常）。 */
    val available: Boolean = try {
        System.loadLibrary("zvec_jni")
        true
    } catch (t: Throwable) {
        false
    }

    val version: String
        get() = if (available) nativeVersion() else "unavailable"

    private external fun nativeVersion(): String
    private external fun nativeOpen(path: String, dim: Int): Long
    private external fun nativeClose(handle: Long)
    private external fun nativeUpsert(
        handle: Long, pk: String, space: String, kind: String,
        content: String?, meta: String?, hits: Long, updatedAt: Long, vec: FloatArray,
        flush: Boolean
    ): Boolean
    private external fun nativeQuery(
        handle: Long, vec: FloatArray?, ftsText: String?, filter: String?, topk: Int
    ): String
    private external fun nativeDeleteByPk(handle: Long, pks: Array<String>): Int
    private external fun nativeDocCount(handle: Long): Long
    private external fun nativeFlush(handle: Long)
    private external fun nativeScan(handle: Long, space: String?, maxResults: Int): String

    /** 迁移专用（S1 zvec→SQLite 收编，随后随 zvec 摘除）：分页导出，每行带 embedding 向量。 */
    private external fun nativeDump(handle: Long, skip: Int, maxResults: Int): String

    /** 一个打开的 collection 句柄（用完必须 close）；dim 为该库的向量维度（建库时固定）。 */
    class Collection(private val handle: Long, val dim: Int) {
        fun upsert(
            pk: String, space: String, kind: String, content: String?,
            meta: String?, hits: Long, updatedAt: Long, vec: FloatArray,
            flush: Boolean = true
        ) {
            require(vec.size == dim) { "向量维度必须 $dim（当前库），实际 ${vec.size}" }
            synchronized(ZvecEngine) {
                nativeUpsert(handle, pk, space, kind, content, meta, hits, updatedAt, vec, flush)
            }
        }

        /** 批量导入收尾统一落盘（配合 upsert(flush=false)，迁移场景用）。 */
        fun flush() = synchronized(ZvecEngine) { nativeFlush(handle) }

        /** 向量/FTS/过滤混合查询（vec 与 ftsText 至少给一个；filter 为 zvec 标量表达式如 space = "agent"）。 */
        fun query(vec: FloatArray? = null, ftsText: String? = null, filter: String? = null, topk: Int = 5): JSONArray {
            if (vec != null) require(vec.size == dim) { "查询向量维度必须 $dim（当前库），实际 ${vec.size}" }
            return synchronized(ZvecEngine) {
                JSONArray(nativeQuery(handle, vec, ftsText, filter, topk))
            }
        }

        fun deleteByPk(pks: List<String>): Int = synchronized(ZvecEngine) {
            nativeDeleteByPk(handle, pks.toTypedArray())
        }

        fun docCount(): Long = synchronized(ZvecEngine) { nativeDocCount(handle) }

        /** 全表遍历 + space 过滤（管理界面列表；快照语义，maxResults 上限防膨胀）。 */
        fun scan(space: String?, maxResults: Int = 5000): JSONArray = synchronized(ZvecEngine) {
            JSONArray(nativeScan(handle, space, maxResults))
        }

        /** 迁移专用：分页导出且每行带 vec（JSONArray，元素 {pk,space,kind,content,meta,hits,updated_at,vec}）。 */
        fun dump(skip: Int, maxResults: Int = 500): JSONArray = synchronized(ZvecEngine) {
            JSONArray(nativeDump(handle, skip, maxResults))
        }

        fun close() = synchronized(ZvecEngine) { nativeClose(handle) }
    }

    /** 打开（路径不存在才按 dim 建库；已存在只 open、失败直报原始错误——zvec create 要求路径不存在，
     *  不可回退 create 掩盖 open 错误）。已存在库的维度以建库时为准——dim 传错会在写入时校验暴露。 */
    fun open(path: String, dim: Int = DIM): Collection {
        check(available) { "zvec native 库不可用" }
        val h = synchronized(ZvecEngine) { nativeOpen(path, dim) }
        check(h != 0L) { "zvec open 失败" }
        return Collection(h, dim)
    }

    /**
     * P0 自检：建库 → 写入（中文 FTS/空间隔离/向量）→ 查询 → 删改 → 重开恢复，
     * 全链路走一遍并返回报告文本（任何一步失败抛异常，由调用方上屏/落日志）。
     */
    fun selfTest(rootDir: File): String {
        check(available) { "zvec native 库不可用（非 arm64 或 .so 缺失）" }
        val dir = File(rootDir, "zvec_selftest").apply { deleteRecursively() }
        val report = StringBuilder()
        val rng = java.util.Random(7)
        fun randVec() = FloatArray(DIM) { rng.nextFloat() - 0.5f }.also { v ->
            var n = 0f; for (x in v) n += x * x
            n = if (n > 0) kotlin.math.sqrt(n) else 1f
            for (i in v.indices) v[i] /= n
        }

        open(dir.absolutePath).use { coll ->
            // 写入 200 条：两个 space、中文内容、随机向量
            val texts = listOf(
                "明天早上八点提醒我带伞出门", "用户偏好：喜欢美式咖啡不加糖",
                "每周一早上发周报邮件", "出门别淋雨记得看天气预报"
            )
            val t0 = System.nanoTime()
            for (i in 0 until 200) {
                coll.upsert(
                    pk = "doc$i", space = if (i % 2 == 0) "agent" else "script:1",
                    kind = "knowledge", content = texts[i % 4], meta = null,
                    hits = 0, updatedAt = i.toLong(), vec = randVec()
                )
            }
            report.append("写入 200 条: ").append((System.nanoTime() - t0) / 1_000_000).append(" ms\n")

            check(coll.docCount() == 200L) { "docCount 期望 200，实际 ${coll.docCount()}" }

            // 空间过滤：只查 agent 空间
            val hits = coll.query(vec = randVec(), filter = "space = \"agent\"", topk = 50)
            check(hits.length() > 0) { "空间过滤查询无结果" }
            for (i in 0 until hits.length()) {
                check(hits.getJSONObject(i).getString("space") == "agent") { "空间过滤越界" }
            }
            report.append("空间隔离过滤: ${hits.length()} 条全部属于 agent ✓\n")

            // 中文 FTS
            val fts = coll.query(ftsText = "带伞", topk = 3)
            check(fts.length() > 0) { "FTS 无命中" }
            report.append("中文 FTS[带伞]: ${fts.length()} 条命中 ✓\n")

            // 删除
            check(coll.deleteByPk(listOf("doc0", "doc1")) == 2) { "删除失败" }
            check(coll.docCount() == 198L) { "删除后计数错误" }
            report.append("删除 2 条 ✓\n")
        }
        report.append("关闭后重开: ")
        open(dir.absolutePath).use { coll ->
            check(coll.docCount() == 198L) { "重开后数据丢失（期望 198，实际 ${coll.docCount()}）" }
            report.append("数据完整 ✓\n")
        }
        dir.deleteRecursively()
        return report.append("zvec 版本: ").append(version).toString()
    }

    /** 简易 use 扩展（Collection 不实现 Closeable，避免误用 close 两次的语义）。 */
    private inline fun <R> Collection.use(block: (Collection) -> R): R {
        try {
            return block(this)
        } finally {
            close()
        }
    }
}
