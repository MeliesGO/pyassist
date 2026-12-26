package com.pyassist.engine.zvec

import android.content.Context
import android.util.Log
import com.pyassist.api.VectorDbApi
import com.pyassist.data.StateStore
import com.pyassist.data.VectorStore
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * zvec → SQLite 一次性收编器（S1，随 S3 摘除 zvec 一并删除）：把旧 zvec 库（zvec_vdb / zvec_vdb_sem /
 * zvec_vdb_sem_d<N>）连向量带条目搬进 [VectorStore]。
 *
 * 纪律：
 * - **只补缺不覆盖**（[VectorStore.insertMissingBatch]）：收编发生在 SQLite 已接收新写入之后，覆盖会回滚用户新数据。
 * - **旧目录原样保留**（不删不改名，损坏库除外）：收编出错可重来，S3 摘除时再统一清理。
 * - **跨进程互斥**：主进程与 :py 的 prewarm 都会调；filesDir/zvec_migrate.lock 文件锁抢不到就跳过。
 * - **幂等**：按目录记 state.db（domain=zvec_migrated；旧 zvec_migrated.json 首次读取幂等导入），
 *   成功过的目录不再碰；锁竞争/临时失败不记，下次预热重试。
 * - **损坏库只隔离一次**：open 判损坏 → 改名 .corrupt.bak 并记已处理，绝不循环（旧版 .corrupt.bak.N 套娃的教训）。
 *
 * 调用方向：Kotlin 内部（VectorDbApi.prewarm 的后台线程），不经 Chaquopy；阻塞 IO，禁止主线程调用。
 */
object ZvecMigrator {
    private const val TAG = "ZvecMigrator"
    private const val LOCK_FILE = "zvec_migrate.lock"
    private const val PAGE = 500
    private const val CORRUPT_SUFFIX = ".corrupt.bak"

    /** 收编结果摘要；空串 = 无事可做（无旧库/已收编/zvec native 不可用）。 */
    fun migrate(ctx: Context): String {
        val filesDir = ctx.filesDir
        val dirs = listLegacyDirs(filesDir.list().orEmpty().toList())
        if (dirs.isEmpty() || !ZvecEngine.available) return ""
        val done = loadDone(ctx)
        val todo = dirs.filter { it !in done }
        if (todo.isEmpty()) return ""

        RandomAccessFile(File(filesDir, LOCK_FILE), "rw").use { raf ->
            val lock = runCatching { raf.channel.tryLock() }.getOrNull()
                ?: return "zvec 收编：另一进程正在进行，跳过"
            try {
                val store = VectorStore.get(ctx)
                val report = StringBuilder()
                for (name in todo) {
                    // 持锁后重读：等锁期间另一进程可能已收编完
                    if (name in loadDone(ctx)) continue
                    report.append(migrateOne(ctx, filesDir, name, store)).append('\n')
                }
                return report.toString().trim()
            } finally {
                runCatching { lock.release() }
            }
        }
    }

    /**
     * zvec 残留统一清理（S3 收口；IO，持迁移锁，**不依赖 native 可用性**——只读 state.db done 记录 + 文件操作）：
     * 收编全部终态后，删旧库原目录与历史隔离备份（.corrupt.bak 套娃 / .prevrebuild），回收磁盘。
     * 数据已收编入 vdb.db（ok）或本就不读（corrupt），删除安全幂等；任一旧库未终态则整体不动（防灭待收编数据）。
     * 调用方向：Kotlin 内部（VectorDbApi.prewarm 后台线程），阻塞 IO 禁主线程。返回摘要（空 = 无事可做）。
     */
    fun reclaimLegacy(ctx: Context): String {
        val filesDir = ctx.filesDir
        if (reclaimCandidates(filesDir.list().orEmpty().toList(), loadDone(ctx)).isEmpty()) return ""
        RandomAccessFile(File(filesDir, LOCK_FILE), "rw").use { raf ->
            val lock = runCatching { raf.channel.tryLock() }.getOrNull()
                ?: return "zvec 残留清理：另一进程正在进行，跳过"
            try {
                // 持锁后重读：等锁期间另一进程可能已清完
                val fresh = reclaimCandidates(filesDir.list().orEmpty().toList(), loadDone(ctx))
                var removed = 0
                var bytes = 0L
                for (name in fresh) {
                    val d = File(filesDir, name)
                    if (!d.exists()) continue
                    bytes += d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    if (d.deleteRecursively()) removed++
                }
                if (removed == 0) return ""
                Log.i(TAG, "zvec 残留清理：删 $removed 目录（约 ${bytes / (1024 * 1024)}MB），数据已收编入 vdb.db")
                return "zvec 残留清理：删除 $removed 个旧库/隔离目录（数据已在 vdb.db）"
            } finally {
                runCatching { lock.release() }
            }
        }
    }

    /** 收编单个库目录；成功/损坏隔离记 done，锁竞争等临时失败不记。 */
    private fun migrateOne(ctx: Context, filesDir: File, name: String, store: VectorStore): String {
        val dir = File(filesDir, name)
        var moved = 0
        var scanned = 0
        try {
            val coll = ZvecEngine.open(dir.absolutePath, dimOfDirName(name))
            try {
                var skip = 0
                while (true) {
                    val page = coll.dump(skip, PAGE)
                    if (page.length() == 0) break
                    val docs = ArrayList<VectorStore.BatchDoc>(page.length())
                    for (i in 0 until page.length()) {
                        val o = page.getJSONObject(i)
                        val vArr = o.getJSONArray("vec")
                        if (vArr.length() == 0) continue // 无向量的行无法入库（vec NOT NULL），跳过
                        docs += VectorStore.BatchDoc(
                            pk = o.getString("pk"), space = o.getString("space"),
                            kind = o.optString("kind", "knowledge"),
                            content = o.optString("content").ifEmpty { null },
                            meta = o.optString("meta").ifEmpty { null },
                            hits = o.optLong("hits"), updatedAt = o.optLong("updated_at"),
                            vec = FloatArray(vArr.length()) { j -> vArr.getDouble(j).toFloat() }
                        )
                    }
                    scanned += page.length()
                    if (docs.isNotEmpty()) moved += store.insertMissingBatch(docs)
                    skip += page.length()
                    if (page.length() < PAGE) break
                }
            } finally {
                runCatching { coll.close() }
            }
            markDone(ctx, name, "ok scanned=$scanned added=$moved")
            return "zvec 收编 $name：扫描 $scanned 条，新增 $moved 条（旧目录保留）"
        } catch (t: Throwable) {
            val m = t.message.orEmpty()
            if (m.contains("lock", ignoreCase = true)) {
                Log.w(TAG, "$name 被占用，下次预热重试: $m")
                return "zvec 收编 $name：库被占用，稍后重试"
            }
            if (VectorDbApi.isCorruptOpenError(t)) {
                // 损坏只隔离一次并记已处理——绝不循环（旧 .corrupt.bak.N 套娃教训）
                val dest = File(filesDir, name + CORRUPT_SUFFIX)
                val renamed = !dest.exists() && runCatching { dir.renameTo(dest) }.getOrDefault(false)
                markDone(ctx, name, "corrupt renamed=$renamed")
                Log.e(TAG, "$name 损坏，已放弃收编（renamed=$renamed）: $m")
                return "zvec 收编 $name：库损坏，已放弃（${if (renamed) "已改名 $name$CORRUPT_SUFFIX 留存" else "保留原目录"}）"
            }
            Log.w(TAG, "$name 收编失败（下次预热重试）: $m")
            return "zvec 收编 $name：失败（$m），下次重试"
        }
    }

    // ─── 纯函数（JVM 可测） ───

    /**
     * 从 filesDir 的子项名里挑出旧 zvec 库目录：zvec_vdb / zvec_vdb_sem / zvec_vdb_sem_d<N>。
     * 排除 .corrupt.bak* / .prevrebuild* 等备份（名字不精确匹配）。固定顺序：主库、老语义库、分维库。
     */
    internal fun listLegacyDirs(names: List<String>): List<String> {
        val sem = Regex("^zvec_vdb_sem_d\\d+$")
        val out = ArrayList<String>()
        if ("zvec_vdb" in names) out += "zvec_vdb"
        if ("zvec_vdb_sem" in names) out += "zvec_vdb_sem"
        out += names.filter { sem.matches(it) }.sorted()
        return out
    }

    /** 目录名 → 建库维度（仅 open 签名需要；已存在的库以建库时维度为准）。 */
    internal fun dimOfDirName(name: String): Int =
        Regex("_d(\\d+)$").find(name)?.groupValues?.get(1)?.toIntOrNull() ?: ZvecEngine.DIM

    /**
     * 残留清理候选（纯函数，JVM 直测）：仅当存在旧库原目录且**全部已收编/隔离终态**（doneKeys 齐全）时，
     * 才把全部 zvec_vdb 前缀条目（原目录 + .corrupt.bak、.prevrebuild 历史隔离备份）列为可删——
     * 数据已收编入 vdb.db（ok）或本就不读（corrupt）。任一旧库未终态（lock/临时失败未记 done）→ 返回空，
     * 绝不删（防灭掉待收编数据）；无旧库原目录（已清完/只剩孤儿备份）→ 返回空（保守，无收编凭证不动）。
     * 恒排除 vdb.db（live 内核）与 zvec_migrate.lock、zvec_migrated.json（前缀不匹配 zvec_vdb）。
     */
    internal fun reclaimCandidates(names: List<String>, doneKeys: Set<String>): List<String> {
        val legacy = listLegacyDirs(names)
        if (legacy.isEmpty() || legacy.any { it !in doneKeys }) return emptyList()
        return names.filter { it.startsWith("zvec_vdb") }
    }

    private fun loadDone(ctx: Context): Set<String> = runCatching {
        val raw = StateStore.get(ctx).getJson(
            StateStore.domainZvecMigrated(), StateStore.zvecMigratedFile(ctx), "{}"
        )
        JSONObject(raw).keys().asSequence().toSet()
    }.getOrDefault(emptySet())

    private fun markDone(ctx: Context, name: String, note: String) {
        runCatching {
            StateStore.get(ctx).mutateJson(
                StateStore.domainZvecMigrated(), StateStore.zvecMigratedFile(ctx), "{}"
            ) { cur ->
                val root = runCatching { JSONObject(cur) }.getOrDefault(JSONObject())
                root.put(name, note)
                root.toString()
            }
        }
    }
}
