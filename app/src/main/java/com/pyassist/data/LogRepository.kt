package com.pyassist.data

import android.content.Context
import com.pyassist.data.db.RunLogDao
import com.pyassist.data.db.RunLogEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/** 运行日志仓库：run_logs 表的写入/查询封装，供引擎与日志页使用。 */
@Singleton
class LogRepository @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val runLogDao: RunLogDao,
    private val runStepDao: com.pyassist.data.db.RunStepDao,
    private val scriptDao: com.pyassist.data.db.ScriptDao
) {
    /** 开始一次运行：写入 RUNNING 记录（category 按 LogTaxonomy 推导），返回 logId。
     *  chainId/resumeSeg 为长任务续跑链标识（非续跑 run 用默认值）。 */
    suspend fun startLog(scriptId: Long, triggerType: String, chainId: String = "", resumeSeg: Int = 0): Long =
        runLogDao.insert(
            RunLogEntity(
                scriptId = scriptId,
                triggerType = triggerType,
                startedAt = System.currentTimeMillis(),
                status = STATUS_RUNNING,
                category = LogTaxonomy.categoryOf(scriptId, triggerType),
                chainId = chainId,
                resumeSeg = resumeSeg
            )
        )

    /** 结束一次运行：置状态/完成时间/错误归类（errorKindOf 同一契约）；终态同时镜像一行进
     *  DataSpace（A+B 观察聚合器，供 Phase 3 反思 agent 与面板消费；尽力而为）。
     *  高频内部状态机喂数（LogTaxonomy.shouldPersist=false，如情境状态机）：终态不留痕——
     *  不置终态不镜像，连行带步骤流直接删（刷事件会把日志页和 runs 观察空间灌爆）；
     *  执行期的 RUNNING 行不受影响（状态簿记照常）。 */
    suspend fun finishLog(logId: Long, status: String) {
        val log = runLogDao.getById(logId) ?: return
        if (!LogTaxonomy.shouldPersist(log.triggerType, status)) {
            runStepDao.deleteForLogs(listOf(logId))
            runLogDao.deleteById(logId)
            return
        }
        val finishedAt = System.currentTimeMillis()
        runLogDao.update(
            log.copy(
                status = status, finishedAt = finishedAt,
                errorKind = LogTaxonomy.errorKindOf(status, log.output)
            )
        )
        if (status == STATUS_RUNNING) return
        val name = try { scriptDao.getById(log.scriptId)?.name.orEmpty() } catch (_: Exception) { "" }
        DataSpaceWriter.append(
            ctx, "runs",
            org.json.JSONObject()
                .put("script_id", log.scriptId)
                .put("name", name)
                .put("status", status)
                .put("dur_ms", finishedAt - log.startedAt)
                .put("trigger", log.triggerType)
        )
    }

    /** 追加输出（stdout+stderr 合并），总长截断到 100KB。 */
    suspend fun appendOutput(logId: Long, text: String) {
        val log = runLogDao.getById(logId) ?: return
        val merged = (log.output + text).takeLast(MAX_OUTPUT_CHARS)
        runLogDao.update(log.copy(output = merged))
    }

    /** agent 结构化步骤批量入库（ExecutionBus 500ms 一拍与 appendOutput 同批）。 */
    suspend fun appendSteps(steps: List<com.pyassist.data.db.RunStepEntity>) {
        if (steps.isNotEmpty()) runStepDao.insertAll(steps)
    }

    suspend fun getById(logId: Long): RunLogEntity? = runLogDao.getById(logId)

    /** 续跑协议：首段日志在首次续跑时回填链 id（无 checkpoint 的脚本链列恒空）。 */
    suspend fun setChainId(logId: Long, chainId: String) = runLogDao.setChainId(logId, chainId)

    suspend fun getRunning(): List<RunLogEntity> = runLogDao.getRunning()

    /** 观察单条日志的实时变化（编辑器运行输出面板用）。 */
    fun observeById(logId: Long): Flow<RunLogEntity?> = runLogDao.observeById(logId)

    fun observeForScript(scriptId: Long): Flow<List<RunLogEntity>> =
        runLogDao.observeForScript(scriptId)

    fun observeAll(): Flow<List<RunLogEntity>> = runLogDao.observeAll()

    /** 列表页轻量查询：筛选/搜索（含脚本名）下推 SQL，投影不含 output 全文。 */
    fun observeFilteredSummaries(
        scriptId: Long?, status: String?, triggerType: String?, q: String?, category: String?
    ): Flow<List<com.pyassist.data.db.RunLogSummary>> =
        runLogDao.observeFilteredSummaries(scriptId, status, triggerType, q, category)

    /** 近 24h 分类统计（P3 统计卡）。 */
    fun observeCategoryStats(): Flow<List<com.pyassist.data.db.CategoryStat>> =
        runLogDao.observeCategoryStats(System.currentTimeMillis() - 24 * 3600_000L)

    /** agent 结构化步骤流（详情页时间线）。 */
    fun observeStepsForLog(logId: Long): Flow<List<com.pyassist.data.db.RunStepEntity>> =
        runStepDao.observeForLog(logId)

    /** 一条运行的完整排障报告（复制分享用：分类/状态/错误类/步骤流/输出尾）。 */
    suspend fun buildReport(logId: Long): String {
        val log = runLogDao.getById(logId) ?: return "日志不存在: $logId"
        val name = runCatching { scriptDao.getById(log.scriptId)?.name }.getOrNull() ?: "#${log.scriptId}"
        val stepList = runStepDao.observeForLog(logId).first()
        return buildString {
            append("【运行报告】$name (logId=$logId)\n")
            append("分类: ${log.category}  状态: ${log.status}" +
                (if (log.errorKind.isNotEmpty()) "  错误类: ${log.errorKind}" else "") + "\n")
            append("触发: ${log.triggerType}  开始: ${log.startedAt}  时长: " +
                (if (log.finishedAt > 0) "${log.finishedAt - log.startedAt}ms" else "进行中") + "\n")
            // 长任务续跑链：第几段/链上已有几段（链 id 关联，段 logId 列出便于跳转排障）
            if (log.chainId.isNotEmpty()) {
                val chain = runLogDao.getByChainId(log.chainId)
                append("续跑链: 第${log.resumeSeg + 1}段/链上已有${chain.size}段" +
                    "（chain=${log.chainId.take(8)}…，段: " +
                    chain.joinToString(" → ") { "#${it.id}[${it.status}]" } + "）\n")
            }
            if (stepList.isNotEmpty()) {
                append("── 步骤流（${stepList.size} 步）──\n")
                stepList.forEach { s ->
                    val mark = if (s.ok == 1) "✓" else if (s.ok == 0) "✗" else "·"
                    append("$mark [${s.kind}] ${s.name} ${s.argsBrief.take(120)}\n")
                }
            }
            val tail = log.output.trimEnd().takeLast(3000)
            if (tail.isNotEmpty()) append("── 输出尾部 ──\n").append(tail)
        }
    }

    /** 统计聚合流（SQL 侧计算，不加载实体）。 */
    fun observeStats(): Flow<com.pyassist.data.db.RunLogStats> = runLogDao.observeStats()

    /** 触发类型去重列表（筛选器候选用）。 */
    fun observeTriggerTypes(): Flow<List<String>> = runLogDao.observeTriggerTypes()

    suspend fun delete(logId: Long) {
        runStepDao.deleteForLogs(listOf(logId))
        runLogDao.deleteById(logId)
    }

    suspend fun deleteAll(ids: Collection<Long>) {
        runStepDao.deleteForLogs(ids.toList())
        runLogDao.deleteByIds(ids.toList())
    }

    suspend fun deleteForScript(scriptId: Long) {
        runStepDao.deleteForLogs(runLogDao.getPageForScript(scriptId, 0, 100000).map { it.id })
        runLogDao.deleteForScript(scriptId)
    }

    /** 清除全部失败运行日志（FAILED，连同步骤流）；今日页「待处理 · 失败运行」清理用。返回删除条数。 */
    suspend fun deleteFailed(): Int {
        val ids = runLogDao.getFailedIds()
        if (ids.isEmpty()) return 0
        runStepDao.deleteForLogs(ids)
        return runLogDao.deleteFailed()
    }

    /** 自动清理：保留最近 [KEEP_DAYS] 天 且 最新 [KEEP_COUNT] 条，任一条件触及即删。
     *  产物 outbox 生命周期跟随本留存策略：日志行删了 → 对应 outbox 目录成孤儿一并回收（+ 字节/目录背压）。 */
    suspend fun cleanup(now: Long = System.currentTimeMillis()) {
        val byAge = runLogDao.deleteOlderThan(now - KEEP_DAYS * DAY_MILLIS)
        val byCount = runLogDao.deleteBeyondLatest(KEEP_COUNT)
        if (byAge > 0 || byCount > 0) {
            android.util.Log.i(TAG, "日志自动清理：过期删除 $byAge 条，超量删除 $byCount 条")
        }
        runCatching {
            val keep = runLogDao.allIds().toHashSet()
            val removed = ArtifactRoots.cleanupOutbox(ctx.filesDir, WorkspaceManager.rootOf(ctx), keep)
            if (removed > 0) android.util.Log.i(TAG, "产物 outbox 清理：回收 $removed 个无主/超量目录")
        }.onFailure { android.util.Log.w(TAG, "产物 outbox 清理失败（下次启动重试）", it) }
    }

    /** 一键清空当前筛选范围：条件与列表展示逐字段对齐；参数为 null（搜索词 null/空）= 该维度不限，全不限 = 删除全部日志。 */
    suspend fun deleteMatching(
        scriptId: Long?, status: String?, triggerType: String?, q: String?, category: String?
    ): Int =
        runLogDao.deleteMatching(scriptId, status, triggerType, q, category)

    // ─── 分页查询 ───

    /** 分页获取日志。 */
    suspend fun getPage(page: Int, pageSize: Int = PAGE_SIZE): List<RunLogEntity> =
        runLogDao.getPage(page * pageSize, pageSize)

    /** 按脚本分页获取日志。 */
    suspend fun getPageForScript(scriptId: Long, page: Int, pageSize: Int = PAGE_SIZE): List<RunLogEntity> =
        runLogDao.getPageForScript(scriptId, page * pageSize, pageSize)

    /** 总记录数。 */
    suspend fun count(): Int = runLogDao.count()

    companion object {
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_SUCCESS = "SUCCESS"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_KILLED = "KILLED"
        const val STATUS_TIMEOUT = "TIMEOUT"
        const val STATUS_CANCELED = "CANCELED"

        const val MAX_OUTPUT_CHARS = 100 * 1024

        /** 自动清理策略：保留最近 7 天。 */
        const val KEEP_DAYS = 7L

        /** 自动清理策略：最多保留最新 500 条。 */
        const val KEEP_COUNT = 500

        /** 分页大小。 */
        const val PAGE_SIZE = 50

        private const val DAY_MILLIS = 24L * 60 * 60 * 1000
        private const val TAG = "LogRepository"
    }
}
