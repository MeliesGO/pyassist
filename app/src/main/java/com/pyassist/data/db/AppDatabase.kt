package com.pyassist.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** 应用主数据库，契约见施工文档 Part 1.6。 */
@Database(
    entities = [ScriptEntity::class, TriggerEntity::class, RunLogEntity::class, PackageEntity::class, PyBusStateEntity::class, NodeEntity::class, WorkflowEntity::class, WorkflowRunEntity::class, DeviceEntity::class, SkillEntity::class, ChatSessionEntity::class, ChatMessageEntity::class, TriggerLogEntity::class, ProposalEntity::class, RunStepEntity::class, SceneEntity::class, WatchlistEntity::class, PersonaEntity::class, JobEntity::class, WatchEntity::class],
    version = 33,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun scriptDao(): ScriptDao
    abstract fun triggerDao(): TriggerDao
    abstract fun triggerLogDao(): TriggerLogDao
    abstract fun runStepDao(): RunStepDao
    abstract fun proposalDao(): ProposalDao
    abstract fun runLogDao(): RunLogDao
    abstract fun packageDao(): PackageDao
    abstract fun pybusStateDao(): PyBusStateDao
    abstract fun nodeDao(): NodeDao
    abstract fun workflowDao(): WorkflowDao
    abstract fun workflowRunDao(): WorkflowRunDao
    abstract fun deviceDao(): DeviceDao
    abstract fun skillDao(): SkillDao
    abstract fun chatSessionDao(): ChatSessionDao
    abstract fun chatMessageDao(): ChatMessageDao
    abstract fun sceneDao(): SceneDao
    abstract fun watchlistDao(): WatchlistDao
    abstract fun personaDao(): PersonaDao
    abstract fun jobDao(): JobDao
    abstract fun watchDao(): WatchDao

    companion object {
        /** 1→2：triggers 表加 conditionsJson 列（多条件触发器，空串=无条件）。 */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE triggers ADD COLUMN conditionsJson TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 2→3：scripts 表加 folder 列（脚本文件夹分组，空串=未分类）。 */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scripts ADD COLUMN folder TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 3→4：triggers 表加 lastFiredAt/nextRunAt 列（触发时间展示，0=无记录/未排程）。 */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE triggers ADD COLUMN lastFiredAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE triggers ADD COLUMN nextRunAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 4→5：新增 pybus_state 表（PyBus State 持久化：key/valueJson/expireAt）。 */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pybus_state` (" +
                        "`key` TEXT NOT NULL PRIMARY KEY, " +
                        "`valueJson` TEXT NOT NULL, " +
                        "`expireAt` INTEGER NOT NULL DEFAULT 0)"
                )
            }
        }

        /** 5→6：新增 nodes / workflows / workflow_runs 三张表（图形化编排系统）。 */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `nodes` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`category` TEXT NOT NULL, " +
                        "`description` TEXT NOT NULL DEFAULT '', " +
                        "`nodeType` TEXT NOT NULL, " +
                        "`scriptPath` TEXT NOT NULL, " +
                        "`manifestJson` TEXT NOT NULL, " +
                        "`isBuiltIn` INTEGER NOT NULL DEFAULT 0, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `workflows` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`description` TEXT NOT NULL DEFAULT '', " +
                        "`graphJson` TEXT NOT NULL, " +
                        "`enabled` INTEGER NOT NULL DEFAULT 0, " +
                        "`triggerJson` TEXT NOT NULL DEFAULT '', " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `workflow_runs` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`workflowId` INTEGER NOT NULL, " +
                        "`triggerType` TEXT NOT NULL, " +
                        "`startedAt` INTEGER NOT NULL, " +
                        "`finishedAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`status` TEXT NOT NULL, " +
                        "`nodeOutputs` TEXT NOT NULL DEFAULT '', " +
                        "`error` TEXT NOT NULL DEFAULT '')"
                )
            }
        }

        /** 6→7：triggers 表加 targetType 列（触发器目标类型：SCRIPT=脚本，WORKFLOW=工作流）。 */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE triggers ADD COLUMN targetType TEXT NOT NULL DEFAULT 'SCRIPT'")
            }
        }

        /** 7→8：新增 devices 表（设备注册表：其他设备的信息与联动方式，供 pyext.remote 调用）。 */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `devices` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`channel` TEXT NOT NULL, " +
                        "`address` TEXT NOT NULL, " +
                        "`token` TEXT NOT NULL DEFAULT '', " +
                        "`configJson` TEXT NOT NULL DEFAULT '', " +
                        "`note` TEXT NOT NULL DEFAULT '', " +
                        "`createdAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`updatedAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastSeenAt` INTEGER NOT NULL DEFAULT 0)"
                )
            }
        }

        /**
         * 8→9：scripts 表加 uuid / exposeName 列（脚本能力暴露，Step 34）。
         * uuid 用 randomblob 拼成 UUIDv4 形态回填存量行（纯 SQL，无逐行代码迁移）。
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scripts ADD COLUMN uuid TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE scripts ADD COLUMN exposeName TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    "UPDATE scripts SET uuid = " +
                        "lower(hex(randomblob(4))) || '-' || " +
                        "lower(hex(randomblob(2))) || '-4' || substr(lower(hex(randomblob(2))), 2) || '-' || " +
                        "lower(hex(randomblob(2))) || '-' || " +
                        "lower(hex(randomblob(6))) WHERE uuid = ''"
                )
            }
        }

        /** 9→10：scripts 表加 starred 列（收藏标记，Step 46 收藏夹列表小组件数据源）。 */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scripts ADD COLUMN starred INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 10→11：新增 skills 表（agent 任务模板：名称/触发词/指令模板/工具白名单/版本）。 */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `skills` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`description` TEXT NOT NULL DEFAULT '', " +
                        "`triggerPhrase` TEXT NOT NULL DEFAULT '', " +
                        "`promptTemplate` TEXT NOT NULL DEFAULT '', " +
                        "`allowedToolsJson` TEXT NOT NULL DEFAULT '', " +
                        "`enabled` INTEGER NOT NULL DEFAULT 1, " +
                        "`version` INTEGER NOT NULL DEFAULT 1, " +
                        "`createdAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`updatedAt` INTEGER NOT NULL DEFAULT 0)"
                )
            }
        }

        /** 11→12：新增 chat_sessions / chat_messages 两表（AI 页多会话，消息按 sessionId 隔离）。 */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `chat_sessions` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`updatedAt` INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `chat_messages` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`sessionId` INTEGER NOT NULL, " +
                        "`role` TEXT NOT NULL, " +
                        "`text` TEXT NOT NULL DEFAULT '', " +
                        "`stepsJson` TEXT NOT NULL DEFAULT '', " +
                        "`result` TEXT, " +
                        "`error` INTEGER NOT NULL DEFAULT 0, " +
                        "`scriptId` INTEGER NOT NULL DEFAULT 0, " +
                        "`feedback` INTEGER NOT NULL DEFAULT 0, " +
                        "`kind` TEXT NOT NULL DEFAULT 'normal', " +
                        "`ts` INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chat_messages_sessionId_ts` ON `chat_messages`(`sessionId`, `ts`)")
            }
        }

        /** 12→13：skills 表加 backupJson 列（上一版快照，skill 回滚用）。 */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE skills ADD COLUMN backupJson TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 13→14：skills 表加 scheduleCron 列（skill 定时触发 cron；空=不挂）。 */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE skills ADD COLUMN scheduleCron TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 14→15：skills 表加 bundledScriptsJson 列（C2 组合包附带脚本集）。 */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE skills ADD COLUMN bundledScriptsJson TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 15→16：scripts 表加 language 列（python/javascript——JS 脚本收编脚本库，WebApp 容器 P2）。 */
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scripts ADD COLUMN language TEXT NOT NULL DEFAULT 'python'")
            }
        }

        /** 16→17：triggers 表加 targetPath 列（WEBAPP 目标的容器脚本路径，WebApp 容器挂定时触发）。 */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE triggers ADD COLUMN targetPath TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 18→19：新增 proposals 表（A+B Phase 3 建议收件箱：反思 agent 提交、聊天页采纳）。 */
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `proposals` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`detail` TEXT NOT NULL, " +
                        "`task` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`status` INTEGER NOT NULL)"
                )
            }
        }

        /** 17→18：新增 trigger_logs 表（D1 排障可见性：自动触发链路每次评估一行，触发/未触发+原因）。 */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `trigger_logs` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`triggerId` INTEGER NOT NULL, " +
                        "`ts` INTEGER NOT NULL, " +
                        "`fired` INTEGER NOT NULL, " +
                        "`reason` TEXT NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trigger_logs_triggerId` ON `trigger_logs`(`triggerId`)")
            }
        }

        /**
         * 19→20：分类日志 P1+P2——run_logs 加 category/errorKind 列（按 (scriptId,triggerType) 规则回填，
         * 与 LogTaxonomy.categoryOf/errorKindOf 同一契约）；新增 run_steps 表（agent 结构化步骤）；
         * trigger_logs 加 detail 列（判定链明细：未满足条件/冷却剩余等）。
         */
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE run_logs ADD COLUMN category TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE run_logs ADD COLUMN errorKind TEXT NOT NULL DEFAULT ''")
                // category 回填（与 LogTaxonomy.categoryOf 同规则）
                db.execSQL(
                    "UPDATE run_logs SET category = CASE " +
                        "WHEN scriptId = -1 THEN 'agent' " +
                        "WHEN scriptId IN (-2,-3) THEN 'system' " +
                        "WHEN scriptId = 0 AND triggerType = 'OBSERVER' THEN 'system' " +
                        "WHEN scriptId = 0 AND triggerType = 'manual' THEN 'system' " +
                        "WHEN scriptId = 0 THEN 'agent' " +
                        "WHEN triggerType IN ('mcp','http','device') THEN 'external' " +
                        "ELSE 'script' END"
                )
                // errorKind 回填（终态直译 + FAILED 粗匹配；与 errorKindOf 同优先级序）
                db.execSQL(
                    "UPDATE run_logs SET errorKind = CASE " +
                        "WHEN status IN ('SUCCESS','RUNNING') THEN '' " +
                        "WHEN status = 'TIMEOUT' THEN 'timeout' " +
                        "WHEN status = 'KILLED' THEN 'killed' " +
                        "WHEN output LIKE '%ConnectError%' OR output LIKE '%ReadTimeout%' OR output LIKE '%Connection refused%' OR output LIKE '%URLError%' OR output LIKE '%HTTPError%' THEN 'network' " +
                        "WHEN output LIKE '%401%' OR output LIKE '%api_key%' OR output LIKE '%API key%' OR output LIKE '%quota%' THEN 'llm' " +
                        "WHEN output LIKE '%Permission%' OR output LIKE '%权限%' OR output LIKE '%未授权%' THEN 'permission' " +
                        "WHEN output LIKE '%SyntaxError%' OR output LIKE '%NameError%' OR output LIKE '%AttributeError%' OR output LIKE '%TypeError%' OR output LIKE '%ModuleNotFoundError%' THEN 'syntax' " +
                        "ELSE 'unknown' END WHERE status = 'FAILED'"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `run_steps` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`logId` INTEGER NOT NULL, " +
                        "`seq` INTEGER NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`name` TEXT NOT NULL DEFAULT '', " +
                        "`argsBrief` TEXT NOT NULL DEFAULT '', " +
                        "`ok` INTEGER NOT NULL DEFAULT -1, " +
                        "`ts` INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_run_steps_logId` ON `run_steps`(`logId`)")
                db.execSQL("ALTER TABLE trigger_logs ADD COLUMN detail TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 20→21：scripts 表加 webappId / customPath 列（WebApp 容器脚本登记进脚本库：正文留容器目录，行只记元数据）。 */
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE scripts ADD COLUMN webappId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE scripts ADD COLUMN customPath TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 21→22：新增 scenes 表（场景模式：命名动作组合，顺序执行、单动作失败不中断）。 */
        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `scenes` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`icon` TEXT NOT NULL DEFAULT '', " +
                        "`actionsJson` TEXT NOT NULL DEFAULT '[]', " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL)"
                )
            }
        }

        /** 22→23：产物归工作区 P1——workflows 加 filePath 列（图正文落 `<ws>/workflows/<名称>.workflow.json`），
         *  nodes 加 uuid 列（节点脚本 `<ws>/nodes/<名称>.py` 身份行）。空串=旧行待迁入。 */
        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE workflows ADD COLUMN filePath TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE nodes ADD COLUMN uuid TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 23→24：长任务 checkpoint/续跑协议——run_logs 加 chainId/resumeSeg 列（续跑链关联与段标识）。 */
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE run_logs ADD COLUMN chainId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE run_logs ADD COLUMN resumeSeg INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 24→25：自主账本 S4b——skills 加 useCount/lastUsedAt 列（技能触发计数，90 天零触发治理）。 */
        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE skills ADD COLUMN useCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE skills ADD COLUMN lastUsedAt INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** 25→26：新增 watchlist 表（常驻问答关注列表：问题/目标 URL/巡查频率/命中状态与证据）。 */
        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `watchlist` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`question` TEXT NOT NULL, " +
                        "`url` TEXT NOT NULL, " +
                        "`freqMinutes` INTEGER NOT NULL DEFAULT 60, " +
                        "`enabled` INTEGER NOT NULL DEFAULT 1, " +
                        "`lastCheckAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`status` TEXT NOT NULL DEFAULT 'watching', " +
                        "`evidence` TEXT NOT NULL DEFAULT '', " +
                        "`hitAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`createdAt` INTEGER NOT NULL DEFAULT 0)"
                )
            }
        }

        /** 26→27：新增 personas 表（Character AI 式人格卡，预置卡播种归 PersonaStore.ensureSeeded）；
         *  chat_sessions 加 personaId 列（>0=会话锁定人格，0=跟随全局当前人格）。 */
        val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `personas` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`avatar` TEXT NOT NULL DEFAULT '', " +
                        "`tagline` TEXT NOT NULL DEFAULT '', " +
                        "`personality` TEXT NOT NULL DEFAULT '', " +
                        "`greeting` TEXT NOT NULL DEFAULT '', " +
                        "`ttsVoice` TEXT NOT NULL DEFAULT '', " +
                        "`builtin` INTEGER NOT NULL DEFAULT 0, " +
                        "`createdAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`updatedAt` INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL("ALTER TABLE chat_sessions ADD COLUMN personaId INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * 27→28：triggers 表加 createdAt 列（管家巡检 never_fired 判定：创建超 7 天从未触发）。
         * 存量行用 trigger_logs 最早一条评估时间近似回填（无日志的留 0=未知，巡检按"新触发器"豁免不误报）。
         */
        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE triggers ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "UPDATE triggers SET createdAt = " +
                        "COALESCE((SELECT MIN(ts) FROM trigger_logs WHERE trigger_logs.triggerId = triggers.id), 0)"
                )
            }
        }

        /** 28→29：chat_sessions 加 lastPreview 冗余列（会话列表消息预览，insertMessage 时维护；存量留空）。 */
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_sessions ADD COLUMN lastPreview TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 30→31：chat_messages 加附件列（多模态输入：图片/文件随消息落工作区 shared/inbox，气泡回显用）。 */
        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_messages ADD COLUMN attachmentsJson TEXT NOT NULL DEFAULT ''")
            }
        }

        /** 29→30：新增 jobs 表（B3 任务队列与可靠执行 substrate：延迟执行/退避重试/运行窗口/幂等键/任务链）。 */
        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `jobs` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`targetKey` TEXT NOT NULL DEFAULT '', " +
                        "`displayName` TEXT NOT NULL DEFAULT '', " +
                        "`extrasJson` TEXT NOT NULL DEFAULT '', " +
                        "`status` TEXT NOT NULL DEFAULT 'PENDING', " +
                        "`runAt` INTEGER NOT NULL, " +
                        "`windowStartMin` INTEGER NOT NULL DEFAULT -1, " +
                        "`windowEndMin` INTEGER NOT NULL DEFAULT -1, " +
                        "`retryMax` INTEGER NOT NULL DEFAULT 0, " +
                        "`retryCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`backoffSec` INTEGER NOT NULL DEFAULT 60, " +
                        "`idempotencyKey` TEXT, " +
                        "`chainJson` TEXT NOT NULL DEFAULT '', " +
                        "`runLogId` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastError` TEXT NOT NULL DEFAULT '', " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_jobs_idempotencyKey` " +
                        "ON `jobs`(`idempotencyKey`)"
                )
            }
        }

        /** 31→32：新增 watches 表（Watch 运行时原语：观察资源→条件语义→动作，docs/Watch运行时原语方案.md）。 */
        val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `watches` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`resource` TEXT NOT NULL, " +
                        "`pollMinutes` INTEGER NOT NULL DEFAULT 15, " +
                        "`configJson` TEXT NOT NULL, " +
                        "`enabled` INTEGER NOT NULL DEFAULT 1, " +
                        "`lastCheckAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastSnapshotJson` TEXT NOT NULL DEFAULT '', " +
                        "`edgeState` INTEGER NOT NULL DEFAULT 0, " +
                        "`firstTrueAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`firedEpisode` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastFiredAt` INTEGER NOT NULL DEFAULT 0, " +
                        "`fireCountDate` TEXT NOT NULL DEFAULT '', " +
                        "`fireCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`evidence` TEXT NOT NULL DEFAULT '', " +
                        "`createdAt` INTEGER NOT NULL DEFAULT 0)"
                )
            }
        }

        /** 32→33：chat_sessions 加 unread 列（每会话未读主动消息数——AI 中枢列表微信式角标）。 */
        val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_sessions ADD COLUMN unread INTEGER NOT NULL DEFAULT 0")
            }
        }
    }
}
