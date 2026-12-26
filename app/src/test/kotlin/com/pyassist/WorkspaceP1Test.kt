package com.pyassist

import com.pyassist.data.FullBackupCore
import com.pyassist.data.ScannedNode
import com.pyassist.data.ScannedWorkflow
import com.pyassist.data.WorkspaceManager
import com.pyassist.data.db.NodeEntity
import com.pyassist.data.db.WorkflowEntity
import com.pyassist.webapp.WebAppStore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 产物归工作区 P1 纯逻辑用例：manifest uuid / 三族对账计划 / 路径改道 / 备份三族映射与恢复落点。 */
class WorkspaceP1Test {

    // ─── manifest uuid 补写与解析 ───

    @Test
    fun `manifest 无 uuid 字段解析为空串 写出后回读一致`() {
        val dir = createTempDir()
        File(dir, "manifest.json").writeText("""{"name":"天气","permissions":["state"]}""")
        val m = WebAppStore.readManifest(dir)
        assertEquals("", m.uuid)
        assertEquals("天气", m.name)
        WebAppStore.writeManifest(dir, m.copy(uuid = "u-1"))
        val m2 = WebAppStore.readManifest(dir)
        assertEquals("u-1", m2.uuid)
        assertEquals("天气", m2.name)   // 其他字段不丢
        assertEquals(listOf("state"), m2.permissions)
    }

    @Test
    fun `ensureUuid 缺则补写 已有不动 幂等`() {
        val dir = createTempDir()
        File(dir, "manifest.json").writeText("""{"name":"a"}""")
        val m1 = WebAppStore.ensureUuid(dir)!!
        assertTrue(m1.uuid.isNotBlank())
        val m2 = WebAppStore.ensureUuid(dir)!!
        assertEquals(m1.uuid, m2.uuid)   // 幂等：不重新生成
        // 读坏的目录返回 null
        val bad = createTempDir()
        File(bad, "manifest.json").writeText("{oops")
        assertNull(WebAppStore.ensureUuid(bad))
    }

    // ─── 工作流 文件↔DB 索引同步（planWorkflowReconcile 三态 + 幂等） ───

    private fun wfRow(id: Long, name: String, graph: String, filePath: String) = WorkflowEntity(
        id = id, name = name, graphJson = graph, filePath = filePath, createdAt = 1, updatedAt = 1
    )

    @Test
    fun `工作流对账 新文件登记 外部改文件同步镜像 无变化零写入`() {
        val dir = createTempDir()
        val fNew = File(dir, "日报.workflow.json").apply { writeText("""{"nodes":[]}""") }
        val fKept = File(dir, "老.workflow.json").apply { writeText("""{"nodes":[1]}""") }
        val fChanged = File(dir, "改.workflow.json").apply { writeText("""{"v":2}""") }
        val rows = listOf(
            wfRow(1, "老", """{"nodes":[1]}""", fKept.absolutePath),          // 无变化
            wfRow(2, "改", """{"v":1}""", fChanged.absolutePath),             // 外部改过文件 → 镜像同步
            wfRow(3, "失踪", "{}", File(dir, "不在.workflow.json").absolutePath) // 文件失踪 → 行保留（不在计划里）
        )
        val scanned = listOf(fNew, fKept, fChanged).map {
            ScannedWorkflow(it, it.name.removeSuffix(".workflow.json"), it.readText())
        }
        val plan = WorkspaceManager.planWorkflowReconcile(scanned, rows, 9)
        assertEquals(1, plan.inserts.size)
        assertEquals("日报", plan.inserts[0].name)
        assertEquals(fNew.absolutePath, plan.inserts[0].filePath)
        assertEquals("""{"nodes":[]}""", plan.inserts[0].graphJson)   // 镜像随登记落列
        assertEquals(1, plan.mirrorSyncs.size)
        assertEquals("""{"v":2}""", plan.mirrorSyncs[0].graphJson)
        assertEquals(2L, plan.mirrorSyncs[0].id)

        // 幂等：把计划应用到行集再跑一遍 → 零写入
        val applied = rows.map { r -> plan.mirrorSyncs.find { it.id == r.id } ?: r } + plan.inserts
        val plan2 = WorkspaceManager.planWorkflowReconcile(scanned, applied, 10)
        assertTrue(plan2.inserts.isEmpty())
        assertTrue(plan2.mirrorSyncs.isEmpty())
    }

    @Test
    fun `工作流对账 外部重命名=新文件再登记 旧行保留`() {
        val dir = createTempDir()
        val old = File(dir, "旧名.workflow.json").apply { writeText("{}") }
        val row = wfRow(1, "旧名", "{}", old.absolutePath)
        old.renameTo(File(dir, "新名.workflow.json"))
        val renamed = File(dir, "新名.workflow.json")
        val plan = WorkspaceManager.planWorkflowReconcile(
            listOf(ScannedWorkflow(renamed, "新名", "{}")), listOf(row), 9
        )
        assertEquals(1, plan.inserts.size)          // 新文件登记新行
        assertEquals("新名", plan.inserts[0].name)
        assertTrue(plan.mirrorSyncs.isEmpty())      // 旧行不动（filePath 失踪，镜像兜底仍可跑）
    }

    // ─── 节点 三态 + 幂等（planNodeReconcile） ───

    private fun nodeRow(id: Long, name: String, scriptPath: String, uuid: String) = NodeEntity(
        id = id, name = name, category = "网络", nodeType = "action",
        scriptPath = scriptPath, manifestJson = "{}", uuid = uuid, createdAt = 1, updatedAt = 1
    )

    @Test
    fun `节点对账 新文件登记补头 同uuid跟随重命名 路径在库身份漂移纠偏`() {
        val dir = createTempDir()
        val fNew = File(dir, "新节点.py")                       // 无身份行 → 登记 + 补头
        val fRenamed = File(dir, "改名了.py")                   // 带旧行 uuid → 跟随
        val fDrift = File(dir, "漂移.py")                       // 路径已登记但 uuid 变了 → 纠偏
        val scanned = listOf(
            ScannedNode(fNew, null),
            ScannedNode(fRenamed, "u-old"),
            ScannedNode(fDrift, "u-new")
        )
        val rows = listOf(
            nodeRow(1, "旧名", File(dir, "旧名.py").absolutePath, "u-old"),   // 旧名.py 已被外部改名为 改名了.py
            nodeRow(2, "漂移", fDrift.absolutePath, "u-drift")
        )
        val plan = WorkspaceManager.planNodeReconcile(scanned, rows, 9)
        assertEquals(1, plan.inserts.size)
        assertEquals("新节点", plan.inserts[0].name)
        assertEquals("自定义", plan.inserts[0].category)
        assertEquals(fNew.absolutePath, plan.inserts[0].scriptPath)
        assertEquals(setOf(fNew), plan.headerPatches.keys)      // 只有无头新文件要补身份行
        assertEquals(2, plan.updates.size)
        val follow = plan.updates.first { it.id == 1L }
        assertEquals("改名了", follow.name)                     // 跟随外部重命名
        assertEquals(fRenamed.absolutePath, follow.scriptPath)
        val drift = plan.updates.first { it.id == 2L }
        assertEquals("u-new", drift.uuid)                       // 以文件头为准纠偏

        // 幂等：应用计划后重跑 → 零写入（补头后的文件带上身份行再扫）
        val applied = rows.map { r -> plan.updates.find { it.id == r.id } ?: r } + plan.inserts
        val scanned2 = listOf(
            ScannedNode(fNew, plan.inserts[0].uuid),
            ScannedNode(fRenamed, "u-old"),
            ScannedNode(fDrift, "u-new")
        )
        val plan2 = WorkspaceManager.planNodeReconcile(scanned2, applied, 10)
        assertTrue(plan2.inserts.isEmpty())
        assertTrue(plan2.updates.isEmpty())
        assertTrue(plan2.headerPatches.isEmpty())
    }

    // ─── 目录搬迁路径改道（rebasePath） ───

    @Test
    fun `路径根前缀改写 只在旧根下才改`() {
        val old = "/sdcard/Documents/PyAssist/webapps"
        val new = "/data/data/com.pyassist/files/workspace/webapps"
        assertEquals(
            "$new/天气/py/a.py",
            WorkspaceManager.rebasePath("$old/天气/py/a.py", old, new)
        )
        assertNull(WorkspaceManager.rebasePath("/other/天气/a.py", old, new))
        // 前缀但不能吃分隔符边界：webapps2 不算 webapps 下
        assertNull(WorkspaceManager.rebasePath("$old" + "2/x.py", old, new))
    }

    // ─── workspace_root 标记（markedRoot / stripUuidHeader） ───

    @Test
    fun `markedRoot 正常解析 损坏缺失空值全回落`() {
        val filesDir = createTempDir()
        val fallback = File(filesDir, "workspace")
        // 缺失
        assertEquals(fallback, WorkspaceManager.markedRoot(filesDir, fallback))
        // 正常
        File(filesDir, WorkspaceManager.MARKER_FILE).writeText("""{"root":"/sdcard/Documents/PyAssist"}""")
        assertEquals(File("/sdcard/Documents/PyAssist"), WorkspaceManager.markedRoot(filesDir, fallback))
        // 损坏
        File(filesDir, WorkspaceManager.MARKER_FILE).writeText("{oops")
        assertEquals(fallback, WorkspaceManager.markedRoot(filesDir, fallback))
        // 空 root
        File(filesDir, WorkspaceManager.MARKER_FILE).writeText("""{"root":""}""")
        assertEquals(fallback, WorkspaceManager.markedRoot(filesDir, fallback))
    }

    @Test
    fun `stripUuidHeader 只剥首部身份行`() {
        assertEquals("print(1)", WorkspaceManager.stripUuidHeader("# @uuid u-1\nprint(1)", "python"))
        assertEquals("# 普通注释\nprint(1)", WorkspaceManager.stripUuidHeader("# 普通注释\nprint(1)", "python"))
        assertEquals("x()", WorkspaceManager.stripUuidHeader("// @uuid u\nx()", "javascript"))
    }

    // ─── 备份：三族采集映射与恢复落点 ───

    @Test
    fun `采集 三族从工作区根优先 旧位置合并 同名工作区赢 workspace 遍历跳过三族`() {
        val root = createTempDir("bksrc")
        val filesDir = File(root, "files").apply { mkdirs() }
        val wsRoot = File(filesDir, "workspace")   // 默认根形态：ws 在 filesDir 内
        // 工作区根三族
        File(wsRoot, "webapps/天气/manifest.json").apply { parentFile?.mkdirs(); writeText("""{"name":"w"}""") }
        File(wsRoot, "nodes/天气查询.py").apply { parentFile?.mkdirs(); writeText("# n") }
        File(wsRoot, "workflows/日报.workflow.json").apply { parentFile?.mkdirs(); writeText("{}") }
        File(wsRoot, "scripts/1.py").apply { parentFile?.mkdirs(); writeText("print(1)") }
        // 旧位置：一个未迁入容器 + 一个与工作区同名的容器（撞名工作区赢）
        File(filesDir, "webapps/旧容器/manifest.json").apply { parentFile?.mkdirs(); writeText("{}") }
        File(filesDir, "webapps/天气/manifest.json").apply { parentFile?.mkdirs(); writeText("""{"name":"old"}""") }

        val entries = FullBackupCore.collectFiles(filesDir, includeWorkspace = true, workspaceRoot = wsRoot)
        val paths = entries.map { it.second }.toSet()
        assertTrue("files/webapps/天气/manifest.json" in paths)
        assertTrue("files/webapps/旧容器/manifest.json" in paths)
        assertTrue("files/nodes/天气查询.py" in paths)
        assertTrue("files/workflows/日报.workflow.json" in paths)
        // workspace 遍历不收三族子目录（防重复）
        assertFalse(paths.any { it.startsWith("files/workspace/webapps/") })
        assertFalse(paths.any { it.startsWith("files/workspace/nodes/") })
        assertFalse(paths.any { it.startsWith("files/workspace/workflows/") })
        assertTrue("files/workspace/scripts/1.py" in paths)
        // 撞名工作区赢：天气 的 manifest 内容来自工作区根
        val weather = entries.first { it.second == "files/webapps/天气/manifest.json" }
        assertTrue(weather.first.readText().contains("w"))
        // zip 路径无重复
        assertEquals(paths.size, entries.size)
    }

    @Test
    fun `恢复 三族落当前工作区根 旧位置一并清空`() {
        val root = createTempDir("src")
        val filesDir = File(root, "files").apply { mkdirs() }
        val dbFile = File(root, "databases/pyassist.db").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(1)) }
        val prefsDir = File(root, "shared_prefs").apply { mkdirs() }
        File(filesDir, "webapps/w1/manifest.json").apply { parentFile?.mkdirs(); writeText("""{"name":"w"}""") }
        File(filesDir, "nodes/5.py").apply { parentFile?.mkdirs(); writeText("# node") }
        val zip = File(root, "b.pabackup")
        FullBackupCore.buildZip(
            filesDir, dbFile, prefsDir, zip,
            includeWorkspace = false, schemaVersion = 23,
            versionCode = 1, versionName = "0.1.0", deviceModel = "T"
        )
        val pf = FullBackupCore.preflight(zip)

        // 目标环境：自定义工作区根 + 两处旧残留
        val dst = createTempDir("dst")
        val dFiles = File(dst, "files").apply { mkdirs() }
        val dDb = File(dst, "databases/pyassist.db").apply { parentFile?.mkdirs() }
        val dPrefs = File(dst, "shared_prefs").apply { mkdirs() }
        val dWs = File(dst, "sdcard/PyAssist")
        File(dFiles, "webapps/stale/manifest.json").apply { parentFile?.mkdirs(); writeText("{}") }
        File(dWs, "webapps/stale2/manifest.json").apply { parentFile?.mkdirs(); writeText("{}") }

        FullBackupCore.applyRestore(zip, dFiles, dDb, dPrefs, pf, workspaceRoot = dWs)
        // 三族落当前工作区根
        assertEquals("""{"name":"w"}""", File(dWs, "webapps/w1/manifest.json").readText())
        assertEquals("# node", File(dWs, "nodes/5.py").readText())
        // 不落旧位置
        assertFalse(File(dFiles, "webapps/w1/manifest.json").exists())
        // 两处残留都清掉
        assertFalse(File(dFiles, "webapps/stale").exists())
        assertFalse(File(dWs, "webapps/stale2").exists())
    }

    @Test
    fun `唯一文件名 workflow 扩展名 双段后缀正确递增`() {
        val dir = createTempDir()
        assertEquals(
            "日报.workflow.json",
            WorkspaceManager.uniqueScriptFile(dir, "日报", "workflow.json").name
        )
        File(dir, "日报.workflow.json").writeText("{}")
        assertEquals(
            "日报-2.workflow.json",
            WorkspaceManager.uniqueScriptFile(dir, "日报", "workflow.json").name
        )
    }
}
