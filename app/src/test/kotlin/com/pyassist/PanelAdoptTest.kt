package com.pyassist

import com.pyassist.data.WorkspaceManager
import com.pyassist.ui.panel.PanelDirs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 面板定义迁入与合并扫描用例：isPanelDir 判定 / planPanelsAdopt 三态 / 合并扫描遮蔽 / 绑定路径兜底解析。 */
class PanelAdoptTest {

    // ─── 面板目录判定 ───

    @Test
    fun `isPanelDir 认 panel json 与 yaml 普通目录不认`() {
        val root = createTempDir("panels")
        val jsonDir = File(root, "智能家居").apply { mkdirs() }
        File(jsonDir, "panel.json").writeText("{}")
        val yamlDir = File(root, "旧面板").apply { mkdirs() }
        File(yamlDir, "panel.yaml").writeText("name: x")
        val plainDir = File(root, "普通目录").apply { mkdirs() }
        File(plainDir, "main.py").writeText("x")
        assertTrue(WorkspaceManager.isPanelDir(jsonDir))
        assertTrue(WorkspaceManager.isPanelDir(yamlDir))
        assertFalse(WorkspaceManager.isPanelDir(plainDir))
        assertFalse(WorkspaceManager.isPanelDir(File(root, "不存在")))
        assertFalse(WorkspaceManager.isPanelDir(File(jsonDir, "panel.json")))   // 文件不是目录
    }

    // ─── 迁入计划三态：可移动 / 同名冲突保留旧位 / 非面板（上层先过滤，不入计划） ───

    @Test
    fun `planPanelsAdopt 可移与冲突分流 冲突保留旧位不丢数据`() {
        val plan = WorkspaceManager.planPanelsAdopt(
            legacyPanelNames = listOf("客厅", "卧室", "旧面板"),
            takenNames = setOf("客厅")     // `<ws>/panels` 已有同名 → 冲突保留旧位
        )
        assertEquals(listOf("卧室", "旧面板"), plan.moves)      // 排序后稳定（按 Unicode 码序）
        assertEquals(listOf("客厅"), plan.conflicts)
        // 幂等：全已占 → 全冲突
        val again = WorkspaceManager.planPanelsAdopt(listOf("客厅"), setOf("客厅"))
        assertTrue(again.moves.isEmpty())
        assertEquals(listOf("客厅"), again.conflicts)
    }

    // ─── 合并扫描：新根优先，旧根同名被遮蔽 ───

    @Test
    fun `mergeScans 同目录名取新根 旧根独有保留`() {
        val root = createTempDir("wsp").let { File(it, "panels").apply { mkdirs() } }
        val legacy = createTempDir("legacy")
        fun mkPanel(base: File, dir: String, display: String): File {
            val d = File(base, dir).apply { mkdirs() }
            return File(d, "panel.json").apply { writeText("""{"name":"$display","icon":"🏠"}""") }
        }
        mkPanel(root, "客厅", "客厅新")
        mkPanel(legacy, "客厅", "客厅旧")
        mkPanel(legacy, "卧室", "卧室")
        val merged = PanelDirs.mergeScans(
            com.pyassist.ui.panel.PanelStore.scanPanels(root),
            com.pyassist.ui.panel.PanelStore.scanPanels(legacy)
        )
        assertEquals(2, merged.size)
        // 同名取新根（显示名来自新根定义）
        val living = merged.first { it.third.parentFile?.name == "客厅" }
        assertEquals("客厅新", living.first)
        assertTrue(living.third.path.startsWith(root.path))
        // 旧根独有仍可见（未迁存量只读兼容）
        assertTrue(merged.any { it.third.parentFile?.name == "卧室" })
    }

    // ─── 绑定路径兜底解析（卡级小组件/深链的存量绝对路径） ───

    @Test
    fun `fallbackByDirName 新根优先旧根兜底 yaml 迁移源也能找`() {
        val root = createTempDir("wsp").let { File(it, "panels").apply { mkdirs() } }
        val legacy = createTempDir("legacy")
        File(root, "客厅").apply { mkdirs() }
        File(root, "客厅/panel.json").writeText("{}")
        File(legacy, "旧面板").apply { mkdirs() }
        File(legacy, "旧面板/panel.yaml").writeText("name: x")

        assertEquals(
            File(root, "客厅/panel.json"),
            PanelDirs.fallbackByDirName(root, legacy, "客厅", "panel.json")
        )
        // 请求 panel.json 但只有 yaml → 返回 yaml（渲染层走 legacy 迁移）
        assertEquals(
            File(legacy, "旧面板/panel.yaml"),
            PanelDirs.fallbackByDirName(root, legacy, "旧面板", "panel.json")
        )
        assertNull(PanelDirs.fallbackByDirName(root, legacy, "不存在", "panel.json"))
    }
}
