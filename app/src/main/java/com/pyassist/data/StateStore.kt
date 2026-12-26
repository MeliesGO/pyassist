package com.pyassist.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 跨进程共享状态库（`filesDir/state.db`）：Kotlin 与 Python 经同一张 `state_kv` 表读写
 * 非结构化 JSON 状态（goals/proactive_state/companion_state/experiments 等）。
 * Python 侧镜像 `pyext/statestore.py`，schema 必须保持一致；旧 JSON 文件仅在首次读取时
 * 幂等导入一次并记录 `state_migrations`，之后不再回写。
 */
class StateStore private constructor(private val db: SQLiteDatabase) {

    private val lock = Any()

    init {
        // PRAGMA 会返回结果集，Android execSQL 不接受（SQLiteException），必须走 rawQuery
        db.rawQuery("PRAGMA busy_timeout=5000", null).use { it.moveToFirst() }
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS state_kv ("
                + "domain TEXT PRIMARY KEY NOT NULL,"
                + "value_json TEXT NOT NULL,"
                + "updated_at INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS state_migrations ("
                + "domain TEXT PRIMARY KEY NOT NULL,"
                + "source_path TEXT NOT NULL,"
                + "imported_at INTEGER NOT NULL)"
        )
    }

    /**
     * 读状态域 JSON；库内无记录时尝试从 [legacyFile] 一次性导入（校验 JSON 类型与
     * [defaultJson] 一致），随后落库。返回 JSON 字符串。
     */
    fun getJson(domain: String, legacyFile: File? = null, defaultJson: String = "null"): String {
        val existing = synchronized(lock) { select(domain) }
        if (existing != null) return existing
        val initial = legacyValue(legacyFile, defaultJson)
        return synchronized(lock) {
            val again = select(domain)
            if (again != null) return again
            val now = nowMs()
            db.execSQL(
                "INSERT OR IGNORE INTO state_kv(domain, value_json, updated_at) VALUES(?,?,?)",
                arrayOf(domain, initial, now)
            )
            if (legacyFile != null && legacyFile.isFile) {
                db.execSQL(
                    "INSERT OR IGNORE INTO state_migrations(domain, source_path, imported_at) VALUES(?,?,?)",
                    arrayOf(domain, legacyFile.absolutePath, now)
                )
            }
            select(domain) ?: initial
        }
    }

    /** 覆盖写入状态域 JSON（单写入口）。 */
    fun putJson(domain: String, valueJson: String) {
        synchronized(lock) {
            db.execSQL(
                "INSERT OR REPLACE INTO state_kv(domain, value_json, updated_at) VALUES(?,?,?)",
                arrayOf(domain, valueJson, nowMs())
            )
        }
    }

    /** 事务内读-改-写（跨进程写串行化，避免并发丢更新）；[transform] 返回新的 JSON 字符串。 */
    fun mutateJson(
        domain: String,
        legacyFile: File?,
        defaultJson: String,
        transform: (String) -> String
    ): String = synchronized(lock) {
        db.beginTransactionNonExclusive()
        try {
            val current = select(domain) ?: run {
                val initial = legacyValue(legacyFile, defaultJson)
                val now = nowMs()
                db.execSQL(
                    "INSERT OR IGNORE INTO state_kv(domain, value_json, updated_at) VALUES(?,?,?)",
                    arrayOf(domain, initial, now)
                )
                if (legacyFile != null && legacyFile.isFile) {
                    db.execSQL(
                        "INSERT OR IGNORE INTO state_migrations(domain, source_path, imported_at) VALUES(?,?,?)",
                        arrayOf(domain, legacyFile.absolutePath, now)
                    )
                }
                select(domain) ?: initial
            }
            val next = transform(current)
            db.execSQL(
                "INSERT OR REPLACE INTO state_kv(domain, value_json, updated_at) VALUES(?,?,?)",
                arrayOf(domain, next, nowMs())
            )
            db.setTransactionSuccessful()
            next
        } finally {
            db.endTransaction()
        }
    }

    /** 只读探测：库内有记录返回它；否则读旧位置文件（不落库、不写默认值）；都没有返回 null。 */
    fun getJsonIfPresent(domain: String, legacyFile: File? = null): String? {
        synchronized(lock) { select(domain) }?.let { return it }
        if (legacyFile != null && legacyFile.isFile) {
            return runCatching { legacyFile.readText() }.getOrNull()
        }
        return null
    }

    /** 是否已有某状态域的迁移/初始化记录（测试与排查用）。 */
    fun hasMigration(domain: String): Boolean = synchronized(lock) {
        db.rawQuery(
            "SELECT 1 FROM state_migrations WHERE domain=? LIMIT 1", arrayOf(domain)
        ).use { it.moveToFirst() }
    }

    private fun select(domain: String): String? =
        db.rawQuery(
            "SELECT value_json FROM state_kv WHERE domain=?", arrayOf(domain)
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }

    private fun legacyValue(legacyFile: File?, defaultJson: String): String {
        if (legacyFile == null || !legacyFile.isFile) return defaultJson
        return runCatching { legacyFile.readText() }
            .getOrNull()
            ?.takeIf { matchesDefaultShape(it, defaultJson) }
            ?: defaultJson
    }

    private fun matchesDefaultShape(text: String, defaultJson: String): Boolean {
        val parsed = runCatching {
            val tokener = JSONTokener(text)
            val value = tokener.nextValue()
            check(tokener.nextClean() == '\u0000')
            value
        }.getOrNull() ?: return false
        return if (defaultJson.trimStart().startsWith("[")) {
            parsed is JSONArray
        } else {
            parsed is JSONObject
        }
    }

    private fun nowMs(): Long = System.currentTimeMillis()

    companion object {
        const val DB_NAME = "state.db"
        private const val DOMAIN_GOALS = "goals"
        private const val DOMAIN_PROACTIVE = "proactive_state"
        private const val DOMAIN_COMPANION = "companion_state"
        private const val DOMAIN_EXPERIMENTS = "experiments"
        private const val DOMAIN_MIND_NOW = "mind_now"
        private const val DOMAIN_MIND_STATE = "mind_state"
        private const val DOMAIN_KB_DOCS = "kb_docs"
        private const val DOMAIN_SKILL_CANDIDATES = "skill_candidates"
        private const val DOMAIN_PANEL_USER_TEMPLATES = "panel_user_templates"
        private const val DOMAIN_UBUNTU_MCP = "ubuntu_mcp"
        private const val DOMAIN_LLAMA_SERVER = "llama_server"
        private const val DOMAIN_EMBEDDING_CONFIG = "embedding_config"
        private const val DOMAIN_VDB_SPACE_BIND = "vdb_space_bind"
        private const val DOMAIN_ZVEC_MIGRATED = "zvec_migrated"

        private val instances = ConcurrentHashMap<String, StateStore>()

        fun get(ctx: Context): StateStore = open(File(ctx.filesDir, DB_NAME))

        /** 按文件取实例（`RoutingDashboard.snapshot` 等只持有 filesDir 的路径用）。 */
        fun open(dbFile: File): StateStore {
            val key = dbFile.absolutePath
            return instances.getOrPut(key) {
                val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
                StateStore(db)
            }
        }

        fun goalsFile(ctx: Context): File = File(ctx.filesDir, "goals.json")
        fun proactiveStateFile(ctx: Context): File = File(ctx.filesDir, "proactive_state.json")
        fun companionStateFile(ctx: Context): File = File(ctx.filesDir, "companion_state.json")
        fun experimentsFile(ctx: Context): File = File(ctx.filesDir, "experiments.json")
        fun mindNowFile(ctx: Context): File = File(ctx.filesDir, "mind_now.json")
        fun mindStateFile(ctx: Context): File = File(ctx.filesDir, "mind_state.json")
        fun kbDocsFile(ctx: Context): File = File(ctx.filesDir, "kb_docs.json")
        fun skillCandidatesFile(ctx: Context): File = File(ctx.filesDir, "skill_candidates.json")
        fun panelUserTemplatesFile(ctx: Context): File = File(ctx.filesDir, "panel_user_templates.json")
        fun ubuntuMcpFile(ctx: Context): File = File(ctx.filesDir, "ubuntu_mcp.json")
        fun llamaServerFile(ctx: Context): File = File(ctx.filesDir, "llama_server.json")
        fun embeddingConfigFile(ctx: Context): File = File(ctx.filesDir, "embedding_config.json")
        fun vdbSpaceBindFile(ctx: Context): File = File(ctx.filesDir, "vdb_space_bind.json")
        fun zvecMigratedFile(ctx: Context): File = File(ctx.filesDir, "zvec_migrated.json")

        fun domainGoals(): String = DOMAIN_GOALS
        fun domainProactive(): String = DOMAIN_PROACTIVE
        fun domainCompanion(): String = DOMAIN_COMPANION
        fun domainExperiments(): String = DOMAIN_EXPERIMENTS
        fun domainMindNow(): String = DOMAIN_MIND_NOW
        fun domainMindState(): String = DOMAIN_MIND_STATE
        fun domainKbDocs(): String = DOMAIN_KB_DOCS
        fun domainSkillCandidates(): String = DOMAIN_SKILL_CANDIDATES
        fun domainPanelUserTemplates(): String = DOMAIN_PANEL_USER_TEMPLATES
        fun domainUbuntuMcp(): String = DOMAIN_UBUNTU_MCP
        fun domainLlamaServer(): String = DOMAIN_LLAMA_SERVER
        fun domainEmbeddingConfig(): String = DOMAIN_EMBEDDING_CONFIG
        fun domainVdbSpaceBind(): String = DOMAIN_VDB_SPACE_BIND
        fun domainZvecMigrated(): String = DOMAIN_ZVEC_MIGRATED
    }
}
