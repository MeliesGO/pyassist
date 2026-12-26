package com.pyassist

import com.pyassist.data.FullBackupCore
import com.pyassist.data.StateLifecycle
import com.pyassist.data.StateRegistry
import com.pyassist.data.StateRoot
import com.pyassist.engine.ipc.IpcContract
import com.pyassist.engine.ipc.IpcEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** StateRegistry 持久化状态盘点守卫（Phase 0）：白名单唯一来源、路径/元数据完整性与 Python 域覆盖。 */
class StateRegistryTest {

    @Test
    fun `状态域 id 与 root+path 唯一 且路径合法`() {
        val ids = StateRegistry.entries.map { it.id }
        assertEquals("状态域 id 必须唯一", ids.size, ids.toSet().size)
        val keys = StateRegistry.entries.map { it.root to it.path }
        assertEquals("root+path 必须唯一", keys.size, keys.toSet().size)
        for (e in StateRegistry.entries) {
            assertTrue("${e.id} path 非空", e.path.isNotBlank())
            assertFalse("${e.id} path 不能绝对路径", e.path.startsWith("/"))
            assertFalse("${e.id} path 不能含 ..", e.path.contains(".."))
            assertTrue("${e.id} sourceOfTruth 非空", e.sourceOfTruth.isNotBlank())
            assertTrue("${e.id} writeEntry 非空", e.writeEntry.isNotBlank())
        }
    }

    @Test
    fun `全量备份白名单由 StateRegistry 推导且覆盖现行真相源`() {
        assertEquals(StateRegistry.backupWhitelist(), FullBackupCore.WHITELIST)
        for (rel in listOf(
            "scripts", "webapps", "panel_state", "agent_memory.db", "backups",
            "vdb.db", "zvec_vdb", "zvec_vdb_sem",
            "pyext_store.json", "dataspace.db", "world.db", "scriptdata",
            "nodes", "workflows", "workspace", "state.db"
        )) {
            assertTrue("白名单缺少 $rel", rel in FullBackupCore.WHITELIST)
        }
        // 排除纪律：Python 环境/缓存永不入列
        for (bad in listOf("chaquopy", "pylibs", "webpkgs")) {
            assertFalse("白名单不得含 $bad", FullBackupCore.WHITELIST.any { it.contains(bad) })
        }
        // 白名单条目必须都登记为 filesDir 备份域
        assertEquals(StateRegistry.backupWhitelist(), FullBackupCore.WHITELIST)
        for (rel in FullBackupCore.WHITELIST) {
            val hit = StateRegistry.entries.any {
                it.root == StateRoot.FILES && it.path == rel && it.inFullBackup
            }
            assertTrue("白名单 $rel 未在 StateRegistry 登记", hit)
        }
    }

    @Test
    fun `旧位置只读域必须声明删除计划`() {
        val legacy = StateRegistry.entries.filter { it.lifecycle == StateLifecycle.LEGACY_READ_ONLY }
        assertTrue("应有旧位置只读域", legacy.isNotEmpty())
        for (e in legacy) {
            assertTrue("${e.id} 缺删除计划", e.deleteAfter.isNotBlank())
        }
    }

    @Test
    fun `Python 侧持久化状态文件均已登记`() {
        val paths = StateRegistry.entries.map { it.path }.toSet()
        for (rel in listOf(
            "pyext_store.json", "vdb_space_bind.json", "embedding_config.json",
            "agent_memory.db", "dataspace.db", "world.db", "vdb.db",
            "proactive_state.json", "companion_state.json", "goals.json",
            "foresight_state.json", "perception.json", "pursuit_state.json",
            "rapport_state.json", "situation_state.json", "timemachine_state.json",
            "mind_now.json", "mind_state.json", "mind_digests.jsonl",
            "kb_docs.json", "agent_profile.md", "experiments.json", "lab_signals.jsonl",
            "zvec_migrated.json"
        )) {
            assertTrue("StateRegistry 缺 Python 状态域 $rel", rel in paths)
        }
        assertNotNull(StateRegistry.byId("shared_prefs"))
    }

    @Test
    fun `Phase 2 A 批旧 JSON 只读且共享状态库入备份白名单`() {
        val db = StateRegistry.byId("state_db")
        assertNotNull(db)
        assertTrue(db!!.inFullBackup)
        assertTrue("state.db" in FullBackupCore.WHITELIST)
        for (id in listOf("goals", "proactive_state", "companion_state", "experiments")) {
            val e = StateRegistry.byId(id)
            assertNotNull("缺旧域 $id", e)
            assertEquals("$id 应为旧位置只读", StateLifecycle.LEGACY_READ_ONLY, e!!.lifecycle)
            assertFalse("$id 旧文件不再入白名单", e.inFullBackup)
            assertTrue("$id 需声明删除计划", e.deleteAfter.isNotBlank())
        }
    }

    @Test
    fun `Phase 2 C 批向量状态旧 JSON 只读且不入备份白名单`() {
        for (id in listOf("embedding_config", "vdb_space_bind", "zvec_migrated")) {
            val e = StateRegistry.byId(id)
            assertNotNull("缺 C 批旧域 $id", e)
            assertEquals("$id 应为旧位置只读", StateLifecycle.LEGACY_READ_ONLY, e!!.lifecycle)
            assertFalse("$id 旧文件不再入白名单", e.inFullBackup)
            assertTrue("$id 真相源应指向 state.db", e.sourceOfTruth.contains("state.db state_kv"))
            assertTrue("$id 需声明删除计划", e.deleteAfter.isNotBlank())
        }
        for (rel in listOf("embedding_config.json", "vdb_space_bind.json", "zvec_migrated.json")) {
            assertFalse("白名单不得含旧文件 $rel", rel in FullBackupCore.WHITELIST)
        }
    }

    @Test
    fun `Phase 2 B 批旧 JSON 只读且并入共享状态库真相源`() {
        for (id in listOf(
            "kb_docs", "skill_candidates", "panel_user_templates", "mind_now",
            "mind_state", "llama_server_flags", "ubuntu_mcp"
        )) {
            val e = StateRegistry.byId(id)
            assertNotNull("缺 B 批旧域 $id", e)
            assertEquals("$id 应为旧位置只读", StateLifecycle.LEGACY_READ_ONLY, e!!.lifecycle)
            assertFalse("$id 旧文件不再入白名单", e.inFullBackup)
            assertTrue("$id 真相源应指向 state.db", e.sourceOfTruth.contains("state.db state_kv"))
            assertTrue("$id 需声明删除计划", e.deleteAfter.isNotBlank())
        }
    }
}

/** 执行域 IPC 契约向量（tools/tests/vectors/ipc_execution.json）Kotlin 侧消费与契约镜像守卫。 */
class IpcEnvelopeTest {

    private val contractFile get() = File("../contracts/ipc_execution.v1.json")
    private val vectorFile get() = File("../tools/tests/vectors/ipc_execution.json")

    @Test
    fun `Kotlin 契约常量与 contracts 文件逐项一致`() {
        val c = Json.parseToJsonElement(contractFile.readText()).jsonObject
        assertEquals(IpcContract.PROTOCOL, c.getValue("protocol").jsonPrimitive.content)
        assertEquals(IpcContract.VERSION, c.getValue("version").jsonPrimitive.content.toInt())
        assertEquals(IpcContract.DOMAIN, c.getValue("domain").jsonPrimitive.content)
        assertEquals(
            IpcContract.ENVELOPE_FIELDS,
            c.getValue("envelope_fields").jsonArray.map { it.jsonPrimitive.content }
        )
        val types = c.getValue("types").jsonObject
        assertEquals(IpcContract.TYPES, types.keys.toList())
        for ((type, schemaEl) in types) {
            val schema = schemaEl.jsonObject
            val expected = LinkedHashMap<String, Pair<String, Boolean>>()
            for ((k, v) in schema.getValue("payload_required").jsonObject) {
                expected[k] = v.jsonPrimitive.content to true
            }
            for ((k, v) in schema.getValue("payload_optional").jsonObject) {
                expected[k] = v.jsonPrimitive.content to false
            }
            val actual = IpcContract.SCHEMAS.getValue(type).fields
                .associate { it.name to (it.type to it.required) }
            assertEquals("$type payload schema 漂移", expected, actual)
        }
        assertEquals(
            IpcContract.OUTPUT_STREAMS,
            c.getValue("output_streams").jsonArray.map { it.jsonPrimitive.content }
        )
        assertEquals(
            IpcContract.STATUS_VALUES,
            c.getValue("status_values").jsonArray.map { it.jsonPrimitive.content }
        )
    }

    @Test
    fun `契约向量 valid 通过 invalid 同拒且可 round-trip`() {
        val vec = Json.parseToJsonElement(vectorFile.readText()).jsonObject
        for (el in vec.getValue("valid").jsonArray) {
            val o = el.jsonObject
            val name = o.getValue("name").jsonPrimitive.content
            val envObj = o.getValue("envelope").jsonObject
            val env = IpcEnvelope.parse(envObj.toString())
            assertEquals(name, o.getValue("expect_type").jsonPrimitive.content, env.type)
            assertEquals(
                name,
                o.getValue("expect_correlation_id").jsonPrimitive.content,
                env.correlationId
            )
            val round = IpcEnvelope.parse(env.toJson())
            assertEquals(name, env, round)
        }
        for (el in vec.getValue("invalid").jsonArray) {
            val o = el.jsonObject
            val name = o.getValue("name").jsonPrimitive.content
            val json = o.getValue("envelope").jsonObject.toString()
            assertThrows("$name 应被拒绝", IllegalArgumentException::class.java) {
                IpcEnvelope.parse(json)
            }
        }
    }

    @Test
    fun `create 自动生成 id 与 ts 并校验 correlationId 与 payload`() {
        val payload = buildJsonObject {
            put("logId", 9)
            put("scriptId", 3)
            put("scriptPath", "a.py")
            put("scriptName", "a.py")
            put("extrasJson", "{}")
        }
        val env = IpcEnvelope.create("exec-9", IpcContract.TYPE_START, payload)
        assertTrue(env.id.isNotBlank())
        assertTrue(env.ts > 0)
        assertEquals(env, IpcEnvelope.parse(env.toJson()))
        assertThrows(IllegalArgumentException::class.java) {
            IpcEnvelope.create(" ", IpcContract.TYPE_START, payload)
        }
        assertThrows(IllegalArgumentException::class.java) {
            IpcEnvelope.create("exec-9", IpcContract.TYPE_START, buildJsonObject { put("logId", 9) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            IpcEnvelope.parse("{not json")
        }
    }
}
