package com.pyassist.data

import java.io.File

/**
 * AI 产物 outbox 根解析（产物归工作区 P2，纯函数 JVM 单测直调）：
 * 新产出落 `<ws>/artifacts/outbox/<logId>/`（runner 按 cwd=<ws> 相对写入）；
 * 存量只读兜底链：`<ws>/outbox/<logId>`（P0/P1 跟随根时代）→ `files/workspace/outbox/<logId>`（P0 前）。
 * 运行日志/MCP/HTTP 产物回传一律经本解析，禁止再硬编码 filesDir/workspace/outbox。
 */
object ArtifactRoots {

    /** 新产物目录（写入落点，不要求已存在）。 */
    fun outboxDir(wsRoot: File, logId: Long): File = File(wsRoot, "artifacts/outbox/$logId")

    /** 候选目录（新→旧有序去重；默认根时旧两个候选同路径自动合并）。 */
    fun candidates(filesDir: File, wsRoot: File, logId: Long): List<File> = listOf(
        outboxDir(wsRoot, logId),
        File(wsRoot, "outbox/$logId"),
        File(filesDir, "workspace/outbox/$logId")
    ).distinctBy { it.absolutePath }

    /** 首个存在的产物目录（全不存在 null——无产物）。 */
    fun resolveDir(filesDir: File, wsRoot: File, logId: Long): File? =
        candidates(filesDir, wsRoot, logId).firstOrNull { it.isDirectory }

    /** 逐文件解析（新根优先，旧根兜底；name 单段文件名，防穿越由调用方先行校验）。 */
    fun resolveFile(filesDir: File, wsRoot: File, logId: Long, name: String): File? =
        candidates(filesDir, wsRoot, logId).map { File(it, name) }.firstOrNull { it.isFile }

    // ─── outbox 生命周期（产物留存跟随 run_logs，孤儿 + 背压清理；纯函数 JVM 直测） ───

    /** 目录数背压上限（⚠️文档外决策：对齐 run_logs KEEP_COUNT，孤儿判定才是主清理路）。 */
    const val MAX_OUTBOX_DIRS = 500

    /** 字节背压上限（⚠️文档外决策：256MB 兜底，防个别大产物撑爆磁盘）。 */
    const val MAX_OUTBOX_BYTES = 256L * 1024 * 1024

    /** 三个 outbox 父根（新落点 + 两个旧只读兜底；按绝对路径去重）。 */
    fun outboxRoots(filesDir: File, wsRoot: File): List<File> = listOf(
        File(wsRoot, "artifacts/outbox"),
        File(wsRoot, "outbox"),
        File(filesDir, "workspace/outbox")
    ).distinctBy { it.absolutePath }

    /** 一个 outbox 运行目录的清理投影（logId 取自目录名；bytes 仅背压阶段按需计算）。 */
    data class OutboxEntry(val dir: File, val logId: Long, val mtime: Long, val bytes: Long = 0L)

    /** 孤儿判定（纯函数）：logId 不在存活 run_logs 集合 → 产物已无主（日志行被留存策略删了），删。 */
    fun selectOrphans(entries: List<OutboxEntry>, keepLogIds: Set<Long>): List<OutboxEntry> =
        entries.filter { it.logId !in keepLogIds }

    /**
     * 背压判定（纯函数）：存活目录按 mtime 新→旧贪心保留，受 maxDirs 与累计 maxBytes 双闸；
     * 落选（最旧/超量/超字节）的返回待删。bytes 需调用方预先算好（仅对存活目录算，孤儿不算省 IO）。
     */
    fun selectOverCap(survivors: List<OutboxEntry>, maxDirs: Int, maxBytes: Long): List<OutboxEntry> {
        val ordered = survivors.sortedByDescending { it.mtime }
        val kept = ArrayList<OutboxEntry>()
        var sum = 0L
        for (e in ordered) {
            if (kept.size < maxDirs && sum + e.bytes <= maxBytes) {
                kept += e
                sum += e.bytes
            }
        }
        val keptPaths = kept.map { it.dir.absolutePath }.toHashSet()
        return ordered.filter { it.dir.absolutePath !in keptPaths }
    }

    /**
     * outbox 生命周期清理（IO，启动后台调用，非主线程）：先删孤儿目录（run_logs 行已删），
     * 再对存活目录按目录数/字节背压删最旧。返回删除目录数。keepLogIds = 当前存活 run_logs id 集合
     * （含 RUNNING——正在写产物的运行其日志行在库内，不会被误删）。幂等：清完后再调返回 0。
     */
    fun cleanupOutbox(
        filesDir: File, wsRoot: File, keepLogIds: Set<Long>,
        maxDirs: Int = MAX_OUTBOX_DIRS, maxBytes: Long = MAX_OUTBOX_BYTES
    ): Int {
        val entries = ArrayList<OutboxEntry>()
        for (root in outboxRoots(filesDir, wsRoot)) {
            if (!root.isDirectory) continue
            root.listFiles()?.forEach { d ->
                if (!d.isDirectory) return@forEach
                val id = d.name.toLongOrNull() ?: return@forEach
                entries += OutboxEntry(d, id, d.lastModified())
            }
        }
        var removed = 0
        val orphans = selectOrphans(entries, keepLogIds)
        for (e in orphans) if (e.dir.deleteRecursively()) removed++
        val orphanPaths = orphans.map { it.dir.absolutePath }.toHashSet()
        // 字节只对存活目录算（孤儿已删，无需 walk）；背压闸通常不触发（产物均值极小）
        val survivors = entries.filter { it.dir.absolutePath !in orphanPaths }
            .map { it.copy(bytes = it.dir.walkTopDown().filter { f -> f.isFile }.sumOf { f -> f.length() }) }
        for (e in selectOverCap(survivors, maxDirs, maxBytes)) if (e.dir.deleteRecursively()) removed++
        return removed
    }
}
