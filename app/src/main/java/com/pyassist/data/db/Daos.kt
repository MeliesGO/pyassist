package com.pyassist.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** 脚本元数据 Dao：增删改查 + Flow 观察。 */
@Dao
interface ScriptDao {
    @Insert
    suspend fun insert(entity: ScriptEntity): Long

    @Update
    suspend fun update(entity: ScriptEntity)

    @Query("UPDATE scripts SET name = :name, updatedAt = :updatedAt WHERE id = :id")
    suspend fun rename(id: Long, name: String, updatedAt: Long)

    @Query("UPDATE scripts SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: Long, updatedAt: Long)

    @Query("UPDATE scripts SET runCount = runCount + 1 WHERE id = :id")
    suspend fun incrementRunCount(id: Long)

    @Query("UPDATE scripts SET folder = :folder WHERE id = :id")
    suspend fun setFolder(id: Long, folder: String)

    @Query("UPDATE scripts SET folder = :newFolder WHERE folder = :oldFolder")
    suspend fun renameFolder(oldFolder: String, newFolder: String)

    @Query("DELETE FROM scripts WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM scripts WHERE id = :id")
    suspend fun getById(id: Long): ScriptEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM scripts WHERE name = :name)")
    suspend fun existsByName(name: String): Boolean

    /** 按脚本名查（面板本地引用兜底：AI 生成的组合卡原语曾残留裸脚本名，见 PanelScripts.resolve）。 */
    @Query("SELECT * FROM scripts WHERE name = :name LIMIT 1")
    suspend fun getByName(name: String): ScriptEntity?

    /** 按全局身份 uuid 精确查（备份还原去重 / /call 按 uuid 寻址用）。 */
    @Query("SELECT * FROM scripts WHERE uuid = :uuid AND uuid != '' LIMIT 1")
    suspend fun getByUuid(uuid: String): ScriptEntity?

    /** 能力清单：所有已暴露（exposeName 非空）的脚本。 */
    @Query("SELECT * FROM scripts WHERE exposeName != '' ORDER BY exposeName ASC")
    suspend fun getExposed(): List<ScriptEntity>

    /** 按别名或 uuid 找已暴露脚本（/call 路由用；未暴露的一律不可见）。 */
    @Query("SELECT * FROM scripts WHERE exposeName != '' AND (exposeName = :key OR uuid = :key) LIMIT 1")
    suspend fun findExposedByKey(key: String): ScriptEntity?

    /** 别名唯一性检查（排除脚本自身）。 */
    @Query("SELECT EXISTS(SELECT 1 FROM scripts WHERE exposeName = :name AND id != :excludeId)")
    suspend fun existsExposeName(name: String, excludeId: Long): Boolean

    /** 设置/关闭对外暴露（exposeName 空串=关闭）。 */
    @Query("UPDATE scripts SET exposeName = :exposeName WHERE id = :id")
    suspend fun setExposure(id: Long, exposeName: String)

    /** 收藏开关（Step 46：收藏夹列表小组件数据源）。 */
    @Query("UPDATE scripts SET starred = :starred WHERE id = :id")
    suspend fun setStarred(id: Long, starred: Boolean)

    /**
     * 同步查收藏脚本（按名称排序）。仅供收藏夹小组件 RemoteViewsFactory 在 binder 线程调用，
     * 绝不在主线程调用——Room 未开 allowMainThreadQueries。
     */
    @Query("SELECT * FROM scripts WHERE starred = 1 ORDER BY name ASC")
    fun getStarredSync(): List<ScriptEntity>

    @Query("SELECT * FROM scripts ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ScriptEntity>>

    /** 某 WebApp 容器的全部登记行（同步 upsert/级联删除用）。 */
    @Query("SELECT * FROM scripts WHERE webappId = :webappId")
    suspend fun getByWebapp(webappId: String): List<ScriptEntity>

    /** 全部 WebApp 登记行（孤儿清扫用：容器已删的行摘登记）。 */
    @Query("SELECT * FROM scripts WHERE webappId != ''")
    suspend fun getWebappRegistered(): List<ScriptEntity>
}

/** 场景 Dao：常规 CRUD + Flow 观察（场景模式）。 */
@Dao
interface SceneDao {
    @Insert
    suspend fun insert(entity: SceneEntity): Long

    @Update
    suspend fun update(entity: SceneEntity)

    @Query("DELETE FROM scenes WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM scenes WHERE id = :id")
    suspend fun getById(id: Long): SceneEntity?

    /** 全量列表（HTTP /api/scenes 与 MCP list_scenes 用）。 */
    @Query("SELECT * FROM scenes ORDER BY updatedAt DESC")
    suspend fun getAll(): List<SceneEntity>

    @Query("SELECT * FROM scenes ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<SceneEntity>>
}

/** 触发器 Dao：按脚本维度管理触发器配置。 */
@Dao
interface TriggerDao {
    @Insert
    suspend fun insert(entity: TriggerEntity): Long

    @Update
    suspend fun update(entity: TriggerEntity)

    @Delete
    suspend fun delete(entity: TriggerEntity)

    @Query("DELETE FROM triggers WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM triggers WHERE scriptId = :scriptId")
    suspend fun deleteForScript(scriptId: Long)

    @Query("SELECT * FROM triggers WHERE id = :id")
    suspend fun getById(id: Long): TriggerEntity?

    @Query("SELECT * FROM triggers WHERE scriptId = :scriptId ORDER BY id ASC")
    fun observeForScript(scriptId: Long): Flow<List<TriggerEntity>>

    @Query("SELECT * FROM triggers WHERE enabled = 1")
    suspend fun getEnabled(): List<TriggerEntity>

    /** fire 成功后回写上次触发时间（按 scriptId+type 命中该脚本同类触发器）。 */
    @Query("UPDATE triggers SET lastFiredAt = :at WHERE scriptId = :scriptId AND type = :type")
    suspend fun updateLastFiredAt(scriptId: Long, type: String, at: Long)

    /** 按触发器行 id 回写上次触发时间（哨兵直挂的技能定时：scriptId=0 被多技能共享，不能按 scriptId 批量戳）。 */
    @Query("UPDATE triggers SET lastFiredAt = :at WHERE id = :id")
    suspend fun updateLastFiredAtById(id: Long, at: Long)

    /** 按类型清空触发器（Step 45 迁移：旧磁贴绑定触发器行一次性清除）。 */
    @Query("DELETE FROM triggers WHERE type = :type")
    suspend fun deleteByType(type: String)

    /** 排程/取消时维护下次触发时间（0=未排程）。 */
    @Query("UPDATE triggers SET nextRunAt = :at WHERE id = :id")
    suspend fun updateNextRunAt(id: Long, at: Long)

    @Query("SELECT * FROM triggers ORDER BY id ASC")
    fun observeAll(): Flow<List<TriggerEntity>>

    /** 查询指定工作流的触发器。 */
    @Query("SELECT * FROM triggers WHERE scriptId = :workflowId AND targetType = 'WORKFLOW' ORDER BY id ASC")
    fun observeForWorkflow(workflowId: Long): Flow<List<TriggerEntity>>

    /** 查询指定工作流的触发器（非 Flow）。 */
    @Query("SELECT * FROM triggers WHERE scriptId = :workflowId AND targetType = 'WORKFLOW' ORDER BY id ASC")
    suspend fun getForWorkflow(workflowId: Long): List<TriggerEntity>

    /** 删除指定工作流的触发器。 */
    @Query("DELETE FROM triggers WHERE scriptId = :workflowId AND targetType = 'WORKFLOW'")
    suspend fun deleteForWorkflow(workflowId: Long)

    /** WebApp 容器目标的触发器（targetPath 前缀 = webapps/<appId>/）。 */
    @Query("SELECT * FROM triggers WHERE targetType = 'WEBAPP' AND targetPath LIKE :prefix || '%' ORDER BY id ASC")
    fun observeForWebapp(prefix: String): Flow<List<TriggerEntity>>

    /** WebApp 容器目标的触发器（非 Flow；容器改名跟随 targetPath 改写用）。 */
    @Query("SELECT * FROM triggers WHERE targetType = 'WEBAPP' AND targetPath LIKE :prefix || '%'")
    suspend fun getForWebapp(prefix: String): List<TriggerEntity>

    /** 删除容器全部触发器（容器删除时级联）。 */
    @Query("DELETE FROM triggers WHERE targetType = 'WEBAPP' AND targetPath LIKE :prefix || '%'")
    suspend fun deleteForWebapp(prefix: String)
}

/** 日志列表轻量投影：不含 output 全文（单条可达 100KB），只带尾部 200 字符摘要（列表展示最后一行用）。 */
data class RunLogSummary(
    val id: Long,
    val scriptId: Long,
    val triggerType: String,
    val startedAt: Long,
    val finishedAt: Long,
    val status: String,
    val outputTail: String,
    /** 分类（LogTaxonomy；旧数据迁移已回填）。 */
    val category: String,
    /** 错误类型徽标（空=无）。 */
    val errorKind: String,
    /** 续跑段序号（0=首段/非续跑；>0 列表页打「续跑·第N段」标）。 */
    val resumeSeg: Int
)

/** 分类统计聚合投影（P3 统计卡：近 N 小时按 category 分组的总量/失败量）。 */
data class CategoryStat(
    val category: String,
    val total: Int,
    val failed: Int
)

/** 日志统计聚合投影（全部日志，COUNT/AVG 在 SQL 侧完成，不加载实体）。 */
data class RunLogStats(
    val total: Int,
    val success: Int,
    val failed: Int,
    val running: Int,
    val finished: Int,
    val avgDurationMs: Double?
)

/** 运行日志 Dao：写入与按脚本过滤查询。 */
@Dao
interface RunLogDao {
    @Insert
    suspend fun insert(entity: RunLogEntity): Long

    @Update
    suspend fun update(entity: RunLogEntity)

    @Query("SELECT * FROM run_logs WHERE id = :id")
    suspend fun getById(id: Long): RunLogEntity?

    /** 观察单条日志的实时变化（编辑器输出面板按 logId 精确绑定本次执行）。 */
    @Query("SELECT * FROM run_logs WHERE id = :id")
    fun observeById(id: Long): Flow<RunLogEntity?>

    @Query("SELECT * FROM run_logs WHERE status = 'RUNNING'")
    suspend fun getRunning(): List<RunLogEntity>

    @Query("SELECT * FROM run_logs WHERE scriptId = :scriptId ORDER BY startedAt DESC")
    fun observeForScript(scriptId: Long): Flow<List<RunLogEntity>>

    /** 续跑链全段（运行报告「第几段/共几段」用；按段序号升序）。 */
    @Query("SELECT * FROM run_logs WHERE chainId = :chainId ORDER BY resumeSeg ASC")
    suspend fun getByChainId(chainId: String): List<RunLogEntity>

    /** 轨迹导出（agent 上下文进化 P0）：近 sinceMs 的已完结 agent 运行，新→旧，封顶 limit。 */
    @Query(
        "SELECT * FROM run_logs WHERE category = 'agent' AND status != 'RUNNING'" +
            " AND startedAt > :sinceMs ORDER BY startedAt DESC LIMIT :limit"
    )
    suspend fun recentAgentRunsForExport(sinceMs: Long, limit: Int): List<RunLogEntity>

    /** 体设置「最近触发回看」：给定 triggerType 集合按 startedAt 倒序取最近 limit 条（页面 best-effort 展示）。 */
    @Query("SELECT * FROM run_logs WHERE triggerType IN (:types) ORDER BY startedAt DESC LIMIT :limit")
    suspend fun recentForTriggerTypes(types: List<String>, limit: Int): List<RunLogEntity>

    /** 续跑协议：首段日志在首次续跑时回填链 id。 */
    @Query("UPDATE run_logs SET chainId = :chainId WHERE id = :logId")
    suspend fun setChainId(logId: Long, chainId: String)

    @Query("SELECT * FROM run_logs ORDER BY startedAt DESC")
    fun observeAll(): Flow<List<RunLogEntity>>

    /**
     * 列表页轻量查询（筛选/搜索全部下推 SQL，不进内存）：
     * 搜索同时匹配输出内容与脚本名（scripts 子查询）；参数 null/空 = 该维度不限。
     */
    @Query(
        "SELECT l.id, l.scriptId, l.triggerType, l.startedAt, l.finishedAt, l.status," +
            " SUBSTR(l.output, -200) AS outputTail, l.category, l.errorKind, l.resumeSeg FROM run_logs l" +
            " WHERE (:scriptId IS NULL OR l.scriptId = :scriptId)" +
            " AND (:status IS NULL OR l.status = :status)" +
            " AND (:triggerType IS NULL OR l.triggerType = :triggerType)" +
            " AND (:category IS NULL OR l.category = :category)" +
            " AND (:q IS NULL OR :q = '' OR l.output LIKE '%'||:q||'%'" +
            "      OR l.scriptId IN (SELECT id FROM scripts WHERE name LIKE '%'||:q||'%'))" +
            " ORDER BY l.startedAt DESC"
    )
    fun observeFilteredSummaries(
        scriptId: Long?, status: String?, triggerType: String?, q: String?, category: String?
    ): Flow<List<RunLogSummary>>

    /** 近 N 毫秒按分类统计（P3 统计卡：总量/失败量 SQL 侧聚合）。 */
    @Query(
        "SELECT category, COUNT(*) AS total," +
            " SUM(CASE WHEN status IN ('FAILED','TIMEOUT') THEN 1 ELSE 0 END) AS failed" +
            " FROM run_logs WHERE startedAt > :sinceMs GROUP BY category ORDER BY total DESC"
    )
    fun observeCategoryStats(sinceMs: Long): Flow<List<CategoryStat>>

    /** 触发类型去重列表（筛选器候选用，不随当前筛选收缩）。 */
    @Query("SELECT DISTINCT triggerType FROM run_logs ORDER BY triggerType")    fun observeTriggerTypes(): Flow<List<String>>

    /** 统计聚合（SQL 侧 COUNT/AVG，全部日志，与筛选无关）。 */
    @Query(
        "SELECT COUNT(*) AS total," +
            " SUM(CASE WHEN status='SUCCESS' THEN 1 ELSE 0 END) AS success," +
            " SUM(CASE WHEN status='FAILED' THEN 1 ELSE 0 END) AS failed," +
            " SUM(CASE WHEN status='RUNNING' THEN 1 ELSE 0 END) AS running," +
            " SUM(CASE WHEN finishedAt>0 THEN 1 ELSE 0 END) AS finished," +
            " AVG(CASE WHEN finishedAt>0 THEN finishedAt-startedAt END) AS avgDurationMs" +
            " FROM run_logs"
    )
    fun observeStats(): Flow<RunLogStats>

    /** 分页查询：按 startedAt DESC 排序，跳过 offset 条，取 limit 条。 */
    @Query("SELECT * FROM run_logs ORDER BY startedAt DESC LIMIT :limit OFFSET :offset")
    suspend fun getPage(offset: Int, limit: Int): List<RunLogEntity>

    /** 按脚本分页查询。 */
    @Query("SELECT * FROM run_logs WHERE scriptId = :scriptId ORDER BY startedAt DESC LIMIT :limit OFFSET :offset")
    suspend fun getPageForScript(scriptId: Long, offset: Int, limit: Int): List<RunLogEntity>

    /** 最近一次聊天/语音助手通道运行（scriptId<=0 且 triggerType='VOICE'：AI 页/语音唤醒的 agent 任务），
     *  sinceMs 之后（AI 页切走/进程死亡后的答案自愈：定位该用户问题对应的那次运行）。
     *  2026-09-25 修复：旧版不限通道（scriptId<=0 即可），timemachine/TTS/反思等内置运行会被误捞成
     *  该用户问题的运行——输出里没有 say，写出「任务未正常结束：SUCCESS」墓碑（生产实证 msg 256/260）。 */
    @Query("SELECT * FROM run_logs WHERE scriptId <= 0 AND triggerType = 'VOICE' AND startedAt > :sinceMs ORDER BY id DESC LIMIT 1")
    suspend fun getLatestAssistantAfter(sinceMs: Long): RunLogEntity?

    /** 窗口内的最近一次聊天通道运行（墓碑修复：答案运行必在对应用户消息之后、下一条用户消息之前）。 */
    @Query("SELECT * FROM run_logs WHERE scriptId <= 0 AND triggerType = 'VOICE' AND startedAt > :sinceMs AND startedAt < :beforeMs ORDER BY id DESC LIMIT 1")
    suspend fun getAssistantBetween(sinceMs: Long, beforeMs: Long): RunLogEntity?

    /** 某脚本在某时刻窗口内的最近一次 SCHEDULE 运行（智能任务页「上次运行状态」：
     *  触发器与 run_logs 无外键，按 lastFiredAt 时间窗软关联——同秒多任务可能串，可接受的近似）。 */
    @Query(
        "SELECT * FROM run_logs WHERE scriptId = :scriptId AND triggerType = 'SCHEDULE' " +
            "AND startedAt BETWEEN :fromAt AND :toAt ORDER BY id DESC LIMIT 1"
    )
    suspend fun latestScheduleRunNear(scriptId: Long, fromAt: Long, toAt: Long): RunLogEntity?

    /** 总记录数。 */
    @Query("SELECT COUNT(*) FROM run_logs")
    suspend fun count(): Int

    /** 全部存活日志 id（产物 outbox 生命周期清理用：孤儿目录 = logId 不在本集合）。 */
    @Query("SELECT id FROM run_logs")
    suspend fun allIds(): List<Long>

    @Query("DELETE FROM run_logs WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM run_logs WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM run_logs WHERE scriptId = :scriptId")
    suspend fun deleteForScript(scriptId: Long)

    /** 待清除的失败运行 id（仅 FAILED；今日页「待处理 · 失败运行」清理用，步骤流按此级联删）。 */
    @Query("SELECT id FROM run_logs WHERE status = 'FAILED'")
    suspend fun getFailedIds(): List<Long>

    /** 清除全部失败运行日志（仅 FAILED，成功/超时记录不动）。 */
    @Query("DELETE FROM run_logs WHERE status = 'FAILED'")
    suspend fun deleteFailed(): Int

    /** 自动清理：删除 startedAt 早于 cutoff 的记录。 */
    @Query("DELETE FROM run_logs WHERE startedAt < :cutoffMillis")
    suspend fun deleteOlderThan(cutoffMillis: Long): Int

    /** 自动清理：只保留最新 keep 条（按自增 id 排序），删除更早的。 */
    @Query("DELETE FROM run_logs WHERE id NOT IN (SELECT id FROM run_logs ORDER BY id DESC LIMIT :keep)")
    suspend fun deleteBeyondLatest(keep: Int): Int

    /**
     * 一键清空：删除条件与列表查询 observeFilteredSummaries 逐字段对齐（含搜索词/分类）；
     * 参数为 null（搜索词 null/空）= 该维度不限，全不限 = 删全部。
     */
    @Query(
        "DELETE FROM run_logs WHERE (:scriptId IS NULL OR scriptId = :scriptId)" +
            " AND (:status IS NULL OR status = :status)" +
            " AND (:triggerType IS NULL OR triggerType = :triggerType)" +
            " AND (:category IS NULL OR category = :category)" +
            " AND (:q IS NULL OR :q = '' OR output LIKE '%'||:q||'%'" +
            "      OR scriptId IN (SELECT id FROM scripts WHERE name LIKE '%'||:q||'%'))"
    )
    suspend fun deleteMatching(
        scriptId: Long?, status: String?, triggerType: String?, q: String?, category: String?
    ): Int

    /** 自主账本 S4b：近 N 毫秒的无头运行（scriptId<=0 内置通道），尾部 2000 字符供提取最终 say 摘要。 */
    @Query(
        "SELECT id, triggerType, startedAt, finishedAt, status, SUBSTR(output, -2000) AS outputTail" +
            " FROM run_logs WHERE scriptId <= 0 AND startedAt > :sinceMs" +
            " ORDER BY startedAt DESC LIMIT :limit"
    )
    suspend fun getInternalRunsSince(sinceMs: Long, limit: Int = 100): List<HeadlessRunRow>

    /** 自主账本 S4b：近 N 毫秒无头运行的完成率聚合（终态才算入分母；RUNNING 排除）。 */
    @Query(
        "SELECT COUNT(*) AS total," +
            " SUM(CASE WHEN status = 'SUCCESS' THEN 1 ELSE 0 END) AS succeeded" +
            " FROM run_logs WHERE scriptId <= 0 AND startedAt > :sinceMs AND status != 'RUNNING'"
    )
    suspend fun internalCompletionSince(sinceMs: Long): InternalCompletionRow?
}

/** 自主账本：无头任务行投影（不含 output 全文，尾部 2000 字符提取 say 用）。 */
data class HeadlessRunRow(
    val id: Long,
    val triggerType: String,
    val startedAt: Long,
    val finishedAt: Long,
    val status: String,
    val outputTail: String
)

/** 自主账本：无头运行完成率聚合投影。 */
data class InternalCompletionRow(
    val total: Int,
    val succeeded: Int
)

/** pip 包记录 Dao。 */@Dao
interface PackageDao {
    @Insert
    suspend fun insert(entity: PackageEntity): Long

    @Delete
    suspend fun delete(entity: PackageEntity)

    @Query("DELETE FROM packages WHERE name = :name")
    suspend fun deleteByName(name: String)

    @Query("DELETE FROM packages WHERE source = :source")
    suspend fun deleteBySource(source: String)

    @Query("SELECT * FROM packages ORDER BY installedAt DESC")
    fun observeAll(): Flow<List<PackageEntity>>
}

/**
 * PyBus State 持久化 Dao。供 :py 进程的 StateManager 同步调用（引擎线程池/调度线程，
 * 绝不在主线程调用——Room 未开 allowMainThreadQueries）。
 */
@Dao
interface PyBusStateDao {
    @Query("SELECT * FROM pybus_state WHERE `key` = :key")
    fun get(key: String): PyBusStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(entity: PyBusStateEntity)

    @Query("DELETE FROM pybus_state WHERE `key` = :key")
    fun delete(key: String)

    /** 清理已过期条目（expireAt > 0 且早于 now）。 */
    @Query("DELETE FROM pybus_state WHERE expireAt > 0 AND expireAt <= :now")
    fun deleteExpired(now: Long)
}

/** 节点注册表 Dao。 */
@Dao
interface NodeDao {
    @Insert
    suspend fun insert(entity: NodeEntity): Long

    @Update
    suspend fun update(entity: NodeEntity)

    @Query("DELETE FROM nodes WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM nodes WHERE id = :id")
    suspend fun getById(id: Long): NodeEntity?

    @Query("SELECT * FROM nodes WHERE name = :name LIMIT 1")
    suspend fun getByName(name: String): NodeEntity?

    @Query("SELECT * FROM nodes ORDER BY category ASC, name ASC")
    fun observeAll(): Flow<List<NodeEntity>>

    @Query("SELECT * FROM nodes WHERE category = :category ORDER BY name ASC")
    fun observeByCategory(category: String): Flow<List<NodeEntity>>

    @Query("SELECT DISTINCT category FROM nodes ORDER BY category ASC")
    suspend fun getAllCategories(): List<String>

    @Query("SELECT * FROM nodes WHERE isBuiltIn = 1")
    suspend fun getBuiltIn(): List<NodeEntity>

    /** 按全局身份 uuid 查（工作区对账：外部重命名跟随用）。 */
    @Query("SELECT * FROM nodes WHERE uuid = :uuid AND uuid != '' LIMIT 1")
    suspend fun getByUuid(uuid: String): NodeEntity?

    @Query("UPDATE nodes SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: Long, updatedAt: Long)
}

/** 工作流 Dao。 */
@Dao
interface WorkflowDao {
    @Insert
    suspend fun insert(entity: WorkflowEntity): Long

    @Update
    suspend fun update(entity: WorkflowEntity)

    @Query("DELETE FROM workflows WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM workflows WHERE id = :id")
    suspend fun getById(id: Long): WorkflowEntity?

    @Query("SELECT * FROM workflows ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<WorkflowEntity>>

    @Query("UPDATE workflows SET enabled = :enabled, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean, updatedAt: Long)

    @Query("SELECT * FROM workflows WHERE enabled = 1")
    suspend fun getEnabled(): List<WorkflowEntity>
}

/** 设备注册表 Dao：增删改查 + Flow 观察。 */
@Dao
interface DeviceDao {
    @Insert
    suspend fun insert(entity: DeviceEntity): Long

    @Update
    suspend fun update(entity: DeviceEntity)

    @Query("DELETE FROM devices WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM devices ORDER BY id ASC")
    fun observeAll(): Flow<List<DeviceEntity>>

    @Query("SELECT * FROM devices ORDER BY id ASC")
    suspend fun getAll(): List<DeviceEntity>

    @Query("SELECT * FROM devices WHERE name = :name LIMIT 1")
    suspend fun getByName(name: String): DeviceEntity?

    /** 回写最近连通时间（ping 成功时调用）。 */
    @Query("UPDATE devices SET lastSeenAt = :at WHERE id = :id")
    suspend fun touchSeen(id: Long, at: Long)
}

/** 工作流运行日志 Dao。 */
@Dao
interface WorkflowRunDao {
    @Insert
    suspend fun insert(entity: WorkflowRunEntity): Long

    @Update
    suspend fun update(entity: WorkflowRunEntity)

    @Query("SELECT * FROM workflow_runs WHERE id = :id")
    suspend fun getById(id: Long): WorkflowRunEntity?

    @Query("SELECT * FROM workflow_runs WHERE id = :id")
    fun observeById(id: Long): Flow<WorkflowRunEntity?>

    @Query("SELECT * FROM workflow_runs WHERE workflowId = :workflowId ORDER BY startedAt DESC")
    fun observeForWorkflow(workflowId: Long): Flow<List<WorkflowRunEntity>>

    @Query("SELECT * FROM workflow_runs ORDER BY startedAt DESC")
    fun observeAll(): Flow<List<WorkflowRunEntity>>

    @Query("DELETE FROM workflow_runs WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM workflow_runs WHERE startedAt < :cutoffMillis")
    suspend fun deleteOlderThan(cutoffMillis: Long): Int
}

/** 聊天会话 Dao（AI 页多会话）。 */
@Dao
interface ChatSessionDao {
    @Insert
    suspend fun insert(entity: ChatSessionEntity): Long

    @Update
    suspend fun update(entity: ChatSessionEntity)

    @Query("SELECT * FROM chat_sessions ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ChatSessionEntity>>

    @Query("SELECT * FROM chat_sessions WHERE id = :id")
    suspend fun getById(id: Long): ChatSessionEntity?

    @Query("DELETE FROM chat_sessions WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** 最近活跃的会话（启动时恢复用）。 */
    @Query("SELECT * FROM chat_sessions ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getLatest(): ChatSessionEntity?

    /** 会话绑定人格卡（>0=本会话锁定该人格；0=跟随全局当前人格）。 */
    @Query("UPDATE chat_sessions SET personaId = :personaId WHERE id = :id")
    suspend fun setPersonaId(id: Long, personaId: Long)

    /** 未读主动消息 +1（ChatApi.post 到达；SQL 自增免读改写竞态，AI 中枢角标用）。 */
    @Query("UPDATE chat_sessions SET unread = unread + 1 WHERE id = :id")
    suspend fun bumpUnread(id: Long)

    /** 未读清零（用户打开该会话 / 正在读该会话）。 */
    @Query("UPDATE chat_sessions SET unread = 0 WHERE id = :id")
    suspend fun clearUnread(id: Long)

    /** 全部会话未读总和（AI Tab 角标；Room 流跨进程有效——prefs 计数在 :py 写入时主进程收不到）。 */
    @Query("SELECT COALESCE(SUM(unread), 0) FROM chat_sessions")
    fun observeTotalUnread(): kotlinx.coroutines.flow.Flow<Int>

    /** 会话绑定的人格卡 id（0=未绑定；会话不存在返回 null）。 */
    @Query("SELECT personaId FROM chat_sessions WHERE id = :id")
    suspend fun getPersonaId(id: Long): Long?
}

/** 人格卡 Dao（Character AI 式人格卡：内置预置卡在前，可改不可删由 PersonaStore 守护）。 */
@Dao
interface PersonaDao {
    @Insert
    suspend fun insert(entity: PersonaEntity): Long

    @Update
    suspend fun update(entity: PersonaEntity)

    @Query("DELETE FROM personas WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("SELECT * FROM personas WHERE id = :id")
    suspend fun getById(id: Long): PersonaEntity?

    /** 全量人格卡（内置卡在前，同类内按 id 升序=预置 1-3 固定打头）。 */
    @Query("SELECT * FROM personas ORDER BY builtin DESC, id ASC")
    suspend fun getAll(): List<PersonaEntity>

    /** 全量人格卡 Flow 观察（人格管理页用，排序同 getAll）。 */
    @Query("SELECT * FROM personas ORDER BY builtin DESC, id ASC")
    fun observeAll(): Flow<List<PersonaEntity>>
}

/** 聊天消息 Dao（按 sessionId 隔离）。 */
@Dao
interface ChatMessageDao {
    @Insert
    suspend fun insert(entity: ChatMessageEntity): Long

    @Update
    suspend fun update(entity: ChatMessageEntity)

    @Query("SELECT * FROM chat_messages WHERE sessionId = :sessionId ORDER BY ts ASC, id ASC")
    fun observeForSession(sessionId: Long): Flow<List<ChatMessageEntity>>

    @Query("DELETE FROM chat_messages WHERE sessionId = :sessionId")
    suspend fun deleteForSession(sessionId: Long)

    @Query("DELETE FROM chat_messages WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** 会话最新消息时间戳（会话列表排序/预览用）。 */
    @Query("SELECT MAX(ts) FROM chat_messages WHERE sessionId = :sessionId")
    suspend fun latestTsForSession(sessionId: Long): Long?
}

/** Skill（agent 任务模板）Dao。 */
@Dao
interface SkillDao {
    @Insert
    suspend fun insert(entity: SkillEntity): Long

    @Update
    suspend fun update(entity: SkillEntity)

    @Query("SELECT * FROM skills WHERE id = :id")
    suspend fun getById(id: Long): SkillEntity?

    @Query("SELECT * FROM skills ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<SkillEntity>>

    /** 启用的 skill（agent 注入用）。 */
    @Query("SELECT * FROM skills WHERE enabled = 1 ORDER BY updatedAt DESC")
    suspend fun getEnabled(): List<SkillEntity>

    /** 触发计数+1 并戳最近触发时间（S4b 自主账本：触发词命中/定时 fire 埋点）。 */
    @Query("UPDATE skills SET useCount = useCount + 1, lastUsedAt = :at WHERE id = :id")
    suspend fun recordUse(id: Long, at: Long)

    /** 按名触发计数（agent.py 语义命中经桥只知名称；同名不存在时 0 行静默）。 */
    @Query("UPDATE skills SET useCount = useCount + 1, lastUsedAt = :at WHERE name = :name")
    suspend fun recordUseByName(name: String, at: Long)

    @Query("DELETE FROM skills WHERE id = :id")
    suspend fun deleteById(id: Long)
}

/** 触发器评估日志 Dao（D1 排障可见性：触发/未触发+原因）。 */
@Dao
interface TriggerLogDao {
    @Insert
    suspend fun insert(entity: TriggerLogEntity): Long

    /** 全库最近评估记录（总览页按 triggerId 分组展示，新的在前）。 */
    @Query("SELECT * FROM trigger_logs ORDER BY id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<TriggerLogEntity>>

    /** 单触发器容量裁剪：只保留最近 keep 条。 */
    @Query(
        "DELETE FROM trigger_logs WHERE triggerId = :triggerId AND id NOT IN " +
            "(SELECT id FROM trigger_logs WHERE triggerId = :triggerId ORDER BY id DESC LIMIT :keep)"
    )
    suspend fun pruneForTrigger(triggerId: Long, keep: Int)

    /** 全库过期清理（触发器删除后的孤儿行兜底）。 */
    @Query("DELETE FROM trigger_logs WHERE ts < :cutoff")
    suspend fun pruneBefore(cutoff: Long)

    /** 单触发器视角（详情视图：命中/跳过+完整原因链，新的在前）。 */
    @Query("SELECT * FROM trigger_logs WHERE triggerId = :triggerId ORDER BY id DESC LIMIT :limit")
    fun observeForTrigger(triggerId: Long, limit: Int = 100): Flow<List<TriggerLogEntity>>
}

/** agent 结构化步骤 Dao（分类日志 P1）：按 logId 取步骤时间线；级联随 run_logs 手动清。 */
@Dao
interface RunStepDao {
    @Insert
    suspend fun insertAll(entities: List<RunStepEntity>)

    /** 一次运行的全部步骤（按 seq 升序）。 */
    @Query("SELECT * FROM run_steps WHERE logId = :logId ORDER BY seq ASC")
    fun observeForLog(logId: Long): Flow<List<RunStepEntity>>

    /** 多次运行的全部步骤（轨迹导出用；logId 分组内按 seq 升序）。 */
    @Query("SELECT * FROM run_steps WHERE logId IN (:logIds) ORDER BY logId ASC, seq ASC")
    suspend fun getForLogs(logIds: List<Long>): List<RunStepEntity>

    /** 一次运行的步骤数（列表页徽标用）。 */
    @Query("SELECT COUNT(*) FROM run_steps WHERE logId = :logId")
    suspend fun countForLog(logId: Long): Int

    /** 随 run_logs 删除级联清理（LogRepository.delete/cleanup 调用）。 */
    @Query("DELETE FROM run_steps WHERE logId IN (:logIds)")
    suspend fun deleteForLogs(logIds: List<Long>)

    /**
     * 自主账本 S4b 行为指标聚合（近 N 毫秒，SQL 侧 COUNT，不加载实体）：
     * 工具成败、确认弹窗三态（拒绝/超时从 tool_done 摘要文本识别；允许=危险工具成功调用，近似口径）、
     * 工具调用轮次（tool_call 总数，平均轮次 = 它除以同期无头运行数，展示层算）。
     */
    @Query(
        "SELECT" +
            " SUM(CASE WHEN kind = 'tool_done' AND ok = 1 THEN 1 ELSE 0 END) AS toolOk," +
            " SUM(CASE WHEN kind = 'tool_done' AND ok = 0 THEN 1 ELSE 0 END) AS toolFail," +
            " SUM(CASE WHEN kind = 'tool_done' AND ok = 1 AND name IN (:dangerTools) THEN 1 ELSE 0 END) AS confirmAllowed," +
            " SUM(CASE WHEN kind = 'tool_done' AND ok = 0 AND argsBrief LIKE '%用户%拒绝%' THEN 1 ELSE 0 END) AS confirmDenied," +
            " SUM(CASE WHEN kind = 'tool_done' AND ok = 0 AND argsBrief LIKE '%确认超时%' THEN 1 ELSE 0 END) AS confirmTimeout," +
            " SUM(CASE WHEN kind = 'tool_call' THEN 1 ELSE 0 END) AS toolCalls" +
            " FROM run_steps WHERE ts > :sinceMs"
    )
    suspend fun behaviorStatsSince(sinceMs: Long, dangerTools: List<String>): BehaviorStatRow?
}

/** 自主账本：行为指标聚合投影（指标比率由 AutonomyLedger 纯函数算）。 */
data class BehaviorStatRow(
    val toolOk: Int,
    val toolFail: Int,
    val confirmAllowed: Int,
    val confirmDenied: Int,
    val confirmTimeout: Int,
    val toolCalls: Int
)

/** 建议收件箱 Dao（A+B Phase 3）。 */
@Dao
interface ProposalDao {
    @Insert
    suspend fun insert(entity: ProposalEntity): Long

    /** 待处理建议（新的在前）。 */
    @Query("SELECT * FROM proposals WHERE status = 0 ORDER BY id DESC")
    fun observeActive(): Flow<List<ProposalEntity>>

    /** 同标题的待处理建议（反思提交去重用）。 */
    @Query("SELECT * FROM proposals WHERE status = 0 AND title = :title LIMIT 1")
    suspend fun findActiveByTitle(title: String): ProposalEntity?

    @Query("UPDATE proposals SET status = :status WHERE id = :id")
    suspend fun setStatus(id: Long, status: Int)

    /** 自主账本 S4b 提案账：按状态分组计数（0=待处理 1=已采纳 2=已忽略）。 */
    @Query("SELECT status AS status, COUNT(*) AS cnt FROM proposals GROUP BY status")
    suspend fun countByStatus(): List<ProposalStatusCount>

    /** 最近 N 条提议标题（模式挖掘去重与战绩回流用；含待处理/已处理全部状态，新在前）。 */
    @Query("SELECT title FROM proposals ORDER BY id DESC LIMIT :limit")
    suspend fun recentTitles(limit: Int): List<String>

    /** 收件箱容量裁剪：已处理（采纳/忽略）超过 keep 条时删最旧。 */
    @Query(
        "DELETE FROM proposals WHERE status != 0 AND id NOT IN " +
            "(SELECT id FROM proposals WHERE status != 0 ORDER BY id DESC LIMIT :keep)"
    )
    suspend fun pruneHandled(keep: Int)
}

/** 自主账本：提案状态计数投影。 */
data class ProposalStatusCount(
    val status: Int,
    val cnt: Int
)

/** 常驻问答关注项 Dao（关注列表：UI 流观察 + Worker 到期取数/判定回写）。 */
@Dao
interface WatchlistDao {
    @Insert
    suspend fun insert(entity: WatchlistEntity): Long

    @Update
    suspend fun update(entity: WatchlistEntity)

    @Delete
    suspend fun delete(entity: WatchlistEntity)

    @Query("SELECT * FROM watchlist WHERE id = :id")
    suspend fun getById(id: Long): WatchlistEntity?

    /** 全量关注列表（新的在前）。 */
    @Query("SELECT * FROM watchlist ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<WatchlistEntity>>

    /** 到期项（启用且 上次巡查+频率 ≤ now；最久未查的在前，Worker 逐项串行巡查）。 */
    @Query("SELECT * FROM watchlist WHERE enabled = 1 AND lastCheckAt + freqMinutes * 60000 <= :now ORDER BY lastCheckAt ASC")
    suspend fun dueItems(now: Long): List<WatchlistEntity>

    /** 启用项计数（常驻心跳零对象冻结判定用）。 */
    @Query("SELECT COUNT(*) FROM watchlist WHERE enabled = 1")
    suspend fun countEnabled(): Int
}

/** Watch 观察项 Dao（运行时原语：UI 流观察 + Worker 到期取数/判定回写，docs/Watch运行时原语方案.md）。 */
@Dao
interface WatchDao {
    @Insert
    suspend fun insert(entity: WatchEntity): Long

    @Update
    suspend fun update(entity: WatchEntity)

    @Delete
    suspend fun delete(entity: WatchEntity)

    @Query("SELECT * FROM watches WHERE id = :id")
    suspend fun getById(id: Long): WatchEntity?

    /** 全量观察项（新的在前）。 */
    @Query("SELECT * FROM watches ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<WatchEntity>>

    /** 到期项（启用且 上次观察+周期 ≤ now；最久未查的在前，Worker 逐项串行观察）。 */
    @Query("SELECT * FROM watches WHERE enabled = 1 AND lastCheckAt + pollMinutes * 60000 <= :now ORDER BY lastCheckAt ASC")
    suspend fun dueItems(now: Long): List<WatchEntity>

    @Query("UPDATE watches SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    /** 启用项计数（常驻心跳零对象冻结判定用）。 */
    @Query("SELECT COUNT(*) FROM watches WHERE enabled = 1")
    suspend fun countEnabled(): Int
}

/** 任务队列 Dao（B3 可靠执行 substrate：调度循环取到期任务/幂等查重/状态过滤）。 */
@Dao
interface JobDao {
    @Insert
    suspend fun insert(entity: JobEntity): Long

    @Update
    suspend fun update(entity: JobEntity)

    @Query("SELECT * FROM jobs WHERE id = :id")
    suspend fun getById(id: Long): JobEntity?

    /** 到期候选（status/runAt 下推 SQL；运行窗口过滤在 Kotlin 侧走 JobPolicy.isDue）。 */
    @Query("SELECT * FROM jobs WHERE status = 'PENDING' AND runAt <= :nowMs ORDER BY runAt ASC LIMIT :limit")
    suspend fun getDue(nowMs: Long, limit: Int): List<JobEntity>

    @Query("SELECT COUNT(*) FROM jobs WHERE status = 'RUNNING'")
    suspend fun countRunning(): Int

    /** 幂等查重：同键存活任务（PENDING/RUNNING）不重复入队。 */
    @Query("SELECT * FROM jobs WHERE idempotencyKey = :key AND status IN ('PENDING','RUNNING') LIMIT 1")
    suspend fun getByIdempotency(key: String): JobEntity?

    @Query("SELECT * FROM jobs WHERE status = :status ORDER BY runAt ASC")
    suspend fun getByStatus(status: String): List<JobEntity>

    /** 可选清理：全部已终态任务。 */
    @Query("DELETE FROM jobs WHERE status IN ('DONE','FAILED','CANCELLED')")
    suspend fun clearFinished()
}
