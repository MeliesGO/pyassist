package com.pyassist

import com.pyassist.data.ScriptRepository
import com.pyassist.data.ScannedScript
import com.pyassist.data.WorkspaceManager
import com.pyassist.data.db.ScriptEntity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 产物归工作区 P0 纯逻辑用例：命名去重 / uuid 身份行解析补写 / reconcile 三态 / 对账幂等。 */
class WorkspaceReconcileTest {

    // ─── 命名去重（名-2 递增） ───

    @Test
    fun `重名递增 名-2 名-3 跳号取首个空位`() {
        assertEquals("天气.py", WorkspaceManager.uniqueFileName(emptySet(), "天气", "py"))
        assertEquals("天气-2.py", WorkspaceManager.uniqueFileName(setOf("天气.py"), "天气", "py"))
        assertEquals(
            "天气-3.py",
            WorkspaceManager.uniqueFileName(setOf("天气.py", "天气-2.py"), "天气", "py")
        )
        // -2 被删后下次复用 -2（取首个空位）
        assertEquals(
            "天气-2.py",
            WorkspaceManager.uniqueFileName(setOf("天气.py", "天气-3.py"), "天气", "py")
        )
        // 扩展名参与占位判断：weather.js 与 weather.py 互不冲突
        assertEquals("weather.js", WorkspaceManager.uniqueFileName(setOf("weather.py"), "weather", "js"))
    }

    @Test
    fun `uniqueScriptFile 按目录现状去重 中文空格名原样保留`() {
        val dir = createTempDir()
        assertEquals("微信语音播报.py", WorkspaceManager.uniqueScriptFile(dir, "微信语音播报", "py").name)
        File(dir, "微信语音播报.py").writeText("x")
        assertEquals("微信语音播报-2.py", WorkspaceManager.uniqueScriptFile(dir, "微信语音播报", "py").name)
        File(dir, "my script.js").writeText("x")
        assertEquals("my script-2.js", WorkspaceManager.uniqueScriptFile(dir, "my script", "js").name)
    }

    @Test
    fun `文件名消毒 保留字符换下划线 空白回退`() {
        assertEquals("a_b_c", WorkspaceManager.sanitizeFileName("a/b\\c"))
        assertEquals("a_b", WorkspaceManager.sanitizeFileName("a:b"))
        assertEquals("脚本", WorkspaceManager.sanitizeFileName("  "))
        assertEquals("微信 语音", WorkspaceManager.sanitizeFileName("微信 语音"))
    }

    // ─── uuid 身份行（py 与 js 两种注释） ───

    @Test
    fun `身份行解析 py 井号 js 双斜 互不串台`() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        assertEquals(uuid, WorkspaceManager.parseUuidHeader(listOf("# @uuid $uuid", "print(1)"), ScriptRepository.LANG_PYTHON))
        assertEquals(uuid, WorkspaceManager.parseUuidHeader(listOf("// @uuid $uuid", "x()"), ScriptRepository.LANG_JS))
        // py 文件里的 // 行不算身份行，反之亦然
        assertNull(WorkspaceManager.parseUuidHeader(listOf("// @uuid $uuid"), ScriptRepository.LANG_PYTHON))
        assertNull(WorkspaceManager.parseUuidHeader(listOf("# @uuid $uuid"), ScriptRepository.LANG_JS))
        // 容忍行内多余空白
        assertEquals(uuid, WorkspaceManager.parseUuidHeader(listOf("  #  @uuid  $uuid  "), ScriptRepository.LANG_PYTHON))
        // 非首行（第二行）也能取到
        assertEquals(uuid, WorkspaceManager.parseUuidHeader(listOf("# 注释", "# @uuid $uuid"), ScriptRepository.LANG_PYTHON))
    }

    @Test
    fun `ensureUuidHeader 补写头部 幂等不重复`() {
        val uuid = "u-1"
        val py = WorkspaceManager.ensureUuidHeader("print(1)", ScriptRepository.LANG_PYTHON, uuid)
        assertEquals("# @uuid u-1\nprint(1)", py)
        val js = WorkspaceManager.ensureUuidHeader("pyassist.toast(\"hi\");", ScriptRepository.LANG_JS, uuid)
        assertEquals("// @uuid u-1\npyassist.toast(\"hi\");", js)
        // 已有身份行：原样返回（即使传入的 uuid 不同，以文件头为准）
        assertEquals(py, WorkspaceManager.ensureUuidHeader(py, ScriptRepository.LANG_PYTHON, "u-2"))
        assertEquals(js, WorkspaceManager.ensureUuidHeader(js, ScriptRepository.LANG_JS, "u-2"))
    }

    // ─── reconcile 三态 ───

    private fun row(id: Long, uuid: String, path: String, name: String = "旧名"): ScriptEntity =
        ScriptEntity(id = id, name = name, createdAt = 0, updatedAt = 0, uuid = uuid, customPath = path)

    @Test
    fun `新文件登记 无头文件生成 uuid 待补写`() {
        val dir = createTempDir()
        val headed = File(dir, "有头.py")
        val bare = File(dir, "外部放入.js")
        val scanned = listOf(
            ScannedScript(headed, ScriptRepository.LANG_PYTHON, "uuid-a"),
            ScannedScript(bare, ScriptRepository.LANG_JS, null)
        )
        val plan = WorkspaceManager.planReconcile(scanned, emptyList(), now = 1L)
        assertEquals(2, plan.inserts.size)
        val ins = plan.inserts.first { it.name == "有头" }
        assertEquals("uuid-a", ins.uuid)
        assertEquals(headed.absolutePath, ins.customPath)
        assertEquals(ScriptRepository.LANG_PYTHON, ins.language)
        val insBare = plan.inserts.first { it.name == "外部放入" }
        assertEquals(ScriptRepository.LANG_JS, insBare.language)
        assertTrue(insBare.uuid.isNotBlank())
        // 只有无头文件要补写身份行，且补的 uuid 与登记行一致
        assertEquals(mapOf(bare to insBare.uuid), plan.headerPatches)
        assertTrue(plan.pathUpdates.isEmpty())
    }

    @Test
    fun `文件失踪行保留不删 对账零动作`() {
        val gone = row(1, "uuid-g", File(createTempDir(), "没了.py").absolutePath)
        val plan = WorkspaceManager.planReconcile(emptyList(), listOf(gone), now = 1L)
        assertTrue(plan.inserts.isEmpty() && plan.pathUpdates.isEmpty() && plan.headerPatches.isEmpty())
    }

    @Test
    fun `外部重命名 同 uuid 跟随新文件名与路径`() {
        val dir = createTempDir()
        val old = File(dir, "旧名.py")
        val renamed = File(dir, "新名字.py")
        val existing = row(7, "uuid-r", old.absolutePath, name = "旧名")
        val plan = WorkspaceManager.planReconcile(
            listOf(ScannedScript(renamed, ScriptRepository.LANG_PYTHON, "uuid-r")),
            listOf(existing), now = 9L
        )
        assertTrue(plan.inserts.isEmpty() && plan.headerPatches.isEmpty())
        assertEquals(1, plan.pathUpdates.size)
        val upd = plan.pathUpdates[0]
        assertEquals(7L, upd.id)
        assertEquals("新名字", upd.name)
        assertEquals(renamed.absolutePath, upd.customPath)
        assertEquals("uuid-r", upd.uuid)
        // uuid/path 都没变 → 零动作（正常工作区行）
        val steady = WorkspaceManager.planReconcile(
            listOf(ScannedScript(old, ScriptRepository.LANG_PYTHON, "uuid-r")),
            listOf(existing), now = 10L
        )
        assertTrue(steady.inserts.isEmpty() && steady.pathUpdates.isEmpty() && steady.headerPatches.isEmpty())
    }

    @Test
    fun `webapp 登记行不参与对账 身份撞车后者按新身份`() {
        val dir = createTempDir()
        val wa = File(dir, "容器脚本.py")
        // webapp 登记行（webappId 非空）同 uuid：工作区新文件照常登记，不更新不动它
        val waRow = ScriptEntity(
            id = 3, name = "app/容器脚本.py", createdAt = 0, updatedAt = 0,
            uuid = "uuid-w", webappId = "app", customPath = wa.absolutePath
        )
        val plan = WorkspaceManager.planReconcile(
            listOf(ScannedScript(wa, ScriptRepository.LANG_PYTHON, "uuid-w")),
            listOf(waRow), now = 1L
        )
        assertTrue(plan.pathUpdates.isEmpty())
        // webapp 行 uuid 被排除 → 文件按新登记处理（uuid 撞 uuid-w 的行是 webapp 行，不算冲突）
        assertEquals(1, plan.inserts.size)
    }

    // ─── 幂等（跑两遍结果一致） ───

    @Test
    fun `对账幂等 第二轮零写入`() {
        val dir = createTempDir()
        val f1 = File(dir, "甲.py")
        val f2 = File(dir, "乙.js")
        val scanned = listOf(
            ScannedScript(f1, ScriptRepository.LANG_PYTHON, null),   // 无头 → 补写+登记
            ScannedScript(f2, ScriptRepository.LANG_JS, "uuid-b")
        )
        val first = WorkspaceManager.planReconcile(scanned, emptyList(), now = 1L)
        assertEquals(2, first.inserts.size)
        assertEquals(setOf(f1), first.headerPatches.keys)
        // 第一轮产物（登记行 + 补写后的头）作为第二轮输入 → 完全零动作
        val scanned2 = listOf(
            ScannedScript(f1, ScriptRepository.LANG_PYTHON, first.headerPatches.getValue(f1)),
            ScannedScript(f2, ScriptRepository.LANG_JS, "uuid-b")
        )
        val second = WorkspaceManager.planReconcile(scanned2, first.inserts, now = 2L)
        assertTrue(second.inserts.isEmpty() && second.pathUpdates.isEmpty() && second.headerPatches.isEmpty())
    }
}
