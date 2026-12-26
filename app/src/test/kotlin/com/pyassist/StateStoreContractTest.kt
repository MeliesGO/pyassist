package com.pyassist

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Phase 2 A 批 StateStore 双端接线守卫：消费者统一经 StateStore，禁止绕过单写入口直读写旧 JSON。 */
class StateStoreContractTest {

    private fun src(rel: String): String = File("../app/src/main/java/com/pyassist/$rel").readText()

    @Test
    fun `batch A kotlin consumers route through StateStore`() {
        val goalVm = src("ui/tools/GoalViewModel.kt")
        assertTrue(goalVm.contains("StateStore.get(ctx)"))
        assertTrue(goalVm.contains("store.mutateJson(StateStore.domainGoals()"))
        assertFalse("GoalViewModel 不得再直接写旧 JSON", goalVm.contains("renameTo("))

        val scheduler = src("trigger/reflect/GoalScheduler.kt")
        assertTrue(scheduler.contains("StateStore.get(ctx).getJson(StateStore.domainGoals()"))
        val initBlock = scheduler.substringAfter("fun init(ctx: Context)").substringBefore("}")
        assertTrue("GoalScheduler.init 必须有 isEnabled 保护", initBlock.contains("isEnabled(ctx)"))

        val body = src("ui/settings/BodySettingsScreen.kt")
        assertTrue(body.contains("StateStore.domainProactive()"))
        assertTrue(body.contains("StateStore.domainCompanion()"))
        assertFalse(body.contains("File(ctx.filesDir, \"proactive_state.json\")"))
        assertFalse(body.contains("File(ctx.filesDir, \"companion_state.json\")"))

        val routing = src("ui/settings/RoutingDashboard.kt")
        assertTrue(routing.contains("parseExperimentsJson"))
        assertTrue(routing.contains("StateStore.domainExperiments()"))

        val ledger = src("ui/tools/AutonomyLedgerScreen.kt")
        assertTrue(ledger.contains("StateStore.get(context).getJson("))
        assertFalse(ledger.contains("File(context.filesDir, \"experiments.json\")"))
    }

    @Test
    fun `batch B kotlin consumers route through StateStore`() {
        val kb = src("ui/tools/KnowledgeBaseViewModel.kt")
        assertTrue(kb.contains("StateStore.domainKbDocs()"))
        assertTrue(kb.contains("store.mutateJson(StateStore.domainKbDocs()"))
        assertFalse("KnowledgeBaseViewModel 不得再直接写旧 JSON", kb.contains(".renameTo("))

        val skills = src("ui/skills/SkillListScreen.kt")
        assertTrue(skills.contains("StateStore.domainSkillCandidates()"))
        assertFalse(skills.contains("\"skill_candidates.json\""))

        val panel = src("ui/panel/PanelTemplates.kt")
        assertTrue(panel.contains("StateStore.domainPanelUserTemplates()"))
        assertTrue(panel.contains("mutateJson("))
        assertFalse("PanelUserTemplates 不得直接写文件", panel.contains(".writeText("))

        val ubuntu = src("webide/UbuntuMcpProxy.kt")
        assertTrue(ubuntu.contains("StateStore.domainUbuntuMcp()"))
        assertTrue(ubuntu.contains("mutateJson(StateStore.domainUbuntuMcp()"))
        assertFalse(ubuntu.contains(".renameTo("))
        val admin = src("api/McpAdminApi.kt")
        assertTrue(admin.contains("StateStore.domainUbuntuMcp()"))
        assertFalse(admin.contains("flagsFile.readText()"))

        val llama = src("data/LlamaCppManager.kt")
        assertTrue(llama.contains("StateStore.domainLlamaServer()"))
        assertFalse(llama.contains(".writeText("))
        assertFalse(llama.contains("flagsFile.delete()"))

        val routing = src("ui/settings/RoutingDashboard.kt")
        assertTrue(routing.contains("StateStore.domainMindState()"))
        assertTrue(routing.contains("StateStore.domainMindNow()"))
        assertTrue(routing.contains("getJsonIfPresent"))
    }

    @Test
    fun `batch C vector state consumers route through StateStore`() {
        val store = src("data/StateStore.kt")
        for (token in listOf(
            "DOMAIN_EMBEDDING_CONFIG = \"embedding_config\"",
            "DOMAIN_VDB_SPACE_BIND = \"vdb_space_bind\"",
            "DOMAIN_ZVEC_MIGRATED = \"zvec_migrated\""
        )) assertTrue("StateStore 缺 $token", store.contains(token))

        val emb = src("data/EmbeddingConfigStore.kt")
        assertTrue(emb.contains("StateStore.domainEmbeddingConfig()"))
        assertTrue(emb.contains("store.getJson(") || emb.contains("StateStore.get(ctx).getJson("))
        assertTrue(emb.contains("putJson("))
        assertFalse("EmbeddingConfigStore 不得再写旧 JSON", emb.contains("File(ctx.filesDir, \"embedding_config.json\")"))

        val vdb = src("api/VectorDbApi.kt")
        assertTrue(vdb.contains("StateStore.domainVdbSpaceBind()"))
        assertTrue(vdb.contains("StateStore.domainEmbeddingConfig()"))
        assertTrue(vdb.contains("mutateJson("))
        assertFalse("VectorDbApi 不得再写旧绑定文件", vdb.contains("File(ctx.filesDir, \"vdb_space_bind.json\")"))

        val mig = src("engine/zvec/ZvecMigrator.kt")
        assertTrue(mig.contains("StateStore.domainZvecMigrated()"))
        assertFalse("ZvecMigrator 不得再写旧标记文件", mig.contains("File(ctx.filesDir, \"zvec_migrated.json\")"))

        val helper = src("data/FullBackupHelper.kt")
        assertTrue(helper.contains("\"state.db\""))
        assertFalse(helper.contains("\"vdb_space_bind.json\""))
    }

    @Test
    fun `batch D workspace truth files keep file source with single writers`() {
        val registry = src("data/StateRegistry.kt")
        assertTrue(registry.contains("data/ModelRoutingConfig.kt / pyext/routing.py"))
        assertTrue(registry.contains("webide/McpClientStore.kt（唯一写方"))

        val routingStore = src("data/ModelRoutingConfig.kt")
        assertTrue(routingStore.contains("fun setOverride("))
        assertTrue(routingStore.contains("internal fun setOverrideIn("))
        assertTrue(routingStore.contains("\"\${f.name}.lock\""))

        val screen = src("ui/settings/ModelRoutingScreen.kt")
        assertTrue(screen.contains("ModelRoutingConfig.parseOverrides"))
        assertTrue(screen.contains("ModelRoutingConfig.setOverride"))
        assertFalse("页面不得直接写 routing.json", screen.contains("routing.json.tmp"))

        val pyRouting = File("../app/src/main/python/pyext/routing.py").readText()
        assertTrue(pyRouting.contains("def set_override("))
        assertTrue(pyRouting.contains("fcntl.flock"))
        assertFalse("Python 写入口不得共享固定 tmp 名", pyRouting.contains("tmp = path + \".tmp\""))
    }

    @Test
    fun `state store schema matches python mirror and avoids WAL for backup consistency`() {
        val kt = src("data/StateStore.kt")
        val py = File("../app/src/main/python/pyext/statestore.py").readText()
        for (token in listOf(
            "state_kv", "state_migrations", "value_json", "updated_at",
            "domain TEXT PRIMARY KEY NOT NULL", "source_path", "imported_at"
        )) {
            assertTrue("Kotlin StateStore 缺 $token", kt.contains(token))
            assertTrue("Python statestore 缺 $token", py.contains(token))
        }
        assertTrue(kt.contains("\"state.db\""))
        assertTrue(py.contains("\"state.db\""))
        assertFalse("state.db 不得用 WAL（备份只收主库文件）", kt.contains("journal_mode=WAL"))
        assertFalse("state.db 不得用 WAL（备份只收主库文件）", py.contains("journal_mode=WAL"))
    }

    @Test
    fun `pragma with result set uses rawQuery not execSQL`() {
        for (path in listOf("data/StateStore.kt", "data/AgentMemoryDb.kt")) {
            val src = src(path)
            assertFalse("$path 不得用 execSQL 执行 PRAGMA（Android 会抛 SQLiteException）",
                src.contains("execSQL(\"PRAGMA"))
            assertTrue("$path 应通过 rawQuery 设置 busy_timeout",
                src.contains("rawQuery(\"PRAGMA busy_timeout=5000\""))
        }
    }
}
