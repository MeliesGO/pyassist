package com.pyassist.data

/** 持久化状态域的数据形态。 */
enum class StateKind { ROOM_DB, SQLITE, JSON, JSONL, TEXT, DIRECTORY, PREFS, MARKER }

/** 状态域路径的基准根。 */
enum class StateRoot { FILES, DATABASES, SHARED_PREFS, WORKSPACE }

/** 状态域的主要读写方（Kotlin / Python / 双进程共享）。 */
enum class StateOwner { KOTLIN, PYTHON, BOTH }

/** 状态域生命周期：现行 / 旧位置只读兼容 / 运行期临时。 */
enum class StateLifecycle { ACTIVE, LEGACY_READ_ONLY, EPHEMERAL }

/**
 * 一条持久化状态域盘点记录：真相源、写入入口、备份归属与旧路径删除计划。
 * 全量备份白名单由 [StateRegistry.backupWhitelist] 统一推导，禁止在 FullBackupCore 另写一份。
 */
data class StateDomain(
    val id: String,
    val kind: StateKind,
    val root: StateRoot,
    val path: String,
    val owner: StateOwner,
    val sourceOfTruth: String,
    val writeEntry: String,
    val inFullBackup: Boolean,
    val lifecycle: StateLifecycle = StateLifecycle.ACTIVE,
    val legacyPaths: List<String> = emptyList(),
    val deleteAfter: String = ""
)

/**
 * 持久化状态域唯一盘点表（Phase 0 基线，守卫用例 StateRegistryTest / test_state_registry.py）。
 * 仅作清单与备份白名单事实源，不改变各域既有读写路径；迁移/收口在后续阶段按表推进。
 */
object StateRegistry {
    const val VERSION = 1

    val entries: List<StateDomain> = listOf(
        // ─── Room 主库 ───
        StateDomain(
            id = "room_main",
            kind = StateKind.ROOM_DB,
            root = StateRoot.DATABASES,
            path = "pyassist.db",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "Room 主库（脚本/触发器/日志/聊天/技能等结构化业务数据）",
            writeEntry = "data/db/AppDatabase.kt（Room DAO）",
            inFullBackup = true
        ),

        // ─── filesDir 全量备份白名单（顺序即 FullBackupCore.WHITELIST） ───
        StateDomain(
            id = "scripts_legacy",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "scripts",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "旧格式脚本正文与未迁面板目录的只读兼容位（现行脚本正文在 <ws>/scripts）",
            writeEntry = "data/ScriptRepository.kt（只读兼容；新写入落 WorkspaceIo）",
            inFullBackup = true,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            legacyPaths = listOf("旧 filesDir/scripts"),
            deleteAfter = "P3 清理旧位置残留后删除（WorkspaceCleanup 判定）"
        ),
        StateDomain(
            id = "script_versions",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "script_versions",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "脚本历史版本快照（脚本资产，文档外补充入备份）",
            writeEntry = "data/ScriptRepository.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "webapps",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "webapps",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "WebApp 工程（现行根部在 <ws>/webapps，filesDir/webapps 为旧位兜底）",
            writeEntry = "data/WebAppScriptSync.kt / data/WorkspaceManager.kt",
            inFullBackup = true,
            legacyPaths = listOf("filesDir/webapps")
        ),
        StateDomain(
            id = "panel_state",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "panel_state",
            owner = StateOwner.BOTH,
            sourceOfTruth = "面板/WebApp 状态键值（按面板目录名分文件）",
            writeEntry = "webide/McpTools.kt / pyassist.panel（extras __panel_state_dir）",
            inFullBackup = true
        ),
        StateDomain(
            id = "agent_memory_db",
            kind = StateKind.SQLITE,
            root = StateRoot.FILES,
            path = "agent_memory.db",
            owner = StateOwner.BOTH,
            sourceOfTruth = "agent 私有记忆 SQLite 真相源（memory_save/经验沉淀唯一落点）",
            writeEntry = "pyext/memdb.py / data/AgentMemoryDb.kt（memcheck 失效缓存）",
            inFullBackup = true
        ),
        StateDomain(
            id = "state_db",
            kind = StateKind.SQLITE,
            root = StateRoot.FILES,
            path = "state.db",
            owner = StateOwner.BOTH,
            sourceOfTruth = "跨语言共享状态库（state_kv：goals/proactive/companion/experiments/mind/dream_state/kb_docs/skill_candidates/panel_user_templates/ubuntu_mcp/llama_server/embedding_config/vdb_space_bind/zvec_migrated 等）",
            writeEntry = "data/StateStore.kt / pyext/statestore.py（单写入口）",
            inFullBackup = true
        ),
        StateDomain(
            id = "memdistill_backups",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "backups",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "记忆系统 JSON 快照（memdistill 蒸馏备份 + dream 梦前快照，agent_memory.db 的二次保险）",
            writeEntry = "pyext/memdistill.py / pyext/dream.py",
            inFullBackup = true
        ),
        StateDomain(
            id = "vector_store_db",
            kind = StateKind.SQLITE,
            root = StateRoot.FILES,
            path = "vdb.db",
            owner = StateOwner.BOTH,
            sourceOfTruth = "SQLite 空间向量库（当前唯一向量存储内核，WAL）",
            writeEntry = "data/VectorStore.kt / api/VectorDbApi.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "zvec_vdb",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "zvec_vdb",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧 zvec 向量主库（ZvecMigrator 只读收编，旧目录保留）",
            writeEntry = "engine/zvec/ZvecMigrator.kt（只读收编；写入已切 vdb.db）",
            inFullBackup = true,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "S3 摘除 zvec 后统一清理"
        ),
        StateDomain(
            id = "zvec_vdb_sem",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "zvec_vdb_sem",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧 zvec 语义库（含按维度分库 zvec_vdb_sem_d*，只读收编保留）",
            writeEntry = "engine/zvec/ZvecMigrator.kt（只读收编；写入已切 vdb.db）",
            inFullBackup = true,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "S3 摘除 zvec 后统一清理"
        ),
        StateDomain(
            id = "vdb_space_bind",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "vdb_space_bind.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[vdb_space_bind]",
            writeEntry = "无（写入口 data/StateStore.kt / pyext/statestore.py；VectorDbApi / embedder 经 StateStore；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "pyext_store",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "pyext_store.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "pyext 通用键值存储",
            writeEntry = "pyext/store.py",
            inFullBackup = true
        ),
        StateDomain(
            id = "dataspace_db",
            kind = StateKind.SQLITE,
            root = StateRoot.FILES,
            path = "dataspace.db",
            owner = StateOwner.BOTH,
            sourceOfTruth = "数据空间（default journal，非 WAL）",
            writeEntry = "pyext/dspace.py / data/DataSpaceWriter.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "world_db",
            kind = StateKind.SQLITE,
            root = StateRoot.FILES,
            path = "world.db",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "世界模型实体层（entities/state/mentions + 游标）",
            writeEntry = "pyext/world.py",
            inFullBackup = true
        ),
        StateDomain(
            id = "scriptdata",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "scriptdata",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "脚本专属结构化存储（每脚本一个 JSON 小库）",
            writeEntry = "pyext/dstore.py / ui/data/DataViewModel.kt（只读展示）",
            inFullBackup = true
        ),
        StateDomain(
            id = "nodes",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "nodes",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "自定义节点脚本（现行根部在 <ws>/nodes，filesDir/nodes 为旧位兜底）",
            writeEntry = "data/WorkspaceManager.kt / data/WorkspaceIo.kt",
            inFullBackup = true,
            legacyPaths = listOf("filesDir/nodes")
        ),
        StateDomain(
            id = "workflows",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "workflows",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "工作流正文文件（现行根部在 <ws>/workflows，filesDir/workflows 为旧位兜底）",
            writeEntry = "data/WorkspaceManager.kt / data/WorkspaceIo.kt",
            inFullBackup = true,
            legacyPaths = listOf("filesDir/workflows")
        ),
        StateDomain(
            id = "embedding_config",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "embedding_config.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[embedding_config]",
            writeEntry = "无（写入口 data/StateStore.kt / pyext/statestore.py；EmbeddingConfigStore / embedder 经 StateStore；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "workspace",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "workspace",
            owner = StateOwner.BOTH,
            sourceOfTruth = "工作区根（默认 filesDir/workspace，可切换普通目录；outbox 产物恒排除备份）",
            writeEntry = "data/WorkspaceManager.kt / data/WorkspaceIo.kt",
            inFullBackup = true
        ),

        // ─── filesDir 未入全量备份的 JSON/SQLite/标记（盘点在册，后续阶段收口） ───
        StateDomain(
            id = "proactive_state",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "proactive_state.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[proactive_state]",
            writeEntry = "无（写入口 data/StateStore.kt / pyext/statestore.py；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "companion_state",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "companion_state.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[companion_state]",
            writeEntry = "无（写入口 data/StateStore.kt / pyext/statestore.py；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "goals",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "goals.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[goals]",
            writeEntry = "无（写入口 data/StateStore.kt / pyext/statestore.py；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "kb_docs",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "kb_docs.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[kb_docs]",
            writeEntry = "无（写入口 data/StateStore.kt / pyext/statestore.py；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "skill_candidates",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "skill_candidates.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[skill_candidates]",
            writeEntry = "无（写入口 data/StateStore.kt / pyext/statestore.py；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "panel_user_templates",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "panel_user_templates.json",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[panel_user_templates]",
            writeEntry = "无（写入口 data/StateStore.kt；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "agent_profile",
            kind = StateKind.TEXT,
            root = StateRoot.FILES,
            path = "agent_profile.md",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "常驻用户画像三段式文本",
            writeEntry = "pyext/profile.py",
            inFullBackup = false
        ),
        StateDomain(
            id = "situation_state",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "situation_state.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "情境状态（删文件任务照常跑）",
            writeEntry = "pyext/situation.py",
            inFullBackup = false
        ),
        StateDomain(
            id = "foresight_state",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "foresight_state.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "前瞻项自存状态",
            writeEntry = "pyext/foresight.py",
            inFullBackup = false
        ),
        StateDomain(
            id = "perception_state",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "perception.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "地址/称呼/偏好感知状态（Kotlin 经 body_settings 同步）",
            writeEntry = "pyext/perception.py",
            inFullBackup = false
        ),
        StateDomain(
            id = "pursuit_state",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "pursuit_state.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "追求/跟进状态",
            writeEntry = "pyext/pursuit.py",
            inFullBackup = false
        ),
        StateDomain(
            id = "rapport_state",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "rapport_state.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "关系好感度/阶段/共同经历状态",
            writeEntry = "pyext/rapport.py",
            inFullBackup = false
        ),
        StateDomain(
            id = "timemachine_state",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "timemachine_state.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "时光机增量游标小状态",
            writeEntry = "pyext/timemachine.py",
            inFullBackup = false
        ),
        StateDomain(
            id = "mind_now",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "mind_now.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[mind_now]",
            writeEntry = "无（写入口 data/StateStore.kt / pyext/statestore.py；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "mind_state",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "mind_state.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[mind_state]",
            writeEntry = "无（写入口 data/StateStore.kt / pyext/statestore.py；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "mind_digests",
            kind = StateKind.JSONL,
            root = StateRoot.FILES,
            path = "mind_digests.jsonl",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "心智摘要链（每批一行，cap 200）",
            writeEntry = "pyext/mind.py",
            inFullBackup = false
        ),
        StateDomain(
            id = "experiments",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "experiments.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[experiments]",
            writeEntry = "无（写入口 pyext/statestore.py；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "lab_signals",
            kind = StateKind.JSONL,
            root = StateRoot.FILES,
            path = "lab_signals.jsonl",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "行为信号流",
            writeEntry = "pyext/lab.py",
            inFullBackup = false
        ),
        StateDomain(
            id = "pymodels",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "pymodels",
            owner = StateOwner.BOTH,
            sourceOfTruth = "微模型卡注册表（registry.json）",
            writeEntry = "pyext/forge.py / ui/settings/RoutingDashboard.kt（只读）",
            inFullBackup = false
        ),
        StateDomain(
            id = "llama_server_flags",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "llama_server.json",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[llama_server]",
            writeEntry = "无（写入口 data/StateStore.kt；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "ubuntu_mcp",
            kind = StateKind.JSON,
            root = StateRoot.FILES,
            path = "ubuntu_mcp.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[ubuntu_mcp]",
            writeEntry = "无（写入口 data/StateStore.kt；UbuntuMcpProxy / McpAdminApi 经 StateStore；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "2027-03-31（旧 JSON 迁移源只读保留，Phase 4 清理）"
        ),
        StateDomain(
            id = "zvec_migrated",
            kind = StateKind.MARKER,
            root = StateRoot.FILES,
            path = "zvec_migrated.json",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "旧位置只读兼容；现行真相源 = state.db state_kv[zvec_migrated]（zvec → vdb.db 收编完成标记）",
            writeEntry = "无（写入口 data/StateStore.kt；ZvecMigrator 经 StateStore；旧文件仅首次迁移读取）",
            inFullBackup = false,
            lifecycle = StateLifecycle.LEGACY_READ_ONLY,
            deleteAfter = "S3 摘除 zvec 后随旧库清理"
        ),
        StateDomain(
            id = "memdb_migration_marker",
            kind = StateKind.MARKER,
            root = StateRoot.FILES,
            path = ".zvec_migrated",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "memdb 旧迁移标记",
            writeEntry = "pyext/memdb.py",
            inFullBackup = false,
            lifecycle = StateLifecycle.EPHEMERAL
        ),
        StateDomain(
            id = "workspace_root",
            kind = StateKind.MARKER,
            root = StateRoot.FILES,
            path = "workspace_root.json",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "当前工作区根同步标记（Python cwd/pyext 跟随）",
            writeEntry = "data/WorkspaceManager.kt",
            inFullBackup = false
        ),
        StateDomain(
            id = "steer_voice",
            kind = StateKind.TEXT,
            root = StateRoot.FILES,
            path = "steer_voice.txt",
            owner = StateOwner.BOTH,
            sourceOfTruth = "语音/UI 纠偏文本跨进程传递文件",
            writeEntry = "ui/ai/AiChatViewModel.kt / pyext/agent.py（消费）",
            inFullBackup = false,
            lifecycle = StateLifecycle.EPHEMERAL
        ),
        StateDomain(
            id = "checkpoints",
            kind = StateKind.DIRECTORY,
            root = StateRoot.FILES,
            path = "checkpoints",
            owner = StateOwner.BOTH,
            sourceOfTruth = "长任务断点与 agent 续跑包（完成即删）",
            writeEntry = "engine/CheckpointStore.kt / pyassist._checkpoint",
            inFullBackup = false,
            lifecycle = StateLifecycle.EPHEMERAL
        ),

        // ─── SharedPreferences（全量备份按 shared_prefs/*.xml 全收） ───
        StateDomain(
            id = "shared_prefs",
            kind = StateKind.PREFS,
            root = StateRoot.SHARED_PREFS,
            path = "*.xml",
            owner = StateOwner.BOTH,
            sourceOfTruth = "轻量配置与开关（pyassist_prefs/net_auth/voice_wake/webapp_perms/plugin_sandbox 等）",
            writeEntry = "各模块 getSharedPreferences()",
            inFullBackup = true
        ),

        // ─── 工作区子域（随 workspace 类目入包，受独立开关控制） ───
        StateDomain(
            id = "ws_scripts",
            kind = StateKind.DIRECTORY,
            root = StateRoot.WORKSPACE,
            path = "scripts",
            owner = StateOwner.BOTH,
            sourceOfTruth = "脚本正文真相源（<名称>.py|js，文件头 @uuid）",
            writeEntry = "data/WorkspaceIo.kt / data/ScriptRepository.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_webapps",
            kind = StateKind.DIRECTORY,
            root = StateRoot.WORKSPACE,
            path = "webapps",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "WebApp 工程真相源（一容器一目录）",
            writeEntry = "data/WebAppScriptSync.kt / data/WorkspaceIo.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_workflows",
            kind = StateKind.DIRECTORY,
            root = StateRoot.WORKSPACE,
            path = "workflows",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "工作流真相源（<名称>.workflow.json）",
            writeEntry = "data/WorkspaceIo.kt / data/WorkflowRepository.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_nodes",
            kind = StateKind.DIRECTORY,
            root = StateRoot.WORKSPACE,
            path = "nodes",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "自定义节点 .py 真相源",
            writeEntry = "data/WorkspaceIo.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_panels",
            kind = StateKind.DIRECTORY,
            root = StateRoot.WORKSPACE,
            path = "panels",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "面板定义真相源（panel.json + 本地脚本）",
            writeEntry = "data/PanelDirs（经 WorkspaceIo）",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_services",
            kind = StateKind.DIRECTORY,
            root = StateRoot.WORKSPACE,
            path = "services",
            owner = StateOwner.BOTH,
            sourceOfTruth = "常驻服务定义与日志（upy/docker）",
            writeEntry = "data/ServicesManager.kt / data/WorkspaceIo.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_shared",
            kind = StateKind.DIRECTORY,
            root = StateRoot.WORKSPACE,
            path = "shared",
            owner = StateOwner.BOTH,
            sourceOfTruth = "跨脚本共享数据目录（语义空间 shared:）",
            writeEntry = "pyext/workspace.py / data/WorkspaceIo.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_config",
            kind = StateKind.JSON,
            root = StateRoot.WORKSPACE,
            path = "config.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "工作区脚本默认配置",
            writeEntry = "pyext/util.py",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_routing",
            kind = StateKind.JSON,
            root = StateRoot.WORKSPACE,
            path = "routing.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "算力路由 overrides 配置真相源",
            writeEntry = "data/ModelRoutingConfig.kt / pyext/routing.py（双端各唯一写入口，共享 routing.json.lock）",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_mcp_servers",
            kind = StateKind.JSON,
            root = StateRoot.WORKSPACE,
            path = "mcp_servers.json",
            owner = StateOwner.BOTH,
            sourceOfTruth = "MCP 客户端注册表真相源",
            writeEntry = "webide/McpClientStore.kt（唯一写方；pyext/mcpc_admin.py 经桥调用）",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_playbook",
            kind = StateKind.JSON,
            root = StateRoot.WORKSPACE,
            path = "agent_playbook.json",
            owner = StateOwner.PYTHON,
            sourceOfTruth = "agent 操作手册真相源",
            writeEntry = "pyext/playbook.py",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_plugins",
            kind = StateKind.DIRECTORY,
            root = StateRoot.WORKSPACE,
            path = "plugins",
            owner = StateOwner.KOTLIN,
            sourceOfTruth = "插件安装目录与六面登记表（.registry.json）",
            writeEntry = "data/PluginStore.kt",
            inFullBackup = true
        ),
        StateDomain(
            id = "ws_artifacts",
            kind = StateKind.DIRECTORY,
            root = StateRoot.WORKSPACE,
            path = "artifacts/outbox",
            owner = StateOwner.BOTH,
            sourceOfTruth = "AI/脚本产物收件箱（按备份纪律恒排除）",
            writeEntry = "engine/PythonExecutor.kt / data/ArtifactRoots.kt",
            inFullBackup = false,
            legacyPaths = listOf("outbox", "artifacts/outbox")
        )
    )

    /** filesDir 全量备份白名单：唯一来源，FullBackupCore.WHITELIST 直接引用。 */
    fun backupWhitelist(): List<String> =
        entries.filter { it.root == StateRoot.FILES && it.inFullBackup }.map { it.path }

    /** 按 id 查状态域记录；不存在返回 null。 */
    fun byId(id: String): StateDomain? = entries.firstOrNull { it.id == id }
}
